package org.busystack.caldav.calendar;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import org.springframework.util.MimeTypeUtils;

/** RFC 5545 §8.1. Declarations describe the input stream and cannot select scheduling behavior. */
public record CalendarMedia(boolean ascii, boolean method, Set<String> components) {
  public static final CalendarMedia UNDECLARED = new CalendarMedia(false, false, Set.of());

  public CalendarMedia {
    components = Set.copyOf(components);
  }

  public static CalendarMedia parse(String header) {
    if (header == null) return UNDECLARED;
    var type = MimeTypeUtils.parseMimeType(header);
    var version = type.getParameter("version");
    var charset = type.getCharset();
    if (!type.getType().equalsIgnoreCase("text")
        || !type.getSubtype().equalsIgnoreCase("calendar")
        || charset != null
            && !Set.of(StandardCharsets.UTF_8, StandardCharsets.US_ASCII).contains(charset)
        || version != null && !Set.of("2.0", "\"2.0\"").contains(version))
      throw new IllegalArgumentException("Unsupported calendar representation");

    // The MIME parser's parameter map retains only the final value of a repeated name.
    // RFC 5545 permits several component and optinfo values. Honour quoted separators.
    var components = new HashSet<String>();
    var singletons = new HashSet<String>();
    boolean quoted = false;
    int start = header.indexOf(';') + 1;
    for (int i = start; start > 0 && i <= header.length(); i++) {
      char c = i == header.length() ? ';' : header.charAt(i);
      if (quoted && c == '\\') {
        i++;
      } else if (c == '"') {
        quoted = !quoted;
      } else if (!quoted && c == ';') {
        String parameter = header.substring(start, i).trim();
        start = i + 1;
        if (parameter.isEmpty()) continue;
        int equals = parameter.indexOf('=');
        if (equals <= 0) throw invalid();
        String name = parameter.substring(0, equals).trim().toLowerCase(Locale.ROOT);
        String value = parameter.substring(equals + 1).trim();
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\""))
          value = value.substring(1, value.length() - 1);
        switch (name) {
          case "component", "optinfo" -> {
            if (!value.matches("[a-zA-Z0-9-]+")) throw invalid();
            if (name.equals("component")) components.add(value.toUpperCase(Locale.ROOT));
            // No scheduling or vendor optinfo semantics are selected. Body data remains
            // authoritative.
          }
          case "method", "version", "charset" -> {
            if (!singletons.add(name)) throw invalid();
          }
          default -> {
            /* Unrecognized extension parameters have no processing semantics. */
          }
        }
      }
    }
    if (quoted) throw invalid();
    return new CalendarMedia(
        StandardCharsets.US_ASCII.equals(charset), singletons.contains("method"), components);
  }

  public void checkBytes(byte[] bytes, int length) {
    if (ascii) for (int i = 0; i < length; i++) if (bytes[i] < 0) throw invalid();
  }

  public void check(CalendarContent.Parsed parsed) {
    if (method) throw invalid();
    if (!components.isEmpty()) {
      var actual = new HashSet<String>();
      for (var component : parsed.calendar().getComponents()) actual.add(component.getName());
      checkComponents(actual);
    }
  }

  public void checkComponents(Set<String> actual) {
    // A METHOD property is forbidden on every stored CalDAV object (RFC 4791 §4.1).
    if (method || !components.isEmpty() && !components.equals(actual)) throw invalid();
  }

  private static CalendarValidationException invalid() {
    return new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
  }
}
