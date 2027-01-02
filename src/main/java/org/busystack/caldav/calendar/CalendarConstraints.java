package org.busystack.caldav.calendar;

import java.time.*;
import java.time.temporal.Temporal;
import java.util.*;
import net.fortuna.ical4j.model.*;
import net.fortuna.ical4j.model.property.*;
import net.fortuna.ical4j.transform.recurrence.Frequency;
import org.busystack.caldav.calendar.recurrence.TemporalSupport;

/**
 * Application write-boundary checks for RFC 5545 cross-property constraints. Parsing, typed values
 * and their ordinary validators remain iCal4j responsibilities; no recurrence is expanded here.
 */
public final class CalendarConstraints {
  private CalendarConstraints() {}

  /** Apply the same observance constraints to collection properties and request timezones. */
  public static void validateTimezone(net.fortuna.ical4j.model.component.VTimeZone timezone) {
    validate(timezone, null, Map.of());
  }

  static void validate(net.fortuna.ical4j.model.Calendar calendar, Map<Property, String> lexical) {
    for (String name :
        List.of("UID", "LAST-MODIFIED", "URL", "REFRESH-INTERVAL", "SOURCE", "COLOR"))
      if (calendar.getProperties(name).size() > 1) invalid();
    // RFC 7986 §§5.1–2 permits one calendar name and one description per language.
    // A missing tag has the same undetermined language as an explicit "und".
    for (String name : List.of("NAME", Property.DESCRIPTION)) {
      Set<String> languages = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
      for (var property : calendar.getProperties(name)) {
        String language =
            property
                .getParameter(Parameter.LANGUAGE)
                .map(parameter -> Locale.forLanguageTag(parameter.getValue()).toLanguageTag())
                .orElse("und");
        if (!languages.add(language)) invalid();
      }
    }
    for (Component component : calendar.getComponents()) validate(component, null, lexical);
  }

  static void validateRecurrenceIdentity(Temporal start, Temporal identity) {
    sameType(start, identity);
    sameLocalForm(start, identity);
  }

