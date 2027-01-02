package org.busystack.caldav.calendar;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Inputs and expected outcomes from the wire grammars, independent of the parser's tables. */
class CalendarGrammarMatrixTest {
  private static final List<String> OBJECTS = List.of("VEVENT", "VTODO", "VJOURNAL");

  private static byte[] sample(String component, String body) {
    return ("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Independent//EN\r\nBEGIN:"
            + component
            + "\r\nUID:retained\r\nDTSTAMP:20270102T090000Z\r\nDTSTART:20270102T100000Z\r\n"
            + body
            + "\r\nEND:"
            + component
            + "\r\nEND:VCALENDAR\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static void accept(String component, String body) {
    byte[] input = sample(component, body);
    assertThat(CalendarContent.forStorage(input, component).uid())
        .as("%s %s", component, body)
        .isEqualTo("retained");
    assertThat(input).isEqualTo(sample(component, body));
  }

  private static void reject(String component, String body) {
    assertThatThrownBy(() -> CalendarContent.forStorage(sample(component, body), component))
        .as("%s %s", component, body)
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void sentByDelegationUsesMailtoWithoutNarrowingTheCalendarUserAddress() {
    for (String component : OBJECTS) {
      for (String field : List.of("ORGANIZER", "ATTENDEE")) {
        String address = ":urn:uuid:d1b5b78f-1337-49e7-bef9-9f402ef4fb19";
        accept(component, field + ";SENT-BY=\"mailto:delegate@example.org\"" + address);
        accept(component, field + ";SENT-BY=\"MAILTO:delegate@example.org\"" + address);
        String historical = field + ";SENT-BY=\"https://example.org/delegate\"" + address;
        reject(component, historical);
        reject(
            component,
            field + ";SENT-BY=\"urn:uuid:45bb3ad0-7a67-48d3-a301-86ba6b9ed014\"" + address);
        assertThat(CalendarContent.parse(sample(component, historical), component).uid())
            .isEqualTo("retained");
      }
    }
  }

  @Test
  void xmlReferenceLinksRequireAnXPointerFragmentWithoutDereferencing() {
    String link = "LINK;VALUE=XML-REFERENCE;LINKREL=about:https://example.invalid/document.xml";
    for (String anchor :
        List.of(
            "#part-1",
            "#xpointer(/document/item)",
            "#element(/1/2)",
            "#xmlns(ns=urn:demo)%20xpointer(//ns:item)",
            "#xpointer(item%5E(%5E))")) accept("VEVENT", link + anchor);
    for (String anchor :
        List.of(
            "",
            "#",
            "#/item",
            "#2name",
            "#xpointer(/item",
            "#xpointer(item))",
            "#element(foo%5Ex)",
            "#ns::scheme(path)")) reject("VEVENT", link + anchor);
    assertThat(CalendarContent.parse(sample("VEVENT", link), "VEVENT").uid()).isEqualTo("retained");
  }

  @Test
  void familyRelationshipsAddressUidsWhileTemporalAndExtendedRelationsCanUseUris() {
    for (String kind : OBJECTS) {
      for (String relation : List.of("PARENT", "sibling", "CHILD")) {
        String field = "RELATED-TO;RELTYPE=" + relation;
        accept(kind, field + ":other");
        accept(kind, field + ";VALUE=UID:other");
        String incompatible = field + ";VALUE=URI:https://example.invalid/resource";
        reject(kind, incompatible);
        reject(kind, field + ";VALUE=TEXT:other");
        assertThat(CalendarContent.parse(sample(kind, incompatible), kind).uid())
            .isEqualTo("retained");
      }
      accept(kind, "RELATED-TO:parent");
      reject(kind, "RELATED-TO;VALUE=URI:https://example.invalid/resource");
      accept(
          kind,
          "RELATED-TO;VALUE=URI;RELTYPE=STARTTOFINISH;GAP=-PT15M:https://example.invalid/resource");
      accept(kind, "RELATED-TO;RELTYPE=X-RELATED;VALUE=URI:https://example.invalid/resource");
    }
  }

  @Test
  void knownParticipationStatesAreSpecificToTheParentWithoutCollapsingExtensions() {
    for (String kind : OBJECTS) {
      for (String state :
          List.of("NEEDS-ACTION", "ACCEPTED", "DECLINED", "X-CUSTOM", "FUTURE-STATE"))
        accept(kind, "ATTENDEE;PARTSTAT=" + state + ":mailto:test@example.invalid");
      for (String state : List.of("COMPLETED", "IN-PROCESS", "failed", "TENTATIVE", "DELEGATED")) {
        String line = "ATTENDEE;PARTSTAT=" + state + ":mailto:test@example.invalid";
        if (kind.equals("VTODO")
            || kind.equals("VEVENT") && List.of("TENTATIVE", "DELEGATED").contains(state))
          accept(kind, line);
        else {
          reject(kind, line);
          assertThat(CalendarContent.parse(sample(kind, line), kind).uid()).isEqualTo("retained");
        }
      }
    }
  }

  @Test
  void referencesHaveANonemptyTargetAndPreserveFreeFormIdentifiers() {
    for (String kind : OBJECTS) {
      accept(kind, "LINK;VALUE=UID;LINKREL=about:other");
      accept(kind, "REFID:trip-2027\\,April");
      accept(kind, "CONCEPT:https://example.invalid/categories");
      reject(kind, "LINK;VALUE=UID;LINKREL=about:");
      reject(kind, "RELATED-TO;VALUE=UID:");
      reject(kind, "RELATED-TO:");
      reject(kind, "REFID;VALUE=URI:https://example.invalid/category");
      reject(kind, "CONCEPT:relative");
    }
  }

  @Test
  void propertyPlacementAndTypeAlternativesFollowTheComponentGrammar() {
    for (String kind : OBJECTS) {
      for (String valid :
          List.of(
              "SUMMARY;LANGUAGE=fr:été",
              "X-VENDOR;VALUE=X-FUTURE;X-OPTIONS=a,b:opaque",
              "ATTACH;VALUE=BINARY;ENCODING=BASE64:AA==",
              "ATTACH;VALUE=URI:urn:example:document",
              "CATEGORIES:one,two\\,three",
              "CONTACT;ALTREP=\"https://example.invalid/b\":name",
              "DESCRIPTION:source",
              "RELATED-TO:parent",
              "URL:https://example.invalid/")) accept(kind, valid);
      for (String invalid :
          List.of(
              "SUMMARY;VALUE=URI:urn:example",
              "SUMMARY;ENCODING=BASE64:QUJD",
              "ATTACH;ENCODING=UNSUPPORTED:https://example.invalid",
              "ATTENDEE;VALUE=TEXT:mailto:a@example.invalid",
              "TZOFFSETFROM:+0100",
              "TZURL:https://example.invalid/tz",
              "TZNAME:side-effect",
              "LOCATION-TYPE:WORK",
              "FREEBUSY:20270102T110000Z/PT1H",
              "X-TIME;VALUE=DATE-TIME:20270102T246060Z",
              "CATEGORIES;VALUE=INTEGER:10",
              "PERCENT-COMPLETE;VALUE=FLOAT:4.0",
              "STRUCTURED-DATA:opaque",
              "CONCEPT:relative",
              "LINK;VALUE=XML-REFERENCE:relative",
              "COLOR:red\r\nCOLOR:blue",
              "IMAGE:https://example.invalid/favicon.ico")) reject(kind, invalid);
      if (!kind.equals("VTODO")) {
        reject(kind, "DUE:20270102T110000Z");
        reject(kind, "TASK-MODE:CLIENT");
        reject(kind, "ESTIMATED-DURATION:PT1M");
      } else {
        accept(kind, "DUE:20270102T110000Z");
        accept(kind, "TASK-MODE:CLIENT\r\nESTIMATED-DURATION:PT1M");
      }
      if (!kind.equals("VEVENT")) {
        reject(kind, "DTEND:20270102T110000Z");
        reject(kind, "TRANSP:TRANSPARENT");
      } else {
        accept(kind, "DTEND:20270102T110000Z");
        accept(kind, "TRANSP:TRANSPARENT");
      }
    }
  }

  @Test
  void extensionDataWithDeclaredPrimitiveTypesHasTheSameLexicalBoundaries() {
    for (String valid :
        List.of(
            "DATE:20240229,20280229",
            "DATE-TIME:20240229T235959Z",
            "PERIOD:20240229T090000/20240229T090001",
            "PERIOD:20240229T090000Z/+PT1S",
            "BINARY;ENCODING=BASE64:",
            "BINARY;ENCODING=BASE64:AA==",
            "UTC-OFFSET:+000000",
            "UTC-OFFSET:-235959",
            "X-FUTURE:20230229T300000")) accept("VEVENT", "X-EXT;VALUE=" + valid);
    for (String invalid :
        List.of(
            "DATE:20230229",
            "DATE:20240229,20230229",
            "DATE-TIME:20240230T235959Z",
            "DATE-TIME:20240229T240000Z",
            "PERIOD:20240229T090000/20240229T090000",
            "PERIOD:20240229T090000/20240229T080000",
            "PERIOD:20240229T090000/-PT1S",
            "PERIOD:20240229T090000/PT0S",
            "PERIOD:20240229/20240301",
            "PERIOD:20240230T090000/PT1S",
            "BINARY:AA==",
            "BINARY;ENCODING=BASE64:AA",
            "BINARY;ENCODING=BASE64:AA=A",
            "UTC-OFFSET:+2400",
            "UTC-OFFSET:+0060",
            "UTC-OFFSET:-000060",
            "UTC-OFFSET:-000000")) reject("VEVENT", "X-EXT;VALUE=" + invalid);
  }

  @Test
  void participantLocationAndResourceRulesApplyUnderAllPrimaryComponents() {
    for (String kind : OBJECTS)
      for (String child : List.of("PARTICIPANT", "VLOCATION", "VRESOURCE")) {
        String field =
            switch (child) {
              case "PARTICIPANT" -> "PARTICIPANT-TYPE:ACTIVE";
              case "VLOCATION" -> "NAME:Hall";
              default -> "RESOURCE-TYPE:ROOM";
            };
        String start = "BEGIN:" + child + "\r\n", end = "\r\nEND:" + child;
        accept(kind, start + "UID:b\r\n" + field + end);
        reject(kind, start + field + end);
        reject(kind, start + "UID:b\r\nUID:c\r\n" + field + end);
        reject(kind, start + "UID:b\r\n" + field + "\r\n" + field + end);
        if (child.equals("PARTICIPANT")) reject(kind, start + "UID:b" + end);
      }
  }

  @Test
  void linksHaveNoImplicitRelationAndIntervalsAreNotGuessed() {
    for (String kind : OBJECTS) {
      accept(kind, "LINK;VALUE=URI;LINKREL=about:https://example.invalid/item");
      accept(
          kind,
          "LINK;LINKREL=\"https://example.invalid/derivedFrom\";VALUE=URI:https://example.invalid/task");
      reject(kind, "LINK;VALUE=UID;LINKREL=\"relative\":other");
      accept(kind, "RELATED-TO;VALUE=UID;RELTYPE=FINISHTOSTART;GAP=-PT1M:other");
      accept(kind, "REFID:sibling");
      reject(kind, "RELATED-TO;GAP=P1W2D:other");
      reject(kind, "LINK;VALUE=URI;LINKREL=about:relative");
      reject(kind, "LINK;VALUE=UID;LINKREL=bad!:other");
      String legacy = "LINK;VALUE=UID:other";
      assertThat(CalendarContent.parse(sample(kind, legacy), kind).uid()).isEqualTo("retained");
      reject(kind, legacy);
    }
  }

  @Test
  void calendarDisplayParametersKeepListsAndRejectDuplicateParameters() {
    for (String kind : OBJECTS) {
      accept(kind, "COLOR:LightSlateGrey");
      reject(kind, "COLOR:rebeccapurple");
      reject(kind, "COLOR:#808080");
      accept(
          kind,
          "IMAGE;VALUE=URI;DISPLAY=THUMBNAIL,X-LARGE;FMTTYPE=image/png:https://example.invalid/a.png");
      reject(kind, "IMAGE;VALUE=URI;FMTTYPE=text/html:https://example.invalid/a.png");
      if (!kind.equals("VJOURNAL"))
        accept(kind, "CONFERENCE;FEATURE=AUDIO,VIDEO;VALUE=URI:https://example.invalid/room");
      assertThatThrownBy(
              () ->
                  CalendarContent.forStorage(
                      sample(
                          kind,
                          "IMAGE;DISPLAY=BADGE;DISPLAY=THUMBNAIL;VALUE=URI:https://example.invalid/p"),
                      kind))
          .isInstanceOfSatisfying(
              org.busystack.caldav.calendar.query.QueryException.class,
              failure ->
                  assertThat(failure.kind())
                      .isEqualTo(
                          org.busystack.caldav.calendar.query.QueryException.Kind.INVALID_DATA));
      reject(kind, "BEGIN:VTIMEZONE\r\nTZID:X\r\nEND:VTIMEZONE");
    }
  }

  @Test
  void alarmIdentityAndProximityRequirementsApplyToEventsAndTasks() {
    for (String kind : List.of("VEVENT", "VTODO")) {
      String start =
          "BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:Arrival\r\nTRIGGER:-PT5M\r\nUID:alarm\r\n";
      String end = "\r\nEND:VALARM";
      accept(kind, start + "PROXIMITY:CONNECT" + end);
      String location =
          "\r\nBEGIN:VLOCATION\r\nUID:location\r\nNAME:Office\r\nURL:geo:40.443,-79.945;u=10\r\nEND:VLOCATION";
      for (String mode : List.of("ARRIVE", "DEPART")) {
        accept(kind, start + "PROXIMITY:" + mode + location + end);
        reject(kind, start + "PROXIMITY:" + mode + location.replace("UID:location\r\n", "") + end);
      }
      reject(kind, start + "UID:repeated" + end);
      reject(kind, start + "ATTENDEE:mailto:example@example.invalid" + end);
      reject(kind, start + "ATTACH:urn:example:sound" + end);
      reject(kind, start.replace("DISPLAY", "AUDIO") + "ATTACH:urn:example:sound" + end);
      reject(kind, start + "PROXIMITY:ARRIVE" + end);
      reject(kind, start + "PROXIMITY:DEPART" + end);
      reject(kind, start + "PROXIMITY:CONNECT\r\nPROXIMITY:DISCONNECT" + end);
    }
  }
}
