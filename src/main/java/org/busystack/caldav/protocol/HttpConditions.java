package org.busystack.caldav.protocol;

import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.busystack.caldav.storage.WriteCondition;

/** Adapt the shared validator to CalDAV's transactional storage preconditions. */
final class HttpConditions {
  private HttpConditions() {}

  static WriteCondition write(HttpServletRequest request, DavPaths paths) {
    var condition = org.busystack.dav.http.HttpConditions.write(request);
    return new WriteCondition(
        condition.createOnly(),
        condition.mustExist(),
        condition.matches(),
        condition.excluded(),
        condition.unmodifiedSince(),
        condition.emptyMatch());
  }

  static boolean notModified(HttpServletRequest request, String etag, DavPaths paths) {
    return org.busystack.dav.http.HttpConditions.notModified(request, etag);
  }

  static boolean notModified(
      HttpServletRequest request, String etag, Instant modifiedAt, DavPaths paths) {
    return org.busystack.dav.http.HttpConditions.notModified(request, etag, modifiedAt);
  }
}
