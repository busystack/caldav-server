package org.busystack.caldav.calendar;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** RFC 7986 §§5.1–2, RFC 9073 §§5.1 and 6.5, RFC 10051 §12.1. */
class CalendarMetadataRulesTest {
  private static byte[] object(String global, String kind, String body) {
    return ("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Independent//EN\r\n"
            + global
            + "BEGIN:"
            + kind
            + "\r\nUID:sample\r\nDTSTAMP:20270202T120000Z\r\nDTSTART:20270202T123000Z\r\n"
            + body
            + "END:"
            + kind
            + "\r\nEND:VCALENDAR\r\n")
        .getBytes(StandardCharsets.UTF_8);
  }

  private static void accepts(String global, String kind, String body) {
    assertThat(CalendarContent.forStorage(object(global, kind, body), kind).uid())
        .as("%s %s %s", global, kind, body)
        .isEqualTo("sample");
  }

  private static void rejects(String global, String kind, String body) {
    assertThatThrownBy(() -> CalendarContent.forStorage(object(global, kind, body), kind))
        .as("%s %s %s", global, kind, body)
        .isInstanceOf(CalendarValidationException.class);
  }

  @Test
  void repeatedVariantsAndExtensionSingletonsAreRejectedAtEveryLanguagePosition() {
    for (String tag :
        List.of("de-1996-1996", "sl-rozaj-ROZAJ", "en-A-foo-a-bar", "en-7-twice-7-again")) {
      rejects("NAME;LANGUAGE=" + tag + ":Title\r\n", "VEVENT", "");
      for (String kind : List.of("VEVENT", "VTODO", "VJOURNAL")) {
        String field = "SUMMARY;LANGUAGE=" + tag + ":Value\r\n";
        rejects("", kind, field);
        assertThat(CalendarContent.parse(object("", kind, field), kind).uid()).isEqualTo("sample");
      }
      rejects(
          "",
          "VEVENT",
          "BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION;LANGUAGE="
              + tag
              + ":Message\r\nTRIGGER:-PT5M\r\nEND:VALARM\r\n");
    }
  }

  @Test
  void grandfatheredAndPrivateLanguageTagsRemainSeparateFromVariantChecks() {
    accepts("NAME;LANGUAGE=en:Title\r\nNAME;LANGUAGE=en-2-extra:Alternate\r\n", "VEVENT", "");
    rejects(
        "NAME;LANGUAGE=en-2-extra:Title\r\nNAME;LANGUAGE=EN-2-EXTRA:Duplicate\r\n", "VEVENT", "");
    for (String tag :
        List.of(
            "de-1996",
            "sl-rozaj-biske",
            "en-a-foo-b-foo-x-a-a",
            "en-a-bbb-x-a-ccc",
            "x-private-private",
            "i-klingon",
            "zh-min-nan",
            "sgn-BE-FR",
            "en-GB-oed",
            "zh-cmn-Hans-CN",
            "en-2-repeat-repeat")) {
      accepts(
          "NAME;LANGUAGE=" + tag + ":Title\r\n",
          "VEVENT",
          "DESCRIPTION;LANGUAGE=" + tag + ":Value\r\n");
    }
  }

  @Test
  void extensionLanguageCodesCannotOverrideThePrimarySubtagGrammar() {
    rejects("", "VEVENT", "SUMMARY;LANGUAGE=zh-cmn-yue:Value\r\n");
    rejects("", "VEVENT", "SUMMARY;LANGUAGE=abcd-cmn:Value\r\n");
  }

  @Test
  void reportedTaskExamplesFollowThePublishedUriAndUtcGrammar() {
    // RFC 10051 reports 9251 and 9252 are examples. The URI and UTC rules remain normative.
    String state = "STATUS:FAILED\r\nBEGIN:VSTATUS\r\nSTATUS:FAILED\r\n";
    String end = "END:VSTATUS\r\n";
    String reason = "https://example.com/reason/delivered-on-time";
    accepts("", "VTODO", state + "REASON:" + reason + "\r\nDTSTAMP:20130226T110451Z\r\n" + end);
    rejects("", "VTODO", state + "REASON: " + reason + "\r\n" + end);
    rejects("", "VTODO", state + "DTSTAMP:20130226T1104510Z\r\n" + end);
  }

  @Test
  void calendarTitlesAndDescriptionsAreUniquePerLanguageAndProperty() {
    accepts("NAME;LANGUAGE=en:A\r\nDESCRIPTION;LANGUAGE=en:B\r\n", "VEVENT", "");
    for (String field : List.of("NAME", "DESCRIPTION")) {
      String first = field + ";LANGUAGE=en-GB:One\r\n";
      accepts(first + field + ";LANGUAGE=fr:Deux\r\n", "VEVENT", "");
      rejects(first + field + ";LANGUAGE=EN-gb:Two\r\n", "VEVENT", "");
      rejects(field + ":One\r\n" + field + ":Two\r\n", "VEVENT", "");
    }
    accepts("", "VJOURNAL", "DESCRIPTION:A\r\nDESCRIPTION:B\r\n");
  }

  @Test
  void styledDescriptionsHaveOneOriginalPerComponent() {
    String original = "STYLED-DESCRIPTION;VALUE=TEXT:Source\r\n";
    String explicit = "STYLED-DESCRIPTION;VALUE=TEXT;DERIVED=FALSE:Source\r\n";
    String copy = "STYLED-DESCRIPTION;VALUE=TEXT;DERIVED=TRUE:Copy\r\n";
    for (String kind : List.of("VEVENT", "VTODO", "VJOURNAL", "PARTICIPANT", "VALARM", "VSTATUS")) {
      String component =
          switch (kind) {
            case "PARTICIPANT" ->
                "BEGIN:PARTICIPANT\r\nUID:person\r\nPARTICIPANT-TYPE:ACTIVE\r\n%sEND:PARTICIPANT\r\n";
            case "VALARM" ->
                "BEGIN:VALARM\r\nACTION:DISPLAY\r\nTRIGGER:-PT1M\r\nDESCRIPTION:Alarm\r\n%sEND:VALARM\r\n";
            case "VSTATUS" ->
                "STATUS:FAILED\r\nBEGIN:VSTATUS\r\nSTATUS:FAILED\r\n%sEND:VSTATUS\r\n";
            default -> "%s";
          };
      String primary = component.equals("%s") ? kind : "VTODO";
      accepts("", primary, component.formatted(original + copy));
      accepts("", primary, component.formatted(copy + explicit + copy));
      rejects("", primary, component.formatted(original + explicit));
      rejects("", primary, component.formatted(copy + copy));
    }
  }

  @Test
  void orderIsPositiveAndOnlyForRepeatableProperties() {
    accepts(
        "NAME;LANGUAGE=en;ORDER=1:Name\r\n",
        "VEVENT",
        "COMMENT;ORDER=2:later\r\nCOMMENT;ORDER=1:first\r\n");
    accepts("", "VJOURNAL", "DESCRIPTION;ORDER=1:One\r\nDESCRIPTION;ORDER=2:Two\r\n");
    rejects("COLOR;ORDER=1:red\r\n", "VEVENT", "");
    rejects("", "VEVENT", "DESCRIPTION;ORDER=1:Single\r\n");
    rejects("", "VTODO", "TASK-MODE;ORDER=5:CLIENT\r\n");
    rejects("", "VEVENT", "COMMENT;ORDER=0:First\r\n");
    rejects("", "VJOURNAL", "SUMMARY;ORDER=1:Title\r\n");
  }
}
