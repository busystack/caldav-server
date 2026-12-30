package org.busystack.dav.security.oidc;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.Principal;
import java.time.*;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.stream.Collectors;
import org.busystack.caldav.BusyStackApplication;
import org.busystack.dav.account.AccountService;
import org.busystack.dav.security.BrowserFlowStore;
import org.busystack.dav.security.oauth.OAuthClientService;
import org.busystack.dav.security.passkey.*;
import org.busystack.dav.security.session.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.FactorGrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.*;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.keygen.Base64StringKeyGenerator;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.web.webauthn.api.*;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import tools.jackson.databind.json.JsonMapper;

@SuppressWarnings({"unchecked", "rawtypes"})
public class ReadAdopted {
  private static final String KEY = "SPRING_SECURITY_CONTEXT";
  private static final String ISSUER = "https://identity.example/realms/team";
  private static final String CALLBACK = "http://127.0.0.1:34567/callback";
  private static final String VERIFIER = "valid-code-verifier-for-native-client-01234567890123456789";
  final ConfigurableApplicationContext context;
  final SessionRepository sessions;
  final AccountService accounts;
  final JdbcTemplate jdbc;
  final Properties result = new Properties();
  final HttpClient http = HttpClient.newHttpClient();

  ReadAdopted(ConfigurableApplicationContext context) {
    this.context = context;
    sessions = context.getBean(SessionRepository.class);
    accounts = context.getBean(AccountService.class);
    jdbc = context.getBean(JdbcTemplate.class);
  }

  public static void main(String[] args) throws Exception {
    try(var context=SpringApplication.run(BusyStackApplication.class,
        "--server.address=127.0.0.1", "--server.port=0",
        "--busystack.public-base-url=https://calendar.example",
        "--busystack.issuer=https://calendar.example",
        "--busystack.oidc.enabled=true", "--busystack.oidc.issuer="+ISSUER,
        "--busystack.oidc.client-id=fixture", "--busystack.oidc.client-secret=fixture-only-secret",
        "--busystack.oidc.allowed-users[0].subject=subject-one",
        "--busystack.oidc.allowed-users[0].username=allowed",
        "--busystack.oidc.allowed-users[0].display-name=Allowed user")) {
      new ReadAdopted(context).run(Path.of(args[0]));
    }
  }

  private String base(){
    return "http://127.0.0.1:"+((WebServerApplicationContext)context).getWebServer().getPort();
  }

  private HttpServletRequest request(Session session, Map<String,String> params) {
    var attributes = new HashMap<String,Object>();
    var adapter=Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{HttpSession.class},
        (proxy,method,args)->switch(method.getName()){
          case "getId" -> session.getId();
          case "getAttribute" -> session.getAttribute((String)args[0]);
          case "setAttribute" -> {session.setAttribute((String)args[0],args[1]);yield null;}
          case "removeAttribute" -> {session.removeAttribute((String)args[0]);yield null;}
          default -> throw new UnsupportedOperationException(method.getName());
        });
    return (HttpServletRequest)Proxy.newProxyInstance(getClass().getClassLoader(),
        new Class<?>[]{HttpServletRequest.class},(proxy,method,args)->switch(method.getName()){
          case "getSession" -> adapter;
          case "getParameter" -> params.get(args[0]);
          case "getAttribute" -> attributes.get(args[0]);
          case "setAttribute" -> attributes.put((String)args[0],args[1]);
          default -> throw new UnsupportedOperationException(method.getName());
        });
  }
  private HttpResponse<String> post(String path, Map<String, String> parameters) throws Exception {
    return post(path, form(parameters));
  }

  private HttpResponse<String> post(String path, String form) throws Exception {
    return http.send(
        HttpRequest.newBuilder(URI.create(base() + path))
            .timeout(Duration.ofSeconds(15))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString(form))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  private static String form(Map<String, String> parameters) {
    return parameters.entrySet().stream()
        .map(
            e ->
                URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8)
                    + "="
                    + URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8))
        .collect(Collectors.joining("&"));
  }
  private HttpResponse<String> refresh(String value) throws Exception {
    return post(
        "/oauth2/token",
        Map.of("grant_type", "refresh_token", "client_id", "native-http", "refresh_token", value));
  }

  private static void check(boolean ok,String description) {
    if(!ok)throw new AssertionError(description);
  }

  void run(Path file) throws Exception {
    try(var stream=Files.newInputStream(file)){result.load(stream);}
    var owner=accounts.find("oauth-user");
    check(owner.id().toString().equals(result.getProperty("owner")),"account changed");
    check(owner.securityEpoch().toString().equals(result.getProperty("epoch")),"epoch changed");
    check(accounts.verifyDav("oauth-user",result.getProperty("secret")),"application password lost");
    check(context.getBean(org.busystack.dav.security.oauth.OAuthDavIntrospector.class)
        .introspect(result.getProperty("access")).getName().equals(owner.id().toString()),"access grant lost");
    check(refresh(result.getProperty("refresh")).statusCode()==200,"refresh grant lost");
    var browser=context.getBean(BrowserSession.class);
    String proofKey="org.busystack.caldav.security.session.BrowserSession.proof";
    for(var name:List.of("oauth-user","allowed","expired")){
      var session=sessions.findById(result.getProperty(name));
      check(session!=null,"missing JDBC session");
      var request=request(session,Map.of("state","upgrade-state"));
      SecurityContext security=session.getAttribute(KEY);
      var auth=security.getAuthentication();
      check(session.getAttribute(proofKey) instanceof org.busystack.caldav.security.session.BrowserSession.Proof,
          "missing pre-extraction binary proof");
      var state=browser.state(request,auth);
      if(name.equals("expired")){
        check(state==BrowserSession.State.EXPIRED,"expired proof accepted");
        check(session.getAttribute(proofKey) instanceof org.busystack.caldav.security.session.BrowserSession.Proof,
          "rejected proof converted");
        continue;
      }
      check(state==BrowserSession.State.CURRENT,"valid proof rejected");
      check(name.equals(auth.getName()),"incorrect session account");
      var proof=browser.requireProof(request,auth);
      check(proof.account().equals(accounts.find(name).id()),"key ownership changed");
      check(org.busystack.dav.security.RecentAuthentication.mfaCurrent(auth),"factor lost");
      if(name.equals("oauth-user")){
        var navigation=context.getBean(ProviderNavigation.class);
        check(navigation.removeAuthorizationRequest(request,null)!=null,"provider flow lost");
        var link=ProviderNavigation.link(request);
        check(link!=null&&proof.equals(link.proof()),"link proof detached");
        var ceremonies=context.getBean(CeremonyStore.class);
        var challenge=BrowserFlowStore.fingerprint("fixture-challenge");
        check(ceremonies.consume(session.getId(),CeremonyStore.Purpose.REGISTER,challenge),"ceremony lost");
        check(!ceremonies.consume(session.getId(),CeremonyStore.Purpose.REGISTER,challenge),"ceremony reused");
      } else check(accounts.isExternallyManaged(proof.account()),"federation lost");
      sessions.save(session);
      check(sessions.findById(session.getId()).getAttribute(proofKey) instanceof BrowserSession.Proof,
          "new proof did not persist");
    }
    System.out.println("V19 upgrade verified credentials, OAuth grants, sessions, proof, linking and ceremony state.");
  }
}
