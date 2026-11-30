package org.busystack.caldav.calendar;

import static org.assertj.core.api.Assertions.*;
import static org.busystack.caldav.calendar.CalendarSemanticsTest.*;
import static org.junit.jupiter.api.Assertions.assertAll;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.stream.Stream;
import org.busystack.caldav.calendar.query.*;
import org.busystack.caldav.calendar.query.CalendarFilter.*;
import org.busystack.caldav.calendar.recurrence.CalendarRecurrence;
import org.busystack.caldav.calendar.recurrence.RecurrenceExpander;
import org.busystack.caldav.calendar.recurrence.TemporalSupport;
import org.busystack.caldav.calendar.recurrence.WorkBudget;
import org.busystack.caldav.config.DavCompatibilityProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class CalendarEdgeSemanticsTest {
  @Test
  void relativeAlarmOutsideEventWindowStillMatchesRecurringParent() {
    var c =
        parse(
            "VEVENT",
            "DTSTART:20260101T100000Z\r\nRRULE:FREQ=DAILY;COUNT=5\r\nBEGIN:VALARM\r\nTRIGGER:-P2D\r\nACTION:DISPLAY\r\nDESCRIPTION:Stored reminder\r\nEND:VALARM\r\n");
    var alarm =
        component(
            "VALARM", range("2026-01-02T10:00:00Z", "2026-01-02T10:01:00Z"), List.of(), List.of());
    var filter =
        component(
            "VCALENDAR",
            null,
            List.of(),
            List.of(component("VEVENT", null, List.of(), List.of(alarm))));
    assertThat(new CalendarQuery(QueryLimits.defaults()).matches(c, filter, UTC)).isTrue();
  }

  @Test
  void repeatedAlarmCanReachAfterTheParentsStartQueryWindow() {
    var c =
        parse(
            "VEVENT",
            "DTSTART:20260101T100000Z\r\nRRULE:FREQ=DAILY;COUNT=5\r\nBEGIN:VALARM\r\nTRIGGER:PT1H\r\nREPEAT:2\r\nDURATION:P2D\r\nACTION:DISPLAY\r\nDESCRIPTION:Stored reminder\r\nEND:VALARM\r\n");
    var alarm =
        component(
            "VALARM", range("2026-01-07T11:00:00Z", "2026-01-07T11:01:00Z"), List.of(), List.of());
    var filter =
        component(
            "VCALENDAR",
            null,
            List.of(),
            List.of(component("VEVENT", null, List.of(), List.of(alarm))));
    assertThat(new CalendarQuery(QueryLimits.defaults()).matches(c, filter, UTC)).isTrue();
  }

  @Test
  void periodRdatesDistinguishNominalAndExactDaysAcrossDst() {
    String event =
        "DTSTART;TZID=America/New_York:20260301T120000\r\nRDATE;TZID=America/New_York;VALUE=PERIOD:20260307T120000/";
    assertThat(point(parse("VEVENT", event + "P1D\r\n"), "VEVENT", "2026-03-08T16:30:00Z"))
        .isFalse();
    assertThat(point(parse("VEVENT", event + "PT24H\r\n"), "VEVENT", "2026-03-08T16:30:00Z"))
        .isTrue();
    for (String duration : List.of("pt24h", "+pt24h"))
      assertThat(
              point(parse("VEVENT", event + duration + "\r\n"), "VEVENT", "2026-03-08T16:30:00Z"))
          .as("Elapsed hours in %s", duration)
          .isTrue();
  }

  @Test
  void manyTimezoneQualifiedRdatePeriodsUseTheSameCalendarTimezone() {
    var dates = new StringJoiner(",");
    LocalDate first = LocalDate.of(2026, 1, 2);
    for (int day = 0; day < 600; day++)
      dates.add(
          first.plusDays(day).format(java.time.format.DateTimeFormatter.BASIC_ISO_DATE)
              + "T090000/PT1H");
    var calendar =
        parse(
            "VEVENT",
            "DTSTART;TZID=America/New_York:20260101T090000\r\n"
                + "RDATE;TZID=America/New_York;VALUE=PERIOD:"
                + dates
                + "\r\n");
    var window = range("2026-01-01T00:00:00Z", "2028-01-01T00:00:00Z");
    var master = calendar.calendar().getComponents("VEVENT").getFirst();
    var registeredZone = ((ZonedDateTime) TemporalSupport.date(master, "DTSTART")).getZone();
    var periods =
        new RecurrenceExpander(new WorkBudget(QueryLimits.defaults()))
            .occurrences(calendar, window, FloatingTimezone.of(UTC));
    assertThat(periods)
        .hasSize(601)
        .allSatisfy(
            occurrence ->
                assertThat(((ZonedDateTime) occurrence.dates().get("DTSTART")).getZone())
                    .isEqualTo(registeredZone));
    var busy = new CalendarFreeBusy(QueryLimits.defaults()).query(List.of(calendar), window, UTC);
    assertThat(busy).hasSize(600);
    assertThat(busy.getFirst().start()).isEqualTo(Instant.parse("2026-01-02T14:00:00Z"));
    assertThat(busy)
        .allMatch(
            period -> Duration.between(period.start(), period.end()).equals(Duration.ofHours(1)));
  }

  @Test
  void exdateCanExcludeTheOnlyEventTaskOrJournalOccurrence() {
    var window = range("2026-01-01T10:00:00Z", "2026-01-01T11:00:00Z");
    String fields = "DTSTART:20260101T100000Z\r\nEXDATE:20260101T100000Z\r\n";
    for (String type : List.of("VEVENT", "VTODO", "VJOURNAL")) {
      var calendar = parse(type, fields + (type.equals("VEVENT") ? "DURATION:PT1H\r\n" : ""));
      assertThat(match(calendar, type, window)).as(type).isFalse();
      assertThat(
              new CalendarRecurrence(QueryLimits.defaults())
                  .expand(calendar, window, FloatingTimezone.of(UTC))
                  .getComponents())
          .as(type)
          .isEmpty();
      if (type.equals("VEVENT"))
        assertThat(
                new CalendarFreeBusy(QueryLimits.defaults()).query(List.of(calendar), window, UTC))
            .isEmpty();
    }
  }

  @Test
  void rangeReplacementTimezoneSpellingDoesNotShiftLaterOccurrences() {
    String zone = ";TZID=America/New_York";
    String master =
        event(null, "20260306T140000Z", "RRULE:FREQ=DAILY;COUNT=4\r\nDURATION:PT1H\r\n")
            .replace("DTSTART:20260306T140000Z", "DTSTART" + zone + ":20260306T090000");
    String rid = zone + ";RANGE=THISANDFUTURE:20260307T090000";
    for (String start :
        List.of("DTSTART:20260307T140000Z", "DTSTART" + zone + ":20260307T090000")) {
      var calendar =
          parseComponents(
              "VEVENT",
              master
                  + event(rid, "20260307T140000Z", "DURATION:PT1H\r\n")
                      .replace("DTSTART:20260307T140000Z", start));
      assertThat(point(calendar, "VEVENT", "2026-03-09T13:00:00Z")).as(start).isTrue();
      assertThat(point(calendar, "VEVENT", "2026-03-09T18:00:00Z")).as(start).isFalse();
    }
  }

  static Stream<Arguments> movedRangeCases() {
    return Stream.of("VEVENT", "VTODO")
        .flatMap(
            type ->
                Stream.of("", ";UNTIL=20260103T100000Z", ";COUNT=10")
                    .flatMap(
                        limit ->
                            Stream.of("DURATION", type.equals("VEVENT") ? "DTEND" : "DUE")
                                .map(end -> Arguments.of(type, limit, end))));
  }

  @ParameterizedTest
  @MethodSource("movedRangeCases")
  void narrowReportsKeepTheOverlapOfAMovedOccurrence(String type, String limit, String end) {
    String masterEnd = end.equals("DURATION") ? "DURATION:PT1H" : end + ":20260101T110000Z";
    String overrideEnd = end.equals("DURATION") ? "DURATION:PT1H" : end + ":20260102T130000Z";
    var calendar =
        admitRangeCalendar(
            type,
            (event(
                        null,
                        "20260101T100000Z",
                        "RRULE:FREQ=DAILY" + limit + "\r\n" + masterEnd + "\r\n")
                    + event(
                        ";RANGE=THISANDFUTURE:20260102T100000Z",
                        "20260102T120000Z",
                        overrideEnd + "\r\n"))
                .replace("VEVENT", type));
    assertMovedOccurrence(
        calendar,
        type,
        range("2026-01-03T00:00:00Z", "2026-01-04T00:00:00Z"),
        range("2026-01-03T12:30:00Z", "2026-01-03T12:45:00Z"),
        "20260103T120000Z");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void narrowReportsKeepWallClockMovesAcrossDaylightSaving(boolean moveLater) {
    String from = moveLater ? "20260307T090000" : "20260308T090000";
    String to = moveLater ? "20260308T090000" : "20260307T090000";
    assertMovedOccurrence(
        newYorkDailyRange("20260306T090000", from, to),
        "VEVENT",
        range("2026-03-10T00:00:00Z", "2026-03-11T00:00:00Z"),
        range("2026-03-10T13:00:00Z", "2026-03-10T13:15:00Z"),
        "20260310T130000Z");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void narrowReportsKeepMovesBetweenDifferentOffsets(boolean moveLater) {
    String replacement = moveLater ? "20261028T090000" : "20261026T090000";
    var calendar = newYorkDailyRange("20261025T090000", "20261027T090000", replacement);
    if (moveLater) {
      assertMovedOccurrence(
          calendar,
          "VEVENT",
          range("2026-11-01T00:00:00Z", "2026-11-02T00:00:00Z"),
          range("2026-11-01T14:05:00Z", "2026-11-01T14:15:00Z"),
          "20261101T140000Z");
    } else {
      assertMovedOccurrence(
          calendar,
          "VEVENT",
          range("2026-10-31T00:00:00Z", "2026-11-01T00:00:00Z"),
          range("2026-10-31T13:05:00Z", "2026-10-31T13:15:00Z"),
          "20261031T130000Z");
    }
  }

  @Test
  void narrowReportsKeepMovesOfOriginalStartsInASpringGap() {
    assertMovedOccurrence(
        newYorkDailyRange("20260306T023000", "20260307T023000", "20260307T030000"),
        "VEVENT",
        range("2026-03-08T00:00:00Z", "2026-03-09T00:00:00Z"),
        range("2026-03-08T08:10:00Z", "2026-03-08T08:15:00Z"),
        "20260308T080000Z");
  }

  private static CalendarContent.Parsed newYorkDailyRange(String start, String from, String to) {
    String tzid = ";TZID=America/New_York";
    return admitRangeCalendar(
        "VEVENT",
        (event(null, start, "RRULE:FREQ=DAILY\r\nDURATION:PT30M\r\n")
                + event(tzid + ";RANGE=THISANDFUTURE:" + from, to, "DURATION:PT30M\r\n"))
            .replace("DTSTART:", "DTSTART" + tzid + ":"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"UTC", "TZID", "floating"})
  void shortSecondlyReportsIgnoreOffsetsOutsideTheMove(String dateTimeForm) {
    String suffix = dateTimeForm.equals("UTC") ? "Z" : "";
    String tzid = dateTimeForm.equals("TZID") ? ";TZID=America/New_York" : "";
    var calendar =
        admitRangeCalendar(
            "VEVENT",
            (event(null, "20260101T100000" + suffix, "RRULE:FREQ=SECONDLY\r\nDURATION:PT1S\r\n")
                    + event(
                        tzid + ";RANGE=THISANDFUTURE:20260101T100100" + suffix,
                        "20260101T100101" + suffix,
                        "DURATION:PT1S\r\n"))
                .replace("DTSTART:", "DTSTART" + tzid + ":"));
    var timezone =
        FloatingTimezone.of(dateTimeForm.equals("floating") ? ZoneId.of("America/New_York") : UTC);
    String hour = dateTimeForm.equals("UTC") ? "10" : "15";
    String recurrenceHour = dateTimeForm.equals("TZID") ? "15" : "10";
    assertShortReports(
        calendar,
        timezone,
        range("2026-01-01T" + hour + ":02:00Z", "2026-01-01T" + hour + ":02:01Z"),
        "20260101T" + recurrenceHour + "0200" + (dateTimeForm.equals("floating") ? "" : "Z"),
        "20260101T" + recurrenceHour + "0159" + (dateTimeForm.equals("floating") ? "" : "Z"));
  }

  @Test
  void shortSecondlyReportsIgnoreANearbyButUnreachedTransition() {
    String tzid = ";TZID=America/New_York";
    var calendar =
        admitRangeCalendar(
            "VEVENT",
            (event(null, "20260308T015500", "RRULE:FREQ=SECONDLY\r\nDURATION:PT1S\r\n")
                    + event(
                        tzid + ";RANGE=THISANDFUTURE:20260308T015600",
                        "20260308T015601",
                        "DURATION:PT1S\r\n"))
                .replace("DTSTART:", "DTSTART" + tzid + ":"));
    assertShortReports(
        calendar,
        FloatingTimezone.of(UTC),
        range("2026-03-08T06:58:00Z", "2026-03-08T06:58:01Z"),
        "20260308T065800Z",
        "20260308T065759Z");
  }

  @Test
  void shortMinutelyReportsIgnoreAnOldDateLineTransition() {
    String timezone =
        """
        BEGIN:VTIMEZONE
        TZID:Example/DateLine
        BEGIN:STANDARD
        DTSTART:20111230T000000
        TZOFFSETFROM:-1000
        TZOFFSETTO:+1400
        END:STANDARD
        END:VTIMEZONE
        """
            .replace("\n", "\r\n");
    String tzid = ";TZID=Example/DateLine";
    var calendar =
        admitRangeCalendar(
            "VEVENT",
            timezone
                + (event(null, "20260101T100000", "RRULE:FREQ=MINUTELY\r\nDURATION:PT1M\r\n")
                        + event(
                            tzid + ";RANGE=THISANDFUTURE:20260101T100100",
                            "20260101T100200",
                            "DURATION:PT1M\r\n"))
                    .replace("DTSTART:", "DTSTART" + tzid + ":"));
    assertShortReports(
        calendar,
        FloatingTimezone.of(UTC),
        range("2025-12-31T20:04:00Z", "2025-12-31T20:05:00Z"),
        "20251231T200400Z",
        "20251231T200300Z");
  }

  private static void assertShortReports(
      CalendarContent.Parsed calendar,
      FloatingTimezone timezone,
      TimeRange window,
      String start,
      String recurrenceId) {
    var limits = QueryLimits.defaults();
    var filter =
        component(
            "VCALENDAR",
            null,
            List.of(),
            List.of(component("VEVENT", window, List.of(), List.of())));
    assertAll(
        () -> assertThat(new CalendarQuery(limits).matches(calendar, filter, timezone)).isTrue(),
        () -> {
          var expanded =
              new CalendarRecurrence(limits).expand(calendar, window, timezone).getComponents();
          assertThat(expanded).hasSize(1);
          assertThat(expanded.getFirst().getRequiredProperty("DTSTART").getValue())
              .isEqualTo(start);
          assertThat(expanded.getFirst().getRequiredProperty("RECURRENCE-ID").getValue())
              .isEqualTo(recurrenceId);
        },
        () ->
            assertThat(new CalendarFreeBusy(limits).query(List.of(calendar), window, timezone))
                .containsExactly(
                    new CalendarFreeBusy.BusyPeriod(
                        window.start(), window.end(), CalendarFreeBusy.BusyType.BUSY)));
  }

  private static CalendarContent.Parsed admitRangeCalendar(String type, String components) {
    byte[] original =
        ("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack range overlap fixtures//EN\r\n"
                + withBuiltinTimezones(components)
                + "END:VCALENDAR\r\n")
            .getBytes(StandardCharsets.UTF_8);
    var admitted =
        new CalendarAdmission(new DavCompatibilityProperties(true, true)).admit(original, type);
    assertThat(admitted.content()).isEqualTo(original);
    return admitted.parsed();
  }

  private static void assertMovedOccurrence(
      CalendarContent.Parsed calendar,
      String type,
      TimeRange broad,
      TimeRange narrow,
      String start) {
    var timezone = FloatingTimezone.of(UTC);
    var expanded =
        new CalendarRecurrence(QueryLimits.defaults())
            .expand(calendar, broad, timezone)
            .getComponents();
    assertThat(expanded).hasSize(1);
    assertThat(expanded.getFirst().getRequiredProperty("DTSTART").getValue()).isEqualTo(start);
    assertThat(match(calendar, type, broad)).isTrue();
    assertAll(
        () -> assertThat(match(calendar, type, narrow)).as("calendar-query").isTrue(),
        () ->
            assertThat(
                    new CalendarRecurrence(QueryLimits.defaults())
                        .expand(calendar, narrow, timezone)
                        .getComponents())
                .as("expanded calendar-data")
                .containsExactlyElementsOf(expanded),
        () -> {
          if (type.equals("VEVENT"))
            assertThat(
                    new CalendarFreeBusy(QueryLimits.defaults())
                        .query(List.of(calendar), narrow, timezone))
                .as("free/busy")
                .containsExactly(
                    new CalendarFreeBusy.BusyPeriod(
                        narrow.start(), narrow.end(), CalendarFreeBusy.BusyType.BUSY));
        });
  }

  @Test
  void openStartQueryIncludesExplicitRdateBeforeDtstart() {
    var c =
        parse(
            "VEVENT",
            "DTSTART:20260110T100000Z\r\nRRULE:FREQ=DAILY;COUNT=3\r\nRDATE:20260101T100000Z\r\n");
    assertThat(match(c, "VEVENT", range(null, "2026-01-02T00:00:00Z"))).isTrue();
  }

  @Test
  void staticPropertyRangeDoesNotMaterializeAnUnrelatedRecurrenceWindow() {
    var c =
        parse(
            "VEVENT",
            "DTSTART:20260101T100000Z\r\nRRULE:FREQ=SECONDLY\r\nCREATED:20200101T000000Z\r\n");
    var property =
        new PropertyFilter(
            "CREATED",
            false,
            range("2020-01-01T00:00:00Z", "2020-01-02T00:00:00Z"),
            null,
            List.of());
    var filter =
        component(
            "VCALENDAR",
            null,
            List.of(),
            List.of(component("VEVENT", null, List.of(property), List.of())));
    assertThat(new CalendarQuery(QueryLimits.defaults()).matches(c, filter, UTC)).isTrue();
  }

  @Test
  void statusTransparencyAndFreebusyTypesAreCaseInsensitive() {
    var cancelled =
        parse(
            "VEVENT", "DTSTART:20260101T090000Z\r\nDTEND:20260101T120000Z\r\nSTATUS:cancelled\r\n");
    var transparent =
        parse(
            "VEVENT",
            "DTSTART:20260101T090000Z\r\nDTEND:20260101T120000Z\r\nTRANSP:transparent\r\n");
    var freebusy =
        parse(
            "VFREEBUSY",
            "DTSTART:20260101T000000Z\r\nDTEND:20260102T000000Z\r\nFREEBUSY;FBTYPE=busy-tentative:20260101T090000Z/20260101T100000Z\r\n");
    var result =
        new CalendarFreeBusy(QueryLimits.defaults())
            .query(
                List.of(cancelled, transparent, freebusy),
                range("2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z"),
                UTC);
    assertThat(result)
        .containsExactly(
            new CalendarFreeBusy.BusyPeriod(
                Instant.parse("2026-01-01T09:00:00Z"),
                Instant.parse("2026-01-01T10:00:00Z"),
                CalendarFreeBusy.BusyType.BUSY_TENTATIVE));
  }

  @Test
  void rangeAndAlarmRelatedEnumerationsAreCaseInsensitive() {
    var c =
        parseComponents(
            "VEVENT",
            event(null, "20260101T100000Z", "RRULE:FREQ=DAILY;COUNT=5\r\nDURATION:PT1H\r\n")
                + event(
                    ";RANGE=thisandfuture:20260103T100000Z",
                    "20260103T120000Z",
                    "DURATION:PT2H\r\nBEGIN:VALARM\r\nTRIGGER;RELATED=end:-PT10M\r\nACTION:DISPLAY\r\nDESCRIPTION:Stored reminder\r\nEND:VALARM\r\n"));
    var alarm =
        component(
            "VALARM", range("2026-01-04T13:50:00Z", "2026-01-04T13:51:00Z"), List.of(), List.of());
    var filter =
        component(
            "VCALENDAR",
            null,
            List.of(),
            List.of(component("VEVENT", null, List.of(), List.of(alarm))));
    assertThat(new CalendarQuery(QueryLimits.defaults()).matches(c, filter, UTC)).isTrue();
    assertThat(new TextMatch("end", "i;octet", false).matches("END")).isFalse();
  }

  @Test
  void nominalDurationsUseAConservativeWindowAcrossDifferentDstSeasons() {
    var c =
        parse(
            "VEVENT",
            "DTSTART;TZID=America/New_York:20260307T120000\r\nDURATION:P1D\r\nRRULE:FREQ=DAILY\r\n");
    assertThat(point(c, "VEVENT", "2026-11-01T16:30:00Z")).isTrue();
  }

  @Test
  void localRecurrenceSearchBoundsDoNotReverseAcrossFallBackOverlap() {
    var c =
        parse(
            "VEVENT",
            "DTSTART;TZID=America/New_York:20261031T015955\r\nRRULE:FREQ=DAILY;COUNT=3\r\n");
    assertThat(match(c, "VEVENT", range("2026-11-01T05:59:50Z", "2026-11-01T06:00:10Z"))).isTrue();
  }

  @Test
  void smallFiniteSeriesFromLongAgoDoesNotRequireSearchingEveryInterveningDay() {
    var parsed =
        parse(
            "VEVENT",
            "DTSTART:20000101T100000Z\r\nRRULE:FREQ=DAILY;COUNT=3\r\nRDATE:20260101T100000Z\r\n");
    assertThat(point(parsed, "VEVENT", "2026-01-01T10:00:00Z")).isTrue();
    assertThat(point(parsed, "VEVENT", "2026-01-02T10:00:00Z")).isFalse();
  }

  @Test
  void finiteCountUsesPreGapOffsetEvenWhenTheQueryIsMuchLater() {
    var parsed =
        parse(
            "VEVENT",
            "DTSTART;TZID=America/New_York:20060331T023000\r\nRRULE:FREQ=DAILY;COUNT=3\r\n");
    assertThat(point(parsed, "VEVENT", "2006-04-02T07:30:00Z")).isTrue();
    assertThat(point(parsed, "VEVENT", "2006-04-03T06:30:00Z")).isFalse();
    assertThat(point(parsed, "VEVENT", "2026-01-01T10:00:00Z")).isFalse();
  }

  @Test
  void expiredUntilSeriesAndFutureAnchorsDoNotCauseUnnecessaryHistoricalSearches() {
    var expired =
        parse(
            "VEVENT", "DTSTART:20000101T100000Z\r\nRRULE:FREQ=SECONDLY;UNTIL=20000101T100003Z\r\n");
    assertThat(point(expired, "VEVENT", "2026-01-01T10:00:00Z")).isFalse();
    var future = parse("VEVENT", "DTSTART:20300101T100000Z\r\nRRULE:FREQ=DAILY;COUNT=3\r\n");
    assertThat(point(future, "VEVENT", "2026-01-01T10:00:00Z")).isFalse();
  }

  @Test
  void invalidMonthDatesStillDoNotConsumeCountUnderVerifiedErratum4271() {
    var parsed = parse("VEVENT", "DTSTART:20260131T100000Z\r\nRRULE:FREQ=MONTHLY;COUNT=3\r\n");
    assertThat(point(parsed, "VEVENT", "2026-03-31T10:00:00Z")).isTrue();
    assertThat(point(parsed, "VEVENT", "2026-05-31T10:00:00Z")).isTrue();
    assertThat(point(parsed, "VEVENT", "2026-07-31T10:00:00Z")).isFalse();
  }
}
