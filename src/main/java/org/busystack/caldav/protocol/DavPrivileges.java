package org.busystack.caldav.protocol;

import static org.busystack.caldav.protocol.DavXml.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import javax.xml.namespace.QName;
import org.busystack.dav.protocol.DavException;

/** The supported, effective and writable views of the application's coarse DAV privilege model. */
final class DavPrivileges {
  record Privilege(
      QName name, String description, boolean abstractPrivilege, List<Privilege> children) {
    Privilege {
      children = List.copyOf(children);
    }
  }

  private DavPrivileges() {}

  private static boolean writableCalendarNamespace(DavNode.Kind kind) {
    return Set.of(
            DavNode.Kind.CALENDAR, DavNode.Kind.RESOURCE, DavNode.Kind.HOME, DavNode.Kind.FOLDER)
        .contains(kind);
  }

  private static Privilege leaf(QName name, String description, boolean abstractPrivilege) {
    return new Privilege(name, description, abstractPrivilege, List.of());
  }

  static Privilege supported(DavNode.Kind kind) {
    List<Privilege> privileges = new ArrayList<>();
    List<Privilege> reads = new ArrayList<>();
    reads.add(leaf(d("read-current-user-privilege-set"), "Read current privileges", true));
    if (kind != DavNode.Kind.PRINCIPAL)
      reads.add(leaf(c("read-free-busy"), "Read free/busy information", false));
    privileges.add(
        new Privilege(d("read"), "Read calendar data and permitted properties", false, reads));
    if (writableCalendarNamespace(kind)) {
      // RFC 3744 §§3.9–3.12 define the aggregate even when a contained operation
      // does not apply to the target. Membership rights on non-collections are ignored.
      // Keeping these four abstract prevents granting them independently.
      List<Privilege> writes =
          List.of(
              leaf(d("bind"), "Add members to a collection", true),
              leaf(d("unbind"), "Remove members from a collection", true),
              leaf(d("write-properties"), "Modify writable properties", true),
              leaf(d("write-content"), "Modify calendar object data", true));
      privileges.add(
          new Privilege(
              d("write"), "Modify supported content or collection members", false, writes));
    }
    privileges.add(leaf(d("read-acl"), "Read the permitted ACL", false));
    if (kind == DavNode.Kind.CALENDAR)
      privileges.add(leaf(d("write-acl"), "Collection owner manages sharing", false));
    return new Privilege(d("all"), "All privileges applicable to this resource", false, privileges);
  }

  static Privilege find(DavNode.Kind kind, QName name) {
    return find(supported(kind), name);
  }

  private static Privilege find(Privilege privilege, QName name) {
    if (privilege.name().equals(name)) return privilege;
    for (Privilege child : privilege.children()) {
      Privilege found = find(child, name);
      if (found != null) return found;
    }
    return null;
  }

  static List<QName> effective(DavNode.Kind kind, String permission) {
    if (permission.equals("FREE_BUSY")) return List.of(c("read-free-busy"));
    boolean owner = permission.equals("OWNER");
    boolean writable = owner || permission.equals("WRITE");
    List<QName> result = new ArrayList<>(List.of(d("read")));
    if (kind != DavNode.Kind.PRINCIPAL) result.add(c("read-free-busy"));
    if (writable && writableCalendarNamespace(kind)) result.add(d("write"));
    if (owner) {
      result.add(d("read-acl"));
      if (kind == DavNode.Kind.CALENDAR) result.add(d("write-acl"));
      result.add(d("all"));
    }
    return List.copyOf(result);
  }

  static String permission(DavNode.Kind kind, Set<QName> grants) {
    for (QName name : grants) {
      Privilege supported = find(kind, name);
      if (supported == null) throw new DavException(403, d("not-supported-privilege"));
      if (supported.abstractPrivilege()) throw new DavException(403, d("no-abstract"));
    }
    if (grants.equals(Set.of(c("read-free-busy")))) return "FREE_BUSY";
    if (!grants.contains(d("read"))
        || !Set.of(d("read"), d("write"), c("read-free-busy")).containsAll(grants))
      throw new DavException(403, d("no-ace-conflict"));
    return grants.contains(d("write")) ? "WRITE" : "READ";
  }
}
