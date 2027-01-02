package org.busystack.caldav.calendar.parser;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.busystack.caldav.calendar.CalendarTextValues;
import org.busystack.caldav.calendar.DurationSyntax;

/**
 * Check registered property and VALUE alternatives before typed constructors lose their spelling.
 */
final class CalendarPropertyRules {
  private static final Set<String> OBJECT = Set.of("VEVENT", "VTODO", "VJOURNAL");
  private static final Set<String> CALENDAR = Set.of("VCALENDAR");
  private static final Set<String> SCHEDULABLE = Set.of("VEVENT", "VTODO");
  private static final Set<String> OBSERVANCE = Set.of("STANDARD", "DAYLIGHT");
  private static final Set<String> ALARM = Set.of("VALARM");

  // RFC 7986 §5.9 fixes the vocabulary at CSS Color Level 3 §4.3, including spelling aliases.
  private static final Set<String> CSS_COLORS =
      Set.of(
          """
        aliceblue antiquewhite aqua aquamarine azure beige bisque black blanchedalmond blue
        blueviolet brown burlywood cadetblue chartreuse chocolate coral cornflowerblue
        cornsilk crimson cyan darkblue darkcyan darkgoldenrod darkgray darkgreen darkgrey
        darkkhaki darkmagenta darkolivegreen darkorange darkorchid darkred darksalmon
        darkseagreen darkslateblue darkslategray darkslategrey darkturquoise darkviolet
        deeppink deepskyblue dimgray dimgrey dodgerblue firebrick floralwhite forestgreen
        fuchsia gainsboro ghostwhite gold goldenrod gray green greenyellow grey honeydew
        hotpink indianred indigo ivory khaki lavender lavenderblush lawngreen lemonchiffon
        lightblue lightcoral lightcyan lightgoldenrodyellow lightgray lightgreen lightgrey
        lightpink lightsalmon lightseagreen lightskyblue lightslategray lightslategrey
        lightsteelblue lightyellow lime limegreen linen magenta maroon mediumaquamarine
        mediumblue mediumorchid mediumpurple mediumseagreen mediumslateblue mediumspringgreen
        mediumturquoise mediumvioletred midnightblue mintcream mistyrose moccasin navajowhite
        navy oldlace olive olivedrab orange orangered orchid palegoldenrod palegreen
        paleturquoise palevioletred papayawhip peachpuff peru pink plum powderblue purple red
        rosybrown royalblue saddlebrown salmon sandybrown seagreen seashell sienna silver
        skyblue slateblue slategray slategrey snow springgreen steelblue tan teal thistle
        tomato turquoise violet wheat white whitesmoke yellow yellowgreen
        """
              .strip()
              .split("\\s+"));

  private CalendarPropertyRules() {}

  /** RFC 5545 §§3.6–3.8 with RFCs 7986, 9073, 9074, 9253 and 10051. */
  static void validate(
      String context, String property, Map<String, String> parameters, String value) {
    String type = parameters.getOrDefault("VALUE", "").toUpperCase(Locale.ROOT);
    String encoding = parameters.getOrDefault("ENCODING", "8BIT").toUpperCase(Locale.ROOT);
    if (!Set.of("BASE64", "8BIT").contains(encoding)
        || type.equals("BINARY") != encoding.equals("BASE64")) invalid();
    if (!permitted(context, property)) invalid();
    if (parameters.containsKey("ORDER") && singleton(context, property)) invalid();
    boolean explicit =
        switch (property) {
          case "IMAGE",
              "SOURCE",
              "CONFERENCE",
              "REFRESH-INTERVAL",
              "STRUCTURED-DATA",
              "STYLED-DESCRIPTION",
              "LINK" ->
              true;
          default -> false;
        };
    if (type.isEmpty() && explicit) invalid();
    if (!type.isEmpty() && !accepts(property, type)) invalid();
    if (parameters.containsKey("TZID") && "DATE".equals(type)) invalid();
    if (parameters.containsKey("RANGE") && !property.equals("RECURRENCE-ID")) invalid();
    if (parameters.containsKey("RELATED")
        && (!property.equals("TRIGGER") || type.equals("DATE-TIME"))) invalid();
    if (property.equals("CONCEPT") || type.equals("XML-REFERENCE")) StrictContentHandler.uri(value);
    if (parameters.containsKey("GAP")) {
      if (!property.equals("RELATED-TO")) invalid();
      DurationSyntax.validate(parameters.get("GAP"));
    }
    if (parameters.containsKey("LINKREL") && !property.equals("LINK")) invalid();
    if (property.equals("COLOR") && !CSS_COLORS.contains(value.toLowerCase(Locale.ROOT))) invalid();
    if (property.equals("IMAGE")
        && parameters.containsKey("FMTTYPE")
        && !Rfc6868.value(parameters.get("FMTTYPE")).toLowerCase(Locale.ROOT).startsWith("image/"))
      invalid();
    if (property.equals("REFID") || type.equals("UID")) CalendarTextValues.scalar(value);
    if (property.equals("REFRESH-INTERVAL")) positiveDuration(value);
    if (type.equals("BINARY")) {
      if (value.length() % 4 != 0) invalid();
      Base64.getDecoder().decode(value);
    }
    if (type.equals("PERIOD")) {
      for (String interval : value.split(",", -1)) period(interval, parameters.containsKey("TZID"));
    }
    if (type.equals("UTC-OFFSET")
        || property.equals("TZOFFSETFROM")
        || property.equals("TZOFFSETTO")) {
      for (String item : value.split(",", -1)) {
        if (!item.matches("[+-](?:[01][0-9]|2[0-3])[0-5][0-9](?:[0-5][0-9])?")
            || item.equals("-0000")
            || item.equals("-000000")) invalid();
      }
    }
    if (type.equals("DATE") || type.equals("DATE-TIME")) {
      for (String item : value.split(",", -1)) {
        if (type.equals("DATE")) date(item);
        else dateTime(item, parameters.containsKey("TZID"));
      }
    }
  }

