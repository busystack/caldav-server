package org.busystack.caldav.calendar.recurrence;

import static net.fortuna.ical4j.model.Property.*;

import java.time.*;
import java.time.Duration;
import java.time.temporal.*;
import java.util.*;
import net.fortuna.ical4j.model.*;
import net.fortuna.ical4j.model.property.*;
import org.busystack.caldav.calendar.CalendarContent;
import org.busystack.caldav.calendar.query.*;

/**
 * iCal4j generates RRULE dates; this layer applies exclusions, detached revisions and report
 * bounds.
 */
public final class RecurrenceExpander {
  private final WorkBudget budget;

  public RecurrenceExpander(WorkBudget budget) {
    this.budget = budget;
  }

  public List<Occurrence> occurrences(
      CalendarContent.Parsed parsed, TimeRange requested, FloatingTimezone timezone) {
    return occurrences(parsed, requested, timezone, false);
  }

  public List<Occurrence> occurrences(
      CalendarContent.Parsed parsed,
      TimeRange requested,
      FloatingTimezone timezone,
      boolean includeAlarms) {
    try {
      CalendarTemporalCoverage.check(parsed, requested, timezone);
      return expand(parsed, requested, timezone.zoneId(), includeAlarms, timezone.coverageEnd());
    } catch (java.time.DateTimeException | ArithmeticException ex) {
      throw QueryException.limit();
    } finally {
      java.lang.ref.Reference.reachabilityFence(parsed);
      java.lang.ref.Reference.reachabilityFence(timezone);
    }
  }

