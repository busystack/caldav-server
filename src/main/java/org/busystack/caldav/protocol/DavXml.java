package org.busystack.caldav.protocol;

import java.util.List;
import javax.xml.namespace.QName;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

/** Calendar vocabulary and the existing response prefixes over the bounded shared XML engine. */
public final class DavXml {
  public static final String DAV = org.busystack.dav.protocol.DavXml.DAV;
  public static final String CAL = "urn:ietf:params:xml:ns:caldav";
  public static final int MAX_REQUEST = org.busystack.dav.protocol.DavXml.MAX_REQUEST;
  public static final int MAX_RESPONSE = org.busystack.dav.protocol.DavXml.MAX_RESPONSE;
  public static final int MAX_RESPONSE_WORK = org.busystack.dav.protocol.DavXml.MAX_RESPONSE_WORK;

  private DavXml() {}

  public static QName c(String local) {
    return new QName(CAL, local);
  }

  public static long constructionWork(Node node) {
    return org.busystack.dav.protocol.DavXml.constructionWork(node);
  }

  public static long copyWork(Node node) {
    return org.busystack.dav.protocol.DavXml.copyWork(node);
  }

  public static Element appendCopy(Node parent, Element source) {
    return org.busystack.dav.protocol.DavXml.appendCopy(parent, source);
  }

  public static Element appendAdopt(Node parent, Element source) {
    return org.busystack.dav.protocol.DavXml.appendAdopt(parent, source);
  }

  public static byte[] propertyBytes(Element property) {
    return org.busystack.dav.protocol.DavXml.propertyBytes(property);
  }

  public static Document document() {
    return org.busystack.dav.protocol.DavXml.document();
  }

  public static Element parse(byte[] bytes) {
    return org.busystack.dav.protocol.DavXml.parse(bytes);
  }

  public static List<Element> children(Element parent) {
    return org.busystack.dav.protocol.DavXml.children(parent);
  }

  public static QName name(Element element) {
    return org.busystack.dav.protocol.DavXml.name(element);
  }

  public static QName d(String local) {
    return org.busystack.dav.protocol.DavXml.d(local);
  }

  public static boolean is(Element element, String namespace, String local) {
    return org.busystack.dav.protocol.DavXml.is(element, namespace, local);
  }

  public static Element child(Element parent, String namespace, String local) {
    return org.busystack.dav.protocol.DavXml.child(parent, namespace, local);
  }

  public static Element required(Element parent, String namespace, String local) {
    return org.busystack.dav.protocol.DavXml.required(parent, namespace, local);
  }

  public static List<Element> children(Element parent, String namespace, String... locals) {
    return org.busystack.dav.protocol.DavXml.children(parent, namespace, locals);
  }

  /** DAV character data may not be extended with child elements (RFC 4918 §17). */
  static String pcdata(Element element) {
    if (!children(element).isEmpty()) throw new org.busystack.dav.protocol.DavException(400, null);
    return scalarText(element);
  }

  public static String scalarText(Element element) {
    return org.busystack.dav.protocol.DavXml.scalarText(element);
  }

  public static Element add(Node parent, QName name) {
    var result = org.busystack.dav.protocol.DavXml.add(parent, name);
    if (CAL.equals(name.getNamespaceURI())) result.setPrefix("C");
    return result;
  }

  public static Element text(Node parent, QName name, String value) {
    var result = org.busystack.dav.protocol.DavXml.text(parent, name, value);
    if (CAL.equals(name.getNamespaceURI())) result.setPrefix("C");
    return result;
  }

  public static byte[] bytes(Node node) {
    return org.busystack.dav.protocol.DavXml.bytes(node);
  }
}
