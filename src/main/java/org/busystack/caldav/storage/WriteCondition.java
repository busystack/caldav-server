package org.busystack.caldav.storage;

import java.time.Instant;
import java.util.Set;

/** Evaluate application or HTTP preconditions only after authorization under the mutation lock. */
public record WriteCondition(
    boolean createOnly,
    boolean mustExist,
    Set<String> matches,
    Set<String> excluded,
    Instant unmodifiedSince,
    boolean emptyMatch,
    HttpCheck http) {
  @FunctionalInterface
  public interface HttpCheck {
    void verify(String etag, boolean exists, Instant modifiedAt);
  }

  public WriteCondition(
      boolean createOnly,
      boolean mustExist,
      Set<String> matches,
      Set<String> excluded,
      Instant unmodifiedSince,
      boolean emptyMatch) {
    this(createOnly, mustExist, matches, excluded, unmodifiedSince, emptyMatch, null);
  }

  public static WriteCondition http(HttpCheck check) {
    return new WriteCondition(
        false, false, Set.of(), Set.of(), null, false, java.util.Objects.requireNonNull(check));
  }

  // The portal has an internal state check on a binding. A collection listing has
  // no public entity tag, so that internal value must never satisfy HTTP If-Match.
  void checkBinding(String tag) {
    check(http == null ? tag : null, true);
  }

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
    if (http != null) {
      http.verify(existing, exists, modifiedAt);
      return;
    }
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