  private List<Occurrence> expand(
      CalendarContent.Parsed parsed,
      TimeRange requested,
      ZoneId zone,
      boolean includeAlarms,
      Instant floatingEnd) {
    List<Component> components = new ArrayList<>();
    for (var c : parsed.calendar().getComponents())
      if (!Component.VTIMEZONE.equals(c.getName())) components.add(c);
    Component master =
        components.stream()
            .filter(c -> c.getProperty(RECURRENCE_ID).isEmpty())
            .findFirst()
            .orElse(null);
    if (master == null) {
      var result = new ArrayList<Occurrence>();
      for (Component c : components) {
        budget.charge(1);
        result.add(single(parsed, c, null, TemporalSupport.date(c, RECURRENCE_ID), zone));
      }
      return result;
    }
    Temporal seed = TemporalSupport.date(master, DTSTART);
    boolean journal = Component.VJOURNAL.equals(master.getName());
    boolean recurring =
        !master.getProperties(RRULE).isEmpty()
            || !master.getProperties(RDATE).isEmpty()
            || seed != null && !master.getProperties(EXDATE).isEmpty();
    if (!recurring) {
      var result = new ArrayList<Occurrence>();
      // Existing components are consumed one resource at a time. They spend shared candidate
      // work; generated recurrence dates and retained report results have separate instance bounds.
      budget.charge(1);
      result.add(single(parsed, master, null, null, zone));
      for (Component c : components)
        if (c != master) {
          budget.charge(1);
          result.add(single(parsed, c, null, TemporalSupport.date(c, RECURRENCE_ID), zone));
        }
      return result;
    }
    if (seed == null)
      throw new QueryException(
          QueryException.Kind.INVALID_DATA, "Recurrence requires an explicit DTSTART anchor");
    Map<Object, Component> overrides = new HashMap<>();
    List<Component> ranges = new ArrayList<>();
    for (Component c : components)
      if (c != master) {
        Temporal id = TemporalSupport.date(c, RECURRENCE_ID);
        if (id == null || overrides.put(key(id, seed, zone), c) != null)
          throw new QueryException(
              QueryException.Kind.INVALID_DATA, "Ambiguous recurrence override");
        var rangeParameter = c.getRequiredProperty(RECURRENCE_ID).getParameter(Parameter.RANGE);
        if (rangeParameter.isPresent()) {
          if (!rangeParameter.get().getValue().equalsIgnoreCase("THISANDFUTURE"))
            throw new QueryException(
                QueryException.Kind.INVALID_DATA, "Unsupported recurrence range value");
          ranges.add(c);
        }
      }
    ranges.sort(
        Comparator.comparing(
            c -> TemporalSupport.instant(TemporalSupport.date(c, RECURRENCE_ID), zone)));
    SearchPadding padding = padding(parsed, master, ranges, seed, zone, includeAlarms);
    Instant first =
        requested.start() == null
            ? TemporalSupport.instant(seed, zone)
            : requested.start().minus(padding.before());
    Instant last =
        requested.end() == null
            ? first.plus(Duration.ofDays(budget.limits().maximumRangeDays()))
            : requested.end().plus(padding.after());
    // Explicit RDATEs and detached instances may precede DTSTART; only skip the rule search.
    boolean searchRules = first.isBefore(last);
    if (Duration.between(first, last)
            .compareTo(
                Duration.ofDays(budget.limits().maximumRangeDays() + 2L)
                    .plus(padding.before())
                    .plus(padding.after()))
        > 0) throw QueryException.limit();
    if (floatingEnd != null && last.isAfter(floatingEnd)) throw QueryException.limit();
    for (var bound : parsed.zoneCoverage().values())
      if (last.isAfter(bound)) throw QueryException.limit();
    Temporal[] bounds = ruleBounds(first, last, seed, zone);
    Temporal nativeFirst = bounds[0];
    Temporal nativeLast = bounds[1];
    var dates = new LinkedHashMap<Object, Temporal>();
    dates.put(key(seed, seed, zone), seed);
    var periodEnds = new HashMap<Object, Temporal>();
    for (var property : master.getProperties(RDATE)) {
      RDate<?> rdate = (RDate<?>) property;
      if (rdate.getPeriods().isPresent()) {
        var periodZone =
            property.getParameter(Parameter.TZID).map(p -> parsed.zoneId(p.getValue()));
        // PERIOD has only comma-separated start/end-or-duration values. The established parser
        // validates each value; retain its lexical duration to distinguish P1D from PT24H.
        for (String rawPeriod : parsed.lexicalValue(property).split(",", -1)) {
          var period = net.fortuna.ical4j.model.Period.<Temporal>parse(rawPeriod);
          budget.charge(1);
          Temporal value = period.getStart();
          if (value instanceof LocalDateTime local && periodZone.isPresent())
            value = local.atZone(periodZone.get());
          Object id = key(value, seed, zone);
          dates.put(id, value);
          // RFC 4791 §9.9 gives journals a point or a nominal-day extent.
          // A PERIOD supplies an occurrence start without a serialized end.
          if (journal) continue;
          Temporal end = TemporalSupport.periodEnd(period, rawPeriod, value, zone);
          if (end instanceof LocalDateTime local && periodZone.isPresent())
            end = local.atZone(periodZone.get());
          periodEnds.put(id, end);
        }
      } else
        for (Temporal value : rdate.getDates()) {
          budget.charge(1);
          dates.put(key(value, seed, zone), value);
        }
    }
    if (master.getProperties(RRULE).size() > 1)
      throw new QueryException(
          QueryException.Kind.INVALID_DATA, "Multiple RRULE recurrence sets are undefined");
    for (var property : searchRules ? master.getProperties(RRULE) : List.<Property>of()) {
      Recur<?> original = ((RRule<?>) property).getRecur();
      Temporal localSeed = nativeRange(TemporalSupport.instant(seed, zone), seed, zone);
      if (seed instanceof LocalDateTime || seed instanceof LocalDate) localSeed = seed;
      Temporal lower = original.getCount() > 0 ? localSeed : nativeFirst;
      @SuppressWarnings("unchecked")
      Recur<Temporal> copied = new Recur<>((String) property.getValue());
      Temporal until = original.getUntil();
      if (until != null) {
        if (localSeed instanceof LocalDate) {
          if (!(until instanceof LocalDate))
            throw new QueryException(
                QueryException.Kind.INVALID_DATA, "Recurrence UNTIL type differs from DTSTART");
        } else if (!(until instanceof LocalDateTime)
            || seed instanceof ZonedDateTime
            || seed instanceof OffsetDateTime
            || seed instanceof Instant) {
          until = nativeRange(TemporalSupport.instant(until, zone), seed, zone);
        }
      }
      if (until != null
          && net.fortuna.ical4j.model.TemporalComparator.INSTANCE.compare(until, lower) < 0)
        continue;
      Recur<Temporal> rule = new Recur.Builder<>(copied).count(null).until(until).build();
      int maximum = budget.limits().maximumRuleIncrements() - 5;
      int increments =
          original.getCount() > 0
              ? Math.min(maximum, (int) Math.min(maximum, 2L * original.getCount() + 8))
              : maximum;
      while (true) {
        Temporal upper = nativeLast;
        boolean capped = false;
        if (original.getCount() > 0) {
          Temporal cap =
              localSeed
                  .plus(
                      Math.multiplyExact((long) Math.max(1, original.getInterval()), increments),
                      frequencyUnit(original))
                  .plus(1, localSeed instanceof LocalDate ? ChronoUnit.DAYS : ChronoUnit.NANOS);
          if (net.fortuna.ical4j.model.TemporalComparator.INSTANCE.compare(cap, nativeLast) < 0) {
            upper = cap;
            capped = true;
          }
        }
        budget.rule(original, localSeed, lower, upper);
        List<Temporal> generated;
        try (var stream =
            rule.getDatesAsStream(
                localSeed, lower, upper, budget.limits().maximumInstances() + 1)) {
          // iCal4j's spliterator may advance without emitting pre-window candidates.
          // Keep its stream pipeline rather than adapting it to an Iterator.
          generated =
              stream
                  .peek(candidate -> budget.instance())
                  .map(candidate -> resolveCandidate(candidate, seed, zone))
                  .limit(original.getCount() > 0 ? original.getCount() : Long.MAX_VALUE)
                  .toList();
        }
        if (!capped || generated.size() >= original.getCount()) {
          for (var resolved : generated) dates.putIfAbsent(key(resolved, seed, zone), resolved);
          break;
        }
        if (increments == maximum) throw QueryException.limit();
        increments = Math.min(maximum, increments * 2);
      }
    }
    Set<Object> excluded = new HashSet<>();
    for (var property : master.getProperties(EXDATE))
      for (Temporal value : ((DateListProperty<?>) property).getDates())
        excluded.add(key(value, seed, zone));
    dates.keySet().removeAll(excluded);
    var result = new ArrayList<Occurrence>();
    for (var entry : dates.entrySet()) {
      if (overrides.containsKey(entry.getKey())) continue;
      Temporal original = entry.getValue();
      Component range = null;
      for (Component candidate : ranges) {
        Temporal rid = TemporalSupport.date(candidate, RECURRENCE_ID);
        if (TemporalSupport.instant(rid, zone).isAfter(TemporalSupport.instant(original, zone)))
          break;
        range = candidate;
      }
      Temporal shifted =
          range == null
              ? original
              : shifted(
                  original,
                  seed,
                  TemporalSupport.date(range, RECURRENCE_ID),
                  TemporalSupport.date(range, DTSTART),
                  zone);
      Occurrence occurrence =
          single(parsed, range == null ? master : range, shifted, original, zone);
      if (range == null && periodEnds.containsKey(entry.getKey())) {
        var effective = new HashMap<>(occurrence.dates());
        effective.put(
            Component.VTODO.equals(master.getName()) ? DUE : DTEND, periodEnds.get(entry.getKey()));
        occurrence =
            new Occurrence(
                master, original, effective, true, original, periodEnds.get(entry.getKey()));
      }
      result.add(occurrence);
      if (result.size() > budget.limits().maximumInstances()) throw QueryException.limit();
    }
    for (Component override : overrides.values()) {
      budget.instance();
      result.add(
          single(parsed, override, null, TemporalSupport.date(override, RECURRENCE_ID), zone));
    }
    if (requested.end() == null
        && master.getProperties(RRULE).stream()
            .map(p -> ((RRule<?>) p).getRecur())
            .anyMatch(r -> r.getUntil() == null && r.getCount() <= 0)) {
      // The caller can return true after a match. A negative answer beyond this horizon is not
      // proven.
      result.add(new Occurrence(new UnknownFuture(), null, Map.of(), false, null, null));
    }
    return result;
  }

