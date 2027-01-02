package org.busystack.caldav.calendar;

import java.io.IOException;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import net.fortuna.ical4j.data.ParserException;
import net.fortuna.ical4j.model.Calendar;
import net.fortuna.ical4j.model.Component;
import net.fortuna.ical4j.model.Property;
import net.fortuna.ical4j.model.TimeZoneRegistry;
import org.busystack.caldav.calendar.query.BoundedTimeZoneRegistry;

/** Strict model validation/indexing; admission supplies the authoritative representation octets. */
public final class CalendarContent {
  /** Keeps the calendar's timezone rules alive while its parsed dates are in use. */
  public record Parsed(
      String uid,
      Calendar calendar,
      java.util.Map<Property, String> lexicalValues,
      java.util.Map<String, java.time.Instant> zoneCoverage,
      BoundedTimeZoneRegistry timezones) {
    public Parsed {
      lexicalValues =
          java.util.Collections.unmodifiableMap(new java.util.IdentityHashMap<>(lexicalValues));
      zoneCoverage = java.util.Map.copyOf(zoneCoverage);
    }

    public Parsed(
        String uid,
        Calendar calendar,
        java.util.Map<Property, String> lexicalValues,
        java.util.Map<String, java.time.Instant> zoneCoverage) {
      this(uid, calendar, lexicalValues, zoneCoverage, null);
    }

    public Parsed(String uid, Calendar calendar) {
      this(uid, calendar, java.util.Map.of(), java.util.Map.of());
    }

    public Parsed(String uid, Calendar calendar, java.util.Map<Property, String> lexicalValues) {
      this(uid, calendar, lexicalValues, java.util.Map.of());
    }

    public String lexicalValue(Property property) {
      return lexicalValues.getOrDefault(property, property.getValue());
    }

    public ZoneId zoneId(String tzid) {
      return timezones == null ? TimeZoneRegistry.getGlobalZoneId(tzid) : timezones.getZoneId(tzid);
    }
  }

  public static final int MAX_BYTES = 1048576;

  private static final Set<String> COLLECTION_COMPONENTS =
      Set.of(Component.VEVENT, Component.VTODO, Component.VJOURNAL);

  private CalendarContent() {}

  public static boolean supportsCollectionComponent(String component) {
    return component != null && COLLECTION_COMPONENTS.contains(component);
  }

  /** Apply admission rules only to new writes, including server-side copies. */
  public static Parsed forStorage(byte[] bytes, String supportedComponent) {
    var parsed = parse(bytes, supportedComponent);
    for (var property : parsed.calendar().getProperties())
      CalendarLanguage.checkAdmission(property);
    for (var component : parsed.calendar().getComponents()) validateStoredLinks(component);
    for (var task : parsed.calendar().getComponents(Component.VTODO))
      for (var property : task.getProperties("TASK-MODE"))
        if (!"CLIENT".equalsIgnoreCase(property.getValue()))
          throw new CalendarValidationException(
              CalendarValidationException.Reason.UNSUPPORTED_TASK_MODE);
    return parsed;
  }

  // Apply these input rules on publication, including server-side copies. Preserve access
  // to historical objects that used unqualified links or a general URI as a delegate.
  private static void validateStoredLinks(Component component) {
    for (var property : component.getProperties()) {
      CalendarLanguage.checkAdmission(property);
      // RFC 5545 §3.2.18. The calendar user may use a different address scheme.
      var delegate = property.getParameter("SENT-BY");
      if (delegate.isPresent()
          && !delegate.get().getValue().regionMatches(true, 0, "mailto:", 0, 7))
        throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
      if (property.getName().equals(Property.ATTENDEE)) {
        // RFC 5545 §3.2.12 and RFC 10051 §9.1. The known values are context
        // dependent. Future and experimental participation tokens remain valid.
        String status = parameter(property, "PARTSTAT", "NEEDS-ACTION");
        boolean allowed =
            switch (status) {
              case "COMPLETED", "IN-PROCESS", "FAILED" ->
                  component.getName().equals(Component.VTODO);
              case "TENTATIVE", "DELEGATED" -> !component.getName().equals(Component.VJOURNAL);
              default -> true;
            };
        if (!allowed)
          throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
      }
      if (property.getName().equals(Property.RELATED_TO)) {
        // RFC 9253 §9.1 retains the default PARENT relationship and UID value.
        // Explicit temporal and extension relations can instead name a URI.
        String relation = parameter(property, "RELTYPE", "PARENT");
        String type = parameter(property, "VALUE", "UID");
        if (Set.of("PARENT", "SIBLING", "CHILD").contains(relation) && !type.equals("UID")
            || type.equals("UID") && missingTarget(property))
          throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
      }
      if (property.getName().equals("LINK")) {
        // RFC 9253 §§6.1, 7. LINKREL has no default. XML references require an anchor.
        String type = parameter(property, "VALUE", "");
        if (property.getParameter("LINKREL").isEmpty()
            || type.equals("XML-REFERENCE") && !XmlReference.valid(property.getValue())
            || type.equals("UID") && missingTarget(property))
          throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
      }
    }
    if (component instanceof net.fortuna.ical4j.model.ComponentContainer<?> container)
      for (var child : container.getComponents()) validateStoredLinks(child);
  }