  // RFC 9073 §5.1 ties ORDER to the declared multiplicity, even for a lone occurrence.
  // Alarm ATTACH depends on ACTION and is checked after the component has been read.
  private static boolean singleton(String component, String property) {
    return switch (property) {
      case "NAME" -> !component.equals("VCALENDAR");
      case "DESCRIPTION" -> !component.equals("VCALENDAR") && !component.equals("VJOURNAL");
      case "LOCATION" -> !component.equals("PARTICIPANT");
      case "CALSCALE",
          "METHOD",
          "VERSION",
          "PRODID",
          "UID",
          "DTSTAMP",
          "LAST-MODIFIED",
          "URL",
          "REFRESH-INTERVAL",
          "SOURCE",
          "COLOR",
          "CLASS",
          "CREATED",
          "COMPLETED",
          "DTSTART",
          "DTEND",
          "DUE",
          "DURATION",
          "GEO",
          "ORGANIZER",
          "PERCENT-COMPLETE",
          "PRIORITY",
          "RECURRENCE-ID",
          "SEQUENCE",
          "STATUS",
          "SUMMARY",
          "TRANSP",
          "TZID",
          "TZURL",
          "TZOFFSETFROM",
          "TZOFFSETTO",
          "ACTION",
          "TRIGGER",
          "ACKNOWLEDGED",
          "REPEAT",
          "PROXIMITY",
          "PARTICIPANT-TYPE",
          "CALENDAR-ADDRESS",
          "LOCATION-TYPE",
          "RESOURCE-TYPE",
          "TASK-MODE",
          "ESTIMATED-DURATION",
          "REASON",
          "SUBSTATE" ->
          true;
      default -> false;
    };
  }

  private static boolean permitted(String component, String property) {
    return switch (property) {
      case "CALSCALE", "METHOD", "VERSION", "PRODID", "REFRESH-INTERVAL", "SOURCE" ->
          CALENDAR.contains(component);
      case "NAME" -> Set.of("VCALENDAR", "VLOCATION", "VRESOURCE").contains(component);
      case "PRIORITY", "LOCATION", "CONFERENCE" ->
          SCHEDULABLE.contains(component)
              || !property.equals("CONFERENCE") && component.equals("PARTICIPANT");
      case "GEO" ->
          Set.of("VEVENT", "VTODO", "PARTICIPANT", "VLOCATION", "VRESOURCE").contains(component);
      case "CLASS", "ORGANIZER", "RECURRENCE-ID" ->
          OBJECT.contains(component)
              || component.equals("VFREEBUSY") && property.equals("ORGANIZER");
      case "ATTENDEE" ->
          OBJECT.contains(component) || component.equals("VALARM") || component.equals("VFREEBUSY");
      case "COMPLETED", "DUE", "TASK-MODE", "ESTIMATED-DURATION" -> component.equals("VTODO");
      case "DTEND" -> component.equals("VEVENT") || component.equals("VFREEBUSY");
      case "TRANSP" -> component.equals("VEVENT");
      case "DURATION" -> SCHEDULABLE.contains(component) || component.equals("VALARM");
      case "RRULE", "EXDATE", "RDATE" ->
          OBJECT.contains(component) || OBSERVANCE.contains(component);
      case "DTSTART" ->
          OBJECT.contains(component)
              || OBSERVANCE.contains(component)
              || component.equals("VFREEBUSY");
      case "TZNAME", "TZOFFSETFROM", "TZOFFSETTO" -> OBSERVANCE.contains(component);
      case "TZID", "TZURL" -> component.equals("VTIMEZONE");
      case "FREEBUSY" -> component.equals("VFREEBUSY");
      case "ACTION", "REPEAT", "TRIGGER", "ACKNOWLEDGED", "PROXIMITY" -> ALARM.contains(component);
      case "PARTICIPANT-TYPE", "CALENDAR-ADDRESS" -> component.equals("PARTICIPANT");
      case "LOCATION-TYPE" -> component.equals("VLOCATION");
      case "RESOURCE-TYPE" -> component.equals("VRESOURCE");
      case "COLOR", "IMAGE" -> OBJECT.contains(component) || CALENDAR.contains(component);
      default -> true;
    };
  }