  public static boolean unknownFuture(Occurrence occurrence) {
    return occurrence.component() instanceof UnknownFuture;
  }

  private static final class UnknownFuture extends net.fortuna.ical4j.model.component.XComponent {
    UnknownFuture() {
      super("X-BUSYSTACK-QUERY-LIMIT");
    }
  }

  public static Occurrence single(
      CalendarContent.Parsed parsed,
      Component component,
      Temporal occurrenceStart,
      Temporal recurrenceId,
      ZoneId zone) {
    var fields = new HashMap<String, Temporal>();
    for (var p : component.getProperties())
      if (p instanceof DateProperty<?> d && d.getDate() != null)
        fields.put(p.getName(), d.getDate());
    Temporal start = TemporalSupport.date(component, DTSTART);
    Temporal anchor = occurrenceStart == null ? start : occurrenceStart;
    boolean duration = component.getProperty(DURATION).isPresent();
    if (anchor != null) {
      fields.put(DTSTART, anchor);
      for (String name : List.of(DTEND, DUE)) {
        Temporal end = TemporalSupport.date(component, name);
        if (end != null) fields.put(name, TemporalSupport.exactEnd(start, end, anchor, zone));
      }
      if (duration) {
        var p = component.getRequiredProperty(DURATION);
        fields.put(
            Component.VTODO.equals(component.getName()) ? DUE : DTEND,
            TemporalSupport.duration(parsed, p).addTo(anchor, zone));
      } else if (Component.VEVENT.equals(component.getName()) && !fields.containsKey(DTEND))
        fields.put(DTEND, anchor instanceof LocalDate d ? d.plusDays(1) : anchor);
    }
    Temporal originalStart = recurrenceId == null ? start : recurrenceId;
    Temporal originalEnd = fields.get(Component.VTODO.equals(component.getName()) ? DUE : DTEND);
    return new Occurrence(component, recurrenceId, fields, duration, originalStart, originalEnd);
  }

