package org.busystack.caldav.storage;

import java.time.Instant;
import java.util.Set;

/** HTTP conditions after protocol parsing; evaluation occurs under the mutation lock. */
public record WriteCondition(
    boolean createOnly,
    boolean mustExist,
    Set<String> matches,
    Set<String> excluded,
    Instant unmodifiedSince,
    boolean emptyMatch) {
  public WriteCondition {
    matches = Set.copyOf(matches);
    excluded = Set.copyOf(excluded);
    if (unmodifiedSince != null)
      unmodifiedSince = unmodifiedSince.truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
  }

  public WriteCondition(
      boolean createOnly,
      boolean mustExist,
      Set<String> matches,
      Set<String> excluded,
      Instant unmodifiedSince) {
    this(createOnly, mustExist, matches, excluded, unmodifiedSince, false);
  }

  public WriteCondition(
      boolean createOnly, boolean mustExist, Set<String> matches, Set<String> excluded) {
    this(createOnly, mustExist, matches, excluded, null);
  }

  public WriteCondition(boolean createOnly, boolean mustExist, Set<String> matches) {
    this(createOnly, mustExist, matches, Set.of());
  }

  public static WriteCondition none() {
    return new WriteCondition(false, false, Set.of());
  }

  public static WriteCondition create() {
    return new WriteCondition(true, false, Set.of());
  }

  public static WriteCondition match(String etag) {
    return new WriteCondition(false, true, Set.of(etag));
  }

  public void check(String existing) {
    check(existing, existing != null);
  }

  public void check(String existing, boolean exists) {
    check(existing, exists, null);
  }

  public void check(String existing, boolean exists, Instant modifiedAt) {
    try {
      new org.busystack.dav.http.WriteCondition(
              createOnly, mustExist, matches, excluded, unmodifiedSince, emptyMatch)
          .check(existing, exists, modifiedAt);
    } catch (org.busystack.dav.protocol.DavException failure) {
      if (failure.status() != 412) throw failure;
      throw new StoreException(StoreException.Kind.PRECONDITION);
    }
  }
}
