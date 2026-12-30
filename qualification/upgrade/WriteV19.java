package org.busystack.caldav.security.oidc;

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
import org.busystack.caldav.account.AccountService;
import org.busystack.caldav.security.BrowserFlowStore;
import org.busystack.caldav.security.oauth.OAuthClientService;
import org.busystack.caldav.security.passkey.*;
import org.busystack.caldav.security.session.*;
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
public class WriteV19 {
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

  WriteV19(ConfigurableApplicationContext context) {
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
      new WriteV19(context).run(Path.of(args[0]));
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

  UUID account;
  RegisteredClientRepository registrations;
  OAuth2AuthorizationService authorizations;

  private HttpResponse<String> dav(String method,String path,String body,String... headers) throws Exception {
    String pair="oauth-user:"+result.getProperty("secret");
    var request=HttpRequest.newBuilder(URI.create(base()+"/dav/calendars/"+result.getProperty("owner")+"/"+path))
        .timeout(Duration.ofSeconds(15))
        .header("Authorization","Basic "+Base64.getEncoder().encodeToString(pair.getBytes(StandardCharsets.UTF_8)))
        .method(method,HttpRequest.BodyPublishers.ofString(body,StandardCharsets.UTF_8));
    if(headers.length!=0)request.headers(headers);
    return http.send(request.build(),HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
  }

  private void legacyTask() throws Exception {
    String collection="<C:mkcalendar xmlns:C='urn:ietf:params:xml:ns:caldav' xmlns:D='DAV:'>"
        +"<D:set><D:prop><D:displayname>Task upgrade</D:displayname>"
        +"<C:supported-calendar-component-set><C:comp name='VTODO'/></C:supported-calendar-component-set>"
        +"</D:prop></D:set></C:mkcalendar>";
    for (String path:List.of("before/","after/")) {
      var created=dav("MKCALENDAR",path,collection.replace("Task upgrade","Task upgrade "+path.substring(0,path.length()-1)),"Content-Type","application/xml");
      if(created.statusCode()!=201)throw new AssertionError("V19 MKCALENDAR status "+created.statusCode());
    }
    String task="BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//Upgrade//EN\r\n"
        +"BEGIN:VTODO\r\nUID:legacy-mode\r\nDTSTAMP:20261108T000000Z\r\n"
        +"TASK-MODE:SERVER\r\nSUMMARY:Préparation\r\nX-KEEP:original\r\nEND:VTODO\r\nEND:VCALENDAR\r\n";
    var stored=dav("PUT","before/task.ics",task,"Content-Type","text/calendar","If-None-Match","*");
    if(stored.statusCode()!=201)throw new AssertionError("V19 PUT status "+stored.statusCode());
    result.setProperty("task",task);
    result.setProperty("task.etag",stored.headers().firstValue("ETag").orElseThrow());
  }

  void run(Path file) throws Exception {
    account=accounts.provision("oauth-user","OAuth user","correct horse battery staple",true);
    var local=accounts.find(account);
    result.setProperty("owner",account.toString());
    result.setProperty("epoch",local.securityEpoch().toString());
    result.setProperty("secret",accounts.issueDavCredential(account,"upgrade",Instant.now().plusSeconds(900)).secret());
    legacyTask();
    registrations=context.getBean(RegisteredClientRepository.class);
    authorizations=context.getBean(OAuth2AuthorizationService.class);
    var identities=context.getBean(ExternalIdentityService.class);
    var federated=identities.verifiedLogin(ISSUER,"subject-one",Instant.now(),null,null);
    prepare(federated,true);
    prepare(local,false);
    var response=exchange(seedCode(local.securityEpoch()));
    if(response.statusCode()!=200)throw new AssertionError("legacy PKCE exchange failed");
    var tokens=JsonMapper.builder().build().readTree(response.body());
    result.setProperty("access",tokens.path("access_token").asString());
    result.setProperty("refresh",tokens.path("refresh_token").asString());
    try(var stream=Files.newOutputStream(file)){result.store(stream,null);}
  }

  void prepare(AccountService.Account owner,boolean upstream) {
    var user=ImmutablePublicKeyCredentialUserEntity.builder().id(Bytes.random())
        .name(owner.username()).displayName(owner.displayName()).build();
    context.getBean(AccountPasskeyUsers.class).save(user);
    var record=credential(user);
    context.getBean(AccountPasskeyCredentials.class).save(record);
    String key=record.getCredentialId().toBase64UrlString();
    var auth=UsernamePasswordAuthenticationToken.authenticated(owner.username(),null,List.of(
        SessionSecurity.authority(owner.securityEpoch()),
        new SimpleGrantedAuthority(upstream?"BUSYSTACK_TRUSTED_UPSTREAM":"ROLE_ADMIN"),
        FactorGrantedAuthority.fromAuthority(upstream?FactorGrantedAuthority.AUTHORIZATION_CODE_AUTHORITY:
            FactorGrantedAuthority.PASSWORD_AUTHORITY),
        FactorGrantedAuthority.fromAuthority(FactorGrantedAuthority.WEBAUTHN_AUTHORITY)));
    var session=sessions.createSession();
    var request=request(session,new HashMap<>());
    var security=new SecurityContextImpl(auth);
    session.setAttribute(KEY,security);
    var browser=context.getBean(BrowserSession.class);
    browser.complete(request,auth,key);
    result.setProperty(owner.username(),session.getId());
    if(!upstream){
      var link=context.getBean(ExternalIdentityService.class).prepareLink(auth,request);
      var navigation=context.getBean(ProviderNavigation.class);
      var handle=navigation.startLink(request,link);
      SecurityContextHolder.setContext(security);
      try{
        navigation.saveAuthorizationRequest(OAuth2AuthorizationRequest.authorizationCode()
            .authorizationUri(ISSUER+"/protocol/openid-connect/auth").clientId("fixture")
            .redirectUri("https://calendar.example/login/oauth2/code/upstream").state("upgrade-state")
            .scopes(Set.of("openid")).build(),request(session,Map.of("link",handle)),null);
      }finally{SecurityContextHolder.clearContext();}
      context.getBean(CeremonyStore.class).issue(session.getId(),CeremonyStore.Purpose.REGISTER,
          BrowserFlowStore.fingerprint("fixture-challenge"),auth);
      context.getBean(OAuthClientService.class).registerNative(auth,"native-http","Native HTTP test",Set.of(CALLBACK));
      var valid=browser.requireProof(request,auth);
      var expired=sessions.createSession();
      expired.setAttribute(KEY,security);
      expired.setAttribute(BrowserSession.class.getName()+".proof",
          new BrowserSession.Proof(owner.id(),owner.securityEpoch(),key,
              Instant.now().minus(Duration.ofHours(9)),valid.asserted()));
      sessions.save(expired);
      result.setProperty("expired",expired.getId());
    }
    sessions.save(session);
  }

  private CredentialRecord credential(PublicKeyCredentialUserEntity user) {
    var time = Instant.now().truncatedTo(ChronoUnit.MICROS);
    return ImmutableCredentialRecord.builder()
        .credentialId(Bytes.random())
        .userEntityUserId(user.getId())
        .publicKey(new ImmutablePublicKeyCose(new byte[] {1, 2, 3}))
        .credentialType(PublicKeyCredentialType.PUBLIC_KEY)
        .signatureCount(1)
        .uvInitialized(true)
        .backupEligible(false)
        .backupState(false)
        .transports(Set.of(AuthenticatorTransport.INTERNAL))
        .label("Test key")
        .created(time)
        .lastUsed(time)
        .build();
  }

  private String seedCode(UUID capturedEpoch) throws Exception {
    var client = registrations.findByClientId("native-http");
    var user =
        User.withUsername("oauth-user")
            .password(accounts.find(account).passwordHash())
            .roles("USER")
            .build();
    var authentication =
        UsernamePasswordAuthenticationToken.authenticated(
            user,
            null,
            List.of(
                new SimpleGrantedAuthority("ROLE_USER"),
                org.busystack.caldav.security.session.SessionSecurity.authority(capturedEpoch),
                FactorGrantedAuthority.fromAuthority(FactorGrantedAuthority.PASSWORD_AUTHORITY),
                FactorGrantedAuthority.fromAuthority(FactorGrantedAuthority.WEBAUTHN_AUTHORITY)));
    String challenge =
        Base64.getUrlEncoder()
            .withoutPadding()
            .encodeToString(
                MessageDigest.getInstance("SHA-256")
                    .digest(VERIFIER.getBytes(StandardCharsets.US_ASCII)));
    var request =
        OAuth2AuthorizationRequest.authorizationCode()
            .authorizationUri("https://calendar.example/oauth2/authorize")
            .clientId("native-http")
            .redirectUri(CALLBACK)
            .scopes(Set.of("dav"))
            .additionalParameters(
                Map.of("code_challenge", challenge, "code_challenge_method", "S256"))
            .build();
    var code =
        new OAuth2AuthorizationCode(
            new Base64StringKeyGenerator(Base64.getUrlEncoder().withoutPadding(), 32).generateKey(),
            Instant.now(),
            Instant.now().plusSeconds(60));
    authorizations.save(
        OAuth2Authorization.withRegisteredClient(client)
            .principalName("oauth-user")
            .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
            .authorizedScopes(Set.of("dav"))
            .attribute(Principal.class.getName(), authentication)
            .attribute(OAuth2AuthorizationRequest.class.getName(), request)
            .token(code)
            .build());
    return code.getTokenValue();
  }

  private HttpResponse<String> exchange(String code) throws Exception {
    return post(
        "/oauth2/token",
        Map.of(
            "grant_type",
            "authorization_code",
            "client_id",
            "native-http",
            "redirect_uri",
            CALLBACK,
            "code",
            code,
            "code_verifier",
            VERIFIER));
  }

}