  private static ChronoUnit frequencyUnit(Recur<?> rule) {
    return switch (rule.getFrequency()) {
      case SECONDLY -> ChronoUnit.SECONDS;
      case MINUTELY -> ChronoUnit.MINUTES;
      case HOURLY -> ChronoUnit.HOURS;
      case DAILY -> ChronoUnit.DAYS;
      case WEEKLY -> ChronoUnit.WEEKS;
      case MONTHLY -> ChronoUnit.MONTHS;
      case YEARLY -> ChronoUnit.YEARS;
    };
  }

  private Temporal[] ruleBounds(Instant first, Instant last, Temporal seed, ZoneId floating) {
    var rules = seriesZone(seed, floating).getRules();
    int smallest = rules.getOffset(first).getTotalSeconds(), largest = smallest;
    var transition = rules.nextTransition(first.minusNanos(1));
    while (transition != null && !transition.getInstant().isAfter(last)) {
      budget.charge(1);
      smallest = Math.min(smallest, transition.getOffsetAfter().getTotalSeconds());
      largest = Math.max(largest, transition.getOffsetAfter().getTotalSeconds());
      transition = rules.nextTransition(transition.getInstant());
    }
    // Across an overlap, local start/end can run backwards. Search a conservative local
    // interval using every offset in this request, then apply exact instant predicates.
    var lower = LocalDateTime.ofInstant(first, ZoneOffset.ofTotalSeconds(smallest));
    var upper = LocalDateTime.ofInstant(last, ZoneOffset.ofTotalSeconds(largest));
    return seed instanceof LocalDate
        ? new Temporal[] {lower.toLocalDate(), upper.toLocalDate()}
        : new Temporal[] {lower, upper};
  }

  private static Temporal nativeRange(Instant value, Temporal seed, ZoneId zone) {
    if (seed instanceof LocalDate) return value.atZone(zone).toLocalDate();
    return value.atZone(seriesZone(seed, zone)).toLocalDateTime();
  }

  private static ZoneId seriesZone(Temporal seed, ZoneId floating) {
    if (seed instanceof ZonedDateTime zoned) return zoned.getZone();
    if (seed instanceof OffsetDateTime offset) return offset.getOffset();
    return seed instanceof Instant ? ZoneOffset.UTC : floating;
  }

