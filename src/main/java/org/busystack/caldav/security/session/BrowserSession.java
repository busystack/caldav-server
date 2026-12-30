package org.busystack.caldav.security.session;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

/** Only the original JDBC session value type survives here. Common validates every field. */
public final class BrowserSession {
  private BrowserSession() {}

  public record Proof(UUID account, UUID epoch, String key, Instant established, Instant asserted)
      implements Serializable {}
}
