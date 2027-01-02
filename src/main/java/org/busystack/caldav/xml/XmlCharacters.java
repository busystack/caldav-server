package org.busystack.caldav.xml;

/** XML 1.0 section 2.2 character data, independent of application naming policies. */
public final class XmlCharacters {
  private XmlCharacters() {}

  public static boolean valid(String value) {
    return org.busystack.dav.xml.XmlCharacters.valid(value);
  }
}
