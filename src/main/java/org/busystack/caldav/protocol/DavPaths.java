package org.busystack.caldav.protocol;

import java.util.ArrayList;
import java.util.List;
import org.busystack.dav.config.DeploymentProperties;
import org.busystack.dav.http.DavUris;
import org.busystack.dav.protocol.DavException;

/** URI segments use percent encoding, never application/x-www-form-urlencoded decoding. */
public final class DavPaths {
  private final DeploymentProperties deployment;
  private final String rawPrefix;

  public DavPaths(DeploymentProperties deployment) {
    this.deployment = deployment;
    rawPrefix = deployment.publicBaseUrl().getRawPath() + "/dav/";
  }

  /** A Destination, tagged If URI or XML href is not the Request-URI (RFC 4918 §12.2). */
  public List<String> parse(String href) {
    try {
      return parseTarget(href);
    } catch (DavException failure) {
      if (failure.status() == 414) throw new DavException(400, null);
      throw failure;
    }
  }

  List<String> parseTarget(String href) {
    String path = DavUris.rawPath(href, deployment.publicBaseUrl());
    if (path.equals(rawPrefix.substring(0, rawPrefix.length() - 1))) return List.of();
    if (!path.startsWith(rawPrefix)) throw new DavException(403, null);
    String relative = path.substring(rawPrefix.length());
    if (relative.length() > org.busystack.caldav.storage.DavNamespace.MAX_ENCODED_LENGTH + 1)
      throw new DavException(414, null);
    if (relative.endsWith("/")) relative = relative.substring(0, relative.length() - 1);
    if (relative.isEmpty()) return List.of();
    List<String> segments = new ArrayList<>();
    for (String segment : relative.split("/", -1)) segments.add(decode(segment));
    try {
      org.busystack.caldav.storage.DavNamespace.parts(segments);
    } catch (IllegalArgumentException invalid) {
      throw new DavException(414, null);
    }
    return List.copyOf(segments);
  }

  public String href(List<String> parts, boolean collection) {
    org.busystack.caldav.storage.DavNamespace.parts(parts);
    return deployment.davRoot()
        + String.join("/", parts.stream().map(DavPaths::encode).toList())
        + (!parts.isEmpty() && collection ? "/" : "");
  }

  public static String encode(String part) {
    return DavUris.encode(part);
  }

  private static String decode(String part) {
    String value = DavUris.decode(part);
    if (value.isBlank() || value.length() > 255) throw new DavException(400, null);
    return value;
  }
}