  private static String parameter(Property property, String name, String fallback) {
    return property
        .getParameter(name)
        .map(p -> p.getValue().toUpperCase(java.util.Locale.ROOT))
        .orElse(fallback);
  }

  private static boolean missingTarget(Property property) {
    return property.getValue() == null || property.getValue().isBlank();
  }

  public static Parsed parse(byte[] bytes, String supportedComponent) {
    if (bytes.length == 0 || bytes.length > MAX_BYTES)
      throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
    try {
      String text = CalendarParsingInput.decode(bytes);
      CalendarTextProfile.validate(text);
      var calendar = new AtomicReference<Calendar>();
      var registry = new BoundedTimeZoneRegistry();
      var handler =
          new org.busystack.caldav.calendar.parser.StrictContentHandler(calendar::set, registry);
      var lexical =
          new LexicalContentHandler(
              new org.busystack.caldav.calendar.parser.ParsingLimitsHandler(handler));
      org.busystack.caldav.calendar.parser.ParameterInput.parse(
          CalendarParsingInput.reader(text), lexical);
      Calendar model = calendar.get();
      if (model == null)
        throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
      Set<String> componentTypes = new HashSet<>();
      for (var component : model.getComponents())
        if (!Component.VTIMEZONE.equals(component.getName()))
          componentTypes.add(component.getName());
      if (model.getProperty(Property.METHOD).isPresent() || componentTypes.size() != 1)
        throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_OBJECT);
      validateTimezones(model);
      if (model.validate().hasErrors())
        throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
      CalendarConstraints.validate(model, lexical.values(model));
      String uid = null;
      int masters = 0;
      java.time.temporal.Temporal masterStart = null;
      Set<java.time.temporal.Temporal> recurrenceIds = new HashSet<>();
      for (var component : model.getComponents()) {
        if (Component.VTIMEZONE.equals(component.getName())) continue;
        if (!component.getName().equals(supportedComponent))
          throw new CalendarValidationException(
              CalendarValidationException.Reason.UNSUPPORTED_COMPONENT);
        String current =
            component
                .getProperty(Property.UID)
                .orElseThrow(
                    () ->
                        new CalendarValidationException(
                            CalendarValidationException.Reason.INVALID_DATA))
                .getValue();
        if (current.isBlank() || current.length() > 1024 || (uid != null && !uid.equals(current)))
          throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_OBJECT);
        uid = current;
        var recurrence = component.getProperty(Property.RECURRENCE_ID);
        if (recurrence.isEmpty()) {
          masters++;
          masterStart =
              org.busystack.caldav.calendar.recurrence.TemporalSupport.date(
                  component, Property.DTSTART);
        } else if (!recurrenceIds.add(
            recurrenceKey((net.fortuna.ical4j.model.property.DateProperty<?>) recurrence.get())))
          throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_OBJECT);
      }
      if (uid == null || masters > 1)
        throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_OBJECT);
      if (masterStart != null)
        for (var identity : recurrenceIds)
          CalendarConstraints.validateRecurrenceIdentity(masterStart, identity);
      return new Parsed(uid, model, lexical.values(model), registry.coverage(), registry);
    } catch (CalendarValidationException ex) {
      throw ex;
    } catch (IllegalArgumentException ex) {
      // Library and lexical validation messages may contain submitted values.
      throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
    } catch (IOException | ParserException ex) {
      Throwable nested = ex;
      for (int i = 0; i < 8 && nested != null; i++, nested = nested.getCause()) {
        if (nested instanceof CalendarValidationException invalid) throw invalid;
        if (nested instanceof org.busystack.caldav.calendar.query.QueryException query) throw query;
      }
      // Library exception messages can contain submitted data; never return or log them.
      throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
    }
  }

  private static void validateTimezones(Calendar model) {
    Set<String> defined = new HashSet<>();
    for (var component : model.getComponents(Component.VTIMEZONE)) {
      String id = component.getRequiredProperty(Property.TZID).getValue();
      if (!defined.add(id))
        throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_OBJECT);
    }
    validateTimezoneProperties(model, defined);
    for (var component : model.getComponents()) validateTimezoneTree(component, defined);
  }

  private static void validateTimezoneTree(Component component, Set<String> defined) {
    validateTimezoneProperties(component, defined);
    if (component instanceof net.fortuna.ical4j.model.ComponentContainer<?> nested)
      for (var child : nested.getComponents()) validateTimezoneTree(child, defined);
  }

  private static void validateTimezoneProperties(
      net.fortuna.ical4j.model.PropertyContainer owner, Set<String> defined) {
    for (var property : owner.getProperties())
      for (var parameter : property.getParameters(net.fortuna.ical4j.model.Parameter.TZID))
        if (!defined.contains(parameter.getValue()))
          throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_OBJECT);
  }

  private static java.time.temporal.Temporal recurrenceKey(
      net.fortuna.ical4j.model.property.DateProperty<?> property) {
    var value = property.getDate();
    if (value instanceof java.time.ZonedDateTime date) return date.toInstant();
    if (value instanceof java.time.OffsetDateTime date) return date.toInstant();
    return value;
  }
}