  private static void validate(
      Component component, Component parent, Map<Property, String> lexical) {
    Temporal start = TemporalSupport.date(component, Property.DTSTART);
    boolean event = component.getName().equals(Component.VEVENT);
    boolean task = component.getName().equals(Component.VTODO);
    boolean journal = component.getName().equals(Component.VJOURNAL);
    // RFC 9073 §6.5 and RFC 10051 §12.1. Each nested component has its own original.
    var styled = component.getProperties("STYLED-DESCRIPTION");
    if (styled.size() > 1
        && styled.stream()
                .filter(
                    property ->
                        property
                            .getParameter("DERIVED")
                            .map(parameter -> !parameter.getValue().equalsIgnoreCase("TRUE"))
                            .orElse(true))
                .count()
            != 1) invalid();
    if (journal) JournalConstraints.validate(component, start);
    if (event || task || journal) {
      for (var child : ((ComponentContainer<?>) component).getComponents())
        if (Set.of("PARTICIPANT", "VLOCATION", "VRESOURCE").contains(child.getName()))
          validateNested(child);
      if (component.getProperties("COLOR").size() > 1) invalid();
    }
    if (event && start == null) invalid(); // METHOD is prohibited for stored calendar objects.
    if (event || task) {
      Temporal end = TemporalSupport.date(component, event ? Property.DTEND : Property.DUE);
      Property duration = component.getProperty(Property.DURATION).orElse(null);
      // RFC 10051 §11.1 permits duration-only tasks; events still require DTSTART.
      if (duration != null && (end != null || event && start == null)) invalid();
      if (start != null)
        // §3.8.2.2 applies to every DTEND; §3.6.1 does not give it the
        // singleton restriction used for the preceding property group.
        for (var property : component.getProperties(event ? Property.DTEND : Property.DUE)) {
          Temporal value = ((DateProperty<?>) property).getDate();
          sameType(start, value);
          sameLocalForm(start, value);
          if (compare(start, value) >= 0) invalid();
        }
      for (var memberDuration : component.getProperties(Property.DURATION)) {
        String value = lexical.getOrDefault(memberDuration, memberDuration.getValue());
        positiveDuration(value);
        if (start instanceof LocalDate && value.toUpperCase(Locale.ROOT).contains("T")) invalid();
      }
    }
    if (event || task || journal) {
      Temporal id = TemporalSupport.date(component, Property.RECURRENCE_ID);
      if (id != null && start != null) {
        validateRecurrenceIdentity(start, id);
      }
      for (String name : List.of(Property.RDATE, Property.EXDATE))
        for (var property : component.getProperties(name)) {
          if (property instanceof RDate<?> date && date.getPeriods().isPresent()) {
            if (start instanceof LocalDate) invalid();
            for (var period : date.getPeriods().get()) {
              if (period.getEnd() != null && compare(period.getStart(), period.getEnd()) >= 0)
                invalid();
            }
          } else if (property instanceof DateListProperty<?> dates && start != null)
            for (Temporal date : dates.getDates()) sameType(start, date);
        }
    }
    for (var property : component.getProperties()) {
      String name = property.getName();
      if (name.equals("ESTIMATED-DURATION")) {
        if (!task) invalid();
        positiveDuration(lexical.getOrDefault(property, property.getValue()));
      }
      if (name.equals("TASK-MODE") && (!task || !property.getValue().matches("[A-Za-z0-9-]+")))
        invalid();
      // RFC 10051 §§8,10.2–3: these registered properties have defined
      // placement and syntax even though the upstream validators are empty.
      if (name.equals("REASON")
          && (!Set.of("VSTATUS", "PARTICIPANT").contains(component.getName())
              || !java.net
                  .URI
                  .create(lexical.getOrDefault(property, property.getValue()))
                  .isAbsolute())) invalid();
      if (name.equals("SUBSTATE")
          && (!component.getName().equals("VSTATUS")
              || !property.getValue().matches("[A-Za-z0-9-]+"))) invalid();
      // RFC 5545 §3.8.4.1 forbids participation/identity parameters on
      // alarm and free/busy attendees; a plain alarm delivery address is valid.
      if (Property.ATTENDEE.equals(name)
          && Set.of(Component.VALARM, Component.VFREEBUSY).contains(component.getName()))
        for (String parameter :
            List.of(
                "CUTYPE",
                "MEMBER",
                "ROLE",
                "PARTSTAT",
                "RSVP",
                "DELEGATED-TO",
                "DELEGATED-FROM",
                "SENT-BY",
                "CN",
                "DIR")) if (property.getParameter(parameter).isPresent()) invalid();
      if (Property.ACKNOWLEDGED.equals(name)
          && (!component.getName().equals(Component.VALARM)
              || !(property instanceof DateProperty<?> date)
              || !utc(date.getDate()))) invalid();
      if (Property.COMPLETED.equals(name) && !task) invalid();
      if (Property.PERCENT_COMPLETE.equals(name)
          && !task
          && !component.getName().equals("PARTICIPANT")) invalid();
      if (Set.of(Property.ACTION, Property.TRIGGER, Property.REPEAT).contains(name)
          && !component.getName().equals(Component.VALARM)) invalid();
      if (property instanceof Geo geo
          && (geo.getLatitude().abs().compareTo(java.math.BigDecimal.valueOf(90)) > 0
              || geo.getLongitude().abs().compareTo(java.math.BigDecimal.valueOf(180)) > 0))
        invalid();
      if (property instanceof RRule<?> rule) rule(rule, start, component.getName());
      if (property instanceof DateProperty<?> date) {
        Temporal value = date.getDate();
        if (Set.of(Property.DTSTAMP, Property.CREATED, Property.LAST_MODIFIED, Property.COMPLETED)
                .contains(property.getName())
            && !utc(value)) invalid();
        if (property.getParameter(Parameter.TZID).isPresent()
            && (value instanceof LocalDate || utc(value))) invalid();
      }
    }
    if (component.getName().equals(Component.VALARM)) alarm(component, parent, lexical);
    if (component.getName().equals("PARTICIPANT"))
      for (String name : List.of("REASON", Property.PERCENT_COMPLETE))
        if (component.getProperties(name).size() > 1) invalid();
    if (component.getName().equals("VSTATUS")) {
      if (parent == null
          || !Set.of("VTODO", "VEVENT", "VJOURNAL", "PARTICIPANT", "VFREEBUSY")
              .contains(parent.getName())
          || parent.getProperties(Property.STATUS).size() != 1
          || component.getProperties(Property.STATUS).size() != 1) invalid();
      for (String name :
          List.of(Property.DESCRIPTION, Property.DTSTAMP, "REASON", "SUBSTATE", Property.SUMMARY))
        if (component.getProperties(name).size() > 1) invalid();
      // The official VStatus model has no validators yet; validate its original properties.
      for (var property : component.getProperties()) if (property.validate().hasErrors()) invalid();
    }
    if (component instanceof ComponentContainer<?> children)
      for (Component child : children.getComponents()) validate(child, component, lexical);
  }

