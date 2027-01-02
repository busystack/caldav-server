package org.busystack.caldav.protocol;

import static org.assertj.core.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.busystack.dav.account.AccountService;
import org.busystack.dav.http.HttpDateValues;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.w3c.dom.Element;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "busystack.public-base-url=https://calendar.example/team",
      "busystack.issuer=https://calendar.example/team",
      "busystack.dav.allow-sync-depth-one=true",
      "busystack.dav.repair-local-observance-until=true"
    })
@org.springframework.test.annotation.DirtiesContext(
    classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class DavHttpIT {
  @Container
  static final PostgreSQLContainer POSTGRES =
      org.busystack.caldav.testing.LoopbackContainers.postgres();

  @DynamicPropertySource
  static void database(DynamicPropertyRegistry registry) {
    registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
    registry.add("spring.datasource.username", POSTGRES::getUsername);
    registry.add("spring.datasource.password", POSTGRES::getPassword);
    registry.add("server.ssl.enabled", () -> true);
    registry.add(
        "server.ssl.key-store", () -> org.busystack.caldav.testing.TestTls.instance().keyStore());
    registry.add(
        "server.ssl.key-store-password",
        () -> org.busystack.caldav.testing.TestTls.instance().password());
  }

  @LocalServerPort int port;
  @Autowired AccountService accounts;
  @Autowired JdbcTemplate jdbc;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
  UUID alice, bob;
  String aliceAuth, bobAuth, home;
  final HttpClient http =
      HttpClient.newBuilder()
          .sslContext(org.busystack.caldav.testing.TestTls.instance().context())
          .followRedirects(HttpClient.Redirect.NEVER)
          .build();

  @BeforeEach
  void prepare() {
    org.busystack.caldav.testing.FixtureDatabase.clearAccounts(jdbc);
    alice = accounts.provision("alice", "Alice & Calendar", "a secure Alice password", false);
    bob = accounts.provision("bob", "Bob Tasks", "a secure Bob password", false);
    aliceAuth =
        basic(
            "alice",
            accounts.issueDavCredential(alice, "client", Instant.now().plusSeconds(3600)).secret());
    bobAuth =
        basic(
            "bob",
            accounts.issueDavCredential(bob, "client", Instant.now().plusSeconds(3600)).secret());
    home = "/calendars/" + alice + "/";
  }

  private String basic(String user, String secret) {
    return "Basic "
        + Base64.getEncoder()
            .encodeToString((user + ":" + secret).getBytes(StandardCharsets.UTF_8));
  }

  private HttpRequest.Builder request(String path, String auth) {
    return HttpRequest.newBuilder(URI.create("https://127.0.0.1:" + port + "/team/dav" + path))
        .header("Authorization", auth);
  }

  private HttpResponse<String> sendAs(
      String method, String path, String body, String auth, String... headers) throws Exception {
    var builder =
        request(path, auth)
            .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
    if (headers.length > 0) builder.headers(headers);
    return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private HttpResponse<String> send(String method, String path, String body, String... headers)
      throws Exception {
    return sendAs(method, path, body, aliceAuth, headers);
  }

  private String create(String name, String component) throws Exception {
    String path = home + name + "/";
    assertThat(
            send(
                    "MKCALENDAR",
                    path,
                    "<C:mkcalendar xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:set><D:prop><D:displayname>"
                        + name
                        + "</D:displayname><C:supported-calendar-component-set><C:comp name='"
                        + component
                        + "'/></C:supported-calendar-component-set></D:prop></D:set></C:mkcalendar>")
                .statusCode())
        .isEqualTo(201);
    return path;
  }

  private static String event(String uid, String summary) {
    return "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack protocol fixture//EN\r\nBEGIN:VEVENT\r\nUID:"
        + uid
        + "\r\nDTSTAMP:20260101T000000Z\r\nDTSTART:20261027T100000Z\r\nDTEND:20261027T110000Z\r\nSUMMARY:"
        + summary
        + "\r\nX-CLIENT-PROPERTY;X-PARAM=kept:preserve me\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n";
  }

  private static String query(String filter) {
    return "<C:calendar-query xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:prop><D:getetag/><C:calendar-data/></D:prop><C:filter><C:comp-filter name='VCALENDAR'>"
        + filter
        + "</C:comp-filter></C:filter></C:calendar-query>";
  }

  private static String sync(String token, int limit) {
    return "<D:sync-collection xmlns:D='DAV:'><D:sync-token>"
        + token
        + "</D:sync-token><D:sync-level>1</D:sync-level><D:limit><D:nresults>"
        + limit
        + "</D:nresults></D:limit><D:prop><D:getetag/></D:prop></D:sync-collection>";
  }

  private static Element xml(HttpResponse<String> response) {
    return DavXml.parse(response.body().getBytes(StandardCharsets.UTF_8));
  }

  private static String text(HttpResponse<String> response, String namespace, String local) {
    return xml(response).getElementsByTagNameNS(namespace, local).item(0).getTextContent();
  }

  @Test
  void taskModeDiscoveryProtectionAndAtomicRejection() throws Exception {
    String tasks = create("task-modes", "VTODO");
    String member = tasks + "mode.ics";
    String ns = "urn:ietf:params:xml:ns:caldav";
    String declaration = " xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'>";
    String select = "<D:prop><C:supported-task-mode-set/></D:prop>";
    for (String target : List.of(home, tasks)) {
      String body = "<D:propfind" + declaration + select + "</D:propfind>";
      var modes = send("PROPFIND", target, body, "Depth", "0");
      assertThat(modes.statusCode()).isEqualTo(207);
      assertThat(text(modes, ns, "supported-task-mode")).isEqualTo("CLIENT");
      assertThat(xml(modes).getElementsByTagNameNS(ns, "supported-task-mode").getLength()).isOne();
      var all = send("PROPFIND", target, "", "Depth", "0");
      assertThat(all.statusCode()).isEqualTo(207);
      assertThat(all.body()).doesNotContain("supported-task-mode");
    }
    String patch =
        "<D:propertyupdate"
            + declaration
            + "<D:remove>"
            + select
            + "</D:remove></D:propertyupdate>";
    var denied = send("PROPPATCH", tasks, patch);
    assertThat(denied.statusCode()).isEqualTo(207);
    assertThat(denied.body()).contains("403 Forbidden", "cannot-modify-protected-property");

    String task =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Tasks//EN\r\nBEGIN:VTODO\r\n"
            + "UID:mode\r\nDTSTAMP:20261108T000000Z\r\nTASK-MODE:client\r\n"
            + "END:VTODO\r\nEND:VCALENDAR\r\n";
    var created = send("PUT", member, task, "If-None-Match", "*");
    assertThat(created.statusCode()).isEqualTo(201);
    String etag = created.headers().firstValue("ETag").orElseThrow();
    String token = currentCollectionToken(tasks);
    for (String mode : List.of("SERVER", "AUTOMATIC", "X-OTHER")) {
      var rejected = send("PUT", member, task.replace("client", mode), "If-Match", etag);
      assertThat(rejected.statusCode()).isEqualTo(403);
      assertThat(xml(rejected).getLocalName()).isEqualTo("error");
      assertThat(xml(rejected).getElementsByTagNameNS(ns, "supported-task-mode").getLength())
          .isOne();
      assertThat(currentCollectionToken(tasks)).isEqualTo(token);
      assertThat(send("GET", member, "", "If-Match", etag).body()).isEqualTo(task);
    }
  }

  @Test
  void rfc10051TasksRoundTripThroughReportsSyncAndConditionalWrites() throws Exception {
    for (String status : List.of("PENDING", "FAILED", "NEEDS-ACTION")) {
      String collection = create("current-" + status.toLowerCase(), "VTODO");
      String member = collection + "task.ics";
      String original =
          "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Current tasks//EN\r\n"
              + "BEGIN:VTODO\r\nUID:current-"
              + status
              + "\r\nDTSTAMP:20261108T000000Z\r\n"
              + "DURATION:PT1H\r\nSTATUS:"
              + status
              + "\r\nSUMMARY:First\r\n"
              + "ESTIMATED-DURATION:PT30M\r\nTASK-MODE:CLIENT\r\n"
              + "X-PRESERVE;X-PARAM=exact:café 日本語\r\n"
              + "BEGIN:VSTATUS\r\nSTATUS:"
              + status
              + "\r\nREASON:urn:example:reason\r\nSUBSTATE:X-WAIT\r\nEND:VSTATUS\r\n"
              + "BEGIN:PARTICIPANT\r\nUID:participant\r\nPARTICIPANT-TYPE:ACTIVE\r\n"
              + "REASON:https://example.invalid/reason\r\nPERCENT-COMPLETE:25\r\nEND:PARTICIPANT\r\n"
              + "END:VTODO\r\nEND:VCALENDAR\r\n";
      var created =
          send("PUT", member, original, "Content-Type", "text/calendar", "If-None-Match", "*");
      assertThat(created.statusCode()).isEqualTo(201);
      String etag = created.headers().firstValue("ETag").orElseThrow();
      assertThat(send("GET", member, "").body()).isEqualTo(original);
      assertThat(
              jdbc.queryForObject(
                  "SELECT content FROM calendar_resources WHERE name='task.ics' AND uid=?",
                  byte[].class,
                  "current-" + status))
          .isEqualTo(original.getBytes(StandardCharsets.UTF_8));
      String select =
          "<C:calendar-multiget xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:prop><D:getetag/><C:calendar-data/></D:prop><D:href>/team/dav"
              + member
              + "</D:href></C:calendar-multiget>";
      var multiget = send("REPORT", collection, select);
      assertThat(multiget.statusCode()).isEqualTo(207);
      assertThat(text(multiget, "urn:ietf:params:xml:ns:caldav", "calendar-data"))
          .isEqualTo(original);
      var queried =
          send(
              "REPORT",
              collection,
              query(
                  "<C:comp-filter name='VTODO'><C:time-range start='20300101T000000Z' end='20300102T000000Z'/></C:comp-filter>"),
              "Depth",
              "1");
      assertThat(queried.statusCode()).isEqualTo(207);
      assertThat(text(queried, "urn:ietf:params:xml:ns:caldav", "calendar-data"))
          .isEqualTo(original);
      String syncBody =
          sync("", 100)
              .replace(
                  "<D:getetag/>",
                  "<D:getetag/><C:calendar-data xmlns:C='urn:ietf:params:xml:ns:caldav'/>");
      var initial = send("REPORT", collection, syncBody, "Depth", "0");
      assertThat(initial.statusCode()).isEqualTo(207);
      assertThat(text(initial, "urn:ietf:params:xml:ns:caldav", "calendar-data"))
          .isEqualTo(original);
      String token = text(initial, "DAV:", "sync-token");
      String edited = original.replace("SUMMARY:First", "SUMMARY:Independent edit");
      assertThat(
              send("PUT", member, edited, "Content-Type", "text/calendar", "If-Match", etag)
                  .statusCode())
          .isEqualTo(204);
      var incremental =
          send(
              "REPORT",
              collection,
              syncBody.replace(
                  "<D:sync-token></D:sync-token>", "<D:sync-token>" + token + "</D:sync-token>"),
              "Depth",
              "0");
      assertThat(incremental.statusCode()).isEqualTo(207);
      assertThat(text(incremental, "urn:ietf:params:xml:ns:caldav", "calendar-data"))
          .isEqualTo(edited);
      assertThat(
              send("PUT", member, original, "Content-Type", "text/calendar", "If-Match", etag)
                  .statusCode())
          .isEqualTo(412);
      String current = send("GET", member, "").headers().firstValue("ETag").orElseThrow();
      assertThat(
              send(
                      "PUT",
                      member,
                      edited.replace("STATUS:" + status, "STATUS:BOGUS"),
                      "Content-Type",
                      "text/calendar",
                      "If-Match",
                      current)
                  .statusCode())
          .isEqualTo(403);
      assertThat(send("GET", member, "").body()).isEqualTo(edited);
      assertThat(send("GET", member, "").headers().firstValue("ETag")).contains(current);
    }
  }

  @Test
  void invalidCurrentTaskMetadataCannotChangeStoredBytesOrSyncState() throws Exception {
    String calendar = create("task-metadata-atomicity", "VTODO");
    UUID collection = datedCollection("task-metadata-atomicity");
    int index = 0;
    for (String fields :
        List.of(
            "BEGIN:VSTATUS\r\nSTATUS:FAILED\r\nREASON:relative-reason\r\nEND:VSTATUS\r\n",
            "BEGIN:VSTATUS\r\nSTATUS:FAILED\r\nSUBSTATE:NOT A TOKEN\r\nEND:VSTATUS\r\n",
            "REASON:urn:example:reason\r\n",
            "SUBSTATE:ERROR\r\n",
            "BEGIN:PARTICIPANT\r\nUID:p\r\nPARTICIPANT-TYPE:ACTIVE\r\n"
                + "REASON:urn:reason:first\r\nREASON:urn:reason:second\r\nEND:PARTICIPANT\r\n",
            "BEGIN:PARTICIPANT\r\nUID:p\r\nPARTICIPANT-TYPE:ACTIVE\r\n"
                + "PERCENT-COMPLETE:10\r\nPERCENT-COMPLETE:20\r\nEND:PARTICIPANT\r\n")) {
      String resource = calendar + index++ + ".ics";
      String valid =
          "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Metadata atomicity//EN\r\n"
              + "BEGIN:VTODO\r\nUID:metadata-"
              + index
              + "\r\nDTSTAMP:20261109T000000Z\r\n"
              + "STATUS:FAILED\r\nDURATION:PT1H\r\nEND:VTODO\r\nEND:VCALENDAR\r\n";
      String invalid = valid.replace("END:VTODO", fields + "END:VTODO");
      var empty = admissionHistoryState(collection);
      assertThat(send("PUT", resource, invalid, "If-None-Match", "*").statusCode()).isEqualTo(403);
      assertThat(send("GET", resource, "").statusCode()).isEqualTo(404);
      assertThat(admissionHistoryState(collection)).isEqualTo(empty);
      assertThat(send("PUT", resource, valid, "If-None-Match", "*").statusCode()).isEqualTo(201);
      var before = send("GET", resource, "");
      String etag = before.headers().firstValue("ETag").orElseThrow();
      String token = currentCollectionToken(calendar);
      var state = admissionHistoryState(collection);
      var rejected = send("PUT", resource, invalid, "If-Match", etag);
      assertThat(rejected.statusCode()).isEqualTo(403);
      assertThat(DavXml.child(xml(rejected), DavXml.CAL, "valid-calendar-data")).isNotNull();
      var after = send("GET", resource, "");
      assertThat(after.body()).isEqualTo(valid);
      assertThat(after.headers().firstValue("ETag")).hasValue(etag);
      assertThat(admissionHistoryState(collection)).isEqualTo(state);
      assertThat(currentCollectionToken(calendar)).isEqualTo(token);
    }
  }

  @Test
  void uriAndStructuredStatusFailuresAreAtomicAndRepeatedTimezoneNamesRoundTrip() throws Exception {
    String calendar = create("core-syntax", "VEVENT");
    UUID collection = datedCollection("core-syntax");
    int index = 0;
    for (String field :
        List.of(
            "URL:relative",
            "ATTENDEE:relative",
            "ORGANIZER:relative",
            "ATTACH:relative",
            "ATTENDEE;MEMBER=\"relative\":mailto:a@example.invalid",
            "DESCRIPTION;ALTREP=\"relative\":Text",
            "X-URI;VALUE=URI:relative",
            "REQUEST-STATUS:2;Success",
            "REQUEST-STATUS:2.0",
            "ATTENDEE;CUTYPE=BAD VALUE:mailto:a@example.invalid",
            "ATTENDEE;ROLE=BAD VALUE:mailto:a@example.invalid",
            "ATTENDEE;PARTSTAT=BAD VALUE:mailto:a@example.invalid",
            "RELATED-TO;RELTYPE=BAD VALUE:other",
            "X-OPAQUE;VALUE=BAD VALUE:opaque",
            "RECURRENCE-ID;RANGE=THISANDPRIOR:20261109T090000Z")) {
      String resource = calendar + index++ + ".ics";
      String valid = event("core-syntax-" + index, "Preserved");
      String invalid = valid.replace("END:VEVENT", field + "\r\nEND:VEVENT");
      var empty = admissionHistoryState(collection);
      assertThat(send("PUT", resource, invalid, "If-None-Match", "*").statusCode()).isEqualTo(403);
      assertThat(send("GET", resource, "").statusCode()).isEqualTo(404);
      assertThat(admissionHistoryState(collection)).isEqualTo(empty);
      assertThat(send("PUT", resource, valid, "If-None-Match", "*").statusCode()).isEqualTo(201);
      String etag = send("GET", resource, "").headers().firstValue("ETag").orElseThrow();
      String token = currentCollectionToken(calendar);
      var state = admissionHistoryState(collection);
      var rejected = send("PUT", resource, invalid, "If-Match", etag);
      assertThat(rejected.statusCode()).isEqualTo(403);
      assertThat(DavXml.child(xml(rejected), DavXml.CAL, "valid-calendar-data")).isNotNull();
      var after = send("GET", resource, "");
      assertThat(after.body()).isEqualTo(valid);
      assertThat(after.headers().firstValue("ETag")).hasValue(etag);
      assertThat(admissionHistoryState(collection)).isEqualTo(state);
      assertThat(currentCollectionToken(calendar)).isEqualTo(token);
    }
    String names = "TZNAME;LANGUAGE=en:Fixed\r\nTZNAME;LANGUAGE=de:Fest\r\n";
    String body =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Timezone names//EN\r\n"
            + "BEGIN:VTIMEZONE\r\nTZID:Qualification/Fixed\r\nBEGIN:STANDARD\r\nDTSTART:19700101T000000\r\n"
            + "TZOFFSETFROM:+0200\r\nTZOFFSETTO:+0200\r\n"
            + names
            + "END:STANDARD\r\nEND:VTIMEZONE\r\n"
            + "BEGIN:VEVENT\r\nUID:timezone-names\r\nDTSTAMP:20261109T000000Z\r\n"
            + "DTSTART;TZID=Qualification/Fixed:20261109T090000\r\nDURATION:PT1H\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n";
    String resource = calendar + "timezone.ics";
    assertThat(send("PUT", resource, body, "If-None-Match", "*").statusCode()).isEqualTo(201);
    assertThat(send("GET", resource, "").body()).isEqualTo(body);
    var result =
        send(
            "REPORT",
            calendar,
            query(
                "<C:comp-filter name='VEVENT'><C:prop-filter name='UID'><C:text-match>timezone-names</C:text-match></C:prop-filter></C:comp-filter>"),
            "Depth",
            "1");
    assertThat(result.statusCode()).isEqualTo(207);
    assertThat(text(result, DavXml.CAL, "calendar-data")).isEqualTo(body);
    var expanded =
        send(
            "REPORT",
            calendar,
            query("<C:comp-filter name='VEVENT'/>")
                .replace(
                    "<C:calendar-data/>",
                    "<C:calendar-data><C:expand start='20261109T060000Z' end='20261109T080000Z'/></C:calendar-data>"),
            "Depth",
            "1");
    assertThat(expanded.statusCode()).isEqualTo(207);
    assertThat(expanded.body()).contains("DTSTART:20261109T070000Z");
    assertThat(send("GET", resource, "").body()).isEqualTo(body);
  }

  @Test
  void discoveryUsesStablePrincipalAndRealComponentCapabilities() throws Exception {
    var root =
        send(
            "PROPFIND",
            "/",
            "<D:propfind xmlns:D='DAV:'><D:prop><D:current-user-principal/><D:principal-collection-set/></D:prop></D:propfind>",
            "Depth",
            "0");
    assertThat(root.statusCode()).isEqualTo(207);
    assertThat(root.body()).contains("https://calendar.example/team/dav/principals/" + alice + "/");
    var principal =
        send(
            "PROPFIND",
            "/principals/" + alice + "/",
            "<D:propfind xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:prop><C:calendar-home-set/><D:displayname/></D:prop></D:propfind>",
            "Depth",
            "0");
    assertThat(principal.statusCode()).isEqualTo(207);
    assertThat(principal.body())
        .contains("Alice &amp; Calendar", "https://calendar.example/team/dav" + home);
    String path = create("tasks", "VTODO");
    var props =
        send("PROPFIND", path, propRequest("<C:supported-calendar-component-set/>"), "Depth", "0");
    assertThat(props.statusCode()).isEqualTo(207);
    assertThat(props.body())
        .contains("VTODO")
        .doesNotContain("calendar-schedule", "calendarserver-sharing");
    var options = send("OPTIONS", path, "");
    assertThat(options.statusCode()).isEqualTo(200);
    assertThat(options.headers().firstValue("DAV").orElseThrow())
        .doesNotContain("schedule", "2", "extended-mkcol");
  }

  @Test
  void acceptedOctetsStrongValidatorsUnicodeAndLiteralPlusRoundTrip() throws Exception {
    String path = create("events", "VEVENT") + "a+b-%E9%9B%AA.ics",
        data = event("unicode-uid", "Café 雪 & <XML>");
    var put =
        send(
            "PUT",
            path,
            data,
            "Content-Type",
            "text/calendar; charset=utf-8",
            "If-None-Match",
            "*");
    assertThat(put.statusCode()).isEqualTo(201);
    String etag = put.headers().firstValue("ETag").orElseThrow();
    assertThat(etag).startsWith("\"").endsWith("\"");
    var get = send("GET", path, "");
    assertThat(get.statusCode()).isEqualTo(200);
    assertThat(get.body()).isEqualTo(data);
    assertThat(get.headers().firstValue("ETag")).hasValue(etag);
    var head = send("HEAD", path, "");
    assertThat(head.statusCode()).isEqualTo(200);
    assertThat(head.body()).isEmpty();
    assertThat(head.headers().firstValue("Content-Length"))
        .hasValue(Integer.toString(data.getBytes(StandardCharsets.UTF_8).length));
    assertThat(send("GET", path, "", "If-None-Match", "W/" + etag).statusCode()).isEqualTo(304);
    assertThat(send("PUT", path, data, "If-Match", "W/" + etag).statusCode()).isEqualTo(412);
    String report =
        "<C:calendar-multiget xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:prop><C:calendar-data/><D:getetag/></D:prop><D:href>https://calendar.example/team/dav"
            + path
            + "</D:href></C:calendar-multiget>";
    var multiget = send("REPORT", path.substring(0, path.lastIndexOf('/') + 1), report);
    assertThat(multiget.statusCode()).isEqualTo(207);
    assertThat(text(multiget, DavXml.CAL, "calendar-data")).isEqualTo(data);
  }

  @Test
  void createUpdateDeletePreconditionsAreEvaluatedInsideMutation() throws Exception {
    String path = create("events", "VEVENT") + "race.ics", data = event("race-uid", "Race");
    HttpRequest first =
        request(path, aliceAuth)
            .header("If-None-Match", "*")
            .PUT(HttpRequest.BodyPublishers.ofString(data))
            .build();
    var a = http.sendAsync(first, HttpResponse.BodyHandlers.ofString());
    var b = http.sendAsync(first, HttpResponse.BodyHandlers.ofString());
    CompletableFuture.allOf(a, b).join();
    assertThat(List.of(a.join().statusCode(), b.join().statusCode()))
        .containsExactlyInAnyOrder(201, 412);
    String old = send("GET", path, "").headers().firstValue("ETag").orElseThrow();
    assertThat(send("PUT", path, event("race-uid", "Changed"), "If-Match", old).statusCode())
        .isEqualTo(204);
    assertThat(send("DELETE", path, "", "If-Match", old).statusCode()).isEqualTo(412);
    assertThat(send("GET", path, "").body()).contains("SUMMARY:Changed");
    String current = send("GET", path, "").headers().firstValue("ETag").orElseThrow();
    assertThat(send("PUT", path, data, "If-None-Match", "W/" + current).statusCode())
        .isEqualTo(412);
    assertThat(send("DELETE", path, "", "If-Match", current).statusCode()).isEqualTo(204);
    assertThat(send("GET", path, "").statusCode()).isEqualTo(404);
  }

  @Test
  void queryMultigetAndFreeBusyUseProtocolBodiesAndBoundedRanges() throws Exception {
    String calendar = create("events", "VEVENT");
    send("PUT", calendar + "one.ics", event("one", "Snow meeting"));
    send("PUT", calendar + "two.ics", event("two", "Other"));
    String filter =
        "<C:comp-filter name='VEVENT'><C:time-range start='20261027T103000Z' end='20261027T113000Z'/><C:prop-filter name='SUMMARY'><C:text-match collation='i;ascii-casemap'>snow</C:text-match></C:prop-filter></C:comp-filter>";
    var query = send("REPORT", calendar, query(filter), "Depth", "1");
    assertThat(query.statusCode()).isEqualTo(207);
    assertThat(query.body()).contains("one.ics").doesNotContain("two.ics");
    var busy =
        send(
            "REPORT",
            calendar,
            "<C:free-busy-query xmlns:C='urn:ietf:params:xml:ns:caldav'><C:time-range start='20261027T000000Z' end='20261028T000000Z'/></C:free-busy-query>",
            "Depth",
            "1");
    assertThat(busy.statusCode()).isEqualTo(200);
    assertThat(busy.body()).contains("BEGIN:VFREEBUSY", "FREEBUSY").doesNotContain("Snow meeting");
    var missing =
        send(
            "REPORT",
            calendar,
            "<C:calendar-multiget xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:prop><D:getetag/></D:prop><D:href>https://calendar.example/team/dav"
                + calendar
                + "absent.ics</D:href></C:calendar-multiget>");
    assertThat(missing.statusCode()).isEqualTo(207);
    assertThat(missing.body()).contains("404 Not Found");
    assertThat(
            send(
                    "REPORT",
                    calendar,
                    query(
                        "<C:comp-filter name='VEVENT'><C:prop-filter name='SUMMARY'><C:text-match collation='evil'>x</C:text-match></C:prop-filter></C:comp-filter>"),
                    "Depth",
                    "1")
                .statusCode())
        .isEqualTo(403);
  }

  @Test
  void initialIncrementalDeletedExpiredAndLimitedSyncAreExplicit() throws Exception {
    String calendar = create("events", "VEVENT");
    assertThat(send("REPORT", calendar, sync("", 100), "Depth", "1").statusCode()).isEqualTo(207);
    assertThat(
            send(
                    "REPORT",
                    calendar,
                    sync("", 100)
                        .replace(
                            "<D:sync-level>1</D:sync-level>",
                            "<D:sync-level>infinite</D:sync-level>"),
                    "Depth",
                    "1")
                .statusCode())
        .isEqualTo(400);
    assertThat(send("REPORT", calendar, sync("", 100), "Depth", "infinity").statusCode())
        .isEqualTo(400);
    assertThat(send("REPORT", calendar, sync("", 100), "Depth", "0", "Depth", "1").statusCode())
        .isEqualTo(400);
    send("PUT", calendar + "one.ics", event("one", "One"));
    var initial = send("REPORT", calendar, sync("", 100), "Depth", "0");
    assertThat(initial.statusCode()).isEqualTo(207);
    String token = text(initial, DavXml.DAV, "sync-token");
    send("PUT", calendar + "two.ics", event("two", "Two"));
    send("DELETE", calendar + "one.ics", "");
    var delta = send("REPORT", calendar, sync(token, 100));
    assertThat(delta.statusCode()).isEqualTo(207);
    assertThat(delta.body()).contains("one.ics", "two.ics", "404 Not Found");
    var partial = send("REPORT", calendar, sync(token, 1));
    assertThat(partial.statusCode()).isEqualTo(207);
    assertThat(partial.body()).contains("HTTP/1.1 507 Insufficient Storage");
    var remaining = send("REPORT", calendar, sync(text(partial, DavXml.DAV, "sync-token"), 1));
    assertThat(remaining.statusCode()).isEqualTo(207);
    assertThat(remaining.body()).doesNotContain("507 Insufficient Storage");
    assertThat(send("REPORT", calendar, sync("urn:invalid", 100)).statusCode()).isEqualTo(403);
    String another = create("another", "VEVENT");
    assertThat(send("REPORT", another, sync(token, 100)).statusCode()).isEqualTo(403);
  }

  @Test
  void mixedFloatingDateFormsFailBeforeCreationOrConditionalReplacement() throws Exception {
    for (String field : List.of("DTEND", "DUE", "RECURRENCE-ID")) {
      String kind = field.equals("DUE") ? "VTODO" : "VEVENT";
      String calendar = create("date-form-" + field, kind);
      UUID collection = datedCollection("date-form-" + field);
      for (boolean floatingStart : List.of(true, false)) {
        String resource = calendar + floatingStart + ".ics";
        String valid =
            "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Date form regression//EN\r\nBEGIN:"
                + kind
                + "\r\nUID:form-"
                + field
                + floatingStart
                + "\r\nDTSTAMP:20261109T000000Z\r\nDTSTART:20261109T090000Z\r\n"
                + field
                + ":20261109T100000Z\r\nEND:"
                + kind
                + "\r\nEND:VCALENDAR\r\n";
        String invalid =
            floatingStart
                ? valid.replace("DTSTART:20261109T090000Z", "DTSTART:20261109T090000")
                : valid.replace(field + ":20261109T100000Z", field + ":20261109T100000");
        var empty = admissionHistoryState(collection);
        var create =
            send("PUT", resource, invalid, "Content-Type", "text/calendar", "If-None-Match", "*");
        assertThat(create.statusCode()).isEqualTo(403);
        assertThat(DavXml.child(xml(create), DavXml.CAL, "valid-calendar-data")).isNotNull();
        assertThat(send("GET", resource, "").statusCode()).isEqualTo(404);
        assertThat(admissionHistoryState(collection)).isEqualTo(empty);
        assertThat(send("PUT", resource, valid, "If-None-Match", "*").statusCode()).isEqualTo(201);
        String etag = send("GET", resource, "").headers().firstValue("ETag").orElseThrow();
        String token = currentCollectionToken(calendar);
        var state = admissionHistoryState(collection);
        var replace =
            send("PUT", resource, invalid, "Content-Type", "text/calendar", "If-Match", etag);
        assertThat(replace.statusCode()).isEqualTo(403);
        assertThat(DavXml.child(xml(replace), DavXml.CAL, "valid-calendar-data")).isNotNull();
        var after = send("GET", resource, "");
        assertThat(after.body()).isEqualTo(valid);
        assertThat(after.headers().firstValue("ETag")).hasValue(etag);
        assertThat(admissionHistoryState(collection)).isEqualTo(state);
        assertThat(currentCollectionToken(calendar)).isEqualTo(token);
      }
    }
  }

  @Test
  void invalidKnownParametersDoNotChangeResourceOrSyncState() throws Exception {
    String calendar = create("parameter-atomicity", "VEVENT");
    UUID collection = datedCollection("parameter-atomicity");
    for (String parameter : List.of("RSVP=MAYBE", "LANGUAGE=en_US", "ALARM-CN", "ALARM-RSVP")) {
      String name =
          parameter.contains("=") ? parameter.substring(0, parameter.indexOf('=')) : parameter;
      String resource = calendar + name + ".ics";
      String valid = event("parameter-" + name, "Preserved");
      String invalid =
          valid.replace(
              "END:VEVENT",
              parameter.startsWith("ALARM-")
                  ? "BEGIN:VALARM\r\nACTION:EMAIL\r\nDESCRIPTION:Synthetic reminder\r\nSUMMARY:Alarm\r\nTRIGGER:-PT5M\r\nATTENDEE;"
                      + (parameter.equals("ALARM-CN") ? "CN=Synthetic" : "RSVP=TRUE")
                      + ":mailto:synthetic@example.invalid\r\nEND:VALARM\r\nEND:VEVENT"
                  : "ATTENDEE;" + parameter + ":mailto:synthetic@example.invalid\r\nEND:VEVENT");
      var empty = admissionHistoryState(collection);
      var creation =
          send("PUT", resource, invalid, "Content-Type", "text/calendar", "If-None-Match", "*");
      assertThat(creation.statusCode()).isEqualTo(403);
      assertThat(DavXml.child(xml(creation), DavXml.CAL, "valid-calendar-data")).isNotNull();
      assertThat(send("GET", resource, "").statusCode()).isEqualTo(404);
      assertThat(admissionHistoryState(collection)).isEqualTo(empty);
      assertThat(send("PUT", resource, valid, "If-None-Match", "*").statusCode()).isEqualTo(201);
      var before = send("GET", resource, "");
      String etag = before.headers().firstValue("ETag").orElseThrow();
      String token = currentCollectionToken(calendar);
      var state = admissionHistoryState(collection);
      var replacement =
          send("PUT", resource, invalid, "Content-Type", "text/calendar", "If-Match", etag);
      assertThat(replacement.statusCode()).isEqualTo(403);
      assertThat(DavXml.child(xml(replacement), DavXml.CAL, "valid-calendar-data")).isNotNull();
      var after = send("GET", resource, "");
      assertThat(after.body()).isEqualTo(valid);
      assertThat(after.headers().firstValue("ETag")).hasValue(etag);
      assertThat(admissionHistoryState(collection)).isEqualTo(state);
      assertThat(currentCollectionToken(calendar)).isEqualTo(token);
    }
  }

  @Test
  void propertyUpdateIsAtomicAndUnknownXmlPropertiesRemainNamespaced() throws Exception {
    String calendar = create("events", "VEVENT");
    var failed =
        send(
            "PROPPATCH",
            calendar,
            "<D:propertyupdate xmlns:D='DAV:'><D:set><D:prop><D:displayname>Must not persist</D:displayname><D:getetag>invalid</D:getetag></D:prop></D:set></D:propertyupdate>");
    assertThat(failed.statusCode()).isEqualTo(207);
    assertThat(failed.body()).contains("403 Forbidden", "424 Failed Dependency");
    assertThat(send("PROPFIND", calendar, "", "Depth", "0").body())
        .contains(">events<")
        .doesNotContain("Must not persist");
    var changed =
        send(
            "PROPPATCH",
            calendar,
            "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:client'><D:set><D:prop><D:displayname>New name</D:displayname><X:metadata xml:lang='ja'><X:value>雪 &amp; ice</X:value></X:metadata></D:prop></D:set></D:propertyupdate>");
    assertThat(changed.statusCode()).isEqualTo(207);
    var props =
        send(
            "PROPFIND",
            calendar,
            "<D:propfind xmlns:D='DAV:' xmlns:X='urn:client'><D:prop><D:displayname/><X:metadata/><X:absent/></D:prop></D:propfind>",
            "Depth",
            "0");
    assertThat(props.statusCode()).isEqualTo(207);
    assertThat(props.body()).contains("New name", "雪 &amp; ice", "404 Not Found", "urn:client");
  }

  private String acl(String permission) {
    return "<D:acl xmlns:D='DAV:'><D:ace><D:principal><D:href>https://calendar.example/team/dav/principals/"
        + bob
        + "/</D:href></D:principal><D:grant><D:privilege><D:read/></D:privilege>"
        + (permission.equals("WRITE") ? "<D:privilege><D:write/></D:privilege>" : "")
        + "</D:grant></D:ace></D:acl>";
  }

  @Test
  void sharingUsesOneCollectionAndAllReadWriteAndRevocationPathsCheckAcl() throws Exception {
    String calendar = create("shared", "VEVENT");
    send("PUT", calendar + "secret.ics", event("secret", "Shared secret"));
    assertThat(send("ACL", calendar, acl("READ")).statusCode()).isEqualTo(200);
    UUID id =
        jdbc.queryForObject(
            "SELECT collection_id FROM dav_bindings WHERE home_id=? AND path='shared'",
            UUID.class,
            alice);
    String shared = "/calendars/" + bob + "/" + id + "/";
    assertThat(sendAs("PROPFIND", "/calendars/" + bob + "/", "", bobAuth, "Depth", "1").body())
        .contains(id.toString());
    assertThat(sendAs("GET", shared + "secret.ics", "", bobAuth).body()).contains("Shared secret");
    assertThat(
            sendAs("PUT", shared + "secret.ics", event("secret", "Forbidden"), bobAuth)
                .statusCode())
        .isEqualTo(403);
    assertThat(sendAs("GET", calendar + "secret.ics", "", bobAuth).statusCode()).isEqualTo(403);
    assertThat(send("ACL", calendar, acl("WRITE")).statusCode()).isEqualTo(200);
    assertThat(
            sendAs("PUT", shared + "secret.ics", event("secret", "Written by Bob"), bobAuth)
                .statusCode())
        .isEqualTo(204);
    assertThat(send("GET", calendar + "secret.ics", "").body()).contains("Written by Bob");
    String token = text(sendAs("REPORT", shared, sync("", 100), bobAuth), DavXml.DAV, "sync-token");
    assertThat(send("ACL", calendar, "<D:acl xmlns:D='DAV:'/>").statusCode()).isEqualTo(200);
    assertThat(sendAs("GET", shared + "secret.ics", "", bobAuth).statusCode()).isIn(403, 404);
    assertThat(sendAs("REPORT", shared, sync(token, 100), bobAuth).statusCode()).isIn(403, 404);
  }

  @Test
  void uidConflictsIdentifyTheConflictingHrefAndKeepBothCollectionsIntact() throws Exception {
    String calendar = create("uid-target", "VEVENT");
    String other = create("uid-source", "VEVENT");
    String existing = calendar + "caf%C3%A9.ics";
    String original = event("unique-existing", "Original");
    assertThat(send("PUT", existing, original).statusCode()).isEqualTo(201);
    assertThat(send("PUT", other + "source.ics", original).statusCode()).isEqualTo(201);
    String properties = propRequest("<D:sync-token/>");
    String before =
        text(send("PROPFIND", calendar, properties, "Depth", "0"), DavXml.DAV, "sync-token");
    var duplicate = send("PUT", calendar + "other.ics", original);
    var changeUid = send("PUT", existing, event("changed-uid", "Changed"));
    var copy =
        send(
            "COPY",
            other + "source.ics",
            "",
            "Destination",
            "https://calendar.example/team/dav" + calendar + "copy.ics");
    var move =
        send(
            "MOVE",
            other + "source.ics",
            "",
            "Destination",
            "https://calendar.example/team/dav" + calendar + "move.ics");
    for (var rejected : List.of(duplicate, changeUid, copy, move)) {
      assertThat(rejected.statusCode()).isEqualTo(403);
      Element conflict = DavXml.required(xml(rejected), DavXml.CAL, "no-uid-conflict");
      assertThat(DavXml.scalarText(DavXml.required(conflict, DavXml.DAV, "href")))
          .isEqualTo("https://calendar.example/team/dav" + existing);
    }
    assertThat(send("GET", existing, "").body()).isEqualTo(original);
    assertThat(send("GET", other + "source.ics", "").body()).isEqualTo(original);
    assertThat(text(send("PROPFIND", calendar, properties, "Depth", "0"), DavXml.DAV, "sync-token"))
        .isEqualTo(before);
  }

  @Test
  void copyMoveResourcesAndCollectionsRespectCollisionsAndSyncHistory() throws Exception {
    String source = create("source", "VEVENT"), destination = create("destination", "VEVENT");
    send("PUT", source + "one.ics", event("one", "Original"));
    assertThat(
            send(
                    "COPY",
                    source + "one.ics",
                    "",
                    "Destination",
                    "https://calendar.example/team/dav" + destination + "copy.ics",
                    "Overwrite",
                    "F")
                .statusCode())
        .isEqualTo(201);
    assertThat(
            send(
                    "COPY",
                    source + "one.ics",
                    "",
                    "Destination",
                    "https://calendar.example/team/dav" + destination + "other.ics",
                    "Overwrite",
                    "F")
                .statusCode())
        .isEqualTo(403);
    assertThat(
            send(
                    "MOVE",
                    destination + "copy.ics",
                    "",
                    "Destination",
                    "https://calendar.example/team/dav" + destination + "moved.ics")
                .statusCode())
        .isEqualTo(201);
    assertThat(send("GET", destination + "copy.ics", "").statusCode()).isEqualTo(404);
    assertThat(
            send(
                    "COPY",
                    source,
                    "",
                    "Destination",
                    "https://calendar.example/team/dav" + home + "empty/",
                    "Depth",
                    "0")
                .statusCode())
        .isEqualTo(201);
    assertThat(send("GET", home + "empty/one.ics", "").statusCode()).isEqualTo(404);
    assertThat(
            send(
                    "MOVE",
                    source,
                    "",
                    "Destination",
                    "https://calendar.example/team/dav" + home + "renamed/",
                    "Depth",
                    "infinity")
                .statusCode())
        .isEqualTo(201);
    assertThat(send("GET", home + "renamed/one.ics", "").body()).contains("Original");
    assertThat(send("GET", source + "one.ics", "").statusCode()).isEqualTo(404);
  }

  @Test
  void foldersAndRequiredPrincipalReportsHaveActualResponseSemantics() throws Exception {
    assertThat(send("MKCOL", home + "folder/", "").statusCode()).isEqualTo(201);
    String calendar = create("folder/events", "VEVENT");
    var expanded =
        send(
            "REPORT",
            calendar,
            "<D:expand-property xmlns:D='DAV:'><D:property name='owner'><D:property name='displayname'/></D:property></D:expand-property>");
    assertThat(expanded.statusCode()).isEqualTo(207);
    assertThat(expanded.body()).contains("Alice &amp; Calendar", "D:response");
    var search =
        send(
            "REPORT",
            "/principals/",
            "<D:principal-property-search xmlns:D='DAV:'><D:property-search><D:prop><D:displayname/></D:prop><D:match>Alice</D:match></D:property-search><D:prop><D:displayname/></D:prop></D:principal-property-search>");
    assertThat(search.statusCode()).isEqualTo(207);
    assertThat(search.body()).contains("Alice &amp; Calendar").doesNotContain("Bob Tasks");
    var searchable =
        send("REPORT", "/principals/", "<D:principal-search-property-set xmlns:D='DAV:'/>");
    assertThat(searchable.statusCode()).isEqualTo(200);
    assertThat(searchable.body()).contains("principal-search-property");
    var principals =
        send(
            "REPORT",
            calendar,
            "<D:acl-principal-prop-set xmlns:D='DAV:'><D:prop><D:displayname/></D:prop></D:acl-principal-prop-set>");
    assertThat(principals.statusCode()).isEqualTo(207);
    assertThat(principals.body()).contains("Alice &amp; Calendar");
  }

  @Test
  void undatedTasksAreStoredWithoutInventingEventDates() throws Exception {
    String calendar = create("tasks", "VTODO"),
        data =
            "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Independent raw task fixture//EN\r\nBEGIN:VTODO\r\nUID:task-1\r\nDTSTAMP:20261027T000000Z\r\nSUMMARY:Undated task\r\nPERCENT-COMPLETE:50\r\nPRIORITY:2\r\nEND:VTODO\r\nEND:VCALENDAR\r\n";
    assertThat(send("PUT", calendar + "task.ics", data).statusCode()).isEqualTo(201);
    assertThat(send("GET", calendar + "task.ics", "").body()).isEqualTo(data);
    assertThat(send("PUT", calendar + "event.ics", event("wrong", "Event")).statusCode())
        .isEqualTo(403);
    var report =
        send(
            "REPORT",
            calendar,
            query(
                "<C:comp-filter name='VTODO'><C:time-range start='20261027T000000Z' end='20261028T000000Z'/></C:comp-filter>"),
            "Depth",
            "1");
    assertThat(report.statusCode()).isEqualTo(207);
    assertThat(report.body()).contains("task.ics");
  }

  @Test
  void metadataAclAndCollectionCreationHonorHttpPreconditions() throws Exception {
    String calendar = create("conditions", "VEVENT"), path = calendar + "one.ics";
    var created = send("PUT", path, event("condition-uid", "Before"));
    String etag = created.headers().firstValue("ETag").orElseThrow();
    String update =
        "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:test'><D:set><D:prop><X:metadata>accepted</X:metadata></D:prop></D:set></D:propertyupdate>";
    assertThat(send("PROPPATCH", path, update, "If-Match", "\"stale\"").statusCode())
        .isEqualTo(412);
    assertThat(send("PROPFIND", path, "", "Depth", "0").body()).doesNotContain("accepted");
    assertThat(send("PROPPATCH", path, update, "If-Match", etag).statusCode()).isEqualTo(207);
    assertThat(send("ACL", calendar, acl("READ"), "If-None-Match", "*").statusCode())
        .isEqualTo(412);
    assertThat(sendAs("PROPFIND", "/calendars/" + bob + "/", "", bobAuth, "Depth", "1").body())
        .doesNotContain("conditions");
    assertThat(send("MKCOL", home + "absent/", "", "If-Match", "*").statusCode()).isEqualTo(412);
    assertThat(send("GET", home + "absent/", "").statusCode()).isEqualTo(404);
    assertThat(send("MKCALENDAR", home + "new/", "", "If-Match", "*").statusCode()).isEqualTo(412);
  }

  @Test
  void revokingTheAuthenticatedWriterBeforePublicationRollsBackSharedPutAndPatch()
      throws Exception {
    String calendar = create("publication", "VEVENT");
    String member = calendar + "event.ics";
    String original = event("publication", "Original");
    assertThat(send("PUT", member, original).statusCode()).isEqualTo(201);
    assertThat(
            send(
                    "ACL",
                    calendar,
                    aclBody(
                        aclGrant(
                            bob,
                            "<D:privilege><D:read/></D:privilege><D:privilege><D:write/></D:privilege>")))
                .statusCode())
        .isEqualTo(200);
    String shared = "/calendars/" + bob + "/" + datedCollection("publication") + "/event.ics";
    String token = currentCollectionToken(calendar);
    String patch =
        "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:client'><D:set><D:prop><X:note>Must roll back</X:note></D:prop></D:set></D:propertyupdate>";
    var transaction = new org.springframework.transaction.support.TransactionTemplate(transactions);
    try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      for (String method : List.of("PUT", "PROPPATCH")) {
        var credential =
            accounts.issueDavCredential(bob, "in-flight", Instant.now().plusSeconds(3600));
        String auth = basic("bob", credential.secret());
        var pending =
            transaction.execute(
                status -> {
                  org.busystack.caldav.storage.DavMutationLock.exclusive(jdbc);
                  int pid = jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class);
                  var request =
                      workers.submit(
                          () ->
                              sendAs(
                                  method,
                                  shared,
                                  method.equals("PUT")
                                      ? event("publication", "Must roll back")
                                      : patch,
                                  auth));
                  // A waiter on our transaction has passed authentication and read its body.
                  org.awaitility.Awaitility.await()
                      .atMost(java.time.Duration.ofSeconds(30))
                      .until(
                          () ->
                              jdbc.queryForObject(
                                  "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE ?=ANY(pg_blocking_pids(pid)))",
                                  Boolean.class,
                                  pid));
                  accounts.revokeDav(bob, credential.id());
                  return request;
                });
        assertThat(pending.get(30, java.util.concurrent.TimeUnit.SECONDS).statusCode())
            .isEqualTo(403);
        assertThat(send("GET", member, "").body()).isEqualTo(original);
        assertThat(currentCollectionToken(calendar)).isEqualTo(token);
        assertThat(
                propertyStatus(
                    send(
                        "PROPFIND",
                        member,
                        propRequest("<X:note xmlns:X='urn:client'/>"),
                        "Depth",
                        "0"),
                    "urn:client",
                    "note"))
            .isEqualTo(404);
      }
    }
    assertThat(
            sendAs("PUT", shared, event("publication", "Current credential"), bobAuth).statusCode())
        .isEqualTo(204);
    assertThat(send("GET", member, "").body()).contains("Current credential");
  }

  @Test
  void taggedDavConditionsCheckOtherResourcesWithoutAWindowForBlindWrites() throws Exception {
    String calendar = create("tagged", "VEVENT"),
        target = calendar + "target.ics",
        gate = calendar + "gate.ics";
    send("PUT", target, event("target-uid", "Original"));
    String gateTag =
        send("PUT", gate, event("gate-uid", "Gate")).headers().firstValue("ETag").orElseThrow();
    String condition = "<https://calendar.example/team/dav" + gate + "> ([" + gateTag + "])";
    assertThat(send("PUT", target, event("target-uid", "Permitted"), "If", condition).statusCode())
        .isEqualTo(204);
    send("PUT", gate, event("gate-uid", "Changed gate"));
    assertThat(
            send("PUT", target, event("target-uid", "Must not persist"), "If", condition)
                .statusCode())
        .isEqualTo(412);
    String targetTag = send("GET", target, "").headers().firstValue("ETag").orElseThrow();
    String alternative = "<https://calendar.example/team/dav" + target + "> ([" + targetTag + "])";
    for (var lists : List.of(condition + " " + alternative, alternative + " " + condition)) {
      assertThat(send("GET", target, "", "If", lists).statusCode()).isEqualTo(200);
    }
    assertThat(
            send(
                    "GET",
                    target,
                    "",
                    "If",
                    condition + " " + alternative.replace(targetTag, "\"stale\""))
                .statusCode())
        .isEqualTo(412);
    assertThat(send("GET", target, "").body())
        .contains("Permitted")
        .doesNotContain("Must not persist");
  }

  @Test
  void hostileInputAndCrossOriginDestinationsFailWithoutPartialWrites() throws Exception {
    String calendar = create("events", "VEVENT");
    assertThat(
            send(
                    "PROPFIND",
                    calendar,
                    "<!DOCTYPE x [<!ENTITY e SYSTEM 'file:///etc/passwd'>]><D:propfind xmlns:D='DAV:'><D:prop><D:displayname>&e;</D:displayname></D:prop></D:propfind>")
                .statusCode())
        .isEqualTo(400);
    assertThat(
            send(
                    "PROPFIND",
                    calendar,
                    "<D:propfind xmlns:D='DAV:'>"
                        + "<D:a>".repeat(40)
                        + "</D:a>".repeat(40)
                        + "</D:propfind>")
                .statusCode())
        .isEqualTo(400);
    var oversized = send("PUT", calendar + "large.ics", "x".repeat(1048577));
    assertThat(oversized.statusCode()).isEqualTo(403);
    assertThat(DavXml.child(xml(oversized), DavXml.CAL, "max-resource-size")).isNotNull();
    var chunked =
        request(calendar + "chunked.ics", aliceAuth)
            .PUT(
                HttpRequest.BodyPublishers.ofInputStream(
                    () -> new java.io.ByteArrayInputStream(new byte[1048577])))
            .build();
    var oversizedStream = http.send(chunked, HttpResponse.BodyHandlers.ofString());
    assertThat(oversizedStream.statusCode()).isEqualTo(403);
    assertThat(DavXml.child(xml(oversizedStream), DavXml.CAL, "max-resource-size")).isNotNull();
    assertThat(send("PUT", calendar + "bad.ics", "malformed").statusCode()).isEqualTo(403);
    assertThat(
            send("PUT", calendar + "compressed.ics", "data", "Content-Encoding", "gzip")
                .statusCode())
        .isEqualTo(415);
    assertThat(
            send("COPY", calendar, "", "Destination", "https://attacker.invalid/dav/calendars/")
                .statusCode())
        .isEqualTo(403);
    assertThat(send("PROPFIND", calendar + "%2e%2e/", "", "Depth", "0").statusCode())
        .isIn(400, 404);
    assertThat(send("GET", calendar + "bad.ics", "").statusCode()).isEqualTo(404);
  }

  @Test
  void principalMatchDepthZeroSearchesMembersRecursivelyAndKeepsRequestScope() throws Exception {
    assertThat(send("MKCOL", home + "nested/", "").statusCode()).isEqualTo(201);
    String calendar = create("nested/events", "VEVENT");
    assertThat(send("PUT", calendar + "one.ics", event("principal-match", "Member")).statusCode())
        .isEqualTo(201);
    String body =
        "<D:principal-match xmlns:D='DAV:'><D:principal-property><D:owner/></D:principal-property><D:prop><D:displayname/></D:prop></D:principal-match>";
    var matched = send("REPORT", home, body, "Depth", "0");
    assertThat(matched.statusCode()).isEqualTo(207);
    assertThat(principalReportHrefs(matched))
        .contains(
            "https://calendar.example/team/dav" + home + "nested/",
            "https://calendar.example/team/dav" + calendar,
            "https://calendar.example/team/dav" + calendar + "one.ics")
        .doesNotContain("https://calendar.example/team/dav" + home);
    assertThat(send("REPORT", home, body, "Depth", "1").statusCode()).isEqualTo(400);
    assertThat(send("REPORT", home, body, "Depth", "infinity").statusCode()).isEqualTo(400);
    String self =
        "<D:principal-match xmlns:D='DAV:'><D:self/><D:prop><D:displayname/></D:prop></D:principal-match>";
    var principals = send("REPORT", "/principals/", self, "Depth", "0");
    assertThat(principals.statusCode()).isEqualTo(207);
    assertThat(principalReportHrefs(principals))
        .containsExactly("https://calendar.example/team/dav/principals/" + alice + "/");
    assertThat(principalReportHrefs(send("REPORT", home, self, "Depth", "0"))).isEmpty();
  }

  @Test
  void principalSearchAndPropertySelectionValidateCommandsBeforeEnumeration() throws Exception {
    String find = "<D:propfind xmlns:D='DAV:' xmlns:X='urn:ext'>%s</D:propfind>";
    for (String invalid :
        List.of(
            "<X:ignored><D:propname/></X:ignored>",
            "<D:include/>",
            "<D:include>unexpected<D:displayname/></D:include><D:allprop/>",
            "<D:prop><![CDATA[unexpected]]><D:displayname/></D:prop>",
            "<D:prop><D:displayname>value</D:displayname></D:prop>",
            "<D:propname/><D:allprop/>")) {
      assertThat(send("PROPFIND", home, find.formatted(invalid), "Depth", "0").statusCode())
          .isEqualTo(400);
    }
    String reordered = "<D:include><D:owner/></D:include><X:hint/><D:allprop/>";
    var included = send("PROPFIND", home, find.formatted(reordered), "Depth", "0");
    assertThat(included.statusCode()).isEqualTo(207);
    assertThat(propertyStatus(included, DavXml.DAV, "owner")).isEqualTo(200);
    String search =
        "<D:principal-property-search xmlns:D='DAV:' xmlns:X='urn:ext'><D:property-search>%s</D:property-search></D:principal-property-search>";
    String prop = "<D:prop><D:displayname/></D:prop>";
    String match = "<D:match>Al<X:ignored>WRONG</X:ignored>ice</D:match>";
    for (String scope : List.of(home, "/principals/")) {
      for (String invalid :
          List.of(
              prop, prop + match + match, match + prop, "<X:hint>" + prop + "</X:hint>" + match))
        assertThat(send("REPORT", scope, search.formatted(invalid), "Depth", "0").statusCode())
            .isEqualTo(400);
      var valid =
          send(
              "REPORT",
              scope,
              search.formatted(prop + "<X:hint><D:match/></X:hint>" + match),
              "Depth",
              "0");
      assertThat(valid.statusCode()).isEqualTo(207);
      assertThat(principalReportHrefs(valid)).hasSize(scope.equals(home) ? 0 : 1);
    }
    String clause = "<D:property-search>" + prop + match + "</D:property-search>";
    String apply = "<D:apply-to-principal-collection-set/>";
    String reportSearch = search.replace("<D:property-search>%s</D:property-search>", "%s");
    for (String invalid :
        List.of(
            reportSearch.formatted(prop + clause),
            reportSearch.formatted(clause + prop + clause),
            reportSearch.formatted(apply + clause),
            reportSearch.formatted(clause + apply + prop),
            reportSearch.formatted(
                clause
                    + "<D:apply-to-principal-collection-set>yes</D:apply-to-principal-collection-set>"),
            "<D:principal-match xmlns:D='DAV:'><D:self>yes</D:self></D:principal-match>",
            "<D:principal-match xmlns:D='DAV:'>" + prop + "<D:self/></D:principal-match>",
            "<D:acl-principal-prop-set xmlns:D='DAV:'/>")) {
      assertThat(send("REPORT", home, invalid, "Depth", "0").statusCode()).isEqualTo(400);
    }
    var selected =
        send(
            "REPORT",
            home,
            reportSearch.formatted(clause + "<X:hint><D:prop/></X:hint>" + clause + prop + apply),
            "Depth",
            "0");
    assertThat(selected.statusCode()).isEqualTo(207);
    assertThat(principalReportHrefs(selected)).hasSize(1);
    String calendar = create("selector", "VEVENT");
    String grant = "<D:privilege><D:read/></D:privilege>";
    String read = aclGrant(bob, grant);
    String misplaced =
        read.replace("<D:grant>" + grant + "</D:grant>", "")
            .replace("<D:ace>", "<D:ace><D:grant>" + grant + "</D:grant>");
    String token = currentCollectionToken(calendar);
    for (String invalid : List.of(misplaced, read.replace("<D:read/>", "<D:read/><X:write/>"))) {
      assertThat(send("ACL", calendar, aclBody(invalid)).statusCode()).isEqualTo(400);
      assertThat(currentCollectionToken(calendar)).isEqualTo(token);
    }
    String report = query("<C:comp-filter name='VEVENT'/>");
    for (String invalid :
        List.of(
            "<C:comp name='VCALENDAR'><C:allcomp/><C:prop name='VERSION'/></C:comp>",
            "<C:expand start='20260101T000000Z' end='20261231T000000Z'/><C:comp name='VCALENDAR'/>")) {
      assertThat(
              send(
                      "REPORT",
                      calendar,
                      report.replace(
                          "<C:calendar-data/>",
                          "<C:calendar-data>" + invalid + "</C:calendar-data>"),
                      "Depth",
                      "1")
                  .statusCode())
          .isEqualTo(400);
    }
    String limit =
        sync("", 1)
            .replace(
                "<D:limit>",
                "<D:limit><X:hint xmlns:X='urn:ext'><D:nresults>0</D:nresults></X:hint>");
    assertThat(send("REPORT", calendar, limit, "Depth", "0").statusCode()).isEqualTo(207);
    assertThat(
            send("REPORT", calendar, limit.replace("<D:nresults>1</D:nresults>", ""), "Depth", "0")
                .statusCode())
        .isEqualTo(400);
  }

  @Test
  void principalAndCalendarLivePropertiesRespectAllpropAndExplicitInclude() throws Exception {
    String principal = "/principals/" + alice + "/";
    String metadata =
        "<D:principal-URL/><D:alternate-URI-set/><D:group-membership/><D:principal-collection-set/>";
    String find =
        "<D:propfind xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:allprop/>%s</D:propfind>";
    var defaults = send("PROPFIND", principal, find.formatted(""), "Depth", "0");
    var explicit =
        send(
            "PROPFIND",
            principal,
            find.formatted("<D:include>" + metadata + "</D:include>"),
            "Depth",
            "0");
    for (String name :
        List.of(
            "principal-URL", "alternate-URI-set", "group-membership", "principal-collection-set")) {
      assertThat(xml(defaults).getElementsByTagNameNS(DavXml.DAV, name).getLength()).isZero();
      assertThat(propertyStatus(explicit, DavXml.DAV, name)).isEqualTo(200);
    }
    String calendar = create("allprops", "VEVENT");
    String patch =
        "<D:propertyupdate xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:X='urn:ext'><D:set><D:prop><C:calendar-description xml:lang='fr'>Rendez-vous</C:calendar-description><X:description>Visible</X:description></D:prop></D:set></D:propertyupdate>";
    assertThat(
            propertyStatus(send("PROPPATCH", calendar, patch), DavXml.CAL, "calendar-description"))
        .isEqualTo(200);
    assertThat(send("PROPFIND", calendar, find.formatted(""), "Depth", "0").body())
        .contains("Visible")
        .doesNotContain("Rendez-vous");
    assertThat(
            send(
                    "PROPFIND",
                    calendar,
                    find.formatted("<D:include><C:calendar-description/></D:include>"),
                    "Depth",
                    "0")
                .body())
        .contains("Rendez-vous", "xml:lang=\"fr\"", "Visible");
  }

  @Test
  void duplicateIfFieldsCannotBecomeAdditionalAlternatives() throws Exception {
    String calendar = create("duplicate-field", "VEVENT");
    String target = calendar + "event.ics";
    String content = event("duplicate", "Original");
    String tag = send("PUT", target, content).headers().firstValue("ETag").orElseThrow();
    String first = "([\"stale\"])", second = "([" + tag + "])";
    assertThat(send("DELETE", target, "", "If", first, "If", second).statusCode()).isEqualTo(400);
    assertThat(send("GET", target, "").body()).isEqualTo(content);
    assertThat(send("GET", target, "", "If", first + " " + second).statusCode()).isEqualTo(200);
  }

  @Test
  void principalSearchAndsAllPropertiesAndUnsearchablePropertiesDoNotMatch() throws Exception {
    String positive =
        "<D:principal-property-search xmlns:D='DAV:'><D:property-search><D:prop><D:displayname/></D:prop><D:match>Alice</D:match></D:property-search><D:prop><D:displayname/></D:prop></D:principal-property-search>";
    assertThat(principalReportHrefs(send("REPORT", "/principals/", positive, "Depth", "0")))
        .containsExactly("https://calendar.example/team/dav/principals/" + alice + "/");
    String mixed =
        "<D:principal-property-search xmlns:D='DAV:' xmlns:X='urn:unindexed'><D:property-search><D:prop><D:displayname/><X:department/></D:prop><D:match>Alice</D:match></D:property-search><D:prop><D:displayname/></D:prop></D:principal-property-search>";
    var unmatched = send("REPORT", "/principals/", mixed, "Depth", "0");
    assertThat(unmatched.statusCode()).isEqualTo(207);
    assertThat(principalReportHrefs(unmatched)).isEmpty();
  }

  @Test
  void effectivePrivilegesAreSpecificToResourceTypeAndCoarseGrantChildrenAreAbstract()
      throws Exception {
    String calendar = create("privileges", "VEVENT");
    assertThat(send("PUT", calendar + "one.ics", event("privileges", "One")).statusCode())
        .isEqualTo(201);
    String current =
        "<D:propfind xmlns:D='DAV:'><D:prop><D:current-user-privilege-set/></D:prop></D:propfind>";
    for (String path : List.of("/", "/principals/", "/principals/" + alice + "/")) {
      var response = send("PROPFIND", path, current, "Depth", "0");
      assertThat(response.statusCode()).isEqualTo(207);
      assertThat(xml(response).getElementsByTagNameNS("DAV:", "write").getLength()).isZero();
      assertThat(xml(response).getElementsByTagNameNS("DAV:", "write-acl").getLength()).isZero();
    }
    var resource = send("PROPFIND", calendar + "one.ics", current, "Depth", "0");
    assertThat(xml(resource).getElementsByTagNameNS("DAV:", "write-content").getLength()).isZero();
    assertThat(xml(resource).getElementsByTagNameNS("DAV:", "write-acl").getLength()).isZero();
    assertThat(xml(resource).getElementsByTagNameNS("DAV:", "bind").getLength()).isZero();
    var collection = send("PROPFIND", calendar, current, "Depth", "0");
    assertThat(xml(collection).getElementsByTagNameNS("DAV:", "write-acl").getLength())
        .isEqualTo(1);
    var supported =
        send(
            "PROPFIND",
            calendar,
            "<D:propfind xmlns:D='DAV:'><D:prop><D:supported-privilege-set/></D:prop></D:propfind>",
            "Depth",
            "0");
    var privileges = xml(supported).getElementsByTagNameNS("DAV:", "supported-privilege");
    boolean checked = false;
    for (int index = 0; index < privileges.getLength(); index++) {
      var privilege = (Element) privileges.item(index);
      if (DavXml.child(DavXml.required(privilege, "DAV:", "privilege"), "DAV:", "write-properties")
          != null) {
        assertThat(DavXml.child(privilege, "DAV:", "abstract")).isNotNull();
        checked = true;
      }
    }
    assertThat(checked).isTrue();
  }

  private static List<String> principalReportHrefs(HttpResponse<String> response) {
    var nodes = xml(response).getElementsByTagNameNS("DAV:", "response");
    return java.util.stream.IntStream.range(0, nodes.getLength())
        .mapToObj(
            index -> DavXml.required((Element) nodes.item(index), "DAV:", "href").getTextContent())
        .toList();
  }

  @Autowired org.busystack.caldav.sharing.GroupService groupDirectory;
  @Autowired org.busystack.caldav.storage.DavStore propertyStore;

  private org.springframework.security.core.Authentication groupAdministrator() {
    var account = accounts.find("group-administrator");
    if (account == null)
      account =
          accounts.find(
              accounts.provision(
                  "group-administrator",
                  "Group administrator",
                  "correct horse battery staple",
                  true));
    return org.springframework.security.authentication.UsernamePasswordAuthenticationToken
        .authenticated(
            account.username(),
            null,
            List.of(
                new org.springframework.security.core.authority.SimpleGrantedAuthority(
                    "ROLE_ADMIN"),
                org.busystack.dav.security.session.SessionSecurity.authority(
                    account.securityEpoch()),
                org.springframework.security.core.authority.FactorGrantedAuthority.fromAuthority(
                    org.springframework.security.core.authority.FactorGrantedAuthority
                        .PASSWORD_AUTHORITY),
                org.springframework.security.core.authority.FactorGrantedAuthority.fromAuthority(
                    org.springframework.security.core.authority.FactorGrantedAuthority
                        .WEBAUTHN_AUTHORITY)));
  }

  @Test
  void groupAcesUseStandardPrincipalUrlsAndOneSharedCalendarAuthority() throws Exception {
    String calendar = create("group-events", "VEVENT");
    var administrator = groupAdministrator();
    UUID group = groupDirectory.create(administrator, "Calendar editors", java.util.Set.of("bob"));
    String groupHref = "https://calendar.example/team/dav/principals/" + group + "/";
    String acl =
        "<D:acl xmlns:D='DAV:'><D:ace><D:principal><D:href>"
            + groupHref
            + "</D:href></D:principal><D:grant><D:privilege><D:read/></D:privilege><D:privilege><D:write/></D:privilege></D:grant></D:ace></D:acl>";
    assertThat(send("ACL", calendar, acl).statusCode()).isEqualTo(200);
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='group-events'",
            UUID.class,
            alice);
    String shared = "/calendars/" + bob + "/" + id + "/";
    assertThat(
            sendAs(
                    "PUT",
                    shared + "shared.ics",
                    event("group-shared", "Written by member"),
                    bobAuth)
                .statusCode())
        .isEqualTo(201);
    assertThat(send("GET", calendar + "shared.ics", "").body()).contains("Written by member");
    var principal =
        sendAs(
            "PROPFIND",
            "/principals/" + group + "/",
            "<D:propfind xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:prop><D:displayname/><D:group-member-set/><C:calendar-home-set/></D:prop></D:propfind>",
            bobAuth,
            "Depth",
            "0");
    assertThat(principal.statusCode()).isEqualTo(207);
    assertThat(principal.body())
        .contains("Calendar editors", "/principals/" + bob + "/", "404 Not Found");
    var membership =
        sendAs(
            "PROPFIND",
            "/principals/" + bob + "/",
            "<D:propfind xmlns:D='DAV:'><D:prop><D:group-membership/></D:prop></D:propfind>",
            bobAuth,
            "Depth",
            "0");
    assertThat(membership.body()).contains(groupHref);
    String self =
        "<D:principal-match xmlns:D='DAV:'><D:self/><D:prop><D:displayname/></D:prop></D:principal-match>";
    assertThat(
            principalReportHrefs(
                sendAs("REPORT", "/principals/" + group + "/", self, bobAuth, "Depth", "0")))
        .containsExactly(groupHref);
    assertThat(principalReportHrefs(sendAs("REPORT", "/principals/", self, bobAuth, "Depth", "0")))
        .contains(groupHref, "https://calendar.example/team/dav/principals/" + bob + "/");
    var aclPrincipals =
        send(
            "REPORT",
            calendar,
            "<D:acl-principal-prop-set xmlns:D='DAV:'><D:prop><D:displayname/></D:prop></D:acl-principal-prop-set>");
    assertThat(principalReportHrefs(aclPrincipals)).contains(groupHref);
    groupDirectory.update(administrator, group, "Calendar editors", java.util.Set.of());
    assertThat(sendAs("GET", shared + "shared.ics", "", bobAuth).statusCode()).isIn(403, 404);
    assertThat(send("GET", calendar + "shared.ics", "").body()).contains("Written by member");
  }

  @Test
  void aclPrincipalReportsRequireReadAclAndReturnActualGroupOwner() throws Exception {
    String calendar = create("acl-principal-permissions", "VEVENT");
    var administrator = groupAdministrator();
    UUID group =
        groupDirectory.create(administrator, "Restricted directory", java.util.Set.of("bob"));
    String report =
        "<D:acl-principal-prop-set xmlns:D='DAV:'><D:prop><D:displayname/></D:prop></D:acl-principal-prop-set>";
    var deniedGroupReport = sendAs("REPORT", "/principals/" + group + "/", report, bobAuth);
    assertThat(deniedGroupReport.statusCode()).isEqualTo(403);
    var need = DavXml.required(xml(deniedGroupReport), "DAV:", "need-privileges");
    var failing = DavXml.required(need, "DAV:", "resource");
    assertThat(DavXml.required(failing, "DAV:", "href").getTextContent())
        .isEqualTo("https://calendar.example/team/dav/principals/" + group + "/");
    assertThat(DavXml.child(DavXml.required(failing, "DAV:", "privilege"), "DAV:", "read-acl"))
        .isNotNull();
    assertThat(send("ACL", calendar, acl("READ")).statusCode()).isEqualTo(200);
    assertThat(send("REPORT", "/principals/" + bob + "/", report).statusCode()).isEqualTo(403);
    UUID calendarId =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='acl-principal-permissions'",
            UUID.class,
            alice);
    String shared = "/calendars/" + bob + "/" + calendarId + "/";
    var deniedWrite =
        sendAs("PUT", shared + "not-writable.ics", event("not-writable", "Denied"), bobAuth);
    assertThat(deniedWrite.statusCode()).isEqualTo(403);
    var writeFailure =
        DavXml.required(
            DavXml.required(xml(deniedWrite), "DAV:", "need-privileges"), "DAV:", "resource");
    assertThat(DavXml.required(writeFailure, "DAV:", "href").getTextContent())
        .isEqualTo("https://calendar.example/team/dav" + shared);
    assertThat(DavXml.child(DavXml.required(writeFailure, "DAV:", "privilege"), "DAV:", "write"))
        .isNotNull();
    var deniedOwnership = sendAs("DELETE", shared, "", bobAuth);
    assertThat(deniedOwnership.statusCode()).isEqualTo(403);
    var ownerFailure =
        DavXml.required(
            DavXml.required(xml(deniedOwnership), "DAV:", "need-privileges"), "DAV:", "resource");
    assertThat(
            DavXml.child(DavXml.required(ownerFailure, "DAV:", "privilege"), "DAV:", "write-acl"))
        .isNotNull();
    UUID administratorId = accounts.find(administrator.getName()).id();
    String administratorAuth =
        basic(
            administrator.getName(),
            accounts
                .issueDavCredential(
                    administratorId, "group owner report", Instant.now().plusSeconds(3600))
                .secret());
    var ownerReport = sendAs("REPORT", "/principals/" + group + "/", report, administratorAuth);
    assertThat(ownerReport.statusCode()).isEqualTo(207);
    assertThat(principalReportHrefs(ownerReport))
        .containsExactly("https://calendar.example/team/dav/principals/" + administratorId + "/");
    assertThat(principalReportHrefs(sendAs("REPORT", "/principals/" + bob + "/", report, bobAuth)))
        .containsExactly("https://calendar.example/team/dav/principals/" + bob + "/");
  }

  @Test
  void partialGroupWritePrivilegeCannotEscalateReadOnlySharing() throws Exception {
    String calendar = create("group-read-only", "VEVENT");
    UUID group = groupDirectory.create(groupAdministrator(), "Readers", java.util.Set.of("bob"));
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='group-read-only'",
            UUID.class,
            alice);
    String principal =
        "<D:principal><D:href>https://calendar.example/team/dav/principals/"
            + group
            + "/</D:href></D:principal>";
    String read =
        "<D:acl xmlns:D='DAV:'><D:ace>"
            + principal
            + "<D:grant><D:privilege><D:read/></D:privilege></D:grant></D:ace></D:acl>";
    assertThat(send("ACL", calendar, read).statusCode()).isEqualTo(200);
    String partial =
        "<D:acl xmlns:D='DAV:'><D:ace>"
            + principal
            + "<D:grant><D:privilege><D:read/></D:privilege><D:privilege><D:write-properties/></D:privilege></D:grant></D:ace></D:acl>";
    assertThat(send("ACL", calendar, partial).statusCode()).isEqualTo(403);
    assertThat(
            sendAs(
                    "PUT",
                    "/calendars/" + bob + "/" + id + "/forbidden.ics",
                    event("forbidden", "Forbidden"),
                    bobAuth)
                .statusCode())
        .isEqualTo(403);
  }

  @Test
  void displayNamePreservesXmlLanguageAndResourceMetadataDoesNotRenameOrRewriteContent()
      throws Exception {
    String calendar = home + "language/";
    assertThat(
            send(
                    "MKCALENDAR",
                    calendar,
                    "<C:mkcalendar xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:set><D:prop><D:displayname xml:lang='fr'>Vacances</D:displayname></D:prop></D:set></C:mkcalendar>")
                .statusCode())
        .isEqualTo(201);
    String prop = "<D:propfind xmlns:D='DAV:'><D:prop><D:displayname/></D:prop></D:propfind>";
    var name =
        (Element)
            xml(send("PROPFIND", calendar, prop, "Depth", "0"))
                .getElementsByTagNameNS("DAV:", "displayname")
                .item(0);
    assertThat(name.getAttributeNS(javax.xml.XMLConstants.XML_NS_URI, "lang")).isEqualTo("fr");
    String content = event("language-event", "Original content");
    var put = send("PUT", calendar + "original.ics", content);
    String etag = put.headers().firstValue("ETag").orElseThrow();
    String patch =
        "<D:propertyupdate xmlns:D='DAV:'><D:set><D:prop><D:displayname xml:lang='ja'>予定</D:displayname></D:prop></D:set></D:propertyupdate>";
    assertThat(send("PROPPATCH", calendar + "original.ics", patch).statusCode()).isEqualTo(207);
    var resourceName =
        (Element)
            xml(send("PROPFIND", calendar + "original.ics", prop, "Depth", "0"))
                .getElementsByTagNameNS("DAV:", "displayname")
                .item(0);
    assertThat(resourceName.getTextContent()).isEqualTo("予定");
    assertThat(resourceName.getAttributeNS(javax.xml.XMLConstants.XML_NS_URI, "lang"))
        .isEqualTo("ja");
    var get = send("GET", calendar + "original.ics", "");
    assertThat(get.body()).isEqualTo(content);
    assertThat(get.headers().firstValue("ETag").orElseThrow()).isEqualTo(etag);
    assertThat(
            send(
                    "PROPPATCH",
                    calendar + "original.ics",
                    "<D:propertyupdate xmlns:D='DAV:'><D:remove><D:prop><D:displayname/></D:prop></D:remove></D:propertyupdate>")
                .statusCode())
        .isEqualTo(207);
    assertThat(
            text(
                send("PROPFIND", calendar + "original.ics", prop, "Depth", "0"),
                "DAV:",
                "displayname"))
        .isEqualTo("original.ics");
    propertyStore.renameDisplayName(alice, alice, "language", "Renamed");
    var renamed =
        (Element)
            xml(send("PROPFIND", calendar, prop, "Depth", "0"))
                .getElementsByTagNameNS("DAV:", "displayname")
                .item(0);
    assertThat(renamed.getTextContent()).isEqualTo("Renamed");
    assertThat(renamed.hasAttributeNS(javax.xml.XMLConstants.XML_NS_URI, "lang")).isFalse();
  }

  @Test
  void collectionGetAndHeadEvaluatePreconditionsWithoutInventingValidators() throws Exception {
    String calendar = create("collection-conditions", "VEVENT");
    for (String collection : List.of(home, calendar)) {
      for (String method : List.of("GET", "HEAD")) {
        assertThat(send(method, collection, "", "If-Match", "*").statusCode()).isEqualTo(200);
        var none = send(method, collection, "", "If-None-Match", "*");
        assertThat(none.statusCode()).isEqualTo(304);
        assertThat(none.body()).isEmpty();
        assertThat(none.headers().firstValue("ETag")).isEmpty();
        assertThat(send(method, collection, "", "If-Match", "\"unknown\"").statusCode())
            .isEqualTo(412);
        assertThat(send(method, collection, "", "If-None-Match", "W/\"unknown\"").statusCode())
            .isEqualTo(200);
      }
      assertThat(send("GET", collection, "", "If-None-Match", "malformed").statusCode())
          .isEqualTo(400);
    }
    var redirect =
        send("GET", calendar.substring(0, calendar.length() - 1), "", "If-None-Match", "*");
    assertThat(redirect.statusCode()).isEqualTo(308);
    assertThat(redirect.headers().firstValue("Location"))
        .contains("https://calendar.example/team/dav" + calendar);
    assertThat(sendAs("GET", calendar, "", bobAuth, "If-None-Match", "*").statusCode())
        .isEqualTo(403);
  }

  @Test
  void freeBusyReportsAreCollectionOnlyAndConcealAnUnreadableRequestTarget() throws Exception {
    String calendar = create("freebusy-contract", "VEVENT");
    assertThat(
            send("PUT", calendar + "event.ics", event("freebusy-contract", "Visible")).statusCode())
        .isEqualTo(201);
    String report =
        "<C:free-busy-query xmlns:C='urn:ietf:params:xml:ns:caldav'><C:time-range start='20261027T000000Z' end='20261028T000000Z'/></C:free-busy-query>";
    assertThat(send("REPORT", calendar, report, "Depth", "1").statusCode()).isEqualTo(200);
    assertThat(send("REPORT", calendar + "event.ics", report).statusCode()).isEqualTo(403);
    var supported =
        send(
            "PROPFIND",
            calendar + "event.ics",
            "<D:propfind xmlns:D='DAV:'><D:prop><D:supported-report-set/></D:prop></D:propfind>",
            "Depth",
            "0");
    assertThat(supported.statusCode()).isEqualTo(207);
    assertThat(supported.body())
        .contains("calendar-query", "calendar-multiget")
        .doesNotContain("free-busy-query");
    assertThat(sendAs("REPORT", calendar, report, bobAuth, "Depth", "1").statusCode())
        .isEqualTo(404);
    assertThat(sendAs("REPORT", calendar, query(""), bobAuth, "Depth", "1").statusCode())
        .isEqualTo(403);
  }

  @Test
  void mismatchedRecurrenceIdentityFailsBeforeWritingOrIndexing() throws Exception {
    for (String type : List.of("VEVENT", "VTODO", "VJOURNAL")) {
      String name = "recurrence-identity-" + type.toLowerCase(java.util.Locale.ROOT);
      String calendar = create(name, type), href = calendar + "series.ics";
      UUID collection = datedCollection(name);
      String header = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack//QA//EN\r\n";
      String entry = "BEGIN:" + type + "\r\nUID:series-id\r\nDTSTAMP:20261126T000000Z\r\n";
      String end = "END:" + type + "\r\n";
      String valid =
          header
              + entry
              + "DTSTART;VALUE=DATE:20261126\r\nRRULE:FREQ=DAILY;COUNT=2\r\n"
              + end
              + entry
              + "RECURRENCE-ID;VALUE=DATE:20261127\r\nDTSTART;VALUE=DATE:20261128\r\n"
              + end
              + "END:VCALENDAR\r\n";
      String invalid =
          valid.replace(
              "RECURRENCE-ID;VALUE=DATE:20261127\r\nDTSTART;VALUE=DATE:20261128",
              "RECURRENCE-ID:20261127T090000Z\r\nDTSTART:20261128T100000Z");
      var empty = admissionHistoryState(collection);
      String before = currentCollectionToken(calendar);
      var rejected = send("PUT", href, invalid, "If-None-Match", "*");
      assertThat(rejected.statusCode()).isEqualTo(403);
      assertThat(DavXml.child(xml(rejected), DavXml.CAL, "valid-calendar-data")).isNotNull();
      assertThat(send("GET", href, "").statusCode()).isEqualTo(404);
      assertThat(admissionHistoryState(collection)).isEqualTo(empty);
      assertThat(currentCollectionToken(calendar)).isEqualTo(before);
      var created = send("PUT", href, valid, "If-None-Match", "*");
      assertThat(created.statusCode()).isEqualTo(201);
      String etag = created.headers().firstValue("ETag").orElseThrow();
      var state = admissionHistoryState(collection);
      String token = currentCollectionToken(calendar);
      assertThat(send("PUT", href, invalid, "If-Match", etag).statusCode()).isEqualTo(403);
      var stored = send("GET", href, "");
      assertThat(stored.statusCode()).isEqualTo(200);
      assertThat(stored.body()).isEqualTo(valid);
      assertThat(stored.headers().firstValue("ETag")).contains(etag);
      assertThat(admissionHistoryState(collection)).isEqualTo(state);
      assertThat(currentCollectionToken(calendar)).isEqualTo(token);
      var report =
          send(
              "REPORT",
              calendar,
              query(
                  "<C:comp-filter name='"
                      + type
                      + "'><C:time-range start='20261128T000000Z' end='20261129T000000Z'/></C:comp-filter>"),
              "Depth",
              "1");
      assertThat(report.statusCode()).isEqualTo(207);
      assertThat(report.body()).contains("series.ics");
    }
  }

  @Test
  void journalResourcesUseConditionalWritesQuerySyncAndTransfers() throws Exception {
    String journals = create("journals", "VJOURNAL"), archive = create("archive", "VJOURNAL");
    String events = create("journal-control", "VEVENT");
    String href = journals + "different-from-uid.ics";
    String body =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack journal HTTP fixture//EN\r\n"
            + "BEGIN:VJOURNAL\r\nUID:journal-uid\r\nDTSTAMP:20261125T060000Z\r\n"
            + "DTSTART:20261125T090000Z\r\nRRULE:FREQ=DAILY;COUNT=2\r\n"
            + "DESCRIPTION;LANGUAGE=en:First\r\nDESCRIPTION;LANGUAGE=fr:Deux\r\n"
            + "STATUS:FINAL\r\nX-TEST;X-PARAM=keep:unknown\r\nEND:VJOURNAL\r\nEND:VCALENDAR\r\n";
    var created = send("PUT", href, body, "If-None-Match", "*");
    assertThat(created.statusCode()).isEqualTo(201);
    String etag = created.headers().firstValue("ETag").orElseThrow();
    assertThat(send("HEAD", href, "").headers().firstValue("ETag")).contains(etag);
    assertThat(send("GET", href, "").body()).isEqualTo(body);
    var found =
        send(
            "REPORT",
            journals,
            query(
                "<C:comp-filter name='VJOURNAL'><C:time-range start='20261126T090000Z' end='20261126T090001Z'/>"
                    + "<C:prop-filter name='DESCRIPTION'><C:text-match>Deux</C:text-match>"
                    + "<C:param-filter name='LANGUAGE'><C:text-match>fr</C:text-match>"
                    + "</C:param-filter></C:prop-filter></C:comp-filter>"),
            "Depth",
            "1");
    assertThat(found.statusCode()).isEqualTo(207);
    assertThat(found.body()).contains("different-from-uid.ics", "Deux");
    var baseline = send("REPORT", journals, sync("", 100), "Depth", "0");
    String token = text(baseline, DavXml.DAV, "sync-token");
    assertThat(send("PUT", href, body, "If-Match", "\"stale\"").statusCode()).isEqualTo(412);
    assertThat(
            send("PUT", href, body.replace("STATUS:FINAL", "STATUS:FAILED"), "If-Match", etag)
                .statusCode())
        .isEqualTo(403);
    assertThat(send("PUT", journals + "uid-collision.ics", body, "If-None-Match", "*").statusCode())
        .isEqualTo(403);
    assertThat(sendAs("GET", href, "", bobAuth).statusCode()).isIn(403, 404);
    String destinationPrefix = "https://calendar.example/team/dav";
    assertThat(
            send("MOVE", href, "", "Destination", destinationPrefix + events + "wrong.ics")
                .statusCode())
        .isEqualTo(403);
    assertThat(send("GET", href, "").body()).isEqualTo(body);
    assertThat(
            text(
                send("REPORT", journals, sync(token, 100), "Depth", "0"), DavXml.DAV, "sync-token"))
        .isEqualTo(token);
    assertThat(
            send("COPY", href, "", "Destination", destinationPrefix + archive + "copy.ics")
                .statusCode())
        .isEqualTo(201);
    assertThat(send("GET", archive + "copy.ics", "").body()).isEqualTo(body);
    String updated = body.replace("STATUS:FINAL", "STATUS:DRAFT");
    var changed = send("PUT", href, updated, "If-Match", etag);
    assertThat(changed.statusCode()).isEqualTo(204);
    String newEtag = changed.headers().firstValue("ETag").orElseThrow();
    assertThat(newEtag).isNotEqualTo(etag);
    assertThat(send("DELETE", href, "", "If-Match", newEtag).statusCode()).isEqualTo(204);
    var delta = send("REPORT", journals, sync(token, 100), "Depth", "0");
    assertThat(delta.body()).contains("different-from-uid.ics", "404");
    assertThat(text(delta, DavXml.DAV, "sync-token")).isNotEqualTo(token);
  }

  @Test
  void detachedJournalReportsKeepIdentityAndMatchOriginalPositionWhenLimited() throws Exception {
    String journals = create("detached-journals", "VJOURNAL");
    String href = journals + "detached.ics";
    String header =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack//Detached journal QA//EN\r\n";
    String entry = "BEGIN:VJOURNAL\r\nUID:detached-report\r\nDTSTAMP:20261126T000000Z\r\n";
    String body =
        header
            + entry
            + "RECURRENCE-ID:20261127T090000Z\r\nDTSTART:20261127T110000Z\r\nDESCRIPTION:First\r\nEND:VJOURNAL\r\n"
            + entry
            + "RECURRENCE-ID:20261128T090000Z\r\nDTSTART:20261128T120000Z\r\nDESCRIPTION:Second\r\nEND:VJOURNAL\r\nEND:VCALENDAR\r\n";
    var created = send("PUT", href, body, "If-None-Match", "*");
    assertThat(created.statusCode()).isEqualTo(201);
    String etag = created.headers().firstValue("ETag").orElseThrow();
    String expand =
        "<C:calendar-data><C:expand start='20261127T000000Z' end='20261129T000000Z'/></C:calendar-data>";
    String multiget =
        "<C:calendar-multiget xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:prop><C:calendar-data/></D:prop><D:href>https://calendar.example/team/dav"
            + href
            + "</D:href></C:calendar-multiget>";
    var queried =
        send(
            "REPORT",
            journals,
            query("<C:comp-filter name='VJOURNAL'/>").replace("<C:calendar-data/>", expand),
            "Depth",
            "1");
    var fetched = send("REPORT", journals, multiget.replace("<C:calendar-data/>", expand));
    for (var response : List.of(queried, fetched)) {
      assertThat(response.statusCode()).isEqualTo(207);
      var lines = text(response, DavXml.CAL, "calendar-data").lines().toList();
      assertThat(lines.stream().filter(line -> line.startsWith("RECURRENCE-ID:")))
          .containsExactly("RECURRENCE-ID:20261127T090000Z", "RECURRENCE-ID:20261128T090000Z");
      assertThat(lines.stream().filter(line -> line.startsWith("DTSTART:")))
          .containsExactly("DTSTART:20261127T110000Z", "DTSTART:20261128T120000Z");
      assertThat(lines).doesNotContain("DTEND:20261127T110000Z", "DTEND:20261128T120000Z");
    }
    for (String hour : List.of("09", "11")) {
      String limit =
          "<C:calendar-data><C:limit-recurrence-set start='20261127T"
              + hour
              + "0000Z' end='20261127T"
              + hour
              + "0001Z'/></C:calendar-data>";
      var result = send("REPORT", journals, multiget.replace("<C:calendar-data/>", limit));
      assertThat(result.statusCode()).isEqualTo(207);
      assertThat(text(result, DavXml.CAL, "calendar-data"))
          .contains("RECURRENCE-ID:20261127T090000Z", "DTSTART:20261127T110000Z")
          .doesNotContain("RECURRENCE-ID:20261128T090000Z");
    }
    var after = send("GET", href, "");
    assertThat(after.body()).isEqualTo(body);
    assertThat(after.headers().firstValue("ETag")).contains(etag);
  }

  @Test
  void detachedJournalReportNormalizesDatesAndEmbeddedZoneIdentities() throws Exception {
    String journals = create("detached-journal-forms", "VJOURNAL");
    String zone =
        "BEGIN:VTIMEZONE\r\nTZID:Qualification/Fixed\r\nBEGIN:STANDARD\r\n"
            + "DTSTART:19700101T000000\r\nTZOFFSETFROM:+0200\r\nTZOFFSETTO:+0200\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\n";
    String expand =
        "<C:calendar-data><C:expand start='20261127T000000Z' end='20261201T000000Z'/></C:calendar-data>";
    record Form(
        String name,
        String parameters,
        String first,
        String moved,
        String definition,
        String expandedIdentity,
        String expandedStart) {}
    for (var form :
        List.of(
            new Form(
                "date",
                ";VALUE=DATE",
                "20261127",
                "20261129",
                "",
                "RECURRENCE-ID;VALUE=DATE:20261127",
                "DTSTART;VALUE=DATE:20261129"),
            new Form(
                "zone",
                ";TZID=Qualification/Fixed",
                "20261127T090000",
                "20261129T110000",
                zone,
                "RECURRENCE-ID:20261127T070000Z",
                "DTSTART:20261129T090000Z"))) {
      String href = journals + form.name() + ".ics";
      String body =
          "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack//Journal QA//EN\r\n"
              + form.definition()
              + "BEGIN:VJOURNAL\r\nUID:journal-"
              + form.name()
              + "\r\nDTSTAMP:20261126T000000Z\r\nRECURRENCE-ID"
              + form.parameters()
              + ":"
              + form.first()
              + "\r\nDTSTART"
              + form.parameters()
              + ":"
              + form.moved()
              + "\r\nEND:VJOURNAL\r\nEND:VCALENDAR\r\n";
      assertThat(send("PUT", href, body, "If-None-Match", "*").statusCode()).isEqualTo(201);
      String selector =
          query(
              "<C:comp-filter name='VJOURNAL'><C:prop-filter name='UID'>"
                  + "<C:text-match>journal-"
                  + form.name()
                  + "</C:text-match></C:prop-filter></C:comp-filter>");
      var expanded =
          send("REPORT", journals, selector.replace("<C:calendar-data/>", expand), "Depth", "1");
      assertThat(expanded.statusCode()).isEqualTo(207);
      var lines = text(expanded, DavXml.CAL, "calendar-data").lines().toList();
      assertThat(lines)
          .contains(form.expandedIdentity(), form.expandedStart())
          .doesNotContain("BEGIN:VTIMEZONE");
      String limit =
          "<C:calendar-data><C:limit-recurrence-set start='20261127T000000Z' end='20261128T000000Z'/></C:calendar-data>";
      var limited =
          send("REPORT", journals, selector.replace("<C:calendar-data/>", limit), "Depth", "1");
      assertThat(limited.statusCode()).isEqualTo(207);
      assertThat(text(limited, DavXml.CAL, "calendar-data").lines())
          .contains("RECURRENCE-ID" + form.parameters() + ":" + form.first());
      assertThat(send("GET", href, "").body()).isEqualTo(body);
    }
  }

  @Test
  void journalAclPreservesOwnerWriterReaderAndGroupViewsAcrossDowngrade() throws Exception {
    String journals = create("journal-shared", "VJOURNAL");
    String href = journals + "shared.ics";
    String body =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//BusyStack//Journal sharing QA//EN\r\n"
            + "BEGIN:VJOURNAL\r\nUID:shared-journal\r\nDTSTAMP:20261126T000000Z\r\n"
            + "CLASS:PRIVATE\r\nDESCRIPTION;LANGUAGE=en:Original\r\nEND:VJOURNAL\r\nEND:VCALENDAR\r\n";
    var created = send("PUT", href, body, "If-None-Match", "*");
    assertThat(created.statusCode()).isEqualTo(201);
    String firstEtag = created.headers().firstValue("ETag").orElseThrow();
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='journal-shared'",
            UUID.class,
            alice);
    UUID reader =
        accounts.provision(
            "journalreader", "Journal Reader", "journal reader private fixture password", false);
    UUID groupMember =
        accounts.provision(
            "journalgroup",
            "Journal Group Member",
            "journal group private fixture password",
            false);
    UUID unrelated =
        accounts.provision(
            "journalunrelated",
            "Journal Unrelated",
            "journal unrelated private fixture password",
            false);
    String readerAuth =
        basic(
            "journalreader",
            accounts
                .issueDavCredential(reader, "reader fixture", Instant.now().plusSeconds(3600))
                .secret());
    String groupAuth =
        basic(
            "journalgroup",
            accounts
                .issueDavCredential(groupMember, "group fixture", Instant.now().plusSeconds(3600))
                .secret());
    String unrelatedAuth =
        basic(
            "journalunrelated",
            accounts
                .issueDavCredential(unrelated, "unrelated fixture", Instant.now().plusSeconds(3600))
                .secret());
    UUID group =
        groupDirectory.create(
            groupAdministrator(), "Journal access", java.util.Set.of("journalgroup"));
    String read = "<D:privilege><D:read/></D:privilege>",
        write = "<D:privilege><D:write/></D:privilege>";
    String additionalReaders = aclGrant(reader, read) + aclGrant(group, read);
    assertThat(
            send("ACL", journals, aclBody(aclGrant(bob, read + write) + additionalReaders))
                .statusCode())
        .isEqualTo(200);
    record Sharee(UUID principal, String credential) {}
    for (var share :
        List.of(
            new Sharee(bob, bobAuth),
            new Sharee(reader, readerAuth),
            new Sharee(groupMember, groupAuth))) {
      String address = "/calendars/" + share.principal() + "/" + id + "/";
      var capability =
          sendAs(
              "PROPFIND",
              address,
              propRequest("<C:supported-calendar-component-set/><D:current-user-privilege-set/>"),
              share.credential(),
              "Depth",
              "0");
      assertThat(capability.statusCode()).isEqualTo(207);
      assertThat(capability.body()).contains("VJOURNAL");
      var visible = sendAs("GET", address + "shared.ics", "", share.credential());
      assertThat(visible.statusCode()).isEqualTo(200);
      // BusyStack applies ACL authorization and serves the authoritative bytes to readers.
      assertThat(visible.body()).isEqualTo(body);
      assertThat(visible.headers().firstValue("ETag")).hasValue(firstEtag);
    }
    String writerHref = "/calendars/" + bob + "/" + id + "/shared.ics";
    assertThat(sendAs("GET", href, "", unrelatedAuth).statusCode()).isIn(403, 404);
    String updated = body.replace("Original", "Writer revision");
    var firstUpdate = sendAs("PUT", writerHref, updated, bobAuth, "If-Match", firstEtag);
    assertThat(firstUpdate.statusCode()).isEqualTo(204);
    String currentEtag = firstUpdate.headers().firstValue("ETag").orElseThrow();
    assertThat(currentEtag).isNotEqualTo(firstEtag);
    assertThat(send("GET", href, "").body()).isEqualTo(updated);
    assertThat(send("ACL", journals, aclBody(aclGrant(bob, read) + additionalReaders)).statusCode())
        .isEqualTo(200);
    String token = currentCollectionToken(journals);
    var history = admissionHistoryState(id);
    String queued = updated.replace("Writer revision", "Offline edit");
    assertThat(sendAs("PUT", writerHref, queued, bobAuth, "If-Match", currentEtag).statusCode())
        .isEqualTo(403);
    assertThat(
            sendAs(
                    "DELETE",
                    "/calendars/" + reader + "/" + id + "/shared.ics",
                    "",
                    readerAuth,
                    "If-Match",
                    currentEtag)
                .statusCode())
        .isEqualTo(403);
    assertThat(
            sendAs(
                    "PUT",
                    "/calendars/" + groupMember + "/" + id + "/shared.ics",
                    queued,
                    groupAuth,
                    "If-Match",
                    currentEtag)
                .statusCode())
        .isEqualTo(403);
    assertThat(currentCollectionToken(journals)).isEqualTo(token);
    assertThat(admissionHistoryState(id)).isEqualTo(history);
    assertThat(send("GET", href, "").body()).isEqualTo(updated);
    assertThat(send("ACL", journals, aclBody(additionalReaders)).statusCode()).isEqualTo(200);
    assertThat(sendAs("GET", writerHref, "", bobAuth).statusCode()).isIn(403, 404);
    assertThat(
            send("ACL", journals, aclBody(aclGrant(bob, read + write) + additionalReaders))
                .statusCode())
        .isEqualTo(200);
    assertThat(sendAs("GET", writerHref, "", bobAuth).headers().firstValue("ETag"))
        .hasValue(currentEtag);
    assertThat(sendAs("PUT", writerHref, queued, bobAuth, "If-Match", currentEtag).statusCode())
        .isEqualTo(204);
    assertThat(send("GET", href, "").body()).isEqualTo(queued);
  }

  @Test
  void calendarValidationPreconditionsAreDistinctAndRejectedWritesPreserveBothCollections()
      throws Exception {
    String events = create("validation-events", "VEVENT"),
        tasks = create("validation-tasks", "VTODO");
    String original = event("validation-master", "Original"), resource = events + "original.ics";
    var created = send("PUT", resource, original);
    assertThat(created.statusCode()).isEqualTo(201);
    String originalEtag = created.headers().firstValue("ETag").orElseThrow();
    String task =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Independent validation fixture//EN\r\nBEGIN:VTODO\r\nUID:task-validation\r\nDTSTAMP:20261027T000000Z\r\nSUMMARY:Valid undated task\r\nEND:VTODO\r\nEND:VCALENDAR\r\n";
    assertThat(send("PUT", tasks + "task.ics", task).statusCode()).isEqualTo(201);
    String eventToken = text(send("REPORT", events, sync("", 100)), DavXml.DAV, "sync-token");
    String taskToken = text(send("REPORT", tasks, sync("", 100)), DavXml.DAV, "sync-token");
    String method = original.replace("VERSION:2.0\r\n", "VERSION:2.0\r\nMETHOD:PUBLISH\r\n");
    String mixed =
        original.replace(
            "END:VCALENDAR\r\n",
            "BEGIN:VTODO\r\nUID:validation-master\r\nDTSTAMP:20261027T000000Z\r\nEND:VTODO\r\nEND:VCALENDAR\r\n");
    String mixedUid =
        original.replace(
            "END:VCALENDAR\r\n",
            "BEGIN:VEVENT\r\nUID:different-uid\r\nDTSTAMP:20261027T000000Z\r\nRECURRENCE-ID:20261028T100000Z\r\nDTSTART:20261028T100000Z\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n");
    String missingZone =
        original
            .replace("DTSTART:20261027T100000Z", "DTSTART;TZID=America/New_York:20261027T100000")
            .replace("DTEND:20261027T110000Z", "DTEND;TZID=America/New_York:20261027T110000");
    for (String invalid : List.of(method, mixed, mixedUid, missingZone)) {
      var rejected = send("PUT", resource, invalid, "If-Match", originalEtag);
      assertThat(rejected.statusCode()).isEqualTo(403);
      assertThat(DavXml.child(xml(rejected), DavXml.CAL, "valid-calendar-object-resource"))
          .isNotNull();
    }
    for (String invalid : List.of("not iCalendar", "")) {
      var malformed = send("PUT", resource, invalid, "If-Match", originalEtag);
      assertThat(malformed.statusCode()).isEqualTo(403);
      assertThat(DavXml.child(xml(malformed), DavXml.CAL, "valid-calendar-data")).isNotNull();
    }
    var unsupported = send("PUT", resource, task, "If-Match", originalEtag);
    assertThat(unsupported.statusCode()).isEqualTo(403);
    assertThat(DavXml.child(xml(unsupported), DavXml.CAL, "supported-calendar-component"))
        .isNotNull();
    for (String operation : List.of("COPY", "MOVE")) {
      var rejected =
          send(
              operation,
              tasks + "task.ics",
              "",
              "Destination",
              "https://calendar.example/team/dav" + events + "task.ics");
      assertThat(rejected.statusCode()).isEqualTo(403);
      assertThat(DavXml.child(xml(rejected), DavXml.CAL, "supported-calendar-component"))
          .isNotNull();
      assertThat(send("GET", tasks + "task.ics", "").body()).isEqualTo(task);
      assertThat(send("GET", events + "task.ics", "").statusCode()).isEqualTo(404);
    }
    var current = send("GET", resource, "");
    assertThat(current.body()).isEqualTo(original);
    assertThat(current.headers().firstValue("ETag")).contains(originalEtag);
    assertThat(text(send("REPORT", events, sync("", 100)), DavXml.DAV, "sync-token"))
        .isEqualTo(eventToken);
    assertThat(text(send("REPORT", tasks, sync("", 100)), DavXml.DAV, "sync-token"))
        .isEqualTo(taskToken);
    String zoned =
        event("embedded-zone", "Embedded zone")
            .replace(
                "BEGIN:VEVENT\r\n",
                "BEGIN:VTIMEZONE\r\nTZID:Custom/Zone\r\nBEGIN:STANDARD\r\nDTSTART:19700101T000000\r\nTZOFFSETFROM:+0200\r\nTZOFFSETTO:+0200\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\nBEGIN:VEVENT\r\n")
            .replace("DTSTART:20261027T100000Z", "DTSTART;TZID=Custom/Zone:20261027T100000")
            .replace("DTEND:20261027T110000Z", "DTEND;TZID=Custom/Zone:20261027T110000");
    assertThat(send("PUT", events + "embedded-zone.ics", zoned).statusCode()).isEqualTo(201);
    assertThat(send("GET", events + "embedded-zone.ics", "").body()).isEqualTo(zoned);
  }

  private String currentCollectionToken(String collection) throws Exception {
    var response =
        send(
            "PROPFIND",
            collection,
            "<D:propfind xmlns:D='DAV:'><D:prop><D:sync-token/></D:prop></D:propfind>",
            "Depth",
            "0");
    assertThat(response.statusCode()).isEqualTo(207);
    return text(response, DavXml.DAV, "sync-token");
  }

  @Test
  void residualCalendarGrammarFailuresRejectCreationAndConditionalReplacementAtomically()
      throws Exception {
    for (String name :
        List.of(
            "invalid-leading-token",
            "invalid-unicode-leading-token",
            "invalid-unicode-bom-leading-token",
            "invalid-zero-byday",
            "invalid-plus-zero-byday",
            "invalid-minus-zero-byday",
            "invalid-weeks-days")) {
      String source =
          name.equals("invalid-minus-zero-byday")
              ? "invalid-zero-byday"
              : name.contains("unicode") ? "invalid-leading-token" : name;
      String invalid = independentAdmissionFixture(source);
      if (name.equals("invalid-minus-zero-byday"))
        invalid = invalid.replace("BYDAY=0MO", "BYDAY=-0MO");
      if (name.contains("unicode"))
        invalid =
            invalid.replace(
                "XBEGIN:VCALENDAR",
                (name.contains("-bom-") ? "\uFEFF" : "") + "beg\u0131n:vcalendar");
      String uid =
          invalid
              .lines()
              .filter(line -> line.startsWith("UID:"))
              .findFirst()
              .orElseThrow()
              .substring(4);
      String calendar = create(name, "VEVENT"), resource = calendar + "resource.ics";
      UUID collection = datedCollection(name);
      var empty = admissionHistoryState(collection);
      String emptyToken = currentCollectionToken(calendar);
      var creation =
          send("PUT", resource, invalid, "Content-Type", "text/calendar", "If-None-Match", "*");
      assertThat(creation.statusCode()).as(name + " creation").isEqualTo(403);
      assertThat(DavXml.child(xml(creation), DavXml.CAL, "valid-calendar-data")).isNotNull();
      assertThat(send("GET", resource, "").statusCode()).isEqualTo(404);
      assertThat(admissionHistoryState(collection)).isEqualTo(empty);
      assertThat(empty.get("resources")).isEqualTo(0L);
      assertThat(empty.get("versions")).isEqualTo(0L);
      assertThat(empty.get("changes")).isEqualTo(0L);
      assertThat(currentCollectionToken(calendar)).isEqualTo(emptyToken);

      String previous = event(uid, "Preserved conditional-write control");
      assertThat(send("PUT", resource, previous, "If-None-Match", "*").statusCode()).isEqualTo(201);
      var before =
          http.send(
              request(resource, aliceAuth).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
      assertThat(before.statusCode()).isEqualTo(200);
      assertThat(before.body()).isEqualTo(previous.getBytes(StandardCharsets.UTF_8));
      String etag = before.headers().firstValue("ETag").orElseThrow();
      var state = admissionHistoryState(collection);
      String token = currentCollectionToken(calendar);
      var replacement =
          send("PUT", resource, invalid, "Content-Type", "text/calendar", "If-Match", etag);
      assertThat(replacement.statusCode()).as(name + " conditional replacement").isEqualTo(403);
      assertThat(DavXml.child(xml(replacement), DavXml.CAL, "valid-calendar-data")).isNotNull();
      var after =
          http.send(
              request(resource, aliceAuth).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
      assertThat(after.statusCode()).isEqualTo(200);
      assertThat(after.body()).isEqualTo(before.body());
      assertThat(after.headers().firstValue("ETag")).contains(etag);
      assertThat(admissionHistoryState(collection)).isEqualTo(state);
      assertThat(currentCollectionToken(calendar)).isEqualTo(token);
      var incremental = send("REPORT", calendar, sync(token, 100), "Depth", "0");
      assertThat(incremental.statusCode()).isEqualTo(207);
      assertThat(xml(incremental).getElementsByTagNameNS(DavXml.DAV, "response").getLength())
          .isZero();
    }
  }

  @Test
  void residualCalendarLegalNeighborsAndInitialCaseBomVariantsKeepExactGetBytes() throws Exception {
    String calendar = create("lexical-legal-neighbors", "VEVENT");
    for (String name :
        List.of("valid-first-weekday", "valid-last-weekday", "valid-one-week", "valid-nine-days")) {
      String resource = calendar + name + ".ics", body = independentAdmissionFixture(name);
      assertThat(send("PUT", resource, body, "If-None-Match", "*").statusCode()).isEqualTo(201);
      var get =
          http.send(
              request(resource, aliceAuth).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
      assertThat(get.statusCode()).isEqualTo(200);
      assertThat(get.body()).isEqualTo(body.getBytes(StandardCharsets.UTF_8));
    }
    int ordinal = 0;
    for (String boundary :
        List.of(
            "BEGIN:VCALENDAR",
            "begin:vcalendar",
            "bEgIn:vCaLeNdAr",
            "\uFEFFBEGIN:VCALENDAR",
            "\uFEFFbEgIn:vCaLeNdAr")) {
      String resource = calendar + "boundary-" + ordinal + ".ics";
      String body =
          event("boundary-" + ordinal++, "CaseSensitive TEXT and BOM control")
              .replaceFirst("BEGIN:VCALENDAR", boundary);
      assertThat(send("PUT", resource, body, "If-None-Match", "*").statusCode()).isEqualTo(201);
      var get =
          http.send(
              request(resource, aliceAuth).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
      assertThat(get.statusCode()).isEqualTo(200);
      assertThat(get.body()).isEqualTo(body.getBytes(StandardCharsets.UTF_8));
    }
  }

  private static String independentAdmissionFixture(String name) throws Exception {
    try (var input =
        DavHttpIT.class.getResourceAsStream(
            "/calendar/independent-verification/" + name + ".ics")) {
      if (input == null) throw new IllegalStateException("Missing independent admission fixture");
      return new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private java.util.Map<String, Object> admissionHistoryState(UUID collection) {
    return jdbc.queryForMap(
        "SELECT c.revision, (SELECT count(*) FROM calendar_resources r WHERE r.collection_id=c.id) AS resources,"
            + " (SELECT coalesce(max(r.revision),0) FROM calendar_resources r WHERE r.collection_id=c.id) AS resource_revision,"
            + " (SELECT count(*) FROM calendar_resource_versions v WHERE v.collection_id=c.id) AS versions,"
            + " (SELECT count(*) FROM collection_changes h WHERE h.collection_id=c.id) AS changes"
            + " FROM collections c WHERE c.id=?",
        collection);
  }

  @Test
  void syncStateTokensWorkInTaggedAndUntaggedDavIfWithNegationAndCollectionScoping()
      throws Exception {
    String calendar = create("sync-state", "VEVENT"), other = create("sync-state-other", "VEVENT");
    String href = "https://calendar.example/team/dav" + calendar;
    String initial = currentCollectionToken(calendar);
    assertThat(send("GET", calendar, "", "If", "(<" + initial + ">)").statusCode()).isEqualTo(200);
    String first = calendar + "first.ics";
    assertThat(
            send(
                    "PUT",
                    first,
                    event("sync-first", "First"),
                    "If",
                    "<" + href + "> (<" + initial + ">)")
                .statusCode())
        .isEqualTo(201);
    assertThat(
            send(
                    "PUT",
                    calendar + "stale.ics",
                    event("sync-stale", "Denied"),
                    "If",
                    "<" + href + "> (<" + initial + ">)")
                .statusCode())
        .isEqualTo(412);
    String current = currentCollectionToken(calendar);
    assertThat(current).isNotEqualTo(initial);
    assertThat(
            send(
                    "PUT",
                    calendar + "negated.ics",
                    event("sync-negated", "Negated"),
                    "If",
                    "<" + href + "> (Not <" + initial + ">)")
                .statusCode())
        .isEqualTo(201);
    current = currentCollectionToken(calendar);
    assertThat(
            send(
                    "PUT",
                    calendar + "denied.ics",
                    event("sync-denied", "Denied"),
                    "If",
                    "<" + href + "> (Not <" + current + ">)")
                .statusCode())
        .isEqualTo(412);
    assertThat(
            send(
                    "PUT",
                    calendar + "wrong-collection.ics",
                    event("sync-wrong", "Denied"),
                    "If",
                    "<" + href + "> (<" + currentCollectionToken(other) + ">)")
                .statusCode())
        .isEqualTo(412);
    String firstEtag = send("GET", first, "").headers().firstValue("ETag").orElseThrow();
    String mixed =
        "<"
            + href
            + "> (<"
            + current
            + ">) ([\"wrong\"]) <https://calendar.example/team/dav"
            + first
            + "> (["
            + firstEtag
            + "] Not <urn:uuid:unknown-lock>)";
    assertThat(send("GET", first, "", "If", mixed, "If-None-Match", firstEtag).statusCode())
        .isEqualTo(304);
    assertThat(send("PUT", first, event("sync-first", "Changed"), "If", mixed).statusCode())
        .isEqualTo(204);
    assertThat(send("GET", calendar + "stale.ics", "").statusCode()).isEqualTo(404);
    assertThat(send("GET", calendar + "denied.ics", "").statusCode()).isEqualTo(404);
  }

  @Test
  void syncStateConditionWaitsForAnInFlightMutationBeforeEvaluating() throws Exception {
    String calendar = create("sync-state-concurrent", "VEVENT");
    UUID collection =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='sync-state-concurrent'",
            UUID.class,
            alice);
    String before = currentCollectionToken(calendar);
    var locked = new java.util.concurrent.CountDownLatch(1);
    var finish = new java.util.concurrent.CountDownLatch(1);
    var holderPid = new java.util.concurrent.atomic.AtomicInteger();
    try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var writer =
          workers.submit(
              () ->
                  new org.springframework.transaction.support.TransactionTemplate(transactions)
                      .executeWithoutResult(
                          status -> {
                            org.busystack.caldav.storage.DavMutationLock.shared(jdbc);
                            holderPid.set(
                                jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                            locked.countDown();
                            try {
                              if (!finish.await(15, java.util.concurrent.TimeUnit.SECONDS))
                                throw new AssertionError("Sync condition coordination timed out");
                            } catch (InterruptedException interrupted) {
                              Thread.currentThread().interrupt();
                              throw new AssertionError(interrupted);
                            }
                            propertyStore.putResource(
                                alice,
                                collection,
                                "committed.ics",
                                event("sync-committed", "Committed first")
                                    .getBytes(StandardCharsets.UTF_8),
                                org.busystack.caldav.storage.WriteCondition.create());
                          }));
      try {
        assertThat(locked.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var conditional =
            workers.submit(
                () ->
                    send(
                        "PUT",
                        calendar + "conditional.ics",
                        event("sync-conditional", "Must fail"),
                        "If",
                        "<https://calendar.example/team/dav" + calendar + "> (<" + before + ">)"));
        org.awaitility.Awaitility.await()
            .atMost(java.time.Duration.ofSeconds(10))
            .untilAsserted(
                () ->
                    assertThat(
                            jdbc.queryForObject(
                                "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE ?=ANY(pg_blocking_pids(pid)))",
                                Boolean.class,
                                holderPid.get()))
                        .isTrue());
        finish.countDown();
        writer.get(15, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(conditional.get(15, java.util.concurrent.TimeUnit.SECONDS).statusCode())
            .isEqualTo(412);
      } finally {
        finish.countDown();
      }
    }
    assertThat(send("GET", calendar + "committed.ics", "").statusCode()).isEqualTo(200);
    assertThat(send("GET", calendar + "conditional.ics", "").statusCode()).isEqualTo(404);
    var delta = send("REPORT", calendar, sync(before, 100));
    assertThat(delta.statusCode()).isEqualTo(207);
    assertThat(delta.body()).contains("committed.ics").doesNotContain("conditional.ics");
  }

  @Test
  void syncTokenOnlyPropertiesAndConditionsDoNotLoadCollectionBodies() throws Exception {
    String calendar = create("metadata-token", "VEVENT");
    UUID collection =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='metadata-token'",
            UUID.class,
            alice);
    // Deliberately oversized database-only bodies isolate the metadata/report budget distinction.
    jdbc.update(
        "INSERT INTO calendar_resources(collection_id,name,uid,content,etag,revision) SELECT ?,value::text||'.ics',value::text,decode(repeat('41',1048576),'hex'),'\"budget-fixture\"',value FROM generate_series(1,33) value",
        collection);
    jdbc.update("UPDATE collections SET revision=33 WHERE id=?", collection);
    String token = currentCollectionToken(calendar);
    var metadata = send("REPORT", calendar, sync("", 100));
    assertThat(metadata.statusCode()).isEqualTo(207);
    assertThat(xml(metadata).getElementsByTagNameNS("DAV:", "getetag").getLength()).isEqualTo(33);
    assertThat(
            send(
                    "PUT",
                    calendar + "small.ics",
                    event("metadata-small", "Small"),
                    "If",
                    "<https://calendar.example/team/dav" + calendar + "> (<" + token + ">)")
                .statusCode())
        .isEqualTo(201);
    assertThat(currentCollectionToken(calendar)).isNotEqualTo(token);
  }

  @Test
  void resourceMultigetCardinalityAndUnsignedSyncLimitsHaveDistinctContracts() throws Exception {
    String calendar = create("report-contracts", "VEVENT"), resource = calendar + "one.ics";
    assertThat(send("PUT", resource, event("report-one", "One")).statusCode()).isEqualTo(201);
    String href = "<D:href>https://calendar.example/team/dav" + resource + "</D:href>";
    String prefix =
        "<C:calendar-multiget xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:prop><D:getetag/></D:prop>";
    assertThat(
            send("REPORT", resource, prefix + href + "</C:calendar-multiget>", "Depth", "infinity")
                .statusCode())
        .isEqualTo(207);
    assertThat(
            send("REPORT", resource, prefix + href + href + "</C:calendar-multiget>").statusCode())
        .isEqualTo(400);
    for (String invalid : List.of("-1", "+1", " 1", "1.0"))
      assertThat(
              send(
                      "REPORT",
                      calendar,
                      sync("", 1)
                          .replace(
                              "<D:nresults>1</D:nresults>",
                              "<D:nresults>" + invalid + "</D:nresults>"))
                  .statusCode())
          .isEqualTo(400);
    var zero = send("REPORT", calendar, sync("", 0));
    assertThat(zero.statusCode()).isEqualTo(507);
    assertThat(zero.body()).doesNotContain("sync-token");
    for (String ceiling : List.of("10001", "9".repeat(1000))) {
      var accepted =
          send(
              "REPORT",
              calendar,
              sync("", 1)
                  .replace(
                      "<D:nresults>1</D:nresults>", "<D:nresults>" + ceiling + "</D:nresults>"));
      assertThat(accepted.statusCode())
          .as("The client ceiling may exceed the server page size")
          .isEqualTo(207);
      var result = xml(accepted);
      assertThat(result.getElementsByTagNameNS("DAV:", "response").getLength()).isEqualTo(1);
      assertThat(result.getElementsByTagNameNS("DAV:", "getetag").getLength()).isEqualTo(1);
      assertThat(result.getElementsByTagNameNS("DAV:", "sync-token").getLength()).isEqualTo(1);
      assertThat(accepted.body()).contains("one.ics").doesNotContain(" 507 ");
    }
    assertThat(
            send(
                    "REPORT",
                    calendar,
                    sync("", 1)
                        .replace("<D:nresults>1</D:nresults>", "<D:nresults>00001</D:nresults>"))
                .statusCode())
        .isEqualTo(207);
  }

  @Test
  void collectionAliasesReferenceLengthAndObjectDepthRespectTheRequestTarget() throws Exception {
    String prefix = "https://calendar.example/team/dav";
    String alias = home + "slashless", calendar = alias + "/";
    var created = send("MKCALENDAR", alias, "");
    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(created.headers().firstValue("Content-Location")).contains(prefix + calendar);
    var target = send("PROPFIND", alias, "", "Depth", "0");
    assertThat(target.statusCode()).isEqualTo(207);
    assertThat(target.headers().firstValue("Content-Location")).contains(prefix + calendar);
    assertThat(text(target, "DAV:", "href")).isEqualTo(prefix + calendar);
    var forbidden = sendAs("PROPFIND", alias, "", bobAuth, "Depth", "0");
    assertThat(forbidden.statusCode()).isEqualTo(403);
    assertThat(forbidden.headers().firstValue("Content-Location")).isEmpty();

    String file = calendar + "a.ics", content = event("object-depth", "Object Depth");
    assertThat(send("PUT", file, content).statusCode()).isEqualTo(201);
    var resource = send("PROPFIND", file, "", "Depth", "1");
    assertThat(resource.statusCode()).isEqualTo(207);
    assertThat(resource.headers().firstValue("Content-Location")).isEmpty();
    String other = create("depth-target", "VEVENT") + "a.ics";
    assertThat(send("COPY", file, "", "Destination", prefix + other, "Depth", "1").statusCode())
        .isEqualTo(201);
    assertThat(
            send("MOVE", other, "", "Destination", prefix + other + ".moved", "Depth", "0")
                .statusCode())
        .isEqualTo(201);
    assertThat(send("GET", other + ".moved", "").body()).isEqualTo(content);
    assertThat(
            send("MOVE", alias, "", "Destination", prefix + home + "moved", "Depth", "0")
                .statusCode())
        .isEqualTo(400);

    String deep = calendar + "d/".repeat(21) + "a.ics";
    assertThat(send("GET", deep, "").statusCode()).isEqualTo(414);
    assertThat(send("MOVE", file, "", "Destination", prefix + deep).statusCode()).isEqualTo(400);
    String report =
        "<C:calendar-multiget xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:prop><D:getetag/></D:prop><D:href>"
            + prefix
            + deep
            + "</D:href></C:calendar-multiget>";
    assertThat(send("REPORT", alias, report).statusCode()).isEqualTo(400);
    assertThat(send("GET", file, "").body()).isEqualTo(content);
  }

  @Test
  void aclReplacementPreconditionsPreserveThePreviousGrant() throws Exception {
    String path = create("acl-restrictions", "VEVENT");
    String read = aclGrant(bob, "<D:privilege><D:read/></D:privilege>");
    assertThat(send("ACL", path, aclBody(read)).statusCode()).isEqualTo(200);
    String explicit = propRequest("<D:acl/><D:sync-token/>");
    var snapshot = send("PROPFIND", path, explicit, "Depth", "0");
    assertThat(snapshot.statusCode()).isEqualTo(207);
    assertThat(snapshot.body()).contains(bob.toString());
    var cases =
        java.util.Map.of(
            "no-invert",
                read.replace("<D:principal>", "<D:invert><D:principal>")
                    .replace("</D:principal>", "</D:principal></D:invert>"),
            "grant-only", read.replace("D:grant", "D:deny"),
            "no-protected-ace-conflict", read.replace("</D:ace>", "<D:protected/></D:ace>"),
            "no-inherited-ace-conflict",
                read.replace(
                    "</D:ace>",
                    "<D:inherited><D:href>https://calendar.example/team/dav/</D:href></D:inherited></D:ace>"),
            "not-supported-privilege", read.replace("<D:read/>", "<D:unknown-privilege/>"),
            "no-abstract", read.replace("<D:read/>", "<D:write-content/>"),
            "no-ace-conflict", read.replace("<D:read/>", "<D:write-acl/>"));
    for (var rejected : cases.entrySet()) {
      var denied = send("ACL", path, aclBody(rejected.getValue()));
      assertThat(denied.statusCode()).as(rejected.getKey()).isEqualTo(403);
      assertThat(DavXml.child(xml(denied), DavXml.DAV, rejected.getKey())).isNotNull();
      assertThat(send("PROPFIND", path, explicit, "Depth", "0").body()).isEqualTo(snapshot.body());
    }
  }

  @Test
  void multigetBoundsRepeatedResourceResolutionBeforeBuildingAnUnboundedResponse()
      throws Exception {
    String calendar = create("multiget-budget", "VEVENT"), resource = calendar + "large.ics";
    String content =
        event("large-report", "Large report")
            .replace("END:VEVENT\r\n", "X-BULK:" + "a".repeat(1047000) + "\r\nEND:VEVENT\r\n");
    assertThat(send("PUT", resource, content).statusCode()).isEqualTo(201);
    String href = "<D:href>https://calendar.example/team/dav" + resource + "</D:href>";
    String report =
        "<C:calendar-multiget xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:prop><D:getetag/></D:prop>"
            + href.repeat(34)
            + "</C:calendar-multiget>";
    var repeated =
        send("REPORT", calendar, report.replace("<D:getetag/>", "<D:getetag/><C:calendar-data/>"));
    assertThat(repeated.statusCode()).isEqualTo(207);
    assertThat(xml(repeated).getElementsByTagNameNS("DAV:", "response").getLength()).isEqualTo(1);
    assertThat(text(repeated, DavXml.CAL, "calendar-data")).contains("UID:large-report");

    String missing = href.replace("large.ics", "absent.ics");
    var aliases =
        send(
            "REPORT",
            calendar,
            report.replace(
                href.repeat(34),
                href + href.replace("large.ics", "%6Carge.ics") + missing.repeat(2)));
    assertThat(aliases.statusCode()).isEqualTo(207);
    assertThat(xml(aliases).getElementsByTagNameNS("DAV:", "response").getLength()).isEqualTo(2);
    assertThat(aliases.body()).contains("404 Not Found", "200 OK");

    // Exercise the original 34 MiB response budget with 34 distinct resource URLs.
    var unique = new StringBuilder(href);
    for (int i = 1; i < 34; i++) {
      String name = "large-" + i + ".ics";
      assertThat(
              send("PUT", calendar + name, content.replace("large-report", "large-report-" + i))
                  .statusCode())
          .isEqualTo(201);
      unique.append(href.replace("large.ics", name));
    }
    report = report.replace(href.repeat(34), unique);
    var metadata = send("REPORT", calendar, report);
    assertThat(metadata.statusCode()).isEqualTo(207);
    assertThat(xml(metadata).getElementsByTagNameNS("DAV:", "getetag").getLength()).isEqualTo(34);
    assertThat(xml(metadata).getElementsByTagNameNS("DAV:", "response").getLength()).isEqualTo(34);
    var limited =
        send("REPORT", calendar, report.replace("<D:getetag/>", "<D:getetag/><C:calendar-data/>"));
    assertThat(limited.statusCode()).isEqualTo(507);
    assertThat(limited.body())
        .contains("number-of-matches-within-limits")
        .doesNotContain("multistatus", "calendar-data");
    assertThat(send("GET", resource, "").body()).isEqualTo(content);
  }

  private UUID datedCollection(String display) {
    return jdbc.queryForObject(
        "SELECT id FROM collections WHERE owner_id=? AND name=?", UUID.class, alice, display);
  }

  private void setModificationDate(UUID collection, String name, Instant modifiedAt) {
    jdbc.update(
        "UPDATE calendar_resources SET updated_at=? WHERE collection_id=? AND name=?",
        java.sql.Timestamp.from(modifiedAt),
        collection,
        name);
  }

  @Test
  void resourceModificationDatesRoundTripWithWholeSecondHttpPrecision() throws Exception {
    String calendar = create("http-dates", "VEVENT"), resource = calendar + "event.ics";
    String content = event("http-dates", "Unchanged representation");
    assertThat(send("PUT", resource, content).statusCode()).isEqualTo(201);
    Instant modified = Instant.parse("2020-01-01T12:00:00.987654Z");
    setModificationDate(datedCollection("http-dates"), "event.ics", modified);
    String date = HttpDateValues.format(modified);
    var get = send("GET", resource, "");
    String etag = get.headers().firstValue("ETag").orElseThrow();
    assertThat(get.statusCode()).isEqualTo(200);
    assertThat(get.body()).isEqualTo(content);
    assertThat(get.headers().firstValue("Last-Modified")).contains(date);
    assertThat(get.headers().firstValue("Date")).isPresent();
    var head = send("HEAD", resource, "");
    assertThat(head.statusCode()).isEqualTo(200);
    assertThat(head.body()).isEmpty();
    assertThat(head.headers().firstValue("Last-Modified")).contains(date);
    String properties =
        "<D:propfind xmlns:D='DAV:'><D:prop><D:getlastmodified/></D:prop></D:propfind>";
    assertThat(
            text(send("PROPFIND", resource, properties, "Depth", "0"), "DAV:", "getlastmodified"))
        .isEqualTo(date);
    for (String method : List.of("GET", "HEAD")) {
      var cached = send(method, resource, "", "If-Modified-Since", date);
      assertThat(cached.statusCode()).isEqualTo(304);
      assertThat(cached.body()).isEmpty();
      assertThat(cached.headers().firstValue("Last-Modified")).contains(date);
      assertThat(cached.headers().firstValue("ETag")).contains(etag);
      assertThat(
              send(
                      method,
                      resource,
                      "",
                      "If-Modified-Since",
                      HttpDateValues.format(modified.minusSeconds(1)))
                  .statusCode())
          .isEqualTo(200);
      assertThat(
              send(
                      method,
                      resource,
                      "",
                      "If-Unmodified-Since",
                      HttpDateValues.format(modified.minusSeconds(1)),
                      "If-None-Match",
                      etag)
                  .statusCode())
          .isEqualTo(412);
      assertThat(
              send(
                      method,
                      resource,
                      "",
                      "If-Match",
                      etag,
                      "If-Unmodified-Since",
                      HttpDateValues.format(modified.minusSeconds(1)))
                  .statusCode())
          .isEqualTo(200);
      assertThat(
              send(
                      method,
                      resource,
                      "",
                      "If-None-Match",
                      "\"different\"",
                      "If-Modified-Since",
                      date)
                  .statusCode())
          .isEqualTo(200);
    }
    assertThat(send("PUT", resource, content, "If-Unmodified-Since", date).statusCode())
        .isEqualTo(204);
    String patch =
        "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:client'><D:set><D:prop><X:color>blue</X:color></D:prop></D:set></D:propertyupdate>";
    assertThat(send("PROPPATCH", resource, patch, "If-Unmodified-Since", date).statusCode())
        .isEqualTo(207);
    assertThat(send("GET", resource, "").headers().firstValue("Last-Modified")).contains(date);
    assertThat(send("GET", resource, "").body()).isEqualTo(content);
    var protectedDate =
        send(
            "PROPPATCH",
            resource,
            "<D:propertyupdate xmlns:D='DAV:'><D:set><D:prop><D:getlastmodified>"
                + date
                + "</D:getlastmodified></D:prop></D:set></D:propertyupdate>");
    assertThat(protectedDate.statusCode()).isEqualTo(207);
    assertThat(protectedDate.body()).contains("403 Forbidden", "cannot-modify-protected-property");
  }

  @Test
  void staleDateMutationConditionsLeaveBytesPropertiesRevisionsAndSyncUnchanged() throws Exception {
    String calendar = create("date-writes", "VEVENT"), target = create("date-target", "VEVENT");
    String resource = calendar + "event.ics", original = event("date-write", "Original");
    assertThat(send("PUT", resource, original).statusCode()).isEqualTo(201);
    Instant modified = Instant.parse("2020-01-01T12:00:00.500Z");
    setModificationDate(datedCollection("date-writes"), "event.ics", modified);
    String stale = HttpDateValues.format(modified.minusSeconds(1));
    String token = currentCollectionToken(calendar), targetToken = currentCollectionToken(target);
    var before = send("GET", resource, "");
    String etag = before.headers().firstValue("ETag").orElseThrow();
    assertThat(
            send("PUT", resource, event("date-write", "Rejected"), "If-Unmodified-Since", stale)
                .statusCode())
        .isEqualTo(412);
    assertThat(send("DELETE", resource, "", "If-Unmodified-Since", stale).statusCode())
        .isEqualTo(412);
    for (String method : List.of("COPY", "MOVE"))
      assertThat(
              send(
                      method,
                      resource,
                      "",
                      "If-Unmodified-Since",
                      stale,
                      "Destination",
                      "https://calendar.example/team/dav" + target + "copied.ics")
                  .statusCode())
          .isEqualTo(412);
    String patch =
        "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:client'><D:set><D:prop><X:color>rejected</X:color></D:prop></D:set></D:propertyupdate>";
    assertThat(send("PROPPATCH", resource, patch, "If-Unmodified-Since", stale).statusCode())
        .isEqualTo(412);
    assertThat(send("GET", resource, "").body()).isEqualTo(original);
    assertThat(send("GET", resource, "").headers().firstValue("ETag")).contains(etag);
    assertThat(currentCollectionToken(calendar)).isEqualTo(token);
    assertThat(currentCollectionToken(target)).isEqualTo(targetToken);
    var color =
        send(
            "PROPFIND",
            resource,
            "<D:propfind xmlns:D='DAV:' xmlns:X='urn:client'><D:prop><X:color/></D:prop></D:propfind>",
            "Depth",
            "0");
    assertThat(color.body()).contains("404 Not Found").doesNotContain("rejected");
    assertThat(
            send(
                    "PUT",
                    resource,
                    event("date-write", "Accepted"),
                    "If-Match",
                    etag,
                    "If-Unmodified-Since",
                    stale)
                .statusCode())
        .isEqualTo(204);
    assertThat(
            send(
                    "DELETE",
                    resource,
                    "",
                    "If-Unmodified-Since",
                    HttpDateValues.format(Instant.now().plusSeconds(3600)))
                .statusCode())
        .isEqualTo(204);
  }

  @Test
  void legacyAndInvalidHttpDatesHaveTheirSpecifiedWireBehavior() throws Exception {
    String calendar = create("legacy-dates", "VEVENT"), resource = calendar + "event.ics";
    String content = event("legacy-date", "Dates");
    assertThat(send("PUT", resource, content).statusCode()).isEqualTo(201);
    setModificationDate(
        datedCollection("legacy-dates"), "event.ics", Instant.parse("1994-11-06T08:49:37.250Z"));
    for (String date :
        List.of(
            "Sun, 06 Nov 1994 08:49:37 GMT",
            "Sunday, 06-Nov-94 08:49:37 GMT",
            "Sun Nov  6 08:49:37 1994")) {
      assertThat(send("GET", resource, "", "If-Modified-Since", date).statusCode()).isEqualTo(304);
      assertThat(send("PUT", resource, content, "If-Unmodified-Since", date).statusCode())
          .isEqualTo(204);
    }
    for (String invalid :
        List.of(
            "invalid date",
            "Sun, 06 Nov 1994 08:49:37 GMT, Sun, 06 Nov 1994 08:49:37 GMT",
            "Sun, 06 Nov 1994 08:49:37 GMT trailing")) {
      assertThat(send("GET", resource, "", "If-Modified-Since", invalid).statusCode())
          .isEqualTo(200);
      assertThat(send("PUT", resource, content, "If-Unmodified-Since", invalid).statusCode())
          .isEqualTo(204);
    }
    assertThat(
            send(
                    "GET",
                    resource,
                    "",
                    "If-Modified-Since",
                    "Sun, 06 Nov 1994 08:49:37 GMT",
                    "If-Modified-Since",
                    "Sun, 06 Nov 1994 08:49:37 GMT")
                .statusCode())
        .isEqualTo(200);
    assertThat(
            send(
                    "PUT",
                    resource,
                    content,
                    "If-Unmodified-Since",
                    "Sun, 06 Nov 1993 08:49:37 GMT",
                    "If-Unmodified-Since",
                    "Sun, 06 Nov 1993 08:49:37 GMT")
                .statusCode())
        .isEqualTo(204);
    assertThat(
            send("PUT", resource, content, "If-Modified-Since", "Sun, 06 Nov 1994 08:49:37 GMT")
                .statusCode())
        .isEqualTo(204);
  }

  @Test
  void futureStoredDatesAreClampedToResponseDateForHeadersPropertiesAndConditions()
      throws Exception {
    String calendar = create("future-dates", "VEVENT"), resource = calendar + "event.ics";
    String content = event("future-date", "Restored future timestamp");
    assertThat(send("PUT", resource, content).statusCode()).isEqualTo(201);
    setModificationDate(
        datedCollection("future-dates"), "event.ics", Instant.parse("2100-01-01T00:00:00Z"));
    var get = send("GET", resource, "");
    assertThat(get.headers().firstValue("Last-Modified"))
        .isEqualTo(get.headers().firstValue("Date"));
    var prop =
        send(
            "PROPFIND",
            resource,
            "<D:propfind xmlns:D='DAV:'><D:prop><D:getlastmodified/></D:prop></D:propfind>",
            "Depth",
            "0");
    var responseDate =
        java.time.ZonedDateTime.parse(
                prop.headers().firstValue("Date").orElseThrow(),
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant();
    var propertyDate =
        java.time.ZonedDateTime.parse(
                text(prop, "DAV:", "getlastmodified"),
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
            .toInstant();
    assertThat(propertyDate).isBeforeOrEqualTo(responseDate);
    String effectiveUpperBound = HttpDateValues.format(Instant.now().plusSeconds(60));
    assertThat(send("GET", resource, "", "If-Modified-Since", effectiveUpperBound).statusCode())
        .isEqualTo(304);
    assertThat(
            send("PUT", resource, content, "If-Unmodified-Since", effectiveUpperBound).statusCode())
        .isEqualTo(204);
  }

  @Test
  void datelessCollectionsIgnoreDateConditionsAndPreserveRedirectAndAuthorizationPrecedence()
      throws Exception {
    String calendar = create("dateless-collections", "VEVENT");
    String past = "Sun, 06 Nov 1994 08:49:37 GMT", future = "Fri, 01 Jan 2100 00:00:00 GMT";
    for (String path : List.of(home, calendar)) {
      var get = send("GET", path, "", "If-Unmodified-Since", past, "If-Modified-Since", future);
      assertThat(get.statusCode()).isEqualTo(200);
      assertThat(get.headers().firstValue("Last-Modified")).isEmpty();
      var prop =
          send(
              "PROPFIND",
              path,
              "<D:propfind xmlns:D='DAV:'><D:prop><D:getlastmodified/></D:prop></D:propfind>",
              "Depth",
              "0");
      assertThat(prop.body()).contains("404 Not Found");
    }
    assertThat(
            send(
                    "GET",
                    calendar.substring(0, calendar.length() - 1),
                    "",
                    "If-Unmodified-Since",
                    past)
                .statusCode())
        .isEqualTo(308);
    assertThat(sendAs("GET", calendar, "", bobAuth, "If-Unmodified-Since", past).statusCode())
        .isEqualTo(403);
  }

  @Test
  void dateConditionalWriteWaitsForTheMutationLockThenChecksCommittedContent() throws Exception {
    String calendar = create("date-concurrent", "VEVENT"), resource = calendar + "event.ics";
    UUID collection = datedCollection("date-concurrent");
    String original = event("date-concurrent", "Original"),
        committed = event("date-concurrent", "Committed first");
    assertThat(send("PUT", resource, original).statusCode()).isEqualTo(201);
    Instant oldDate = Instant.parse("2020-01-01T12:00:00Z");
    setModificationDate(collection, "event.ics", oldDate);
    String before = currentCollectionToken(calendar);
    var locked = new java.util.concurrent.CountDownLatch(1);
    var finish = new java.util.concurrent.CountDownLatch(1);
    var holderPid = new java.util.concurrent.atomic.AtomicInteger();
    try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var writer =
          workers.submit(
              () ->
                  new org.springframework.transaction.support.TransactionTemplate(transactions)
                      .executeWithoutResult(
                          status -> {
                            org.busystack.caldav.storage.DavMutationLock.shared(jdbc);
                            holderPid.set(
                                jdbc.queryForObject("SELECT pg_backend_pid()", Integer.class));
                            jdbc.queryForObject(
                                "SELECT id FROM collections WHERE id=? FOR UPDATE",
                                UUID.class,
                                collection);
                            locked.countDown();
                            try {
                              if (!finish.await(15, java.util.concurrent.TimeUnit.SECONDS))
                                throw new AssertionError("Date condition coordination timed out");
                            } catch (InterruptedException interrupted) {
                              Thread.currentThread().interrupt();
                              throw new AssertionError(interrupted);
                            }
                            propertyStore.putResource(
                                alice,
                                collection,
                                "event.ics",
                                committed.getBytes(StandardCharsets.UTF_8),
                                org.busystack.caldav.storage.WriteCondition.none());
                          }));
      try {
        assertThat(locked.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var conditional =
            workers.submit(
                () ->
                    send(
                        "PUT",
                        resource,
                        event("date-concurrent", "Must fail"),
                        "If-Unmodified-Since",
                        HttpDateValues.format(oldDate)));
        org.awaitility.Awaitility.await()
            .atMost(java.time.Duration.ofSeconds(10))
            .untilAsserted(
                () ->
                    assertThat(
                            jdbc.queryForObject(
                                "SELECT EXISTS(SELECT 1 FROM pg_stat_activity WHERE ?=ANY(pg_blocking_pids(pid)))",
                                Boolean.class,
                                holderPid.get()))
                        .isTrue());
        finish.countDown();
        writer.get(15, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(conditional.get(15, java.util.concurrent.TimeUnit.SECONDS).statusCode())
            .isEqualTo(412);
      } finally {
        finish.countDown();
      }
    }
    assertThat(send("GET", resource, "").body()).isEqualTo(committed);
    var delta = send("REPORT", calendar, sync(before, 100));
    assertThat(delta.statusCode()).isEqualTo(207);
    assertThat(xml(delta).getElementsByTagNameNS("DAV:", "getetag").getLength()).isEqualTo(1);
  }

  @Test
  void multigetAtHomePreservesSuccessfulEntriesBesideMissingAncestors() throws Exception {
    String calendar = create("mixed", "VEVENT");
    String resource = calendar + "valid.ics";
    assertThat(send("PUT", resource, event("mixed-member", "Valid")).statusCode()).isEqualTo(201);
    String report =
        "<C:calendar-multiget xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'>"
            + "<D:prop><D:getetag/></D:prop><D:href>/team/dav"
            + resource
            + "</D:href>"
            + "<D:href>/team/dav"
            + home
            + "missing/leaf.ics</D:href>"
            + "<D:href>/team/dav"
            + calendar
            + "missing.ics</D:href></C:calendar-multiget>";
    var response = send("REPORT", home, report);
    assertThat(response.statusCode()).isEqualTo(207);
    assertThat(xml(response).getElementsByTagNameNS("DAV:", "response").getLength()).isEqualTo(3);
    assertThat(xml(response).getElementsByTagNameNS("DAV:", "getetag").getLength()).isEqualTo(1);
    assertThat(response.body()).contains("HTTP/1.1 404 Not Found");
  }

  @Test
  void nestedExpansionPreservesAvailablePropertiesBesideMissingAncestors() throws Exception {
    String calendar = create("expanded-mixed", "VEVENT"), resource = calendar + "valid.ics";
    assertThat(send("PUT", resource, event("expanded-member", "Valid")).statusCode())
        .isEqualTo(201);
    String patch =
        "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:test'><D:set><D:prop><X:link>"
            + "<D:href>/team/dav"
            + resource
            + "</D:href><D:href>/team/dav"
            + home
            + "absent/leaf.ics</D:href></X:link></D:prop></D:set></D:propertyupdate>";
    assertThat(send("PROPPATCH", calendar, patch).statusCode()).isEqualTo(207);
    var response =
        send(
            "REPORT",
            calendar,
            "<D:expand-property xmlns:D='DAV:'>"
                + "<D:property name='link' namespace='urn:test'><D:property name='getetag'/>"
                + "</D:property></D:expand-property>",
            "Depth",
            "0");
    assertThat(response.statusCode()).isEqualTo(207);
    assertThat(xml(response).getElementsByTagNameNS("DAV:", "getetag").getLength()).isEqualTo(1);
    assertThat(response.body()).contains("HTTP/1.1 404 Not Found");
  }

  @Test
  void selectiveQueriesAndFreeBusyScanBodiesInBatchesBeyondTheFormerAggregateLimit()
      throws Exception {
    String calendar = create("large-selective", "VEVENT");
    UUID id = datedCollection("large-selective");
    String body =
        event("{UID}", "Unrelated")
            .replace("END:VEVENT\r\n", "X-BULK:" + "a".repeat(1047000) + "\r\nEND:VEVENT\r\n");
    new org.springframework.transaction.support.TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              jdbc.update(
                  "INSERT INTO calendar_resources(collection_id,name,uid,content,etag,revision) SELECT ?,n::text||'.ics',n::text,convert_to(replace(?,'{UID}',n::text),'UTF8'),'\"large-fixture\"',n FROM generate_series(1,33) n",
                  id,
                  body);
              jdbc.update("UPDATE collections SET revision=33 WHERE id=?", id);
            });
    assertThat(send("PUT", calendar + "needle.ics", event("needle", "Only match")).statusCode())
        .isEqualTo(201);
    var result =
        send(
            "REPORT",
            calendar,
            query(
                "<C:comp-filter name='VEVENT'><C:prop-filter name='SUMMARY'><C:text-match>Only match</C:text-match></C:prop-filter></C:comp-filter>"),
            "Depth",
            "1");
    assertThat(result.statusCode()).isEqualTo(207);
    assertThat(xml(result).getElementsByTagNameNS("DAV:", "response").getLength()).isEqualTo(1);
    assertThat(result.body()).contains("needle.ics").doesNotContain("X-BULK");
    var busy =
        send(
            "REPORT",
            calendar,
            "<C:free-busy-query xmlns:C='urn:ietf:params:xml:ns:caldav'><C:time-range start='20261027T000000Z' end='20261028T000000Z'/></C:free-busy-query>",
            "Depth",
            "1");
    assertThat(busy.statusCode()).isEqualTo(200);
    assertThat(busy.body()).contains("BEGIN:VFREEBUSY");
    var metadata =
        send(
            "PROPFIND",
            calendar,
            "<D:propfind xmlns:D='DAV:'><D:prop><D:getetag/></D:prop></D:propfind>",
            "Depth",
            "1");
    assertThat(metadata.statusCode()).isEqualTo(207);
    assertThat(xml(metadata).getElementsByTagNameNS("DAV:", "getetag").getLength()).isEqualTo(35);
    assertThat(xml(metadata).getElementsByTagNameNS("DAV:", "response").getLength()).isEqualTo(35);
  }

  @Test
  void selectiveTimeRangesHandleMoreOriginalResourcesThanTheRecurrenceInstanceLimit()
      throws Exception {
    String calendar = create("many-originals", "VEVENT");
    UUID id = datedCollection("many-originals");
    String body = event("{UID}", "Cardinality needle");
    new org.springframework.transaction.support.TransactionTemplate(transactions)
        .executeWithoutResult(
            status -> {
              jdbc.update(
                  "INSERT INTO calendar_resources(collection_id,name,uid,content,etag,revision) SELECT ?,n::text||'.ics',n::text,convert_to(replace(CASE WHEN n=5000 THEN ? ELSE replace(?,'20261027','20000101') END,'{UID}',n::text),'UTF8'),'\"cardinality-fixture\"',n FROM generate_series(1,10037) n",
                  id,
                  body,
                  body);
              jdbc.update("UPDATE collections SET revision=10037 WHERE id=?", id);
            });
    var result =
        send(
            "REPORT",
            calendar,
            query(
                    "<C:comp-filter name='VEVENT'><C:time-range start='20261027T000000Z' end='20261028T000000Z'/></C:comp-filter>")
                .replace("<C:calendar-data/>", ""),
            "Depth",
            "1");
    assertThat(result.statusCode()).describedAs(result.body()).isEqualTo(207);
    assertThat(xml(result).getElementsByTagNameNS("DAV:", "response").getLength()).isEqualTo(1);
    assertThat(result.body()).contains("5000.ics");
    var busy =
        send(
            "REPORT",
            calendar,
            "<C:free-busy-query xmlns:C='urn:ietf:params:xml:ns:caldav'><C:time-range start='20261027T000000Z' end='20261028T000000Z'/></C:free-busy-query>",
            "Depth",
            "1");
    assertThat(busy.statusCode()).describedAs(busy.body()).isEqualTo(200);
    assertThat(busy.body()).contains("20261027T100000Z/20261027T110000Z");
  }

  @Test
  void rawSyncPagesFreezeContentAndPropertiesAcrossWritesAndRetries() throws Exception {
    String calendar = create("paged-wire", "VEVENT");
    for (String name : List.of("a", "b", "c")) {
      assertThat(
              send("PUT", calendar + name + ".ics", event("wire-" + name, "original-" + name))
                  .statusCode())
          .isEqualTo(201);
      assertThat(
              send(
                      "PROPPATCH",
                      calendar + name + ".ics",
                      "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:test' xml:lang='fr'><D:set><D:prop><X:note>original-"
                          + name
                          + "</X:note></D:prop></D:set></D:propertyupdate>")
                  .statusCode())
          .isEqualTo(207);
    }
    String report =
        sync("", 1)
            .replace(
                "xmlns:D='DAV:'",
                "xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:X='urn:test'")
            .replace("<D:getetag/>", "<D:getetag/><C:calendar-data/><X:note/>");
    var first = send("REPORT", calendar, report);
    assertThat(first.statusCode()).isEqualTo(207);
    assertThat(first.body()).contains("original-a", "507 Insufficient Storage");
    String cursor = text(first, DavXml.DAV, "sync-token");
    assertThat(send("PUT", calendar + "b.ics", event("wire-b", "changed-b")).statusCode())
        .isEqualTo(204);
    assertThat(
            send(
                    "PROPPATCH",
                    calendar + "b.ics",
                    "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:test'><D:set><D:prop><X:note>changed-b</X:note></D:prop></D:set></D:propertyupdate>")
                .statusCode())
        .isEqualTo(207);
    assertThat(send("DELETE", calendar + "c.ics", "").statusCode()).isEqualTo(204);
    assertThat(
            send("PUT", calendar + "0.ics", event("wire-zero", "new-before-boundary")).statusCode())
        .isEqualTo(201);
    String continuation =
        report.replace(
            "<D:sync-token></D:sync-token>", "<D:sync-token>" + cursor + "</D:sync-token>");
    var second = send("REPORT", calendar, continuation);
    var retry = send("REPORT", calendar, continuation);
    assertThat(second.statusCode()).isEqualTo(207);
    assertThat(text(second, DavXml.CAL, "calendar-data"))
        .contains("original-b")
        .doesNotContain("changed-b");
    assertThat(text(retry, DavXml.CAL, "calendar-data"))
        .isEqualTo(text(second, DavXml.CAL, "calendar-data"));
    assertThat(text(second, "urn:test", "note")).isEqualTo("original-b");
    var third =
        send(
            "REPORT",
            calendar,
            report.replace(
                "<D:sync-token></D:sync-token>",
                "<D:sync-token>" + text(second, DavXml.DAV, "sync-token") + "</D:sync-token>"));
    assertThat(third.statusCode()).isEqualTo(207);
    assertThat(third.body()).contains("original-c").doesNotContain("507 Insufficient Storage");
    var delta = send("REPORT", calendar, sync(text(third, DavXml.DAV, "sync-token"), 100));
    assertThat(delta.statusCode()).isEqualTo(207);
    assertThat(delta.body()).contains("0.ics", "b.ics", "c.ics", "404 Not Found");
    assertThat(send("GET", calendar + "b.ics", "").body()).contains("changed-b");
  }

  @Test
  void partialSyncTokensNeverBypassCurrentSharesOrDisabledAccounts() throws Exception {
    String calendar = create("paged-share", "VEVENT");
    for (String name : List.of("a", "b"))
      send("PUT", calendar + name + ".ics", event("share-" + name, name));
    UUID id = datedCollection("paged-share");
    propertyStore.replaceAcl(
        alice, id, List.of(new org.busystack.caldav.storage.DavStore.Member(bob, "READ")));
    String shared = "/calendars/" + bob + "/" + id + "/";
    var first = sendAs("REPORT", shared, sync("", 1), bobAuth);
    assertThat(first.statusCode()).isEqualTo(207);
    String token = text(first, DavXml.DAV, "sync-token");
    assertThat(send("REPORT", calendar, sync(token, 1)).statusCode()).isEqualTo(403);
    propertyStore.replaceAcl(alice, id, List.of());
    assertThat(sendAs("REPORT", shared, sync(token, 1), bobAuth).statusCode()).isIn(403, 404);
    propertyStore.replaceAcl(
        alice, id, List.of(new org.busystack.caldav.storage.DavStore.Member(bob, "READ")));
    assertThat(sendAs("REPORT", shared, sync(token, 1), bobAuth).statusCode()).isEqualTo(403);
    var fresh = sendAs("REPORT", shared, sync("", 1), bobAuth);
    assertThat(fresh.statusCode()).isEqualTo(207);
    accounts.disable(bob);
    assertThat(
            sendAs("REPORT", shared, sync(text(fresh, DavXml.DAV, "sync-token"), 1), bobAuth)
                .statusCode())
        .isEqualTo(401);
  }

  @Test
  void recursiveRemovalReportsOnlyVisibleNonOwnedChildrenWithoutDeletingTheTarget()
      throws Exception {
    String calendar = create("owned", "VEVENT");
    var acl = aclBody(aclGrant(bob, "<D:privilege><D:read/></D:privilege>"));
    assertThat(send("ACL", calendar, acl).statusCode()).isEqualTo(200);
    String root = "https://calendar.example/team/dav";
    String mount = "/calendars/" + bob + "/container/";
    String source = "/calendars/" + bob + "/empty/";
    for (String path : List.of(mount, source)) {
      assertThat(sendAs("MKCOL", path, "", bobAuth).statusCode()).isEqualTo(201);
    }
    // Exercise a nested legacy mount with a real effective grant. New grants default to the home.
    assertThat(
            jdbc.update(
                "UPDATE dav_bindings SET path='container/shared' WHERE home_id=? AND collection_id IS NOT NULL",
                bob))
        .isOne();
    for (String method : List.of("COPY", "MOVE", "DELETE")) {
      var result =
          method.equals("DELETE")
              ? sendAs(method, mount, "", bobAuth)
              : sendAs(method, source, "", bobAuth, "Destination", root + mount);
      assertThat(result.statusCode()).isEqualTo(207);
      assertThat(principalReportHrefs(result)).containsExactly(root + mount + "shared/");
      assertThat(text(result, DavXml.DAV, "status")).isEqualTo("HTTP/1.1 403 Forbidden");
      assertThat(result.body())
          .contains("need-privileges", "write-acl")
          .doesNotContain(alice.toString());
      assertThat(sendAs("PROPFIND", mount + "shared/", "", bobAuth, "Depth", "0").statusCode())
          .isEqualTo(207);
      assertThat(sendAs("PROPFIND", source, "", bobAuth, "Depth", "0").statusCode()).isEqualTo(207);
    }
    assertThat(sendAs("DELETE", mount + "shared/", "", bobAuth).statusCode()).isEqualTo(403);
  }

  @Test
  void transferOfLegacyOverBudgetResourcePropertiesFailsAtThatResource() throws Exception {
    String calendar = create("legacy-budget", "VEVENT");
    String member = calendar + "one.ics";
    String content = event("legacy-budget", "Kept");
    assertThat(send("PUT", member, content).statusCode()).isEqualTo(201);
    UUID id = datedCollection("legacy-budget");
    // Reproduce a pre-V11 property set on this test's disposable PostgreSQL instance.
    jdbc.execute(
        "ALTER TABLE dav_resource_properties DISABLE TRIGGER dav_resource_property_budget");
    try {
      jdbc.update(
          "INSERT INTO dav_resource_properties(collection_id,resource_name,namespace,name,xml) SELECT ?,'one.ics','urn:old','p'||i,'<p'||i||' xmlns=\"urn:old\">'||repeat('a',63000)||'</p'||i||'>' FROM generate_series(1,17) i",
          id);
    } finally {
      jdbc.execute(
          "ALTER TABLE dav_resource_properties ENABLE TRIGGER dav_resource_property_budget");
    }
    String root = "https://calendar.example/team/dav";
    String destination = home + "destination/";
    assertThat(send("MKCOL", destination, "").statusCode()).isEqualTo(201);
    assertThat(send("MKCOL", destination + "keep/", "").statusCode()).isEqualTo(201);
    for (String method : List.of("COPY", "MOVE")) {
      var result = send(method, calendar, "", "Destination", root + destination);
      assertThat(result.statusCode()).isEqualTo(207);
      assertThat(principalReportHrefs(result)).containsExactly(root + member);
      assertThat(text(result, DavXml.DAV, "status")).isEqualTo("HTTP/1.1 507 Insufficient Storage");
      assertThat(result.body()).contains("property-storage-limit");
      assertThat(send("GET", member, "").body()).isEqualTo(content);
      assertThat(send("PROPFIND", destination + "keep/", "", "Depth", "0").statusCode())
          .isEqualTo(207);
    }
  }

  @Test
  void recursiveNamespaceFailuresIdentifyTheMemberAndPreserveBothTrees() throws Exception {
    String root = "https://calendar.example/team/dav";
    String source = home + "tree/";
    assertThat(send("MKCOL", source, "").statusCode()).isEqualTo(201);
    String calendar = source + DavPaths.encode("旅行 +%") + "/";
    assertThat(send("MKCALENDAR", calendar, "").statusCode()).isEqualTo(201);
    String body = event("transfer-member", "Source");
    assertThat(send("PUT", calendar + "event.ics", body).statusCode()).isEqualTo(201);
    String etag =
        send("GET", calendar + "event.ics", "").headers().firstValue("ETag").orElseThrow();
    String token =
        text(
            send("PROPFIND", calendar, propRequest("<D:sync-token/>"), "Depth", "0"),
            DavXml.DAV,
            "sync-token");

    for (var segments :
        List.of(
            java.util.Collections.nCopies(16, "p"),
            java.util.Collections.nCopies(3, "会".repeat(70)))) {
      String parent = home;
      for (String segment : segments) {
        parent += DavPaths.encode(segment) + "/";
        assertThat(send("MKCOL", parent, "").statusCode()).isEqualTo(201);
      }
      String target = parent + "existing/";
      assertThat(send("MKCOL", target, "").statusCode()).isEqualTo(201);
      assertThat(send("MKCOL", target + "marker/", "").statusCode()).isEqualTo(201);
      for (String method : List.of("COPY", "MOVE")) {
        var result = send(method, source, "", "Destination", root + target, "Overwrite", "T");
        assertThat(result.statusCode()).isEqualTo(207);
        assertThat(principalReportHrefs(result)).containsExactly(root + calendar);
        assertThat(text(result, DavXml.DAV, "status")).isEqualTo("HTTP/1.1 409 Conflict");
        assertThat(
                xml(result)
                    .getElementsByTagNameNS("urn:busystack:params:xml:ns:dav", "namespace-limit")
                    .getLength())
            .isOne();
        assertThat(result.body()).doesNotContain("HTTP/1.1 424", "Failed Dependency");
        assertThat(send("PROPFIND", target + "marker/", "", "Depth", "0").statusCode())
            .isEqualTo(207);
        var original = send("GET", calendar + "event.ics", "");
        assertThat(original.body()).isEqualTo(body);
        assertThat(original.headers().firstValue("ETag")).contains(etag);
        assertThat(
                text(
                    send("PROPFIND", calendar, propRequest("<D:sync-token/>"), "Depth", "0"),
                    DavXml.DAV,
                    "sync-token"))
            .isEqualTo(token);
        assertThat(
                send(method, calendar, "", "Destination", root + target + "marker/").statusCode())
            .isEqualTo(400);
      }
      assertThat(send("COPY", source, "", "Destination", root + target, "Depth", "0").statusCode())
          .isEqualTo(204);
      assertThat(send("PROPFIND", target + "marker/", "", "Depth", "0").statusCode())
          .isEqualTo(404);
    }
  }

  @Test
  void boundaryCollectionsKeepUnicodeResourceUrlsAccessibleThroughShallowDeepCopyAndMove()
      throws Exception {
    String parent = "";
    for (int i = 0; i < 16; i++) {
      parent += (parent.isEmpty() ? "" : "/") + "f" + i;
      assertThat(send("MKCOL", home + parent + "/", "").statusCode()).isEqualTo(201);
    }
    String calendar = create(parent + "/boundary", "VEVENT");
    String name = DavPaths.encode("旅行 %🗓.ics"), content = event("boundary-member", "Kept");
    assertThat(send("PUT", calendar + name, content).statusCode()).isEqualTo(201);
    assertThat(send("GET", calendar + name, "").body()).isEqualTo(content);
    assertThat(
            send(
                    "COPY",
                    calendar,
                    "",
                    "Destination",
                    "https://calendar.example/team/dav" + home + "shallow/",
                    "Depth",
                    "0")
                .statusCode())
        .isEqualTo(201);
    assertThat(send("GET", home + "shallow/" + name, "").statusCode()).isEqualTo(404);
    assertThat(
            send(
                    "COPY",
                    calendar,
                    "",
                    "Destination",
                    "https://calendar.example/team/dav" + home + "deep/")
                .statusCode())
        .isEqualTo(201);
    assertThat(send("GET", home + "deep/" + name, "").body()).isEqualTo(content);
    assertThat(
            send(
                    "MOVE",
                    home + "deep/",
                    "",
                    "Destination",
                    "https://calendar.example/team/dav" + calendar,
                    "Overwrite",
                    "T")
                .statusCode())
        .isEqualTo(204);
    assertThat(send("GET", calendar + name, "").body()).isEqualTo(content);
    assertThat(send("MKCOL", home + parent + "/folder/", "").statusCode()).isEqualTo(201);
    assertThat(send("MKCALENDAR", home + parent + "/folder/too-deep/", "").statusCode())
        .isEqualTo(400);
    assertThat(send("GET", home + parent + "/folder/too-deep/", "").statusCode()).isEqualTo(404);
  }

  @Test
  void concurrentDavWorkAdmissionRejectsBeforeMutationAndRecoversAfterSlotsRelease()
      throws Exception {
    String calendar = create("bounded-work", "VEVENT");
    UUID id = datedCollection("bounded-work");
    var locked = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var holder =
          workers.submit(
              () ->
                  new org.springframework.transaction.support.TransactionTemplate(transactions)
                      .executeWithoutResult(
                          status -> {
                            jdbc.queryForObject(
                                "SELECT id FROM collections WHERE id=? FOR UPDATE", UUID.class, id);
                            locked.countDown();
                            try {
                              if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS))
                                throw new AssertionError("Work admission coordination timed out");
                            } catch (InterruptedException ex) {
                              Thread.currentThread().interrupt();
                              throw new AssertionError(ex);
                            }
                          }));
      try {
        assertThat(locked.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var requests = new java.util.ArrayList<java.util.concurrent.Future<HttpResponse<String>>>();
        for (int i = 0; i < 4; i++) {
          int n = i;
          requests.add(
              workers.submit(
                  () -> send("PUT", calendar + n + ".ics", event("work-" + n, "Bounded"))));
        }
        org.awaitility.Awaitility.await()
            .atMost(java.time.Duration.ofSeconds(15))
            .untilAsserted(
                () ->
                    assertThat(
                            jdbc.queryForObject(
                                "SELECT count(*) FROM pg_stat_activity WHERE datname=current_database() AND wait_event_type='Lock' AND query LIKE '%collections%'",
                                Integer.class))
                        .isGreaterThanOrEqualTo(4));
        var busy = send("REPORT", calendar, sync("", 1));
        assertThat(busy.statusCode()).isEqualTo(503);
        assertThat(busy.headers().firstValue("Retry-After")).contains("1");
        assertThat(busy.body()).doesNotContain("sync-token", "multistatus");
        release.countDown();
        holder.get(15, java.util.concurrent.TimeUnit.SECONDS);
        for (var pending : requests)
          assertThat(pending.get(15, java.util.concurrent.TimeUnit.SECONDS).statusCode())
              .isEqualTo(201);
      } finally {
        release.countDown();
      }
    }
    assertThat(send("REPORT", calendar, sync("", 10)).statusCode()).isEqualTo(207);
  }

  @Test
  void copyAndMoveRejectXmlInvalidDestinationSegmentsBeforeMutation() throws Exception {
    String calendar = create("xml-namespace-source", "VEVENT");
    String target = create("xml-namespace-target", "VEVENT");
    String resource = calendar + "safe.ics", content = event("xml-namespace-source", "Keep");
    assertThat(send("PUT", resource, content).statusCode()).isEqualTo(201);
    String sourceToken = currentCollectionToken(calendar),
        targetToken = currentCollectionToken(target);
    for (String forbidden : List.of("%EF%BF%BE", "%EF%BF%BF")) {
      String invalidResource = target + "bad" + forbidden + "leaf.ics";
      for (String method : List.of("COPY", "MOVE"))
        assertThat(
                send(
                        method,
                        resource,
                        "",
                        "Destination",
                        "https://calendar.example/team/dav" + invalidResource)
                    .statusCode())
            .as(method + " XML-invalid resource destination " + forbidden)
            .isEqualTo(400);
      assertThat(
              send(
                      "MOVE",
                      calendar,
                      "",
                      "Destination",
                      "https://calendar.example/team/dav" + home + "bad" + forbidden + "calendar/")
                  .statusCode())
          .isEqualTo(400);
      assertThat(
              send("PUT", invalidResource, event("xml-invalid-" + forbidden, "Rejected"))
                  .statusCode())
          .isEqualTo(400);
    }
    assertThat(send("GET", resource, "").body()).isEqualTo(content);
    assertThat(currentCollectionToken(calendar)).isEqualTo(sourceToken);
    assertThat(currentCollectionToken(target)).isEqualTo(targetToken);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM calendar_resources WHERE collection_id=?",
                Integer.class,
                datedCollection("xml-namespace-target")))
        .isZero();
    for (String permitted :
        List.of("valid\uFDD0.ics", "valid" + new String(Character.toChars(0x1FFFE)) + ".ics")) {
      String path = target + DavPaths.encode(permitted);
      String data = event("xml-permitted-" + permitted.codePointAt(5), "Preserved");
      assertThat(send("PUT", path, data).statusCode()).isEqualTo(201);
      assertThat(send("GET", path, "").body()).isEqualTo(data);
      var response = send("PROPFIND", path, "", "Depth", "0");
      assertThat(response.statusCode()).isEqualTo(207);
      assertThatCode(() -> xml(response)).doesNotThrowAnyException();
    }
  }

  @Test
  void copyAndMoveRejectFirewallInaccessibleDestinationSegmentsBeforeMutation() throws Exception {
    String calendar = create("namespace-segment", "VEVENT");
    String target = create("namespace-target", "VEVENT");
    String resource = calendar + "safe.ics", content = event("namespace-segment", "Keep");
    assertThat(send("PUT", resource, content).statusCode()).isEqualTo(201);
    String before = currentCollectionToken(calendar);
    for (String forbidden : List.of("%3B", "%E2%80%A8", "%E2%80%A9")) {
      assertThat(
              send(
                      "COPY",
                      resource,
                      "",
                      "Destination",
                      "https://calendar.example/team/dav" + target + "bad" + forbidden + "leaf.ics")
                  .statusCode())
          .isEqualTo(400);
      assertThat(
              send(
                      "MOVE",
                      calendar,
                      "",
                      "Destination",
                      "https://calendar.example/team/dav" + home + "bad" + forbidden + "calendar/")
                  .statusCode())
          .isEqualTo(400);
    }
    assertThat(send("GET", resource, "").body()).isEqualTo(content);
    assertThat(currentCollectionToken(calendar)).isEqualTo(before);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM calendar_resources WHERE collection_id=?",
                Integer.class,
                datedCollection("namespace-segment")))
        .isEqualTo(1);
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM calendar_resources WHERE collection_id=?",
                Integer.class,
                datedCollection("namespace-target")))
        .isZero();
  }

  @Test
  void syncContinuationParentLockWaitFailsBoundedlyWithoutAdvancingToken() throws Exception {
    String calendar = create("sync-cursor-lock", "VEVENT");
    UUID collection = datedCollection("sync-cursor-lock");
    assertThat(send("PUT", calendar + "a.ics", event("sync-lock-a", "A")).statusCode())
        .isEqualTo(201);
    assertThat(send("PUT", calendar + "b.ics", event("sync-lock-b", "B")).statusCode())
        .isEqualTo(201);
    long cursorCount =
        jdbc.queryForObject(
            "SELECT count(*) FROM sync_continuations WHERE collection_id=?",
            Long.class,
            collection);
    String stableBefore = currentCollectionToken(calendar);
    var locked = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var writer =
          workers.submit(
              () ->
                  new org.springframework.transaction.support.TransactionTemplate(transactions)
                      .executeWithoutResult(
                          status -> {
                            jdbc.queryForObject(
                                "SELECT id FROM collections WHERE id=? FOR UPDATE",
                                UUID.class,
                                collection);
                            locked.countDown();
                            try {
                              if (!release.await(30, java.util.concurrent.TimeUnit.SECONDS))
                                throw new AssertionError("Cursor parent lock release timed out");
                            } catch (InterruptedException ex) {
                              Thread.currentThread().interrupt();
                              throw new AssertionError(ex);
                            }
                          }));
      try {
        assertThat(locked.await(10, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        var report = workers.submit(() -> send("REPORT", calendar, sync("", 1)));
        // The continuation transaction has its own deadline; a proxy/client timeout must not
        // leave the servlet and a DAV-work slot waiting indefinitely on the database writer.
        var response = report.get(15, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(503);
        assertThat(response.headers().firstValue("Retry-After")).contains("1");
        assertThat(response.body()).doesNotContain("sync-token");
        assertThat(
                jdbc.queryForObject(
                    "SELECT count(*) FROM sync_continuations WHERE collection_id=?",
                    Long.class,
                    collection))
            .isEqualTo(cursorCount);
      } finally {
        release.countDown();
        writer.get(10, java.util.concurrent.TimeUnit.SECONDS);
      }
    }
    assertThat(currentCollectionToken(calendar)).isEqualTo(stableBefore);
    assertThat(send("REPORT", calendar, sync("", 1)).statusCode()).isEqualTo(207);
    assertThat(send("GET", calendar + "a.ics", "").statusCode()).isEqualTo(200);
  }

  @Test
  void syncEmptyPropertySelectionReturnsAnEmptySuccessfulPropstat() throws Exception {
    String calendar = create("sync-empty-properties", "VEVENT");
    assertThat(send("PUT", calendar + "one.ics", event("empty-prop-sync", "One")).statusCode())
        .isEqualTo(201);
    var report =
        send("REPORT", calendar, sync("", 1).replace("<D:prop><D:getetag/></D:prop>", "<D:prop/>"));
    assertThat(report.statusCode()).isEqualTo(207);
    var result = xml(report);
    assertThat(result.getElementsByTagNameNS("DAV:", "response").getLength()).isEqualTo(1);
    var response = (Element) result.getElementsByTagNameNS("DAV:", "response").item(0);
    assertThat(response.getElementsByTagNameNS("DAV:", "propstat").getLength()).isEqualTo(1);
    var propstat = (Element) response.getElementsByTagNameNS("DAV:", "propstat").item(0);
    var properties = DavXml.required(propstat, "DAV:", "prop");
    assertThat(DavXml.children(properties)).isEmpty();
    assertThat(DavXml.required(propstat, "DAV:", "status").getTextContent())
        .isEqualTo("HTTP/1.1 200 OK");
    assertThat(result.getElementsByTagNameNS("DAV:", "sync-token").getLength()).isEqualTo(1);
  }

  private int propertyStatus(HttpResponse<String> response, String namespace, String local) {
    for (Element item : DavXml.children(xml(response)))
      if (DavXml.is(item, DavXml.DAV, "response"))
        for (Element propstat : DavXml.children(item, DavXml.DAV, "propstat"))
          if (DavXml.child(DavXml.required(propstat, DavXml.DAV, "prop"), namespace, local) != null)
            return Integer.parseInt(
                DavXml.required(propstat, DavXml.DAV, "status").getTextContent().split(" ")[1]);
    throw new AssertionError("Property status missing: " + namespace + local);
  }

  private String propRequest(String body) {
    return "<D:propfind xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:prop>"
        + body
        + "</D:prop></D:propfind>";
  }

  private String aclGrant(UUID principal, String grants) {
    return "<D:ace><D:principal><D:href>https://calendar.example/team/dav/principals/"
        + principal
        + "/</D:href></D:principal><D:grant>"
        + grants
        + "</D:grant></D:ace>";
  }

  private String aclBody(String aces) {
    return "<D:acl xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:X='urn:audit'>"
        + aces
        + "</D:acl>";
  }

  @Test
  void scalarOnlyPropertiesAndCommandValuesRejectNestedMarkup() throws Exception {
    String calendar = create("typed-markup", "VEVENT");
    String before =
        propRequest(
            "<D:displayname/><C:calendar-description/><C:calendar-timezone/><D:sync-token/>");
    var initial = send("PROPFIND", calendar, before, "Depth", "0");
    for (String field : List.of("D:displayname", "C:calendar-description", "C:calendar-timezone")) {
      String element = "<" + field + ">safe<X:extra>unexpected</X:extra></" + field + ">";
      String patch =
          "<D:propertyupdate xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:X='urn:test'><D:set><D:prop>"
              + element
              + "<X:sibling>must roll back</X:sibling></D:prop></D:set></D:propertyupdate>";
      var denied = send("PROPPATCH", calendar, patch);
      assertThat(denied.statusCode()).isEqualTo(207);
      assertThat(denied.body()).contains("409 Conflict", "424 Failed Dependency");
      assertThat(send("PROPFIND", calendar, before, "Depth", "0").body()).isEqualTo(initial.body());
      String mk = patch.replace("D:propertyupdate", "C:mkcalendar");
      assertThat(send("MKCALENDAR", home + "never-created/", mk).statusCode()).isEqualTo(409);
      assertThat(send("GET", home + "never-created/", "").statusCode()).isEqualTo(404);
    }
    for (String field : List.of("sync-token", "sync-level", "nresults")) {
      String report =
          sync("", 2)
              .replace("</D:" + field + ">", "<X:extra xmlns:X='urn:test'/></D:" + field + ">");
      assertThat(report).contains("X:extra");
      assertThat(send("REPORT", calendar, report).statusCode()).as(field).isEqualTo(400);
    }
    String href =
        "<C:calendar-multiget xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:prop><D:getetag/></D:prop><D:href>/team/dav"
            + calendar
            + "<D:ignore/>missing.ics</D:href></C:calendar-multiget>";
    assertThat(send("REPORT", calendar, href).statusCode()).isEqualTo(400);
  }

  @Test
  void commandExtensionsAreIgnoredAsWholeSubtreesWithoutLosingDeadXml() throws Exception {
    String calendar = create("xml-extensions", "VEVENT");
    send("PUT", calendar + "one.ics", event("xml-extensions", "One"));
    String set =
        "<D:set><D:prop><X:kept xml:lang='ja'>before<X:mixed a='v'/>after</X:kept></D:prop></D:set>";
    String normal =
        "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:audit'>" + set + "</D:propertyupdate>";
    String extension =
        normal.replace(
            "</D:propertyupdate>",
            "<X:ignored><D:set><D:prop><X:smuggled>bad</X:smuggled></D:prop></D:set></X:ignored></D:propertyupdate>");
    assertThat(send("PROPPATCH", calendar, normal).statusCode()).isEqualTo(207);
    assertThat(send("PROPPATCH", calendar, extension).statusCode()).isEqualTo(207);
    var values =
        send(
            "PROPFIND",
            calendar,
            propRequest("<X:kept xmlns:X='urn:audit'/><X:smuggled xmlns:X='urn:audit'/>"),
            "Depth",
            "0");
    assertThat(propertyStatus(values, "urn:audit", "kept")).isEqualTo(200);
    assertThat(propertyStatus(values, "urn:audit", "smuggled")).isEqualTo(404);
    assertThat(values.body()).contains("before", "after", "xml:lang=\"ja\"", "a=\"v\"");
    String base = query("<C:comp-filter name='VEVENT'/>");
    String added =
        base.replace(
            "<C:comp-filter name='VEVENT'/>",
            "<C:comp-filter name='VEVENT' xmlns:X='urn:audit' X:ignored='yes'><X:ignored><C:comp-filter name='VTODO'/></X:ignored></C:comp-filter>");
    assertThat(principalReportHrefs(send("REPORT", calendar, added, "Depth", "1")))
        .isEqualTo(principalReportHrefs(send("REPORT", calendar, base, "Depth", "1")));
    String selector =
        "<C:comp name='VCALENDAR'><C:comp name='VEVENT'><C:prop name='UID'/></C:comp></C:comp>";
    String projection =
        base.replace("<C:calendar-data/>", "<C:calendar-data>" + selector + "</C:calendar-data>");
    String extraSelector =
        selector.replace(
            "</C:comp></C:comp>",
            "<X:ignored xmlns:X='urn:audit'><C:prop name='SUMMARY'/></X:ignored></C:comp></C:comp>");
    assertThat(
            text(
                send("REPORT", calendar, projection.replace(selector, extraSelector), "Depth", "1"),
                DavXml.CAL,
                "calendar-data"))
        .isEqualTo(
            text(send("REPORT", calendar, projection, "Depth", "1"), DavXml.CAL, "calendar-data"));
    String read = aclGrant(bob, "<D:privilege><D:read/></D:privilege>");
    String ignoredWrite =
        "<X:ignored>"
            + aclGrant(
                bob, "<D:privilege><D:read/></D:privilege><D:privilege><D:write/></D:privilege>")
            + "</X:ignored>";
    assertThat(send("ACL", calendar, aclBody(read + ignoredWrite)).statusCode()).isEqualTo(200);
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='xml-extensions'",
            UUID.class,
            alice);
    assertThat(
            sendAs("PUT", "/calendars/" + bob + "/" + id + "/bad.ics", event("bad", "Bad"), bobAuth)
                .statusCode())
        .isEqualTo(403);
    String search =
        "<D:principal-search-property-set xmlns:D='DAV:' xmlns:X='urn:audit' X:ignored='yes'><X:ignored><D:property-search/></X:ignored></D:principal-search-property-set>";
    assertThat(send("REPORT", "/principals/", search, "Depth", "0").statusCode()).isEqualTo(200);
    assertThat(send("REPORT", "/principals/", search, "Depth", "0", "Depth", "1").statusCode())
        .isEqualTo(400);

    String expanded =
        "<D:expand-property xmlns:D='DAV:' xmlns:X='urn:audit'><D:property name='owner'><X:ignored><D:property name='acl'/></X:ignored><D:property name='displayname'/></D:property><X:ignored><D:property name='calendar-data' namespace='urn:ietf:params:xml:ns:caldav'/></X:ignored></D:expand-property>";
    var expansion = send("REPORT", calendar, expanded, "Depth", "0");
    assertThat(expansion.statusCode()).isEqualTo(207);
    assertThat(expansion.body())
        .contains("Alice &amp; Calendar")
        .doesNotContain("calendar-data", "<D:acl>");
    var duplicate = send("PROPPATCH", calendar, normal.replace("<D:set>", "<D:set><D:prop/>"));
    assertThat(duplicate.statusCode()).isEqualTo(400);
  }

  @Test
  void freeBusyOnlyGrantsExposeIntervalsWithoutCalendarObjects() throws Exception {
    assertThat(DavPrivileges.effective(DavNode.Kind.CALENDAR, "FREE_BUSY"))
        .containsExactly(DavXml.c("read-free-busy"));
    String calendar = create("availability-only", "VEVENT");
    String resource = calendar + "private.ics";
    assertThat(send("PUT", resource, event("private-uid", "Private appointment")).statusCode())
        .isEqualTo(201);
    String report =
        "<C:free-busy-query xmlns:C='urn:ietf:params:xml:ns:caldav'>"
            + "<C:time-range start='20261027T000000Z' end='20261028T000000Z'/></C:free-busy-query>";
    assertThat(sendAs("REPORT", calendar, report, bobAuth, "Depth", "1").statusCode())
        .isEqualTo(404);
    String freeBusy = "<D:privilege><C:read-free-busy/></D:privilege>";
    assertThat(send("ACL", calendar, aclBody(aclGrant(bob, freeBusy))).statusCode()).isEqualTo(200);
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM public.collections WHERE owner_id=? AND name='availability-only'",
            UUID.class,
            alice);
    String sharedHome = "/calendars/" + bob + "/";
    String shared = sharedHome + id + "/";
    var acl = send("PROPFIND", calendar, propRequest("<D:acl/>"), "Depth", "0");
    assertThat(acl.body()).contains("read-free-busy");
    for (String target : List.of(calendar, shared, sharedHome)) {
      var result =
          sendAs(
              "REPORT",
              target,
              report,
              bobAuth,
              "Depth",
              target.equals(sharedHome) ? "infinity" : "1");
      assertThat(result.statusCode()).isEqualTo(200);
      assertThat(result.body())
          .contains("20261027T100000Z/20261027T110000Z")
          .doesNotContain("Private appointment", "private-uid", "private.ics");
    }
    assertThat(
            sendAs("PROPFIND", sharedHome, propRequest("<D:displayname/>"), bobAuth, "Depth", "1")
                .body())
        .doesNotContain(id.toString(), "availability-only");
    assertThat(sendAs("GET", shared + "private.ics", "", bobAuth).statusCode()).isIn(403, 404);
    assertThat(
            sendAs("REPORT", shared, query("<C:comp-filter name='VEVENT'/>"), bobAuth, "Depth", "1")
                .statusCode())
        .isIn(403, 404);
    assertThat(sendAs("REPORT", shared, sync("", 20), bobAuth, "Depth", "0").statusCode())
        .isIn(403, 404);
    assertThat(sendAs("PUT", shared + "new.ics", event("new", "No write"), bobAuth).statusCode())
        .isIn(403, 404);
    UUID group =
        groupDirectory.create(groupAdministrator(), "Availability group", java.util.Set.of("bob"));
    assertThat(send("ACL", calendar, aclBody(aclGrant(group, freeBusy))).statusCode())
        .isEqualTo(200);
    assertThat(sendAs("REPORT", calendar, report, bobAuth, "Depth", "1").statusCode())
        .isEqualTo(200);
    String read = "<D:privilege><D:read/></D:privilege>";
    assertThat(
            send("ACL", calendar, aclBody(aclGrant(group, freeBusy) + aclGrant(bob, read)))
                .statusCode())
        .isEqualTo(200);
    assertThat(sendAs("GET", shared + "private.ics", "", bobAuth).statusCode()).isEqualTo(200);
    assertThat(send("ACL", calendar, aclBody("")).statusCode()).isEqualTo(200);
    assertThat(sendAs("REPORT", calendar, report, bobAuth, "Depth", "1").statusCode())
        .isEqualTo(404);
  }

  @Test
  void abstractAclGrantsFailAtomicallyAndEffectivePrivilegesAreNonabstract() throws Exception {
    String calendar = create("model", "VEVENT");
    send("PUT", calendar + "one.ics", event("model", "One"));
    String read = aclGrant(bob, "<D:privilege><D:read/></D:privilege>");
    assertThat(send("ACL", calendar, aclBody(read)).statusCode()).isEqualTo(200);
    String before =
        text(
            send("PROPFIND", calendar, propRequest("<D:sync-token/>"), "Depth", "0"),
            DavXml.DAV,
            "sync-token");
    for (String abstractName :
        List.of(
            "read-current-user-privilege-set",
            "write-properties",
            "write-content",
            "bind",
            "unbind")) {
      String element = "D:" + abstractName;
      var failure =
          send(
              "ACL",
              calendar,
              aclBody(
                  aclGrant(
                      bob,
                      "<D:privilege><D:read/></D:privilege><D:privilege><"
                          + element
                          + "/></D:privilege>")));
      assertThat(failure.statusCode()).isEqualTo(403);
      assertThat(xml(failure).getElementsByTagNameNS(DavXml.DAV, "no-abstract").getLength())
          .isEqualTo(1);
    }
    assertThat(
            text(
                send("PROPFIND", calendar, propRequest("<D:sync-token/>"), "Depth", "0"),
                DavXml.DAV,
                "sync-token"))
        .isEqualTo(before);
    assertThat(send("ACL", calendar, aclBody(read)).statusCode()).isEqualTo(200);
    assertThat(
            text(
                send("PROPFIND", calendar, propRequest("<D:sync-token/>"), "Depth", "0"),
                DavXml.DAV,
                "sync-token"))
        .isEqualTo(before);
    assertThat(send("MKCOL", home + "ordinary-model/", "").statusCode()).isEqualTo(201);
    for (String path :
        List.of(
            "/",
            "/principals/",
            "/principals/" + alice + "/",
            home,
            home + "ordinary-model/",
            calendar,
            calendar + "one.ics")) {
      var response =
          send(
              "PROPFIND",
              path,
              propRequest("<D:supported-privilege-set/><D:current-user-privilege-set/>"),
              "Depth",
              "0");
      assertNonabstractEffectivePrivileges(xml(response), true);
    }
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='model'", UUID.class, alice);
    String shared = "/calendars/" + bob + "/" + id + "/";
    assertNonabstractEffectivePrivileges(
        xml(
            sendAs(
                "PROPFIND",
                shared,
                propRequest("<D:supported-privilege-set/><D:current-user-privilege-set/>"),
                bobAuth,
                "Depth",
                "0")),
        false);
    assertThat(
            send(
                    "ACL",
                    calendar,
                    aclBody(
                        aclGrant(
                            bob,
                            "<D:privilege><D:read/></D:privilege><D:privilege><D:write/></D:privilege>")))
                .statusCode())
        .isEqualTo(200);
    var writer =
        sendAs(
            "PROPFIND",
            shared + "one.ics",
            propRequest("<D:supported-privilege-set/><D:current-user-privilege-set/>"),
            bobAuth,
            "Depth",
            "0");
    assertNonabstractEffectivePrivileges(xml(writer), false);
    assertThat(xml(writer).getElementsByTagNameNS(DavXml.DAV, "write").getLength())
        .isGreaterThan(1);
    UUID group =
        groupDirectory.create(groupAdministrator(), "ACL model group", java.util.Set.of("bob"));
    assertThat(
            send("ACL", calendar, aclBody(aclGrant(group, "<D:privilege><D:read/></D:privilege>")))
                .statusCode())
        .isEqualTo(200);
    assertNonabstractEffectivePrivileges(
        xml(
            sendAs(
                "PROPFIND",
                shared,
                propRequest("<D:supported-privilege-set/><D:current-user-privilege-set/>"),
                bobAuth,
                "Depth",
                "0")),
        false);
    assertThat(
            send(
                    "ACL",
                    calendar,
                    aclBody(
                        aclGrant(
                            group,
                            "<D:privilege><D:read/></D:privilege><D:privilege><D:write/></D:privilege>")))
                .statusCode())
        .isEqualTo(200);
    assertNonabstractEffectivePrivileges(
        xml(
            sendAs(
                "PROPFIND",
                shared + "one.ics",
                propRequest("<D:supported-privilege-set/><D:current-user-privilege-set/>"),
                bobAuth,
                "Depth",
                "0")),
        false);
  }

  private void assertNonabstractEffectivePrivileges(Element root, boolean owner) {
    var supported = root.getElementsByTagNameNS(DavXml.DAV, "supported-privilege");
    java.util.Set<javax.xml.namespace.QName> nonabstract = new java.util.HashSet<>();
    for (int i = 0; i < supported.getLength(); i++) {
      Element privilege = (Element) supported.item(i);
      if (DavXml.child(privilege, DavXml.DAV, "abstract") == null)
        nonabstract.add(
            DavXml.name(
                DavXml.children(DavXml.required(privilege, DavXml.DAV, "privilege")).getFirst()));
    }
    Element current =
        (Element) root.getElementsByTagNameNS(DavXml.DAV, "current-user-privilege-set").item(0);
    java.util.Set<javax.xml.namespace.QName> actual = new java.util.HashSet<>();
    for (Element privilege : DavXml.children(current, DavXml.DAV, "privilege"))
      actual.add(DavXml.name(DavXml.children(privilege).getFirst()));
    assertThat(nonabstract).containsAll(actual);
    assertThat(actual.contains(DavXml.d("all"))).isEqualTo(owner);
  }

  @Test
  void propertyInventoriesAndQueryCollationsRespectVisibilityAndReportContext() throws Exception {
    String calendar = create("property-inventory", "VEVENT");
    send("PUT", calendar + "one.ics", event("property-inventory", "One"));
    assertThat(send("MKCOL", home + "property-folder/", "").statusCode()).isEqualTo(201);
    for (String path :
        List.of(
            "/",
            "/principals/",
            "/calendars/",
            home,
            home + "property-folder/",
            calendar,
            calendar + "one.ics")) {
      var response =
          send(
              "PROPFIND",
              path,
              propRequest("<D:group/><D:supported-report-set/><C:supported-collation-set/>"),
              "Depth",
              "0");
      assertThat(propertyStatus(response, DavXml.DAV, "group")).isEqualTo(200);
      assertThat(propertyStatus(response, DavXml.CAL, "supported-collation-set")).isEqualTo(200);
      assertThat(response.body()).contains("calendar-query", "i;ascii-casemap", "i;octet");
    }
    String report = query("<C:comp-filter name='VEVENT'/>");
    assertThat(send("REPORT", "/", report, "Depth", "0").statusCode()).isEqualTo(207);
    var principal = send("REPORT", "/principals/" + alice + "/", report, "Depth", "0");
    assertThat(principal.statusCode()).isEqualTo(403);
    assertThat(DavXml.child(xml(principal), DavXml.DAV, "supported-report")).isNotNull();
    var names =
        send(
            "PROPFIND",
            calendar,
            "<D:propfind xmlns:D='DAV:'><D:propname/></D:propfind>",
            "Depth",
            "0");
    assertThat(xml(names).getElementsByTagNameNS(DavXml.DAV, "acl").getLength()).isEqualTo(1);
    assertThat(xml(names).getElementsByTagNameNS(DavXml.DAV, "group").getLength()).isEqualTo(1);
    assertThat(xml(names).getElementsByTagNameNS(DavXml.CAL, "calendar-data").getLength()).isZero();
    var all =
        send(
            "PROPFIND",
            calendar,
            "<D:propfind xmlns:D='DAV:'><D:allprop/></D:propfind>",
            "Depth",
            "0");
    assertThat(xml(all).getElementsByTagNameNS(DavXml.DAV, "acl").getLength()).isZero();
    assertThat(xml(all).getElementsByTagNameNS(DavXml.DAV, "sync-token").getLength()).isZero();
    assertThat(xml(all).getElementsByTagNameNS(DavXml.CAL, "supported-collation-set").getLength())
        .isZero();
    assertThat(xml(names).getElementsByTagNameNS(DavXml.CAL, "supported-collation-set").getLength())
        .isOne();
    var data =
        send("PROPFIND", calendar + "one.ics", propRequest("<C:calendar-data/>"), "Depth", "0");
    assertThat(propertyStatus(data, DavXml.CAL, "calendar-data")).isEqualTo(404);
    assertThat(data.body()).doesNotContain("BEGIN:VCALENDAR");
    for (String property : List.of("<D:group/>", "<C:supported-collation-set/>")) {
      var protectedWrite =
          send(
              "PROPPATCH",
              calendar,
              "<D:propertyupdate xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:set><D:prop>"
                  + property
                  + "</D:prop></D:set></D:propertyupdate>");
      assertThat(protectedWrite.body()).contains("cannot-modify-protected-property");
    }
    assertThat(
            send("ACL", calendar, aclBody(aclGrant(bob, "<D:privilege><D:read/></D:privilege>")))
                .statusCode())
        .isEqualTo(200);
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='property-inventory'",
            UUID.class,
            alice);
    String shared = "/calendars/" + bob + "/" + id + "/";
    var readerNames =
        sendAs(
            "PROPFIND",
            shared,
            "<D:propfind xmlns:D='DAV:'><D:propname/></D:propfind>",
            bobAuth,
            "Depth",
            "0");
    assertThat(xml(readerNames).getElementsByTagNameNS(DavXml.DAV, "acl").getLength()).isZero();
    var readerAcl = sendAs("PROPFIND", shared, propRequest("<D:acl/>"), bobAuth, "Depth", "0");
    assertThat(propertyStatus(readerAcl, DavXml.DAV, "acl")).isEqualTo(403);
    assertThat(readerAcl.body())
        .contains("need-privileges", "read-acl")
        .doesNotContain("<D:grant>");
    assertThat(
            send("REPORT", calendar, query("<C:comp-filter name='VEVENT'/>"), "Depth", "1").body())
        .contains("BEGIN:VCALENDAR");
    assertThat(send("REPORT", calendar, sync("", 10), "Depth", "0").statusCode()).isEqualTo(207);
  }

  @Test
  void resourceOptionsChecksCurrentReadAccessAndReportsSupportedTargetMethods() throws Exception {
    String calendar = create("options-access", "VEVENT");
    send("PUT", calendar + "one.ics", event("options-access", "One"));
    assertThat(
            send("OPTIONS", calendar + "one.ics", "").headers().firstValue("Allow").orElseThrow())
        .contains("PUT")
        .doesNotContain("MKCALENDAR", "ACL");
    assertThat(sendAs("OPTIONS", calendar + "one.ics", "", bobAuth).statusCode()).isEqualTo(403);
    assertThat(send("OPTIONS", calendar + "missing.ics", "").statusCode()).isEqualTo(404);
    assertThat(
            send("ACL", calendar, aclBody(aclGrant(bob, "<D:privilege><D:read/></D:privilege>")))
                .statusCode())
        .isEqualTo(200);
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='options-access'",
            UUID.class,
            alice);
    String shared = "/calendars/" + bob + "/" + id + "/one.ics";
    assertThat(sendAs("OPTIONS", shared, "", bobAuth).statusCode()).isEqualTo(200);
    assertThat(
            send(
                    "ACL",
                    calendar,
                    aclBody(
                        aclGrant(
                            bob,
                            "<D:privilege><D:read/></D:privilege><D:privilege><D:write/></D:privilege>")))
                .statusCode())
        .isEqualTo(200);
    assertThat(sendAs("OPTIONS", shared, "", bobAuth).statusCode()).isEqualTo(200);
    assertThat(send("ACL", calendar, aclBody("")).statusCode()).isEqualTo(200);
    assertThat(sendAs("OPTIONS", shared, "", bobAuth).statusCode()).isIn(403, 404);
  }

  @Test
  void queryTimezonesAreValidatedBeforeEnumeratingEmptyCalendar() throws Exception {
    String calendar = create("empty-query-timezone", "VEVENT");
    String archived;
    try (var fixture = getClass().getResourceAsStream("/calendar/audit/future-zone.ics")) {
      assertThat(fixture).isNotNull();
      archived = new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
    }
    String valid =
        archived.substring(0, archived.indexOf("BEGIN:VEVENT\r\n")) + "END:VCALENDAR\r\n";
    String template =
        query("<C:comp-filter name='VEVENT'/>")
            .replace(
                "</C:calendar-query>",
                "<C:timezone><![CDATA[__TIMEZONE__]]></C:timezone></C:calendar-query>");
    String selected = "<D:displayname/><C:calendar-timezone/><D:sync-token/>";
    var before = send("PROPFIND", calendar, propRequest(selected), "Depth", "0");
    String token = text(before, DavXml.DAV, "sync-token");
    var control = send("REPORT", calendar, template.replace("__TIMEZONE__", valid), "Depth", "1");
    assertThat(control.statusCode()).isEqualTo(207);
    assertThat(principalReportHrefs(control)).isEmpty();
    for (String invalid :
        List.of(
            "not a calendar",
            valid.replace("UNTIL=20290531T230000Z", "UNTIL=20290531T230000"),
            valid.replace("UNTIL=20290531T230000Z", "UNTIL=20290531"))) {
      var failure =
          send("REPORT", calendar, template.replace("__TIMEZONE__", invalid), "Depth", "1");
      assertThat(failure.statusCode()).isEqualTo(403);
      assertThat(xml(failure).getElementsByTagNameNS(DavXml.CAL, "valid-calendar-data").getLength())
          .isEqualTo(1);
      assertThat(xml(failure).getElementsByTagNameNS(DavXml.CAL, "valid-filter").getLength())
          .isZero();
      var after = send("PROPFIND", calendar, propRequest(selected), "Depth", "0");
      assertThat(after.body()).isEqualTo(before.body());
      assertThat(text(after, DavXml.DAV, "sync-token")).isEqualTo(token);
    }
    String repeated =
        template
            .replace("__TIMEZONE__", valid)
            .replace(
                "</C:calendar-query>",
                "<C:timezone><![CDATA[" + valid + "]]></C:timezone></C:calendar-query>");
    assertThat(send("REPORT", calendar, repeated, "Depth", "1").statusCode()).isEqualTo(400);
    String extension =
        template
            .replace("__TIMEZONE__", valid)
            .replace(
                "</C:calendar-query>",
                "<X:ignored xmlns:X='urn:audit'><C:timezone>not a calendar</C:timezone></X:ignored></C:calendar-query>");
    var extended = send("REPORT", calendar, extension, "Depth", "1");
    assertThat(extended.statusCode()).isEqualTo(207);
    assertThat(extended.body()).isEqualTo(control.body());
    String bounded =
        valid.replace(
            "BEGIN:VTIMEZONE\r\n", "X-WORK-LIMIT:" + "a".repeat(65536) + "\r\nBEGIN:VTIMEZONE\r\n");
    var limited = send("REPORT", calendar, template.replace("__TIMEZONE__", bounded), "Depth", "1");
    assertThat(limited.statusCode()).isEqualTo(507);
    assertThat(
            xml(limited)
                .getElementsByTagNameNS(DavXml.DAV, "number-of-matches-within-limits")
                .getLength())
        .isEqualTo(1);
    assertThat(send("PROPFIND", calendar, propRequest(selected), "Depth", "0").body())
        .isEqualTo(before.body());
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM calendar_resources r JOIN collections c ON c.id=r.collection_id WHERE c.owner_id=?",
                Integer.class,
                alice))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT count(*) FROM collections WHERE owner_id=?", Integer.class, alice))
        .isEqualTo(1);
  }

  @Test
  void timezonePropertyFailuresKeepCalDavConditionAndAtomicSiblingState() throws Exception {
    String calendar = create("timezone-property-errors", "VEVENT");
    String valid =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Timezone property//EN\r\nBEGIN:VTIMEZONE\r\nTZID:Fixed\r\nBEGIN:STANDARD\r\nDTSTART:19700101T000000\r\nTZOFFSETFROM:+0100\r\nTZOFFSETTO:+0100\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\nEND:VCALENDAR\r\n";
    String start =
        "<D:propertyupdate xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:set><D:prop><C:calendar-timezone><![CDATA[";
    String end =
        "]]></C:calendar-timezone><D:displayname>changed</D:displayname></D:prop></D:set></D:propertyupdate>";
    assertThat(send("PROPPATCH", calendar, start + valid + end).statusCode()).isEqualTo(207);
    String archived;
    try (var fixture = getClass().getResourceAsStream("/calendar/audit/future-zone.ics")) {
      assertThat(fixture).isNotNull();
      archived = new String(fixture.readAllBytes(), StandardCharsets.UTF_8);
    }
    String utcUntil =
        archived.substring(0, archived.indexOf("BEGIN:VEVENT\r\n")) + "END:VCALENDAR\r\n";
    var validRecurrence = send("PROPPATCH", calendar, start + utcUntil + end);
    assertThat(propertyStatus(validRecurrence, DavXml.CAL, "calendar-timezone")).isEqualTo(200);
    assertThat(propertyStatus(validRecurrence, DavXml.DAV, "displayname")).isEqualTo(200);
    String selected = "<C:calendar-timezone/><D:displayname/><D:sync-token/>";
    var before = send("PROPFIND", calendar, propRequest(selected), "Depth", "0");
    String syncToken = text(before, DavXml.DAV, "sync-token");
    int index = 0;
    for (String invalid :
        List.of(
            "not a calendar",
            event("not-timezone", "Event"),
            valid.replace(
                "END:VCALENDAR",
                valid.substring(valid.indexOf("BEGIN:VTIMEZONE"), valid.indexOf("END:VCALENDAR"))
                    + "END:VCALENDAR"),
            utcUntil.replace("UNTIL=20290531T230000Z", "UNTIL=20290531T230000"),
            utcUntil.replace("UNTIL=20290531T230000Z", "UNTIL=20290531"))) {
      var failure =
          send("PROPPATCH", calendar, start + invalid + end.replace("changed", "not-applied"));
      assertThat(propertyStatus(failure, DavXml.CAL, "calendar-timezone")).isEqualTo(409);
      assertThat(propertyStatus(failure, DavXml.DAV, "displayname")).isEqualTo(424);
      assertThat(xml(failure).getElementsByTagNameNS(DavXml.CAL, "valid-calendar-data").getLength())
          .isEqualTo(1);
      var after = send("PROPFIND", calendar, propRequest(selected), "Depth", "0");
      assertThat(after.body()).isEqualTo(before.body());
      assertThat(text(after, DavXml.DAV, "sync-token")).isEqualTo(syncToken);
      String rejected = home + "timezone-initialization-" + index++ + "/";
      int collectionCount =
          jdbc.queryForObject(
              "SELECT count(*) FROM collections WHERE owner_id=?", Integer.class, alice);
      String initialization =
          "<C:mkcalendar xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:set><D:prop><D:displayname>not-created</D:displayname><C:calendar-timezone><![CDATA["
              + invalid
              + "]]></C:calendar-timezone></D:prop></D:set></C:mkcalendar>";
      var rejectedCreation = send("MKCALENDAR", rejected, initialization);
      assertThat(rejectedCreation.statusCode()).isEqualTo(409);
      assertThat(
              xml(rejectedCreation)
                  .getElementsByTagNameNS(DavXml.CAL, "valid-calendar-data")
                  .getLength())
          .isEqualTo(1);
      assertThat(send("GET", rejected, "").statusCode()).isEqualTo(404);
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM collections WHERE owner_id=?", Integer.class, alice))
          .isEqualTo(collectionCount);
      assertThat(send("PROPFIND", calendar, propRequest(selected), "Depth", "0").body())
          .isEqualTo(before.body());
    }
    String initialized = home + "timezone-initialization-valid/";
    assertThat(
            send(
                    "MKCALENDAR",
                    initialized,
                    "<C:mkcalendar xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:set><D:prop><C:calendar-timezone><![CDATA["
                        + utcUntil
                        + "]]></C:calendar-timezone></D:prop></D:set></C:mkcalendar>")
                .statusCode())
        .isEqualTo(201);
    assertThat(
            propertyStatus(
                send("PROPFIND", initialized, propRequest("<C:calendar-timezone/>"), "Depth", "0"),
                DavXml.CAL,
                "calendar-timezone"))
        .isEqualTo(200);
  }

  @Test
  void calendarMediaDeclarationsMustAgreeWithTheStoredModelBeforePublication() throws Exception {
    String calendar = create("media-consistency", "VEVENT");
    String path = calendar + "item.ics";
    String original = event("media-consistency", "Original");
    var created =
        send(
            "PUT",
            path,
            original,
            "Content-Type",
            "text/calendar; charset=us-ascii; component=\"vevent\"; x-example=\"a;method=REQUEST\"");
    assertThat(created.statusCode()).isEqualTo(201);
    String etag = created.headers().firstValue("ETag").orElseThrow();
    String token = text(send("REPORT", calendar, sync("", 100)), DavXml.DAV, "sync-token");
    for (String parameter :
        List.of(
            "method=REQUEST",
            "MeThOd=\"PUBLISH\"",
            "component=VTODO",
            "component=VTODO;component=VEVENT",
            "optinfo=\"bad value\"")) {
      var rejected =
          send(
              "PUT",
              path,
              event("media-consistency", "Edited"),
              "Content-Type",
              "text/calendar;" + parameter,
              "If-Match",
              etag);
      assertThat(rejected.statusCode()).as(parameter).isEqualTo(403);
      assertThat(DavXml.child(xml(rejected), DavXml.CAL, "valid-calendar-data"))
          .as(parameter)
          .isNotNull();
      var absent =
          send(
              "PUT",
              calendar + "new.ics",
              event("another", "New"),
              "Content-Type",
              "text/calendar;" + parameter,
              "If-None-Match",
              "*");
      assertThat(absent.statusCode()).as(parameter).isEqualTo(403);
      assertThat(DavXml.child(xml(absent), DavXml.CAL, "valid-calendar-data"))
          .as(parameter)
          .isNotNull();
    }
    var scheduled =
        send(
            "PUT",
            path,
            original.replace("BEGIN:VEVENT", "METHOD:PUBLISH\r\nBEGIN:VEVENT"),
            "Content-Type",
            "text/calendar; method=PUBLISH");
    assertThat(scheduled.statusCode()).isEqualTo(403);
    assertThat(DavXml.child(xml(scheduled), DavXml.CAL, "valid-calendar-object-resource"))
        .isNotNull();
    String zoned =
        original
            .replace(
                "BEGIN:VEVENT\r\n",
                "BEGIN:VTIMEZONE\r\nTZID:Custom/Zone\r\nBEGIN:STANDARD\r\nDTSTART:19700101T000000\r\nTZOFFSETFROM:+0200\r\nTZOFFSETTO:+0200\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\nBEGIN:VEVENT\r\n")
            .replace("DTSTART:20261027T100000Z", "DTSTART;TZID=Custom/Zone:20261027T100000")
            .replace("DTEND:20261027T110000Z", "DTEND;TZID=Custom/Zone:20261027T110000");
    assertThat(
            send("PUT", path, zoned, "Content-Type", "text/calendar;component=VEVENT").statusCode())
        .isEqualTo(403);
    assertThat(send("GET", calendar + "new.ics", "").statusCode()).isEqualTo(404);
    var unchanged = send("GET", path, "");
    assertThat(unchanged.body()).isEqualTo(original);
    assertThat(unchanged.headers().firstValue("ETag")).contains(etag);
    assertThat(text(send("REPORT", calendar, sync("", 100)), DavXml.DAV, "sync-token"))
        .isEqualTo(token);
    assertThat(
            send(
                    "PUT",
                    path,
                    zoned,
                    "Content-Type",
                    "text/calendar;component=VTIMEZONE;component=VEVENT",
                    "If-Match",
                    etag)
                .statusCode())
        .isEqualTo(204);
    assertThat(send("GET", path, "").body()).isEqualTo(zoned);
  }

  @Test
  void calendarObjectMediaAndMissingParentErrorsHaveNamedConditions() throws Exception {
    String calendar = create("calendar-media", "VEVENT");
    String resource = calendar + "item.ics";
    String body = event("calendar-media", "Original");
    assertThat(
            send(
                    "PUT",
                    resource,
                    body,
                    "Content-Type",
                    "text/calendar;version=\"2.0\";charset=UTF-8")
                .statusCode())
        .isEqualTo(201);
    assertThat(
            send("PUT", resource, body, "Content-Type", "text/calendar;charset=US-ASCII")
                .statusCode())
        .isEqualTo(204);
    var wrongCharset =
        send(
            "PUT",
            resource,
            body.replace("Original", "Événement"),
            "Content-Type",
            "text/calendar;charset=US-ASCII");
    assertThat(wrongCharset.statusCode()).isEqualTo(403);
    assertThat(DavXml.child(xml(wrongCharset), DavXml.CAL, "valid-calendar-data")).isNotNull();
    for (String type :
        List.of(
            "application/json", "text/calendar;version=1.0", "text/calendar;charset=ISO-8859-1")) {
      var rejected = send("PUT", resource, body, "Content-Type", type);
      assertThat(rejected.statusCode()).isEqualTo(403);
      assertThat(DavXml.child(xml(rejected), DavXml.CAL, "supported-calendar-data")).isNotNull();
    }
    String missing = home + "no-parent/";
    var put = send("PUT", missing + "item.ics", body);
    var copy =
        send(
            "COPY",
            resource,
            "",
            "Destination",
            "https://calendar.example/team/dav" + missing + "item.ics");
    var move =
        send(
            "MOVE",
            resource,
            "",
            "Destination",
            "https://calendar.example/team/dav" + missing + "item.ics");
    var create = send("MKCALENDAR", missing + "child/", "");
    for (var rejected : List.of(put, copy, move, create)) {
      assertThat(rejected.statusCode()).isEqualTo(409);
      assertThat(DavXml.child(xml(rejected), DavXml.CAL, "calendar-collection-location-ok"))
          .isNotNull();
    }
    assertThat(send("GET", resource, "").body()).isEqualTo(body);
    assertThat(send("GET", missing, "").statusCode()).isEqualTo(404);
  }

  @Test
  void acknowledgementAndAbsoluteTriggerDateFiltersUseWireCalendarValues() throws Exception {
    String calendar = create("alarm-date-filter", "VEVENT");
    String resource = calendar + "absolute.ics";
    String body =
        event("alarm-date", "Alarm")
            .replace(
                "END:VEVENT",
                "BEGIN:VALARM\r\nACTION:DISPLAY\r\nDESCRIPTION:Reminder\r\n"
                    + "TRIGGER;VALUE=DATE-TIME:20261027T093000Z\r\nACKNOWLEDGED:20261027T093100Z\r\n"
                    + "END:VALARM\r\nEND:VEVENT");
    var admitted = send("PUT", resource, body);
    assertThat(admitted.statusCode()).isEqualTo(201);
    String filter =
        "<C:comp-filter name='VEVENT'><C:comp-filter name='VALARM'>"
            + "<C:prop-filter name='__PROPERTY__'><C:time-range start='20261027T090000Z'"
            + " end='20261027T100000Z'/></C:prop-filter></C:comp-filter></C:comp-filter>";
    for (String property : List.of("ACKNOWLEDGED", "TRIGGER")) {
      String request = query(filter.replace("__PROPERTY__", property));
      var match = send("REPORT", calendar, request, "Depth", "1");
      assertThat(match.statusCode()).isEqualTo(207);
      assertThat(principalReportHrefs(match))
          .containsExactly("https://calendar.example/team/dav" + resource);
      var gap = send("REPORT", calendar, request.replace("T090000Z", "T094000Z"), "Depth", "1");
      assertThat(gap.statusCode()).isEqualTo(207);
      assertThat(principalReportHrefs(gap)).isEmpty();
    }
    var invalid =
        send(
            "PUT",
            resource,
            body.replace("ACKNOWLEDGED:20261027T093100Z", "ACKNOWLEDGED:20261027T093100"));
    assertThat(invalid.statusCode()).isEqualTo(403);
    assertThat(send("GET", resource, "").body()).isEqualTo(body);
    assertThat(send("GET", resource, "").headers().firstValue("ETag"))
        .isEqualTo(admitted.headers().firstValue("ETag"));
  }

  @Test
  void reportPreconditionsApplyEvenToEmptyCollections() throws Exception {
    String calendar = create("empty-report-preconditions", "VEVENT");
    String baseline = query("<C:comp-filter name='VEVENT'/>");
    assertThat(send("REPORT", calendar, baseline, "Depth", "1").statusCode()).isEqualTo(207);
    var badType =
        send(
            "REPORT",
            calendar,
            baseline.replace(
                "<C:calendar-data/>", "<C:calendar-data content-type='application/json'/>"),
            "Depth",
            "1");
    assertThat(badType.statusCode()).isEqualTo(403);
    assertThat(
            xml(badType).getElementsByTagNameNS(DavXml.CAL, "supported-calendar-data").getLength())
        .isEqualTo(1);
    var badNesting =
        send(
            "REPORT",
            calendar,
            query("<C:comp-filter name='VTODO'><C:comp-filter name='VEVENT'/></C:comp-filter>"),
            "Depth",
            "1");
    assertThat(badNesting.statusCode()).isEqualTo(403);
    assertThat(xml(badNesting).getElementsByTagNameNS(DavXml.CAL, "valid-filter").getLength())
        .isEqualTo(1);
    var badOrder =
        send(
            "REPORT",
            calendar,
            query(
                "<C:comp-filter name='VEVENT'><C:prop-filter name='SUMMARY'/>"
                    + "<C:time-range start='20261027T000000Z'/></C:comp-filter>"),
            "Depth",
            "1");
    assertThat(badOrder.statusCode()).isEqualTo(403);
    assertThat(DavXml.child(xml(badOrder), DavXml.CAL, "valid-filter")).isNotNull();
    var badProperty =
        send(
            "REPORT",
            calendar,
            query(
                "<C:comp-filter name='VEVENT'><C:prop-filter name='SUMMARY'>"
                    + "<C:time-range start='20261027T000000Z'/></C:prop-filter></C:comp-filter>"),
            "Depth",
            "1");
    assertThat(badProperty.statusCode()).isEqualTo(403);
    assertThat(xml(badProperty).getElementsByTagNameNS(DavXml.CAL, "valid-filter").getLength())
        .isEqualTo(1);
    String multiget =
        "<C:calendar-multiget xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'>"
            + "<D:prop><C:calendar-data version='1.0'/></D:prop>"
            + "<D:href>/team/dav"
            + calendar
            + "missing.ics</D:href></C:calendar-multiget>";
    var badVersion = send("REPORT", calendar, multiget);
    assertThat(badVersion.statusCode()).isEqualTo(403);
    assertThat(
            xml(badVersion)
                .getElementsByTagNameNS(DavXml.CAL, "supported-calendar-data")
                .getLength())
        .isEqualTo(1);
  }

  @Test
  void mkcalendarAndCollectionDeleteRespectCacheAndDepthRules() throws Exception {
    String calendar = home + "strict-collection-methods/";
    var created = send("MKCALENDAR", calendar, "");
    assertThat(created.statusCode()).isEqualTo(201);
    assertThat(created.headers().firstValue("Cache-Control")).hasValue("no-cache");
    var exists = send("MKCALENDAR", calendar, "");
    assertThat(exists.statusCode()).isEqualTo(405);
    assertThat(exists.headers().firstValue("Cache-Control")).hasValue("no-cache");
    String resource = calendar + "item.ics";
    String body = event("depth-delete", "Item");
    assertThat(send("PUT", resource, body).statusCode()).isEqualTo(201);
    for (String depth : List.of("0", "1")) {
      assertThat(send("DELETE", calendar, "", "Depth", depth).statusCode()).isEqualTo(400);
      assertThat(send("GET", resource, "").body()).isEqualTo(body);
    }
    assertThat(send("DELETE", calendar, "", "Depth", "infinity").statusCode()).isEqualTo(204);
    assertThat(send("GET", resource, "").statusCode()).isEqualTo(404);
  }

  @Test
  void nonemptyMkcalendarRequiresRecognizedSetAndPropWithoutCreatingState() throws Exception {
    int index = 0;
    for (String content :
        List.of(
            "",
            "<D:set/>",
            "<D:set><D:prop/></D:set><D:set><D:prop/></D:set>",
            "<D:set><D:prop/><D:prop/></D:set>",
            "<X:ignored><D:set><D:prop/></D:set></X:ignored>")) {
      String path = home + "invalid-mkcalendar-" + index++ + "/";
      int before =
          jdbc.queryForObject(
              "SELECT count(*) FROM collections WHERE owner_id=?", Integer.class, alice);
      var result =
          send(
              "MKCALENDAR",
              path,
              "<C:mkcalendar xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:' xmlns:X='urn:audit'>"
                  + content
                  + "</C:mkcalendar>");
      assertThat(result.statusCode()).isEqualTo(400);
      assertThat(send("GET", path, "").statusCode()).isEqualTo(404);
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM collections WHERE owner_id=?", Integer.class, alice))
          .isEqualTo(before);
    }
    assertThat(send("MKCALENDAR", home + "empty-http-body/", "").statusCode()).isEqualTo(201);
    assertThat(
            send(
                    "MKCALENDAR",
                    home + "valid-empty-prop/",
                    "<C:mkcalendar xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:set><D:prop/></D:set></C:mkcalendar>")
                .statusCode())
        .isEqualTo(201);
  }

  @Test
  void operationSpecificFailureStatusHeadersAndConditionsArePreserved() throws Exception {
    String calendar = create("failure-contracts", "VEVENT");
    for (String target : List.of("/", home, "/principals/" + alice)) {
      var result = send("DELETE", target, "");
      assertThat(result.statusCode()).isEqualTo(405);
      assertThat(result.headers().firstValue("Allow").orElseThrow())
          .contains("GET", "PROPFIND")
          .doesNotContain("DELETE");
      assertThat(xml(result).getElementsByTagNameNS(DavXml.DAV, "need-privileges").getLength())
          .isZero();
    }
    for (String method : List.of("MKCOL", "MKCALENDAR")) {
      var result = send(method, calendar, "");
      assertThat(result.statusCode()).isEqualTo(405);
      assertThat(result.headers().firstValue("Allow").orElseThrow())
          .contains("GET", "PROPFIND", "ACL")
          .doesNotContain("MKCALENDAR");
      if (method.equals("MKCALENDAR"))
        assertThat(
                xml(result).getElementsByTagNameNS(DavXml.DAV, "resource-must-be-null").getLength())
            .isEqualTo(1);
    }
    var forbidden =
        send("PROPFIND", "/calendars/" + bob + "/", propRequest("<D:displayname/>"), "Depth", "0");
    assertThat(forbidden.statusCode()).isEqualTo(403);
    Element privileges =
        (Element) xml(forbidden).getElementsByTagNameNS(DavXml.DAV, "need-privileges").item(0);
    assertThat(DavXml.child(privileges, DavXml.DAV, "resource")).isNotNull();
    String inaccessibleHome = "/team/dav/calendars/" + bob + "/";
    assertThat(
            send(
                    "PROPPATCH",
                    calendar,
                    "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:audit'><D:set><D:prop><X:target><D:href>"
                        + inaccessibleHome
                        + "</D:href></X:target></D:prop></D:set></D:propertyupdate>")
                .statusCode())
        .isEqualTo(207);
    var expanded =
        send(
            "REPORT",
            calendar,
            "<D:expand-property xmlns:D='DAV:'><D:property name='target' namespace='urn:audit'><D:property name='displayname'/></D:property></D:expand-property>",
            "Depth",
            "0");
    assertThat(expanded.statusCode()).isEqualTo(207);
    Element missingPrivileges =
        (Element) xml(expanded).getElementsByTagNameNS(DavXml.DAV, "need-privileges").item(0);
    Element missingResource = DavXml.required(missingPrivileges, DavXml.DAV, "resource");
    assertThat(DavXml.required(missingResource, DavXml.DAV, "href").getTextContent())
        .endsWith(inaccessibleHome);
    assertThat(
            DavXml.child(
                DavXml.required(missingResource, DavXml.DAV, "privilege"), DavXml.DAV, "read"))
        .isNotNull();
    String read = aclGrant(bob, "<D:privilege><D:read/></D:privilege>");
    var count = send("ACL", calendar, aclBody(read.repeat(1001)));
    assertThat(count.statusCode()).isEqualTo(403);
    assertThat(xml(count).getElementsByTagNameNS(DavXml.DAV, "limited-number-of-aces").getLength())
        .isEqualTo(1);
    var invalidPrincipal =
        send("ACL", calendar, aclBody(read.replace(bob.toString(), "not-a-principal-id")));
    assertThat(invalidPrincipal.statusCode()).isEqualTo(403);
    assertThat(DavXml.child(xml(invalidPrincipal), DavXml.DAV, "recognized-principal")).isNotNull();
    var duplicate = send("ACL", calendar, aclBody(read.repeat(2)));
    assertThat(duplicate.statusCode()).isEqualTo(403);
    assertThat(xml(duplicate).getElementsByTagNameNS(DavXml.DAV, "no-ace-conflict").getLength())
        .isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT count(*) FROM collection_members", Integer.class))
        .isZero();
  }

  @Test
  void freeBusyGeneratesOneCompleteValidComponentForEmptyAndOccupiedCalendars() throws Exception {
    String calendar = create("generated-freebusy", "VEVENT");
    String request =
        "<C:free-busy-query xmlns:C='urn:ietf:params:xml:ns:caldav'><C:time-range start='20261027T000000Z' end='20261028T000000Z'/></C:free-busy-query>";
    for (boolean populated : List.of(false, true)) {
      if (populated) send("PUT", calendar + "one.ics", event("generated-freebusy", "One"));
      var response = send("REPORT", calendar, request, "Depth", "1");
      assertThat(response.statusCode()).isEqualTo(200);
      var parsed =
          new net.fortuna.ical4j.data.CalendarBuilder()
              .build(new java.io.StringReader(response.body()));
      assertThat(parsed.validate().hasErrors()).isFalse();
      assertThat(parsed.getComponents()).hasSize(1);
      var busy = parsed.getComponents().getFirst();
      assertThat(busy.getName()).isEqualTo("VFREEBUSY");
      assertThat(busy.getProperties("DTSTAMP")).hasSize(1);
      assertThat(busy.getProperties("UID")).hasSize(1);
      assertThat(busy.getProperties("DTSTART")).hasSize(1);
      assertThat(busy.getProperties("DTEND")).hasSize(1);
      assertThat(busy.getProperty("DTSTAMP").orElseThrow().getValue()).endsWith("Z");
      assertThat(busy.getProperties("FREEBUSY").isEmpty()).isEqualTo(!populated);
      if (populated)
        assertThat(response.body())
            .contains("FREEBUSY;FBTYPE=BUSY:20261027T100000Z/20261027T110000Z");
    }
  }

  @Test
  void freeBusyUsesCollectionTimezoneAndIgnoresOutOfContextRequestTimezone() throws Exception {
    String calendar = create("freebusy-floating-zone", "VEVENT");
    String zone =
        "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Floating timezone test//EN\r\nBEGIN:VTIMEZONE\r\nTZID:Fixed\r\nBEGIN:STANDARD\r\nDTSTART:19700101T000000\r\nTZOFFSETFROM:+0100\r\nTZOFFSETTO:+0100\r\nEND:STANDARD\r\nEND:VTIMEZONE\r\nEND:VCALENDAR\r\n";
    String patch =
        "<D:propertyupdate xmlns:D='DAV:' xmlns:C='urn:ietf:params:xml:ns:caldav'><D:set><D:prop><C:calendar-timezone><![CDATA["
            + zone
            + "]]></C:calendar-timezone></D:prop></D:set></D:propertyupdate>";
    assertThat(send("PROPPATCH", calendar, patch).statusCode()).isEqualTo(207);
    String floating =
        event("freebusy-floating-zone", "Floating")
            .replace("20261027T100000Z", "20261027T100000")
            .replace("20261027T110000Z", "20261027T110000");
    send("PUT", calendar + "floating.ics", floating);
    String report =
        "<C:free-busy-query xmlns:C='urn:ietf:params:xml:ns:caldav'><C:time-range start='20261027T000000Z' end='20261028T000000Z'/></C:free-busy-query>";
    String extra =
        report.replace(
            "</C:free-busy-query>",
            "<C:timezone><![CDATA["
                + zone.replace("+0100", "+0300")
                + "]]></C:timezone></C:free-busy-query>");
    assertThat(send("REPORT", calendar, report, "Depth", "1").body())
        .contains("20261027T090000Z/20261027T100000Z");
    assertThat(send("REPORT", calendar, extra, "Depth", "1").body())
        .contains("20261027T090000Z/20261027T100000Z")
        .doesNotContain("20261027T070000Z");
  }

  @Test
  void namespaceAliasesRetainResourceIdentityAndCurrentSharedAuthorization() throws Exception {
    String calendar = create("alias+calendar", "VEVENT");
    String first = calendar + "a+b-%E9%9B%AA.ics";
    String alias = calendar.replace("+", "%2B") + "a%2Bb-%e9%9b%aa.ics";
    send("PUT", first, event("alias-identity", "Identity"));
    var original = send("GET", first, "");
    var alternate = send("GET", alias, "");
    assertThat(alternate.statusCode()).isEqualTo(200);
    assertThat(alternate.body()).isEqualTo(original.body());
    assertThat(alternate.headers().firstValue("ETag"))
        .isEqualTo(original.headers().firstValue("ETag"));
    assertThat(
            send("ACL", calendar, aclBody(aclGrant(bob, "<D:privilege><D:read/></D:privilege>")))
                .statusCode())
        .isEqualTo(200);
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='alias+calendar'",
            UUID.class,
            alice);
    String shared = "/calendars/" + bob + "/" + id + "/a%2Bb-%E9%9B%AA.ics";
    assertThat(sendAs("GET", shared, "", bobAuth).body()).isEqualTo(original.body());
    var owner = send("PROPFIND", first, propRequest("<D:owner/>"), "Depth", "0");
    var sharedOwner = sendAs("PROPFIND", shared, propRequest("<D:owner/>"), bobAuth, "Depth", "0");
    assertThat(text(sharedOwner, DavXml.DAV, "owner")).isEqualTo(text(owner, DavXml.DAV, "owner"));
    assertThat(sendAs("PUT", shared, event("alias-identity", "Forbidden"), bobAuth).statusCode())
        .isEqualTo(403);
    assertThat(send("ACL", calendar, aclBody("")).statusCode()).isEqualTo(200);
    assertThat(sendAs("GET", shared, "", bobAuth).statusCode()).isIn(403, 404);
    assertThat(sendAs("OPTIONS", shared, "", bobAuth).statusCode()).isIn(403, 404);
  }

  @Test
  void legacyInvalidResourcesRemainRetrievableButCannotBypassValidationThroughCollectionCopy()
      throws Exception {
    String calendar = create("legacy-copy", "VEVENT");
    String invalid = event("legacy-copy", "Legacy").replace("DTSTART:20261027T100000Z\r\n", "");
    UUID id =
        jdbc.queryForObject(
            "SELECT id FROM collections WHERE owner_id=? AND name='legacy-copy'",
            UUID.class,
            alice);
    jdbc.update(
        "INSERT INTO calendar_resources(collection_id,name,uid,content,etag,revision) VALUES(?,?,?,?,?,1)",
        id,
        "legacy.ics",
        "legacy-copy",
        invalid.getBytes(StandardCharsets.UTF_8),
        "\"legacy\"");
    jdbc.update("UPDATE collections SET revision=1 WHERE id=?", id);
    assertThat(send("GET", calendar + "legacy.ics", "").body()).isEqualTo(invalid);
    int before =
        jdbc.queryForObject(
            "SELECT count(*) FROM collections WHERE owner_id=?", Integer.class, alice);
    for (String method : List.of("COPY", "MOVE")) {
      String target = home + "legacy-destination-" + method + "/";
      var result =
          send(method, calendar, "", "Destination", "https://calendar.example/team/dav" + target);
      assertThat(result.statusCode()).isEqualTo(207);
      assertThat(result.body()).contains("valid-calendar-data", "403 Forbidden");
      assertThat(principalReportHrefs(result))
          .containsExactly("https://calendar.example/team/dav" + calendar + "legacy.ics");
      assertThat(send("GET", target, "").statusCode()).isEqualTo(404);
      assertThat(
              jdbc.queryForObject(
                  "SELECT count(*) FROM collections WHERE owner_id=?", Integer.class, alice))
          .isEqualTo(before);
      assertThat(send("GET", calendar + "legacy.ics", "").body()).isEqualTo(invalid);
    }
    assertThat(send("DELETE", calendar + "legacy.ics", "").statusCode()).isEqualTo(204);
  }

  @Test
  void originalFutureTimezoneFixtureProducesValidFreeBusyAndPreservesSourceBytes()
      throws Exception {
    String calendar = create("future-freebusy", "VEVENT");
    String body;
    try (var input = getClass().getResourceAsStream("/calendar/audit/future-zone.ics")) {
      assertThat(input).isNotNull();
      body = new String(input.readAllBytes(), StandardCharsets.UTF_8);
    }
    assertThat(send("PUT", calendar + "future.ics", body).statusCode()).isEqualTo(201);
    String request =
        "<C:free-busy-query xmlns:C='urn:ietf:params:xml:ns:caldav'><C:time-range start='20400401T000000Z' end='20400402T000000Z'/></C:free-busy-query>";
    var response = send("REPORT", calendar, request, "Depth", "1");
    assertThat(response.statusCode()).isEqualTo(200);
    var parsed =
        new net.fortuna.ical4j.data.CalendarBuilder()
            .build(new java.io.StringReader(response.body()));
    assertThat(parsed.validate().hasErrors()).isFalse();
    assertThat(parsed.getComponents()).hasSize(1);
    assertThat(parsed.getComponents().getFirst().getProperties("DTSTAMP")).hasSize(1);
    assertThat(response.body()).contains("20400401T100000Z/20400401T110000Z");
    assertThat(send("GET", calendar + "future.ics", "").body()).isEqualTo(body);
  }

  @Test
  void concurrentPropertyPatchesRetainBothValuesAndCompleteSyncState() throws Exception {
    String calendar = create("property-interleaving", "VEVENT"), path = calendar + "one.ics";
    String content = event("property-interleaving", "One");
    send("PUT", path, content);
    String token = text(send("REPORT", calendar, sync("", 10)), DavXml.DAV, "sync-token");
    var etag = send("GET", path, "").headers().firstValue("ETag").orElseThrow();
    try (var workers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
      var a =
          workers.submit(
              () ->
                  send(
                      "PROPPATCH",
                      path,
                      "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:audit'><D:set><D:prop><X:first>one</X:first></D:prop></D:set></D:propertyupdate>"));
      var b =
          workers.submit(
              () ->
                  send(
                      "PROPPATCH",
                      path,
                      "<D:propertyupdate xmlns:D='DAV:' xmlns:X='urn:audit'><D:set><D:prop><X:second>two</X:second></D:prop></D:set></D:propertyupdate>"));
      assertThat(a.get().statusCode()).isEqualTo(207);
      assertThat(b.get().statusCode()).isEqualTo(207);
    }
    var properties =
        send(
            "PROPFIND",
            path,
            propRequest("<X:first xmlns:X='urn:audit'/><X:second xmlns:X='urn:audit'/>"),
            "Depth",
            "0");
    assertThat(propertyStatus(properties, "urn:audit", "first")).isEqualTo(200);
    assertThat(propertyStatus(properties, "urn:audit", "second")).isEqualTo(200);
    assertThat(text(properties, "urn:audit", "first")).isEqualTo("one");
    assertThat(text(properties, "urn:audit", "second")).isEqualTo("two");
    String request =
        sync(token, 10)
            .replace(
                "<D:getetag/>",
                "<D:getetag/><X:first xmlns:X='urn:audit'/><X:second xmlns:X='urn:audit'/>");
    var changes = send("REPORT", calendar, request);
    assertThat(principalReportHrefs(changes))
        .containsExactly("https://calendar.example/team/dav" + path);
    assertThat(text(changes, "urn:audit", "first")).isEqualTo("one");
    assertThat(text(changes, "urn:audit", "second")).isEqualTo("two");
    var original = send("GET", path, "");
    assertThat(original.body()).isEqualTo(content);
    assertThat(original.headers().firstValue("ETag").orElseThrow()).isEqualTo(etag);
  }

  @Test
  void oversizedCalendarPutReportsAdvertisedSizePreconditionWithoutChangingState()
      throws Exception {
    String calendar = create("size-precondition", "VEVENT"), path = calendar + "one.ics";
    String content = event("size-precondition", "Original");
    var created = send("PUT", path, content);
    var maximum = send("PROPFIND", calendar, propRequest("<C:max-resource-size/>"), "Depth", "0");
    assertThat(text(maximum, DavXml.CAL, "max-resource-size"))
        .isEqualTo(Integer.toString(org.busystack.caldav.calendar.CalendarContent.MAX_BYTES));
    String template =
        event("size-at-limit", "At limit").replace("END:VEVENT\r\n", "X-BULK:\r\nEND:VEVENT\r\n");
    String atLimit =
        template.replace(
            "X-BULK:\r\n",
            "X-BULK:"
                + "a"
                    .repeat(
                        org.busystack.caldav.calendar.CalendarContent.MAX_BYTES
                            - template.getBytes(StandardCharsets.UTF_8).length)
                + "\r\n");
    assertThat(atLimit.getBytes(StandardCharsets.UTF_8))
        .hasSize(org.busystack.caldav.calendar.CalendarContent.MAX_BYTES);
    assertThat(
            send("PUT", calendar + "limit.ics", atLimit, "Content-Type", "text/calendar")
                .statusCode())
        .isEqualTo(201);
    assertThat(send("GET", calendar + "limit.ics", "").body()).isEqualTo(atLimit);
    assertThat(
            send(
                    "PUT",
                    calendar + "limit.ics",
                    atLimit.replace("X-BULK:a", "X-BULK:"),
                    "Content-Type",
                    "text/calendar")
                .statusCode())
        .isEqualTo(204);
    String before =
        text(
            send("PROPFIND", calendar, propRequest("<D:sync-token/>"), "Depth", "0"),
            DavXml.DAV,
            "sync-token");
    for (String target : List.of(path, calendar + "missing.ics")) {
      var response =
          send(
              "PUT",
              target,
              "x".repeat(org.busystack.caldav.calendar.CalendarContent.MAX_BYTES + 1),
              "Content-Type",
              "text/calendar");
      assertThat(response.statusCode()).isEqualTo(403);
      assertThat(xml(response).getElementsByTagNameNS(DavXml.CAL, "max-resource-size").getLength())
          .isEqualTo(1);
    }
    assertThat(send("GET", path, "").body()).isEqualTo(content);
    assertThat(send("GET", path, "").headers().firstValue("ETag"))
        .isEqualTo(created.headers().firstValue("ETag"));
    assertThat(send("GET", calendar + "missing.ics", "").statusCode()).isEqualTo(404);
    assertThat(
            text(
                send("PROPFIND", calendar, propRequest("<D:sync-token/>"), "Depth", "0"),
                DavXml.DAV,
                "sync-token"))
        .isEqualTo(before);
  }

  @Test
  void semanticListTextQueriesReturnCorrectHrefsOverHttpForEscapesAndCollations() throws Exception {
    String calendar = create("semantic-text-http", "VEVENT");
    String original;
    String originalQuery;
    try (var input = getClass().getResourceAsStream("/calendar/audit/valid-text-list.ics");
        var request = getClass().getResourceAsStream("/calendar/audit/categories-query.xml")) {
      assertThat(input).isNotNull();
      assertThat(request).isNotNull();
      original = new String(input.readAllBytes(), StandardCharsets.UTF_8);
      originalQuery = new String(request.readAllBytes(), StandardCharsets.UTF_8);
    }
    String originalPath = calendar + "original.ics";
    assertThat(send("PUT", originalPath, original, "Content-Type", "text/calendar").statusCode())
        .isEqualTo(201);
    assertThat(send("GET", originalPath, "").body()).isEqualTo(original);
    var originalResult = send("REPORT", calendar, originalQuery, "Depth", "1");
    assertThat(originalResult.statusCode()).isEqualTo(207);
    assertThat(principalReportHrefs(originalResult))
        .containsExactly("https://calendar.example/team/dav" + originalPath);

    // Add typed-value neighbors after checking the original counterexample unchanged.
    // Columns are resource name, iCalendar encoded TEXT, and decoded semantic TEXT.
    String[][] cases = {
      {"original", "alpha\\;beta", "alpha;beta"},
      {"comma", "alpha\\,beta", "alpha,beta"},
      {"backslash", "alpha\\\\beta", "alpha\\beta"},
      {"newline", "alpha\\nbeta", "alpha\nbeta"}
    };
    java.util.Set<String> all = new java.util.HashSet<>();
    for (String[] value : cases) {
      String resource = calendar + value[0] + ".ics";
      String body =
          original
              .replace("UID:valid-text-list", "UID:semantic-http-" + value[0])
              .replace("CATEGORIES:alpha\\;beta,other", "CATEGORIES:" + value[1] + ",other")
              .replace(
                  "END:VEVENT\r\n",
                  "RESOURCES:" + value[1] + ",other\r\nSUMMARY:" + value[1] + "\r\nEND:VEVENT\r\n");
      // The original resource's UID remains immutable during its corrective replacement.
      if (value[0].equals("original"))
        body = body.replace("UID:semantic-http-original", "UID:valid-text-list");
      assertThat(send("PUT", resource, body, "Content-Type", "text/calendar").statusCode())
          .isEqualTo(value[0].equals("original") ? 204 : 201);
      assertThat(send("GET", resource, "").body()).isEqualTo(body);
      all.add("https://calendar.example/team/dav" + resource);
    }
    String repeatedPath = calendar + "repeated.ics";
    String repeated =
        original
            .replace("UID:valid-text-list", "UID:semantic-http-repeated")
            .replace(
                "CATEGORIES:alpha\\;beta,other",
                "CATEGORIES:RepeatedFirst\r\nCATEGORIES:RepeatedSecond")
            .replace(
                "END:VEVENT\r\n",
                "RESOURCES:RepeatedFirst\r\nRESOURCES:RepeatedSecond\r\nSUMMARY:RepeatedSummary\r\nEND:VEVENT\r\n");
    assertThat(send("PUT", repeatedPath, repeated, "Content-Type", "text/calendar").statusCode())
        .isEqualTo(201);
    assertThat(send("GET", repeatedPath, "").body()).isEqualTo(repeated);
    String repeatedHref = "https://calendar.example/team/dav" + repeatedPath;
    all.add(repeatedHref);

    for (String property : List.of("CATEGORIES", "RESOURCES", "SUMMARY")) {
      for (String collation : List.of("i;octet", "i;ascii-casemap")) {
        for (String[] value : cases) {
          String expected = "https://calendar.example/team/dav" + calendar + value[0] + ".ics";
          var positive =
              send(
                  "REPORT",
                  calendar,
                  semanticTextQuery(property, value[2], collation, false),
                  "Depth",
                  "1");
          assertThat(positive.statusCode()).isEqualTo(207);
          assertThat(principalReportHrefs(positive)).containsExactly(expected);
          var negative =
              send(
                  "REPORT",
                  calendar,
                  semanticTextQuery(property, value[2], collation, true),
                  "Depth",
                  "1");
          assertThat(negative.statusCode()).isEqualTo(207);
          var otherResources = new java.util.HashSet<>(all);
          otherResources.remove(expected);
          assertThat(principalReportHrefs(negative))
              .containsExactlyInAnyOrderElementsOf(otherResources);
        }
        var caseMatch =
            send(
                "REPORT",
                calendar,
                semanticTextQuery(property, "ALPHA;BETA", collation, false),
                "Depth",
                "1");
        assertThat(caseMatch.statusCode()).isEqualTo(207);
        if (collation.equals("i;ascii-casemap"))
          assertThat(principalReportHrefs(caseMatch))
              .containsExactly("https://calendar.example/team/dav" + originalPath);
        else assertThat(principalReportHrefs(caseMatch)).isEmpty();
        if (!property.equals("SUMMARY")) {
          for (String value : List.of("RepeatedFirst", "RepeatedSecond")) {
            var instance =
                send(
                    "REPORT",
                    calendar,
                    semanticTextQuery(property, value, collation, false),
                    "Depth",
                    "1");
            assertThat(instance.statusCode()).isEqualTo(207);
            assertThat(principalReportHrefs(instance)).containsExactly(repeatedHref);
          }
        }
      }
    }
  }

  @Test
  void reportsRestoreFoldedUtf8CharactersWithoutChangingAuthoritativeBytes() throws Exception {
    String calendar = create("split-utf8", "VEVENT"), path = calendar + "folded.ics";
    String summary = "before€ middle🙂after", original = event("split-utf8", summary);
    String[] parts = original.split("€|🙂", -1);
    byte[] euro = "€".getBytes(StandardCharsets.UTF_8);
    byte[] smile = "🙂".getBytes(StandardCharsets.UTF_8);
    var folded = new java.io.ByteArrayOutputStream();
    folded.writeBytes(parts[0].getBytes(StandardCharsets.UTF_8));
    folded.write(euro, 0, 1);
    folded.writeBytes("\r\n ".getBytes(StandardCharsets.US_ASCII));
    folded.write(euro, 1, euro.length - 1);
    folded.writeBytes(parts[1].getBytes(StandardCharsets.UTF_8));
    folded.write(smile, 0, 2);
    folded.writeBytes("\r\n\t".getBytes(StandardCharsets.US_ASCII));
    folded.write(smile, 2, smile.length - 2);
    folded.writeBytes(parts[2].getBytes(StandardCharsets.UTF_8));
    byte[] raw = folded.toByteArray();
    var put =
        http.send(
            request(path, aliceAuth)
                .header("Content-Type", "text/calendar; charset=utf-8")
                .header("If-None-Match", "*")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(raw))
                .build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    assertThat(put.statusCode()).isEqualTo(201);
    String etag = put.headers().firstValue("ETag").orElseThrow();
    var before =
        http.send(request(path, aliceAuth).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    assertThat(before.statusCode()).isEqualTo(200);
    assertThat(before.body()).isEqualTo(raw);
    assertThat(before.headers().firstValue("ETag")).hasValue(etag);
    String href = "https://calendar.example/team/dav" + path;
    String multiget =
        "<C:calendar-multiget xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:prop><D:getetag/><C:calendar-data/></D:prop><D:href>"
            + href
            + "</D:href></C:calendar-multiget>";
    String synchronization =
        sync("", 10)
            .replace(
                "<D:getetag/>",
                "<D:getetag/><C:calendar-data xmlns:C='urn:ietf:params:xml:ns:caldav'/>");
    var queried =
        send(
            "REPORT",
            calendar,
            semanticTextQuery("SUMMARY", "€ middle🙂", "i;octet", false),
            "Depth",
            "1");
    var fetched = send("REPORT", calendar, multiget);
    var synchronizedData = send("REPORT", calendar, synchronization, "Depth", "0");
    for (var report : List.of(queried, fetched, synchronizedData)) {
      assertThat(report.statusCode()).isEqualTo(207);
      assertThat(principalReportHrefs(report)).containsExactly(href);
      assertThat(text(report, DavXml.DAV, "getetag")).isEqualTo(etag);
      String content = text(report, DavXml.CAL, "calendar-data");
      assertThat(content).isEqualTo(original).doesNotContain("\uFFFD");
      var parsed =
          org.busystack.caldav.calendar.CalendarContent.parse(
              content.getBytes(StandardCharsets.UTF_8), "VEVENT");
      var event = parsed.calendar().getComponents().getFirst();
      assertThat(event.getRequiredProperty(net.fortuna.ical4j.model.Property.SUMMARY).getValue())
          .isEqualTo(summary);
      assertThat(event.getRequiredProperty("X-CLIENT-PROPERTY").getValue())
          .isEqualTo("preserve me");
    }
    String selected =
        "<C:calendar-data><C:comp name='VCALENDAR'><C:comp name='VEVENT'><C:prop name='SUMMARY'/></C:comp></C:comp></C:calendar-data>";
    var projected = send("REPORT", calendar, multiget.replace("<C:calendar-data/>", selected));
    assertThat(projected.statusCode()).isEqualTo(207);
    assertThat(principalReportHrefs(projected)).containsExactly(href);
    assertThat(text(projected, DavXml.CAL, "calendar-data"))
        .contains("SUMMARY:" + summary)
        .doesNotContain("\uFFFD", "UID:", "DTSTART:", "X-CLIENT-PROPERTY");
    var after =
        http.send(request(path, aliceAuth).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    assertThat(after.statusCode()).isEqualTo(200);
    assertThat(after.body()).isEqualTo(raw);
    assertThat(after.headers().firstValue("ETag")).hasValue(etag);
  }

  private String semanticTextQuery(
      String property, String value, String collation, boolean negate) {
    String text = value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    return query(
        "<C:comp-filter name='VEVENT'><C:prop-filter name='"
            + property
            + "'><C:text-match collation='"
            + collation
            + "' negate-condition='"
            + (negate ? "yes" : "no")
            + "'>"
            + text
            + "</C:text-match></C:prop-filter></C:comp-filter>");
  }

  private static String capturedObservanceFixture(String zone) throws Exception {
    try (var input =
        DavHttpIT.class.getResourceAsStream(
            "/calendar/observance-until/thunderbird159-" + zone + ".ics")) {
      return new String(
          java.util.Objects.requireNonNull(input).readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void repairedPutOmitsValidatorsButAllReadPathsUseCorrectedAuthoritativeBytes() throws Exception {
    for (String zone : List.of("vancouver", "berlin")) {
      String calendar = create("observance-http-" + zone, "VEVENT"), path = calendar + "client.ics";
      String input = capturedObservanceFixture(zone);
      String before = currentCollectionToken(calendar);
      var put = send("PUT", path, input, "Content-Type", "text/calendar", "If-None-Match", "*");
      assertThat(put.statusCode()).isEqualTo(201);
      assertThat(put.headers().firstValue("ETag")).isEmpty();
      assertThat(put.headers().firstValue("Last-Modified")).isEmpty();
      var get = send("GET", path, "");
      String stored = get.body(), etag = get.headers().firstValue("ETag").orElseThrow();
      assertThat(stored).isNotEqualTo(input);
      assertThat(etag).startsWith("\"").doesNotStartWith("W/");
      org.busystack.caldav.calendar.CalendarContent.parse(
          stored.getBytes(StandardCharsets.UTF_8), "VEVENT");
      assertThat(
              text(
                  send("PROPFIND", path, propRequest("<D:getetag/>"), "Depth", "0"),
                  DavXml.DAV,
                  "getetag"))
          .isEqualTo(etag);
      String multiget =
          "<C:calendar-multiget xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:prop><C:calendar-data/><D:getetag/></D:prop><D:href>https://calendar.example/team/dav"
              + path
              + "</D:href></C:calendar-multiget>";
      var multi = send("REPORT", calendar, multiget);
      assertThat(multi.statusCode()).isEqualTo(207);
      assertThat(text(multi, DavXml.CAL, "calendar-data")).isEqualTo(stored);
      var sync =
          send(
              "REPORT",
              calendar,
              sync(before, 10)
                  .replace(
                      "<D:getetag/>",
                      "<D:getetag/><C:calendar-data xmlns:C='urn:ietf:params:xml:ns:caldav'/>"),
              "Depth",
              "0");
      assertThat(sync.statusCode()).isEqualTo(207);
      assertThat(text(sync, DavXml.CAL, "calendar-data")).isEqualTo(stored);
      // These instants follow the captured rules: Vancouver's last 2026 onset leaves UTC-07;
      // Berlin's winter 2026 offset is UTC+01. No host future-DST assumption is involved.
      String start = zone.equals("vancouver") ? "20261109T170000Z" : "20261109T090000Z";
      String end = zone.equals("vancouver") ? "20261109T180000Z" : "20261109T100000Z";
      String filter =
          "<C:comp-filter name='VEVENT'><C:time-range start='"
              + start
              + "' end='"
              + end
              + "'/></C:comp-filter>";
      var query =
          send(
              "REPORT",
              calendar,
              query(filter)
                  .replace(
                      "<C:calendar-data/>",
                      "<C:calendar-data><C:expand start='20261109T000000Z' end='20261110T000000Z'/></C:calendar-data>"),
              "Depth",
              "1");
      assertThat(query.statusCode()).isEqualTo(207);
      assertThat(principalReportHrefs(query))
          .containsExactly("https://calendar.example/team/dav" + path);
      assertThat(text(query, DavXml.CAL, "calendar-data"))
          .contains("DTSTART:" + start, "DTEND:" + end);
      var busy =
          send(
              "REPORT",
              calendar,
              "<C:free-busy-query xmlns:C='urn:ietf:params:xml:ns:caldav'><C:time-range start='20261109T000000Z' end='20261110T000000Z'/></C:free-busy-query>",
              "Depth",
              "1");
      assertThat(busy.statusCode()).isEqualTo(200);
      assertThat(busy.body()).contains(start + "/" + end);
      // Transformation is relative to this request, including repeated original submissions.
      var repeated = send("PUT", path, input, "If-Match", etag);
      assertThat(repeated.statusCode()).isEqualTo(204);
      assertThat(repeated.headers().firstValue("ETag")).isEmpty();
      assertThat(repeated.headers().firstValue("Last-Modified")).isEmpty();
      assertThat(send("GET", path, "").body()).isEqualTo(stored);
      assertThat(send("GET", path, "").headers().firstValue("ETag")).contains(etag);
      var valid = send("PUT", path, stored, "If-Match", etag);
      assertThat(valid.statusCode()).isEqualTo(204);
      assertThat(valid.headers().firstValue("ETag")).contains(etag);
      String edited =
          stored
              .replace("T100000\r\nDTEND", "T120000\r\nDTEND")
              .replace("T110000\r\nTRANSP", "T130000\r\nTRANSP");
      assertThat(send("PUT", path, edited, "If-Match", etag).statusCode()).isEqualTo(204);
      assertThat(send("GET", path, "").body()).isEqualTo(edited);
    }
  }

  @Test
  void repairFailuresConflictsAndConcurrentWritesPreserveAtomicHistoryAndSync() throws Exception {
    String calendar = create("observance-atomic", "VEVENT"), path = calendar + "one.ics";
    String original = capturedObservanceFixture("vancouver");
    var accepted = send("PUT", path, original);
    assertThat(accepted.statusCode()).isEqualTo(201);
    var stored = send("GET", path, "");
    String etag = stored.headers().firstValue("ETag").orElseThrow();
    UUID collection =
        jdbc.queryForObject(
            "SELECT collection_id FROM dav_bindings WHERE home_id=? AND path=?",
            UUID.class,
            alice,
            "observance-atomic");
    var state = admissionHistoryState(collection);
    String token = currentCollectionToken(calendar);
    for (String invalid :
        List.of(
            original.replace(
                "TZOFFSETFROM:-080000", "TZOFFSETFROM:-080000\r\nTZOFFSETFROM:-070000"),
            original.replace("UNTIL=19610924T020000", "UNTIL=19610931T020000"),
            original.replace("BYDAY=-1SU", "BYDAY=0SU"),
            original.replace("FREQ=YEARLY", "FREQ=YEARLY;COUNT=1"),
            original.replace("FREQ=YEARLY", "FREQ=YEARLY;FREQ=YEARLY"),
            original.replaceFirst("BEGIN:VCALENDAR", "XBEGIN:VCALENDAR"),
            original.replace("DTEND;TZID=America/Vancouver:20261109T110000", "DURATION:P1W2D"))) {
      for (String target : List.of(path, calendar + "rejected.ics")) {
        var rejected = send("PUT", target, invalid, "If-Match", target.equals(path) ? etag : "*");
        assertThat(rejected.statusCode()).isEqualTo(403);
        assertThat(
                xml(rejected).getElementsByTagNameNS(DavXml.CAL, "valid-calendar-data").getLength())
            .isEqualTo(1);
        assertThat(admissionHistoryState(collection)).isEqualTo(state);
        assertThat(currentCollectionToken(calendar)).isEqualTo(token);
        assertThat(send("GET", path, "").body()).isEqualTo(stored.body());
        assertThat(send("GET", path, "").headers().firstValue("ETag")).contains(etag);
        assertThat(send("GET", calendar + "rejected.ics", "").statusCode()).isEqualTo(404);
      }
    }
    assertThat(send("PUT", path, original, "If-Match", "\"stale\"").statusCode()).isEqualTo(412);
    assertThat(send("PUT", path, original, "If-None-Match", "*").statusCode()).isEqualTo(412);
    assertThat(send("PUT", calendar + "duplicate.ics", original, "If-None-Match", "*").statusCode())
        .isEqualTo(403);
    assertThat(admissionHistoryState(collection)).isEqualTo(state);
    assertThat(currentCollectionToken(calendar)).isEqualTo(token);
    try (var workers = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var first =
          workers.submit(
              () ->
                  send(
                      "PUT",
                      path,
                      original.replace("SUMMARY:TB159", "SUMMARY:First TB159"),
                      "If-Match",
                      etag));
      var second =
          workers.submit(
              () ->
                  send(
                      "PUT",
                      path,
                      original.replace("SUMMARY:TB159", "SUMMARY:Second TB159"),
                      "If-Match",
                      etag));
      assertThat(List.of(first.get().statusCode(), second.get().statusCode()))
          .containsExactlyInAnyOrder(204, 412);
    }
    assertThat(((Number) admissionHistoryState(collection).get("revision")).longValue())
        .isEqualTo(((Number) state.get("revision")).longValue() + 1);
  }

  @Test
  void aclHierarchyAndCapabilitiesMatchAllEightDavResourceKinds() throws Exception {
    String calendar = create("tree", "VEVENT");
    String item = calendar + "one.ics", folder = home + "tree-folder/";
    String principal = "/principals/" + alice + "/";
    assertThat(send("PUT", item, event("share-tree", "One")).statusCode()).isEqualTo(201);
    assertThat(send("MKCOL", folder, "").statusCode()).isEqualTo(201);
    String properties =
        propRequest(
            "<D:owner/><D:group/><D:acl/><D:acl-restrictions/><D:inherited-acl-set/><D:principal-collection-set/><D:supported-privilege-set/><D:current-user-privilege-set/><D:supported-report-set/>");
    for (String path :
        List.of("/", "/calendars/", "/principals/", principal, home, folder, calendar, item)) {
      var response = send("PROPFIND", path, properties, "Depth", "0");
      assertThat(response.statusCode()).isEqualTo(207);
      for (String local :
          List.of(
              "owner",
              "group",
              "acl",
              "acl-restrictions",
              "inherited-acl-set",
              "principal-collection-set",
              "supported-privilege-set",
              "current-user-privilege-set",
              "supported-report-set"))
        assertThat(propertyStatus(response, "DAV:", local)).as("%s %s", path, local).isEqualTo(200);
      DavPrivilegeAssertions.check(
          xml(response),
          path.startsWith(home),
          path.equals(principal),
          path.equals(calendar),
          "OWNER");
      var options = send("OPTIONS", path, "");
      var tokens = List.of(options.headers().firstValue("DAV").orElseThrow().split(", *"));
      assertThat(tokens)
          .contains("1", "3", "calendar-access", "access-control")
          .doesNotContain("2");
      assertThat(tokens.contains("sync-collection")).as(path).isEqualTo(path.equals(calendar));
      assertThat(xml(response).getElementsByTagNameNS("DAV:", "sync-collection").getLength())
          .isEqualTo(path.equals(calendar) ? 1 : 0);
      assertThat(
              List.of(options.headers().firstValue("Allow").orElseThrow().split(", *"))
                  .contains("ACL"))
          .isEqualTo(path.equals(calendar));
    }
    String admin = groupAdministrator().getName();
    String adminAuth =
        basic(
            admin,
            accounts
                .issueDavCredential(
                    accounts.find(admin).id(), "admin", Instant.now().plusSeconds(300))
                .secret());
    for (String method : List.of("OPTIONS", "GET", "PROPFIND"))
      assertThat(sendAs(method, item, "", adminAuth).statusCode()).isEqualTo(403);
    assertThat(sendAs("ACL", calendar, acl("READ"), adminAuth).statusCode()).isEqualTo(403);
    assertThat(send("ACL", calendar, acl("WRITE")).statusCode()).isEqualTo(200);
    String shared = "/calendars/" + bob + "/" + datedCollection("tree") + "/";
    for (String permission : List.of("WRITE", "READ")) {
      assertThat(send("ACL", calendar, acl(permission)).statusCode()).isEqualTo(200);
      for (String path : List.of(shared, shared + "one.ics")) {
        var response = sendAs("PROPFIND", path, properties, bobAuth, "Depth", "0");
        DavPrivilegeAssertions.check(xml(response), true, false, path.equals(shared), permission);
        assertThat(propertyStatus(response, "DAV:", "acl")).isEqualTo(403);
      }
      assertThat(sendAs("ACL", shared, aclBody(""), bobAuth).statusCode()).isEqualTo(403);
      assertThat(
              sendAs("PUT", shared + "one.ics", event("share-tree", permission), bobAuth)
                  .statusCode())
          .isEqualTo(permission.equals("WRITE") ? 204 : 403);
    }
    assertThat(send("GET", item, "").body()).isEqualTo(event("share-tree", "WRITE"));
  }

  @Test
  void expandEveryHrefEvenInsideAcesAndKeepRequestedPropertiesInPlace() throws Exception {
    String calendar = create("tree-expand", "VEVENT");
    assertThat(send("ACL", calendar, acl("WRITE")).statusCode()).isEqualTo(200);
    String request =
        "<D:expand-property xmlns:D='DAV:'><D:property name='acl'><D:property name='displayname'/></D:property><D:property name='acl'><D:property name='principal-URL'/></D:property></D:expand-property>";
    var expanded = send("REPORT", calendar, request);
    assertThat(expanded.statusCode()).isEqualTo(207);
    assertThat(text(expanded, "DAV:", "displayname")).isEqualTo("Bob Tasks");
    assertThat(text(expanded, "DAV:", "principal-URL"))
        .isEqualTo("https://calendar.example/team/dav/principals/" + bob + "/");
    var aces = xml(expanded).getElementsByTagNameNS("DAV:", "ace");
    assertThat(aces.getLength()).isEqualTo(2);
    var recipient = DavXml.required((Element) aces.item(1), "DAV:", "principal");
    assertThat(DavXml.child(recipient, "DAV:", "href")).isNull();
    assertThat(DavXml.required(recipient, "DAV:", "response")).isNotNull();
    String shared = "/calendars/" + bob + "/" + datedCollection("tree-expand") + "/";
    var redacted = sendAs("REPORT", shared, request, bobAuth);
    assertThat(redacted.statusCode()).isEqualTo(207);
    assertThat(redacted.body())
        .contains("403 Forbidden", "read-acl")
        .doesNotContain("Bob Tasks", "<D:ace>");
  }

  @Test
  void mixedAclAndPrincipalCommandsNeverReplaceGrants() throws Exception {
    String calendar = create("grammar-atomic", "VEVENT");
    assertThat(send("ACL", calendar, acl("WRITE")).statusCode()).isEqualTo(200);
    String original =
        send("PROPFIND", calendar, propRequest("<D:acl/><D:sync-token/>"), "Depth", "0").body();
    for (String tag : List.of("acl", "ace", "principal", "grant", "privilege", "read")) {
      String malformed =
          acl("READ")
              .replaceFirst(
                  "<D:" + tag + "[^>]*>",
                  tag.equals("read") ? "<D:read>invalid</D:read>" : "$0invalid");
      assertThat(send("ACL", calendar, malformed).statusCode()).as(tag).isEqualTo(400);
      assertThat(
              send("PROPFIND", calendar, propRequest("<D:acl/><D:sync-token/>"), "Depth", "0")
                  .body())
          .isEqualTo(original);
    }
    for (String report :
        List.of(
            "<principal-match xmlns='DAV:'>invalid<self/></principal-match>",
            "<principal-property-search xmlns='DAV:'><property-search>invalid<prop><displayname/></prop><match>alice</match></property-search></principal-property-search>",
            "<acl-principal-prop-set xmlns='DAV:'>invalid<prop><displayname/></prop></acl-principal-prop-set>",
            "<expand-property xmlns='DAV:'><property name='acl'>invalid</property></expand-property>"))
      assertThat(send("REPORT", calendar, report).statusCode()).isEqualTo(400);
  }

  @Test
  void recoveredAccountsCannotResumeTheirPreDisableSyncView() throws Exception {
    String calendar = create("recovery-view", "VEVENT");
    for (String n : List.of("a", "b"))
      assertThat(send("PUT", calendar + n + ".ics", event("epoch-" + n, n)).statusCode())
          .isEqualTo(201);
    assertThat(send("ACL", calendar, acl("READ")).statusCode()).isEqualTo(200);
    String shared = "/calendars/" + bob + "/" + datedCollection("recovery-view") + "/";
    var prior =
        List.of(
            text(sendAs("REPORT", shared, sync("", 10), bobAuth), "DAV:", "sync-token"),
            text(sendAs("REPORT", shared, sync("", 1), bobAuth), "DAV:", "sync-token"));
    accounts.disable(bob);
    accounts.recoverOffline("bob", "temporarily recovered with strong randomness");
    String fresh =
        basic(
            "bob",
            accounts.issueDavCredential(bob, "new", Instant.now().plusSeconds(300)).secret());
    assertThat(sendAs("GET", shared + "a.ics", "", bobAuth).statusCode()).isEqualTo(401);
    for (String token : prior) {
      var stale = sendAs("REPORT", shared, sync(token, 10), fresh);
      assertThat(stale.statusCode()).isEqualTo(403);
      assertThat(stale.body()).contains("valid-sync-token").doesNotContain("getetag");
    }
    var restarted = sendAs("REPORT", shared, sync("", 10), fresh);
    assertThat(restarted.statusCode()).isEqualTo(207);
    assertThat(restarted.body()).contains("a.ics", "b.ics");
  }

  @Test
  void orderedSyncFieldsAndOpaqueContinuationValuesAreRequired() throws Exception {
    String calendar = create("sync-order", "VEVENT");
    for (String n : List.of("a", "b"))
      assertThat(send("PUT", calendar + n + ".ics", event("ordered-" + n, n)).statusCode())
          .isEqualTo(201);
    String token = "<D:sync-token></D:sync-token>";
    String level = "<D:sync-level>1</D:sync-level>";
    String limit = "<D:limit><D:nresults>1</D:nresults></D:limit>";
    String prop = "<D:prop><D:getetag/></D:prop>";
    for (String fields :
        List.of(
            level + token + prop,
            token + limit + level + prop,
            token + level + prop + limit,
            token + level + level + prop,
            token + token + level + prop,
            token + level + limit + limit + prop,
            token + level + prop + prop,
            token + level,
            token + prop,
            level + prop,
            "mixed" + token + level + prop,
            token + level + limit.replace("<D:limit>", "<D:limit>mixed") + prop,
            token + level + prop.replace("<D:prop>", "<D:prop>mixed"))) {
      var invalid =
          send(
              "REPORT",
              calendar,
              "<D:sync-collection xmlns:D='DAV:'>" + fields + "</D:sync-collection>");
      assertThat(invalid.statusCode()).as(fields).isEqualTo(400);
    }
    String ext = "<extension xmlns='urn:busy:test'><D:sync-level>2</D:sync-level></extension>";
    var initial =
        send(
            "REPORT",
            calendar,
            sync("", 2).replace(level, ext + "<D:sync-level>infinite</D:sync-level>"));
    assertThat(initial.statusCode()).isEqualTo(207);
    String stable = text(initial, "DAV:", "sync-token");
    String page = text(send("REPORT", calendar, sync("", 1)), "DAV:", "sync-token");
    for (String alias :
        List.of(
            stable.substring(0, stable.lastIndexOf(':') + 1)
                + "0"
                + stable.substring(stable.lastIndexOf(':') + 1),
            page.replace(":page:", ":page:0"))) {
      var invalid = send("REPORT", calendar, sync(alias, 2));
      assertThat(invalid.statusCode()).as(alias).isEqualTo(403);
      assertThat(invalid.body()).contains("valid-sync-token");
    }
    for (String original : List.of(stable, page))
      assertThat(send("REPORT", calendar, sync(original, 2)).statusCode()).isEqualTo(207);
  }

  @Test
  void unsupportedRequestBodiesNeverPerformAnOperation() throws Exception {
    String calendar = create("dav-body", "VEVENT"),
        path = calendar + "one.ics",
        destination = calendar + "two.ics";
    String contents = event("body", "Untouched");
    assertThat(send("PUT", path, contents).statusCode()).isEqualTo(201);
    var before = send("PROPFIND", calendar, propRequest("<D:sync-token/>"), "Depth", "0");
    for (String method : List.of("OPTIONS", "GET", "HEAD", "COPY", "MOVE", "DELETE")) {
      var invalid =
          send(
              method,
              path,
              "<extension/>",
              "Destination",
              "https://calendar.example/team/dav" + destination);
      assertThat(invalid.statusCode()).as(method).isEqualTo(415);
      assertThat(send("GET", path, "").body()).isEqualTo(contents);
      assertThat(send("GET", destination, "").statusCode()).isEqualTo(404);
    }
    var streamed =
        request(path, aliceAuth)
            .method(
                "DELETE",
                HttpRequest.BodyPublishers.ofInputStream(
                    () -> new java.io.ByteArrayInputStream(new byte[] {32})))
            .build();
    assertThat(http.send(streamed, HttpResponse.BodyHandlers.discarding()).statusCode())
        .isEqualTo(415);
    assertThat(send("PROPFIND", calendar, propRequest("<D:sync-token/>"), "Depth", "0").body())
        .isEqualTo(before.body());
    assertThat(send("GET", path, "").body()).isEqualTo(contents);
  }

  @Test
  void permissionChecksPrecedeHttpAndDavConditionsEvenOnSharedResources() throws Exception {
    String calendar = create("dav-conditions", "VEVENT"), path = calendar + "one.ics";
    String contents = event("conditions", "Untouched");
    assertThat(send("PUT", path, contents).statusCode()).isEqualTo(201);
    assertThat(send("ACL", calendar, acl("READ")).statusCode()).isEqualTo(200);
    String shared = "/calendars/" + bob + "/" + datedCollection("dav-conditions") + "/";
    String patch =
        "<propertyupdate xmlns='DAV:'><set><prop><v xmlns='urn:vendor'>changed</v></prop></set></propertyupdate>";
    String stale = "\"never\"";
    for (String key : List.of("If", "If-Match")) {
      String value = key.equals("If") ? "([" + stale + "])" : stale;
      for (String method :
          List.of("GET", "OPTIONS", "PROPFIND", "PROPPATCH", "PUT", "DELETE", "ACL")) {
        String target = method.equals("ACL") ? calendar : path;
        String body =
            switch (method) {
              case "PROPPATCH" -> patch;
              case "PUT" -> contents;
              case "ACL" -> aclBody("");
              default -> "";
            };
        assertThat(sendAs(method, target, body, bobAuth, key, value).statusCode())
            .as("%s %s other home", key, method)
            .isEqualTo(403);
        assertThat(
                sendAs(method, target.replace(calendar, shared), body, bobAuth, key, value)
                    .statusCode())
            .as("%s %s shared", key, method)
            .isEqualTo(java.util.Set.of("GET", "OPTIONS", "PROPFIND").contains(method) ? 412 : 403);
        assertThat(send(method, target, body, key, value).statusCode())
            .as("%s %s owner", key, method)
            .isEqualTo(412);
      }
    }
    assertThat(sendAs("GET", shared + "one.ics", "", bobAuth).body()).isEqualTo(contents);
    assertThat(send("PROPFIND", path, propRequest("<v xmlns='urn:vendor'/>"), "Depth", "0").body())
        .contains("404 Not Found");
  }

  @Test
  void commandMixedTextAndMalformedMediaNeverBecomePropertyValues() throws Exception {
    String calendar = create("dav-xml", "VEVENT"), field = "<v xmlns='urn:vendor'/>";
    String patch =
        "<propertyupdate xmlns='DAV:'><set><prop>" + field + "</prop></set></propertyupdate>";
    for (String tag : List.of("propertyupdate", "set", "prop")) {
      String mixed = patch.replace("</" + tag + ">", "wrong</" + tag + ">");
      assertThat(send("PROPPATCH", calendar, mixed).statusCode()).as(tag).isEqualTo(400);
    }
    String mk =
        "<C:mkcalendar xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'><D:set><D:prop/></D:set>bad</C:mkcalendar>";
    assertThat(send("MKCALENDAR", home + "mixed/", mk).statusCode()).isEqualTo(400);
    assertThat(send("GET", home + "mixed/", "").statusCode()).isEqualTo(404);
    for (String invalid :
        List.of(
            "bad<propname/>",
            "<propname>bad</propname>",
            "<allprop>bad</allprop>",
            "<allprop/><include><displayname>bad</displayname></include>"))
      assertThat(
              send(
                      "PROPFIND",
                      calendar,
                      "<propfind xmlns='DAV:'>" + invalid + "</propfind>",
                      "Depth",
                      "0")
                  .statusCode())
          .as(invalid)
          .isEqualTo(400);
    for (String invalid : List.of("text/plain", "application/xml;charset=X-busystack-unknown")) {
      assertThat(send("PROPPATCH", calendar, patch, "Content-Type", invalid).statusCode())
          .as(invalid)
          .isEqualTo(415);
      assertThat(send("PROPFIND", calendar, propRequest(field), "Depth", "0").body())
          .contains("404 Not Found");
    }
    // An internal UTF-8 declaration contradicting a UTF-16 BOM is malformed XML.
    var inconsistent =
        request(calendar, aliceAuth)
            .header("Content-Type", "application/xml; charset=us-ascii")
            .method(
                "PROPPATCH",
                HttpRequest.BodyPublishers.ofByteArray(
                    ("<?xml version='1.0' encoding='UTF-8'?>" + patch)
                        .getBytes(StandardCharsets.UTF_16)))
            .build();
    assertThat(http.send(inconsistent, HttpResponse.BodyHandlers.discarding()).statusCode())
        .isEqualTo(400);
    assertThat(send("PROPFIND", calendar, propRequest(field), "Depth", "0").body())
        .contains("404 Not Found");
    for (var charset : List.of(StandardCharsets.UTF_16, StandardCharsets.ISO_8859_1)) {
      // BOM has precedence over the HTTP charset. With no BOM the HTTP charset
      // has precedence over the in-band declaration.
      String declaration = charset.equals(StandardCharsets.UTF_16) ? "UTF-16" : "UTF-8";
      byte[] bytes =
          ("<?xml version='1.0' encoding='"
                  + declaration
                  + "'?>"
                  + patch.replace(field, "<v xmlns='urn:vendor'>café</v>"))
              .getBytes(charset);
      String media =
          charset.equals(StandardCharsets.UTF_16)
              ? "application/xml; charset=us-ascii"
              : "text/xml; charset=iso-8859-1";
      var valid =
          request(calendar, aliceAuth)
              .header("Content-Type", media)
              .method("PROPPATCH", HttpRequest.BodyPublishers.ofByteArray(bytes))
              .build();
      assertThat(http.send(valid, HttpResponse.BodyHandlers.discarding()).statusCode())
          .as(media)
          .isEqualTo(207);
      assertThat(
              text(send("PROPFIND", calendar, propRequest(field), "Depth", "0"), "urn:vendor", "v"))
          .isEqualTo("café");
    }
  }

  @Test
  void invalidTypedDataDoesNotAffectTheAuthoritativeCalendarOrShares() throws Exception {
    String calendar = create("grammar-storage", "VEVENT"), member = calendar + "one.ics";
    String original = event("unchanged", "Original");
    UUID id = datedCollection("grammar-storage");
    assertThat(send("PUT", member, original).statusCode()).isEqualTo(201);
    assertThat(send("ACL", calendar, acl("READ")).statusCode()).isEqualTo(200);
    String shared = "/calendars/" + bob + "/" + id + "/one.ics";
    String properties = propRequest("<D:acl/><D:sync-token/>");
    var before = send("PROPFIND", calendar, properties, "Depth", "0");
    var state = admissionHistoryState(id);
    String etag = send("GET", member, "").headers().firstValue("ETag").orElseThrow();
    for (String bad :
        List.of(
            "DUE:20270101T110000Z",
            "X-START;VALUE=DATE:20250229",
            "X-CONTENT;VALUE=BINARY:AA==",
            "TZNAME:wrong context",
            "LINK;VALUE=URI:https://example.invalid",
            "BEGIN:PARTICIPANT\r\nUID:person\r\nEND:PARTICIPANT")) {
      String invalid = original.replace("END:VEVENT", bad + "\r\nEND:VEVENT");
      for (String path : List.of(member, calendar + "new.ics")) {
        var rejected =
            send(
                "PUT",
                path,
                invalid,
                path.equals(member) ? "If-Match" : "If-None-Match",
                path.equals(member) ? etag : "*");
        assertThat(rejected.statusCode()).as(bad).isEqualTo(403);
        assertThat(rejected.body()).as(bad).contains("valid-calendar-data");
        assertThat(admissionHistoryState(id)).isEqualTo(state);
        assertThat(send("PROPFIND", calendar, properties, "Depth", "0").body())
            .isEqualTo(before.body());
        var current = sendAs("GET", shared, "", bobAuth);
        assertThat(current.body()).isEqualTo(original);
        assertThat(current.headers().firstValue("ETag")).contains(etag);
        assertThat(send("GET", calendar + "new.ics", "").statusCode()).isEqualTo(404);
      }
    }
  }

  @Test
  void allGetRepresentationsExposeMatchingLengthAndMediaProperties() throws Exception {
    String calendar = create("metadata-size", "VEVENT"), path = calendar + "one.ics";
    assertThat(send("PUT", path, event("meta", "été ⛅")).statusCode()).isEqualTo(201);
    assertThat(send("MKCOL", home + "新/", "").statusCode()).isEqualTo(201);
    for (String current :
        List.of(
            "/",
            "/principals/",
            "/principals/" + alice + "/",
            "/calendars/",
            home,
            home + "新/",
            calendar,
            path)) {
      var get = send("GET", current, "");
      assertThat(get.statusCode()).as(current).isEqualTo(200);
      var head = send("HEAD", current, "");
      assertThat(head.body()).isEmpty();
      var prop =
          send(
              "PROPFIND",
              current,
              propRequest("<D:getcontentlength/><D:getcontenttype/>"),
              "Depth",
              "0");
      var all = send("PROPFIND", current, "", "Depth", "0");
      var names =
          send("PROPFIND", current, "<propfind xmlns='DAV:'><propname/></propfind>", "Depth", "0");
      for (String field : List.of("Content-Length", "Content-Type")) {
        String key = field.equals("Content-Length") ? "getcontentlength" : "getcontenttype";
        String header = get.headers().firstValue(field).orElseThrow();
        assertThat(head.headers().firstValue(field)).contains(header);
        if (field.equals("Content-Length"))
          assertThat(Integer.parseInt(header))
              .isEqualTo(get.body().getBytes(StandardCharsets.UTF_8).length);
        assertThat(text(prop, "DAV:", key)).as(current).isEqualTo(header);
        assertThat(text(all, "DAV:", key)).as(current).isEqualTo(header);
        assertThat(propertyStatus(names, "DAV:", key)).as(current).isEqualTo(200);
      }
    }
  }

  @Test
  void partialPutNeverReplacesContentOrCreatesAnIncompleteResource() throws Exception {
    String calendar = create("partial-put", "VEVENT"), path = calendar + "one.ics";
    String before = event("partial", "Before");
    assertThat(send("PUT", path, before).statusCode()).isEqualTo(201);
    var history = admissionHistoryState(datedCollection("partial-put"));
    for (String target : List.of(path, calendar + "new.ics")) {
      var attempt = send("PUT", target, event("partial", "After"), "Content-Range", "bytes 0-2/10");
      assertThat(attempt.statusCode()).isEqualTo(400);
      assertThat(send("GET", path, "").body()).isEqualTo(before);
      assertThat(send("GET", calendar + "new.ics", "").statusCode()).isEqualTo(404);
      assertThat(admissionHistoryState(datedCollection("partial-put"))).isEqualTo(history);
    }
  }

  @Test
  void pathFormHeadersAndCollectionConditionsObserveOnlyPublicValidators() throws Exception {
    String calendar = create("class-three", "VEVENT"), path = calendar + "one.ics";
    var put = send("PUT", path, event("three", "Initial"));
    String etag = put.headers().firstValue("ETag").orElseThrow();
    String state =
        jdbc.queryForObject(
            "SELECT '\"collection-'||generation||'-'||revision||'\"' FROM collections WHERE id=?",
            String.class,
            datedCollection("class-three"));
    for (String method : List.of("DELETE", "COPY", "MOVE")) {
      String destination = "/team/dav" + home + "target/";
      var denied = send(method, calendar, "", "Destination", destination, "If-Match", state);
      assertThat(denied.statusCode()).as(method).isEqualTo(412);
      assertThat(send("GET", path, "").statusCode()).isEqualTo(200);
      assertThat(send("GET", home + "target/", "").statusCode()).isEqualTo(404);
    }
    assertThat(send("MKCOL", home + "unsupported/", "<mkcol xmlns='DAV:'/>").statusCode())
        .isEqualTo(415);
    String other = create("target", "VEVENT"), target = other + "copy.ics";
    String tagged = "</team/dav" + path + "> ([" + etag + "])";
    var result =
        send("COPY", path, "", "Destination", "/team/dav" + target, "If", tagged, "Overwrite", "F");
    assertThat(result.statusCode()).isEqualTo(201);
    assertThat(send("GET", target, "").body()).isEqualTo(event("three", "Initial"));
    assertThat(
            send(
                    "COPY",
                    path,
                    "",
                    "Destination",
                    "/team/dav" + target,
                    "If",
                    tagged,
                    "Overwrite",
                    "F")
                .statusCode())
        .isEqualTo(412);
    String old = "<propertybehavior xmlns='DAV:'><keepalive>*</keepalive></propertybehavior>";
    assertThat(
            send("MOVE", target, old, "Destination", "/team/dav" + other + "next.ics").statusCode())
        .isEqualTo(415);
    assertThat(send("GET", target, "").body()).isEqualTo(event("three", "Initial"));
  }
}
