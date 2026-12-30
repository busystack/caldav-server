package org.busystack.caldav.storage;

import java.time.Instant;

/** HTTP dates have whole-second precision and cannot be later than response origination. */
public final class ModificationDates {
  private ModificationDates() {}

  public static Instant effective(Instant modifiedAt, Instant origin) {
    return org.busystack.dav.http.ModificationDates.effective(modifiedAt, origin);
  }
}