  private static Temporal resolveCandidate(Temporal candidate, Temporal seed, ZoneId zone) {
    if (seed instanceof LocalDate || seed instanceof LocalDateTime) return candidate;
    LocalDateTime local = (LocalDateTime) candidate;
    if (seed instanceof ZonedDateTime z) {
      // RFC5545 verified erratum4271 applies the pre-gap offset to nonexistent
      // local times. Java atZone shifts the gap by the same amount, preserving
      // that instant; the recurrence still counts toward COUNT.
      return local.atZone(z.getZone());
    }
    if (seed instanceof OffsetDateTime o) return local.atOffset(o.getOffset());
    return local.toInstant(ZoneOffset.UTC);
  }

  private static Object key(Temporal value, Temporal seed, ZoneId zone) {
    if (seed instanceof LocalDate) {
      if (!(value instanceof LocalDate))
        throw new QueryException(QueryException.Kind.INVALID_DATA, "Recurrence DATE types differ");
      return value;
    }
    if (seed instanceof LocalDateTime)
      return value instanceof LocalDateTime
          ? value
          : TemporalSupport.zoned(value, zone).toLocalDateTime();
    return TemporalSupport.instant(value, zone);
  }

  private static Temporal shifted(
      Temporal value, Temporal seed, Temporal rid, Temporal replacement, ZoneId zone) {
    if (replacement == null) return value;
    if (value instanceof LocalDate d
        && rid instanceof LocalDate r
        && replacement instanceof LocalDate s) return d.plusDays(ChronoUnit.DAYS.between(r, s));
    if (value instanceof LocalDateTime local
        && rid instanceof LocalDateTime before
        && replacement instanceof LocalDateTime after)
      return local.plus(Duration.between(before, after));
    ZoneId seriesZone = seriesZone(seed, zone);
    var original = TemporalSupport.zoned(value, zone).withZoneSameInstant(seriesZone);
    var shift = zonedShift(rid, replacement, seriesZone, zone);
    Instant result =
        shift.wallClock()
            ? ZonedDateTime.ofLocal(
                    original.toLocalDateTime().plus(shift.amount()),
                    seriesZone,
                    original.getOffset())
                .toInstant()
            : original.toInstant().plus(shift.amount());
    return TemporalSupport.nativeBound(result, value, zone);
  }

  private record RangeShift(Duration amount, boolean wallClock) {}

  private static RangeShift zonedShift(
      Temporal rid, Temporal replacement, ZoneId seriesZone, ZoneId floating) {
    var before = TemporalSupport.zoned(rid, floating).withZoneSameInstant(seriesZone);
    var after = TemporalSupport.zoned(replacement, floating).withZoneSameInstant(seriesZone);
    // Preserve the series' wall-clock displacement even when an override uses another TZID or UTC.
    Duration difference = Duration.between(before.toLocalDateTime(), after.toLocalDateTime());
    // The two instants in a repeated wall-clock slot can still represent a real move.
    return difference.isZero()
        ? new RangeShift(Duration.between(before, after), false)
        : new RangeShift(difference, true);
  }

  private record SearchPadding(Duration before, Duration after) {}

  private SearchPadding padding(
      CalendarContent.Parsed parsed,
      Component master,
      List<Component> ranges,
      Temporal seed,
      ZoneId zone,
      boolean includeAlarms) {
    Duration before = occurrenceExtent(parsed, master, seed, zone, includeAlarms);
    Duration after = before;
    Duration offsetSpan = null;
    ZoneId seriesZone = seriesZone(seed, zone);
    // Single-instance overrides are emitted separately. Only these templates affect rule dates.
    for (Component range : ranges) {
      Temporal start = TemporalSupport.date(range, DTSTART);
      Temporal rid = TemporalSupport.date(range, RECURRENCE_ID);
      Duration extent = occurrenceExtent(parsed, range, start, zone, includeAlarms);
      RangeShift shift = new RangeShift(Duration.ZERO, false);
      if (start instanceof LocalDate)
        shift = new RangeShift(Duration.ofDays(ChronoUnit.DAYS.between(rid, start)), true);
      else if (start instanceof LocalDateTime)
        shift = new RangeShift(Duration.between(rid, start), true);
      else if (start != null) shift = zonedShift(rid, start, seriesZone, zone);

      Duration variation = Duration.ZERO;
      if (shift.wallClock() && !shift.amount().isZero()) {
        if (offsetSpan == null) offsetSpan = offsetSpan(seriesZone);
        variation = offsetSpan;
      }
      // A moved instance can overlap the query by its full extent beyond its shifted start.
      before = max(before, extent.plus(max(Duration.ZERO, shift.amount().plus(variation))));
      after = max(after, extent.plus(max(Duration.ZERO, shift.amount().negated().plus(variation))));
    }
    return new SearchPadding(before, after);
  }