  private static void rule(RRule<?> property, Temporal start, String component) {
    var rule = property.getRecur();
    Temporal until = rule.getUntil();
    if (start != null && until != null) {
      sameType(start, until);
      if (component.equals("STANDARD") || component.equals("DAYLIGHT")) {
        if (!utc(until)) invalid();
      } else if (start instanceof LocalDateTime) {
        if (!(until instanceof LocalDateTime)) invalid();
      } else if (!(start instanceof LocalDate) && !utc(until)) invalid();
    }
    Frequency frequency = rule.getFrequency();
    for (var day : rule.getDayList()) {
      int ordinal = day.getOffset();
      if (Math.abs(ordinal) > 53
          || ordinal != 0 && frequency != Frequency.MONTHLY && frequency != Frequency.YEARLY
          || ordinal != 0 && frequency == Frequency.YEARLY && !rule.getWeekNoList().isEmpty())
        invalid();
    }
    if (!rule.getMonthDayList().isEmpty() && frequency == Frequency.WEEKLY
        || !rule.getYearDayList().isEmpty()
            && Set.of(Frequency.DAILY, Frequency.WEEKLY, Frequency.MONTHLY).contains(frequency)
        || !rule.getWeekNoList().isEmpty() && frequency != Frequency.YEARLY) invalid();
    for (var values :
        List.of(
            rule.getMonthDayList(),
            rule.getYearDayList(),
            rule.getWeekNoList(),
            rule.getSetPosList())) if (values.contains(0)) invalid();
    if (!rule.getSetPosList().isEmpty()
        && rule.getDayList().isEmpty()
        && rule.getMonthDayList().isEmpty()
        && rule.getYearDayList().isEmpty()
        && rule.getWeekNoList().isEmpty()
        && rule.getMonthList().isEmpty()
        && rule.getHourList().isEmpty()
        && rule.getMinuteList().isEmpty()
        && rule.getSecondList().isEmpty()) invalid();
    // DATE BYHOUR/BYMINUTE/BYSECOND are intentionally not rejected: §3.3.10 requires ignoring them.
  }

  private static void alarm(Component alarm, Component parent, Map<Property, String> lexical) {
    if (alarm.getProperties(Property.ACTION).size() != 1
        || alarm.getProperties(Property.TRIGGER).size() != 1
        || alarm.getProperties(Property.ACKNOWLEDGED).size() > 1) invalid();
    if (alarm.getProperties("UID").size() > 1 || alarm.getProperties("PROXIMITY").size() > 1)
      invalid();
    String proximity =
        alarm.getProperty("PROXIMITY").map(Property::getValue).orElse("").toUpperCase(Locale.ROOT);
    if (alarm.getProperty("PROXIMITY").isPresent() && !proximity.matches("[A-Z0-9-]+")) invalid();
    int locations = 0;
    if (alarm instanceof ComponentContainer<?> children)
      for (var child : children.getComponents())
        if (child.getName().equals("VLOCATION")) {
          if (proximity.isEmpty()) invalid();
          validateNested(child);
          locations++;
        }
    if (Set.of("ARRIVE", "DEPART").contains(proximity) && locations == 0) invalid();
    String action = alarm.getRequiredProperty(Property.ACTION).getValue().toUpperCase(Locale.ROOT);
    if (!action.matches("[A-Z0-9-]+")) invalid();
    if (action.equals("DISPLAY") || action.equals("EMAIL"))
      if (alarm.getProperties(Property.DESCRIPTION).size() != 1) invalid();
    if (action.equals("EMAIL")
        && (alarm.getProperties(Property.SUMMARY).size() != 1
            || alarm.getProperties(Property.ATTENDEE).isEmpty())) invalid();
    if (action.equals("AUDIO")
        && (alarm.getProperties(Property.ATTACH).size() > 1
            || alarm.getProperties(Property.ATTACH).stream()
                .anyMatch(a -> a.getParameter("ORDER").isPresent())
            || alarm.getProperty(Property.DESCRIPTION).isPresent())) invalid();
    if (action.equals("DISPLAY") && alarm.getProperty(Property.ATTACH).isPresent()) invalid();
    if (Set.of("DISPLAY", "AUDIO").contains(action)
        && (alarm.getProperty(Property.ATTENDEE).isPresent()
            || alarm.getProperty(Property.SUMMARY).isPresent())) invalid();
    Property duration = alarm.getProperty(Property.DURATION).orElse(null);
    Property repeat = alarm.getProperty(Property.REPEAT).orElse(null);
    if (alarm.getProperties(Property.DURATION).size() > 1
        || alarm.getProperties(Property.REPEAT).size() > 1) invalid();
    if ((duration == null) != (repeat == null)) invalid();
    if (duration != null) positiveDuration(lexical.getOrDefault(duration, duration.getValue()));
    var trigger = alarm.getProperty(Property.TRIGGER).orElse(null);
    if (!(trigger instanceof Trigger value))
      return; // Ordinary mandatory-property validation runs first.
    if (value.getDate() != null) {
      if (!utc(value.getDate()) || trigger.getParameter(Parameter.RELATED).isPresent()) invalid();
    } else if (parent != null) {
      boolean end =
          trigger
              .getParameter(Parameter.RELATED)
              .map(p -> p.getValue().equalsIgnoreCase("END"))
              .orElse(false);
      boolean start = parent.getProperty(Property.DTSTART).isPresent();
      if (!end && !start) invalid();
      if (end) {
        boolean explicit =
            parent
                .getProperty(
                    parent.getName().equals(Component.VTODO) ? Property.DUE : Property.DTEND)
                .isPresent();
        if (!explicit && !(start && parent.getProperty(Property.DURATION).isPresent())) invalid();
      }
    }
  }

