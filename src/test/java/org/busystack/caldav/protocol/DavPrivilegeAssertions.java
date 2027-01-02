package org.busystack.caldav.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import javax.xml.XMLConstants;
import javax.xml.namespace.QName;
import org.w3c.dom.Element;

/** Independent wire model for RFC 3744 §§3, 5.3–5.5 and RFC 4791 §6. */
final class DavPrivilegeAssertions {
  private static final String DAV = "DAV:";
  private static final Set<String> WRITE =
      Set.of("bind", "unbind", "write-properties", "write-content");
  private static final String CURRENT = "read-current-user-privilege-set";
  private static final Map<String, Set<String>> FORBIDDEN =
      Map.of(
          "read-acl",
          Set.of("read", "write", "write-acl", "write-properties", "write-content", CURRENT),
          "write-acl",
          Set.of("write", "read", "read-acl", CURRENT),
          CURRENT,
          Set.of("write", "read", "read-acl", "write-acl"),
          "write",
          Set.of("read", "read-acl", CURRENT),
          "read",
          Set.of("write", "write-acl", "write-properties", "write-content"));

  private final Set<QName> seen = new HashSet<>();
  private final Set<QName> concrete = new HashSet<>();
  private final Set<QName> effective = new HashSet<>();

  private DavPrivilegeAssertions() {}

  static void check(
      Element response,
      boolean writableNamespace,
      boolean principal,
      boolean shareable,
      String permission) {
    var model = new DavPrivilegeAssertions();
    var tree = one(response, "supported-privilege-set");
    assertThat(DavXml.children(tree)).hasSize(1);
    assertThat(model.visit(DavXml.children(tree).getFirst())).isEqualTo(new QName(DAV, "all"));
    var expected =
        new HashSet<>(
            Set.of(new QName(DAV, "read"), new QName(DAV, "all"), new QName(DAV, "read-acl")));
    var freeBusy = new QName("urn:ietf:params:xml:ns:caldav", "read-free-busy");
    if (!principal) expected.add(freeBusy);
    if (writableNamespace) expected.add(new QName(DAV, "write"));
    if (shareable) expected.add(new QName(DAV, "write-acl"));
    assertThat(model.concrete).isEqualTo(expected);
    assertThat(model.seen).contains(new QName(DAV, CURRENT));
    for (Element item : DavXml.children(one(response, "current-user-privilege-set"))) {
      assertThat(model.effective.add(label(item))).isTrue();
    }
    if (!permission.equals("OWNER")) {
      expected.removeAll(
          Set.of(new QName(DAV, "all"), new QName(DAV, "read-acl"), new QName(DAV, "write-acl")));
      if (permission.equals("READ")) expected.remove(new QName(DAV, "write"));
    }
    assertThat(model.effective).isEqualTo(expected);
    if (permission.equals("OWNER")) {
      for (Element ace : DavXml.children(one(response, "acl"))) {
        for (Element item : DavXml.children(DavXml.required(ace, DAV, "grant")))
          assertThat(model.concrete).contains(label(item));
      }
    }
  }

  private static Element one(Element root, String local) {
    var matches = root.getElementsByTagNameNS(DAV, local);
    assertThat(matches.getLength()).as(local).isEqualTo(1);
    return (Element) matches.item(0);
  }

  private static QName label(Element item) {
    assertThat(DavXml.name(item)).isEqualTo(new QName(DAV, "privilege"));
    var elements = DavXml.children(item);
    assertThat(elements).hasSize(1);
    return DavXml.name(elements.getFirst());
  }

  private QName visit(Element item) {
    assertThat(DavXml.name(item)).isEqualTo(new QName(DAV, "supported-privilege"));
    var parts = DavXml.children(item);
    QName name = label(parts.getFirst());
    assertThat(seen.add(name)).as("duplicate privilege or cycle %s", name).isTrue();
    boolean abstractPrivilege = DavXml.child(item, DAV, "abstract") != null;
    if (!abstractPrivilege) concrete.add(name);
    var description = parts.get(abstractPrivilege ? 2 : 1);
    assertThat(DavXml.name(description)).isEqualTo(new QName(DAV, "description"));
    assertThat(description.getAttributeNS(XMLConstants.XML_NS_URI, "lang")).isNotBlank();
    assertThat(description.getTextContent()).isNotBlank();
    Set<QName> descendants = new HashSet<>(seen);
    for (int i = abstractPrivilege ? 3 : 2; i < parts.size(); i++) visit(parts.get(i));
    var below = new HashSet<>(seen);
    below.removeAll(descendants);
    if (name.getNamespaceURI().equals(DAV)) {
      for (String excluded : FORBIDDEN.getOrDefault(name.getLocalPart(), Set.of()))
        assertThat(below).as("%s aggregation", name).doesNotContain(new QName(DAV, excluded));
      if (name.getLocalPart().equals("write"))
        for (String required : WRITE)
          assertThat(below).as("DAV:write aggregation").contains(new QName(DAV, required));
      if (name.getLocalPart().equals("read")) assertThat(below).contains(new QName(DAV, CURRENT));
    }
    return name;
  }
}