  private Duration offsetSpan(ZoneId zone) {
    var rules = zone.getRules();
    if (rules.isFixedOffset()) return Duration.ZERO;
    // A wall-clock move's elapsed displacement differs by the offsets at its two ends.
    var offsets = new IntSummaryStatistics();
    offsets.accept(rules.getOffset(Instant.EPOCH).getTotalSeconds());
    for (var transition : rules.getTransitions()) {
      budget.charge(1);
      offsets.accept(transition.getOffsetBefore().getTotalSeconds());
      offsets.accept(transition.getOffsetAfter().getTotalSeconds());
    }
    for (var rule : rules.getTransitionRules()) {
      budget.charge(1);
      offsets.accept(rule.getOffsetBefore().getTotalSeconds());
      offsets.accept(rule.getOffsetAfter().getTotalSeconds());
    }
    return Duration.ofSeconds(offsets.getMax() - offsets.getMin());
  }

  private static Duration occurrenceExtent(
      CalendarContent.Parsed parsed,
      Component c,
      Temporal start,
      ZoneId zone,
      boolean includeAlarms) {
    Duration extent = Duration.ZERO;
    if (start != null) {
      for (String name : List.of(DTEND, DUE)) {
        Temporal end = TemporalSupport.date(c, name);
        if (end == null) continue;
        Duration reach =
            start instanceof LocalDate a && end instanceof LocalDate b
                ? durationBound(
                    new TemporalSupport.CalendarDuration(
                        ChronoUnit.DAYS.between(a, b), Duration.ZERO))
                : Duration.between(
                        TemporalSupport.instant(start, zone), TemporalSupport.instant(end, zone))
                    .abs();
        extent = max(extent, reach);
      }
      if (start instanceof LocalDate
          && Set.of(Component.VEVENT, Component.VJOURNAL).contains(c.getName()))
        extent = max(extent, Duration.ofHours(60));
      if (c.getProperty(DURATION).isPresent())
        extent =
            max(
                extent,
                durationBound(TemporalSupport.duration(parsed, c.getRequiredProperty(DURATION))));
    }
    if (includeAlarms && c instanceof ComponentContainer<?> nested) {
      Duration alarmMax = Duration.ZERO;
      for (Component alarm : nested.getComponents()) {
        if (!alarm.getName().equals(Component.VALARM)) continue;
        Trigger trigger = alarm.getRequiredProperty(TRIGGER);
        if (trigger.isAbsolute()) continue;
        Duration reach = durationBound(TemporalSupport.duration(parsed, trigger));
        int repeat = alarm.getProperty(REPEAT).map(p -> ((Repeat) p).getCount()).orElse(0);
        if (repeat < 0)
          throw new QueryException(QueryException.Kind.INVALID_DATA, "Negative alarm repeat count");
        if (repeat > 0)
          reach =
              reach.plus(
                  durationBound(
                          TemporalSupport.duration(parsed, alarm.getRequiredProperty(DURATION)))
                      .multipliedBy(repeat));
        alarmMax = max(alarmMax, reach);
      }
      extent = extent.plus(alarmMax);
    }
    return extent;
  }

  private static Duration max(Duration first, Duration second) {
    return first.compareTo(second) >= 0 ? first : second;
  }

  private static Duration durationBound(TemporalSupport.CalendarDuration duration) {
    try {
      // ZoneOffset permits -18h..+18h. One nominal addition can differ from elapsed days
      // by at most their 36h span, including custom VTIMEZONE definitions.
      return Duration.ofDays(Math.abs(duration.days()))
          .plus(duration.clock().abs())
          .plus(duration.days() == 0 ? Duration.ZERO : Duration.ofHours(36));
    } catch (ArithmeticException ex) {
      throw QueryException.limit();
    }
  }
}