  private static void positiveDuration(String value) {
    var duration = TemporalSupport.duration(value);
    if (duration.days() < 0
        || duration.clock().isNegative()
        || duration.days() == 0 && duration.clock().isZero()) invalid();
  }

  private static void sameType(Temporal first, Temporal second) {
    if ((first instanceof LocalDate) != (second instanceof LocalDate)) invalid();
  }

  private static void sameLocalForm(Temporal first, Temporal second) {
    // RFC 5545 §§3.8.2.2–3,3.8.4.4: the plain local (floating)
    // form is required if and only if DTSTART uses that form.
    if ((first instanceof LocalDateTime) != (second instanceof LocalDateTime)) invalid();
  }

  /** Floating and absolute DATE-TIMEs cannot be ordered without collection timezone context. */
  private static int compare(Temporal first, Temporal second) {
    if (first instanceof LocalDate a && second instanceof LocalDate b) return a.compareTo(b);
    if (first instanceof LocalDateTime a && second instanceof LocalDateTime b)
      return a.compareTo(b);
    if (!(first instanceof LocalDateTime) && !(second instanceof LocalDateTime))
      return TemporalSupport.instant(first, ZoneOffset.UTC)
          .compareTo(TemporalSupport.instant(second, ZoneOffset.UTC));
    return -1;
  }

  private static boolean utc(Temporal value) {
    return value instanceof Instant
        || value instanceof OffsetDateTime offset && offset.getOffset().equals(ZoneOffset.UTC)
        || value instanceof ZonedDateTime zoned
            && zoned.getOffset().equals(ZoneOffset.UTC)
            && zoned.getZone() instanceof ZoneOffset;
  }

  private static void validateNested(Component child) {
    // RFC 10051 §12.1 defines VSTATUS without a UID. CalendarConstraints validates it.
    if (child.getName().equals("VSTATUS")) return;
    if (child.getProperties(Property.UID).size() != 1
        || child.getRequiredProperty(Property.UID).getValue().isBlank()) invalid();
    boolean participant = child.getName().equals("PARTICIPANT");
    if (participant && child.getProperties("PARTICIPANT-TYPE").size() != 1) invalid();
    Set<String> singleton =
        switch (child.getName()) {
          case "PARTICIPANT" ->
              Set.of(
                  "CALENDAR-ADDRESS",
                  Property.CREATED,
                  Property.DESCRIPTION,
                  Property.DTSTAMP,
                  Property.GEO,
                  Property.LAST_MODIFIED,
                  Property.PRIORITY,
                  Property.SEQUENCE,
                  Property.STATUS,
                  Property.SUMMARY,
                  Property.URL);
          case "VLOCATION" -> Set.of(Property.DESCRIPTION, Property.GEO, "LOCATION-TYPE", "NAME");
          case "VRESOURCE" -> Set.of(Property.DESCRIPTION, Property.GEO, "NAME", "RESOURCE-TYPE");
          default -> throw new IllegalStateException("Unexpected component");
        };
    if (singleton.stream().anyMatch(name -> child.getProperties(name).size() > 1)) invalid();
    if (child instanceof ComponentContainer<?> nested)
      for (Component component : nested.getComponents()) {
        if (!participant
            || !Set.of("VLOCATION", "VRESOURCE", "VSTATUS").contains(component.getName()))
          invalid();
        validateNested(component);
      }
  }

  private static void invalid() {
    throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
  }
}