  private static boolean accepts(String name, String type) {
    return switch (name) {
      case "DTSTAMP", "CREATED", "LAST-MODIFIED", "COMPLETED", "ACKNOWLEDGED" ->
          type.equals("DATE-TIME");
      case "DTEND", "DUE", "DTSTART", "RECURRENCE-ID", "EXDATE" ->
          type.equals("DATE") || type.equals("DATE-TIME");
      case "RDATE" -> Set.of("DATE", "DATE-TIME", "PERIOD").contains(type);
      case "TRIGGER" -> type.equals("DATE-TIME") || type.equals("DURATION");
      case "ESTIMATED-DURATION", "REFRESH-INTERVAL", "DURATION" -> type.equals("DURATION");
      case "GEO" -> type.equals("FLOAT");
      case "PERCENT-COMPLETE", "PRIORITY", "REPEAT", "SEQUENCE" -> type.equals("INTEGER");
      case "TZOFFSETFROM", "TZOFFSETTO" -> type.equals("UTC-OFFSET");
      case "RRULE", "EXRULE" -> type.equals("RECUR");
      case "FREEBUSY" -> type.equals("PERIOD");
      case "ATTACH", "IMAGE" -> type.equals("URI") || type.equals("BINARY");
      case "ATTENDEE", "ORGANIZER", "CALENDAR-ADDRESS" -> type.equals("CAL-ADDRESS");
      case "URL", "TZURL", "CONFERENCE", "SOURCE", "CONCEPT", "REASON" -> type.equals("URI");
      case "STYLED-DESCRIPTION" -> type.equals("URI") || type.equals("TEXT");
      case "RELATED-TO" -> Set.of("URI", "UID", "TEXT").contains(type);
      case "LINK" -> Set.of("URI", "UID", "XML-REFERENCE").contains(type);
      case "STRUCTURED-DATA" -> Set.of("URI", "TEXT", "BINARY").contains(type);
      case "CALSCALE",
          "METHOD",
          "PRODID",
          "VERSION",
          "CATEGORIES",
          "CLASS",
          "COMMENT",
          "DESCRIPTION",
          "LOCATION",
          "RESOURCES",
          "STATUS",
          "SUMMARY",
          "TRANSP",
          "TZID",
          "TZNAME",
          "CONTACT",
          "UID",
          "ACTION",
          "REQUEST-STATUS",
          "NAME",
          "COLOR",
          "LOCATION-TYPE",
          "PARTICIPANT-TYPE",
          "RESOURCE-TYPE",
          "TASK-MODE",
          "SUBSTATE",
          "PROXIMITY",
          "REFID" ->
          type.equals("TEXT");
      default -> true;
    };
  }

  private static void date(String value) {
    if (value.length() != 8) invalid();
    try {
      LocalDate.parse(value, DateTimeFormatter.BASIC_ISO_DATE);
    } catch (DateTimeException malformed) {
      invalid();
    }
  }

  private static void dateTime(String value, boolean tzid) {
    if (!value.matches("(?i)[0-9]{8}T(?:[01][0-9]|2[0-3])[0-5][0-9](?:[0-5][0-9]|60)Z?")
        || tzid && value.length() == 16) invalid();
    date(value.substring(0, 8));
  }

  private static void period(String value, boolean tzid) {
    int separator = value.indexOf('/');
    if (separator <= 0 || separator + 1 == value.length()) invalid();
    String start = value.substring(0, separator), end = value.substring(separator + 1);
    dateTime(start, tzid);
    if (Character.isDigit(end.charAt(0))) {
      dateTime(end, tzid);
      if (start.length() != end.length() || end.compareToIgnoreCase(start) <= 0) invalid();
    } else positiveDuration(end);
  }

  private static void positiveDuration(String value) {
    DurationSyntax.validate(value);
    if (value.startsWith("-") || value.chars().noneMatch(c -> c >= '1' && c <= '9')) invalid();
  }

  private static void invalid() {
    throw new IllegalArgumentException("Invalid iCalendar property context or value");
  }
}
