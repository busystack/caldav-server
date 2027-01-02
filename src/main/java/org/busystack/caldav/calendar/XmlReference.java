package org.busystack.caldav.calendar;

import java.net.URI;
import java.util.regex.Pattern;

/** RFC 9253 §7 and XPointer Framework §3.1. Parse the anchor without fetching or executing it. */
final class XmlReference {
  private XmlReference() {}

  // Namespaces in XML 1.0 NCName, with XML 1.0 (fifth edition) NameStartChar minus colon.
  private static final String START =
      "A-Z_a-z\\x{C0}-\\x{D6}\\x{D8}-\\x{F6}\\x{F8}-\\x{2FF}\\x{370}-\\x{37D}\\x{37F}-\\x{1FFF}"
          + "\\x{200C}-\\x{200D}\\x{2070}-\\x{218F}\\x{2C00}-\\x{2FEF}\\x{3001}-\\x{D7FF}"
          + "\\x{F900}-\\x{FDCF}\\x{FDF0}-\\x{FFFD}\\x{10000}-\\x{EFFFF}";

  private static final Pattern NCNAME =
      Pattern.compile(
          "[" + START + "][" + START + ".0-9\\x{B7}\\x{300}-\\x{36F}\\x{203F}-\\x{2040}-]*+");

  static boolean valid(String value) {
    String anchor = URI.create(value).getFragment();
    if (anchor == null || anchor.isEmpty()) return false;
    if (anchor.indexOf('(') < 0) return NCNAME.matcher(anchor).matches();
    // Parse adjacent scheme parts iteratively so deeply nested parentheses cannot consume stack.
    int at = 0;
    while (at < anchor.length()) {
      int open = anchor.indexOf('(', at);
      if (open < 0) return false;
      String name = anchor.substring(at, open);
      int colon = name.indexOf(':');
      if (colon >= 0 && !NCNAME.matcher(name.substring(0, colon)).matches()) return false;
      if (!NCNAME.matcher(name.substring(colon + 1)).matches()) return false;
      int depth = 1;
      at = open + 1;
      while (depth > 0) {
        if (at == anchor.length()) return false;
        char c = anchor.charAt(at++);
        if (c == '(') depth++;
        else if (c == ')') depth--;
        else if (c == '^' && (at == anchor.length() || "^()".indexOf(anchor.charAt(at++)) < 0))
          return false;
      }
      if (at == anchor.length()) return true;
      while (at < anchor.length() && " \t\r\n".indexOf(anchor.charAt(at)) >= 0) at++;
    }
    return false;
  }
}
