package org.busystack.caldav.calendar;

import java.util.HashSet;
import java.util.IllformedLocaleException;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import net.fortuna.ical4j.model.Parameter;
import net.fortuna.ical4j.model.Property;

/** BCP 47 grammar for iCalendar LANGUAGE. The original spelling remains authoritative. */
public final class CalendarLanguage {
  private static final Pattern DIGIT_SINGLETON = Pattern.compile("(?<=-)[0-9](?=-)");

  private CalendarLanguage() {}

  public static void syntax(String value) {
    if (value.isEmpty()) throw new IllformedLocaleException("Empty language tag");
    // RFC 5646 §2.1 also permits a digit as an extension singleton. Locale.Builder
    // only accepts letters. Use a temporary letter solely to check the tag structure.
    new Locale.Builder().setLanguageTag(DIGIT_SINGLETON.matcher(value).replaceAll("a"));
  }

  static String identity(String value) {
    // The JDK would silently truncate a digit-led extension, conflating distinct tags.
    if (DIGIT_SINGLETON.matcher(value).find()) return value;
    return Locale.forLanguageTag(value).toLanguageTag();
  }

  static void checkAdmission(Property property) {
    var language = property.getParameter(Parameter.LANGUAGE);
    if (language.isEmpty()) return;
    String tag = language.get().getValue().toLowerCase(Locale.ROOT);
    // Grandfathered zh-min-nan is not a primary language followed by two extlangs.
    if (tag.equals("zh-min-nan") || tag.startsWith("i-") || tag.startsWith("x-")) return;
    String[] parts = tag.split("-");
    int at = 1;
    if (at < parts.length && extlang(parts[at])) {
      // §2.2.2 reserves the second and third extlang positions.
      if (parts[0].length() > 3) invalid();
      at++;
      if (at < parts.length && extlang(parts[at])) invalid();
    }
    Set<String> seen = new HashSet<>();
    boolean inExtension = false;
    for (; at < parts.length; at++) {
      String part = parts[at];
      if (part.equals("x")) return;
      // §§2.2.5–6. Only variant names and singleton keys must be distinct.
      if (part.length() == 1) {
        if (!seen.add(part)) invalid();
        inExtension = true;
      } else if (!inExtension
          && (part.length() >= 5 || part.length() == 4 && Character.isDigit(part.charAt(0)))
          && !seen.add(part)) invalid();
    }
  }

  private static boolean extlang(String subtag) {
    return subtag.length() == 3 && subtag.chars().allMatch(c -> c >= 'a' && c <= 'z');
  }

  private static void invalid() {
    throw new CalendarValidationException(CalendarValidationException.Reason.INVALID_DATA);
  }
}
