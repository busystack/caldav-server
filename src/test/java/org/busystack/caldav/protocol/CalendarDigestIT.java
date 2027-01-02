package org.busystack.caldav.protocol;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import org.busystack.caldav.testing.TestTls;
import org.busystack.dav.account.AccountService;
import org.busystack.dav.security.DigestCredentials;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = {
      "busystack.public-base-url=https://calendar.example/team",
      "busystack.issuer=https://calendar.example/team",
      "busystack.dav.digest-enabled=true"
    })
@org.springframework.test.annotation.DirtiesContext(
    classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@Testcontainers
class CalendarDigestIT {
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
  @Autowired DigestCredentials credentials;

  @Test
  void sha256CredentialAuthorizesOnlyWhileCurrent() throws Exception {
    var id = accounts.provision("calendar-digest", "Reader", "separate human password", false);
    var credential = credentials.issue(id, "Reader app", Instant.now().plusSeconds(900));
    var url = "https://127.0.0.1:" + port + "/team/dav/calendars/" + id + "/";
    assertThat(propfind(url, credential)).isEqualTo("207");
    assertThat(exchange(url, credential, "OPTIONS", "%{http_code} %{header_json}"))
        .startsWith("200 ")
        .contains("access-control", "calendar-access", "1, 3")
        .doesNotContain("sync-collection", "LOCK");
    accounts.revokeDav(id, credential.id());
    assertThat(propfind(url, credential)).isEqualTo("401");
  }

  private String propfind(String url, DigestCredentials.Issued issued) throws Exception {
    return exchange(url, issued, "PROPFIND", "%{http_code}");
  }

  private String exchange(String url, DigestCredentials.Issued issued, String method, String output)
      throws Exception {
    Path ca = Path.of(URI.create(TestTls.instance().keyStore())).resolveSibling("ca.pem");
    var process =
        new ProcessBuilder(
                "curl",
                "-q",
                "--digest",
                "--cacert",
                ca.toString(),
                "--config",
                "-",
                "--max-time",
                "15",
                "--silent",
                "--request",
                method,
                "--header",
                "Depth: 0",
                "--output",
                "/dev/null",
                "--write-out",
                output,
                url)
            .start();
    try (var stdin = process.getOutputStream()) {
      stdin.write(
          ("user = \"" + issued.login() + ":" + issued.secret() + "\"\n")
              .getBytes(StandardCharsets.US_ASCII));
    }
    var status = new String(process.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
    assertThat(process.waitFor()).isZero();
    return status;
  }
}
