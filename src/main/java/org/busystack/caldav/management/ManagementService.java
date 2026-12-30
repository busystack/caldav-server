package org.busystack.caldav.management;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.busystack.caldav.storage.CalendarStore;
import org.busystack.dav.account.AccountService;
import org.busystack.dav.management.FormValidation;
import org.busystack.dav.security.IssuanceIntents;
import org.busystack.dav.security.RecentAuthentication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Browser operations enforce current account state and sensitive-operation factors at the service.
 */
@Service
public class ManagementService {
  public record Credential(
      UUID id, String label, Instant created, Instant expires, boolean revoked) {
    public String status() {
      return revoked ? "Revoked" : expires.isAfter(Instant.now()) ? "Active" : "Expired";
    }
  }

  public record UserView(
      UUID id, String username, String displayName, boolean administrator, boolean enabled) {}

  public record IndividualShare(
      UUID collection,
      String collectionName,
      String username,
      String permission,
      boolean enabled) {}

  public record SharePage(List<IndividualShare> rows, int page, boolean hasNext) {
    public SharePage {
      rows = List.copyOf(rows);
    }
  }

  public record CredentialResult(AccountService.IssuedCredential secret, UUID credentialId) {}

  private final AccountService accounts;
  private final IssuanceIntents intents;
  private final org.busystack.dav.security.audit.SecurityAudit audit;
  private final CalendarStore calendars;
  private final JdbcTemplate jdbc;
  private final org.busystack.dav.security.session.SessionSecurity sessions;

  private final org.busystack.dav.security.DigestCredentials digests;
  private final boolean digestEnabled;

  public ManagementService(
      AccountService accounts,
      CalendarStore calendars,
      JdbcTemplate jdbc,
      org.busystack.dav.security.session.SessionSecurity sessions,
      IssuanceIntents intents,
      org.busystack.dav.security.audit.SecurityAudit audit,
      org.busystack.dav.security.DigestCredentials digests,
      org.springframework.beans.factory.ObjectProvider<org.busystack.dav.security.DavDigest>
          valve) {
    this.digests = digests;
    this.digestEnabled = valve.getIfAvailable() != null;
    this.accounts = accounts;
    this.calendars = calendars;
    this.jdbc = jdbc;
    this.sessions = sessions;
    this.intents = intents;
    this.audit = audit;
  }

  public UserView current(Authentication auth) {
    return view(requireAccount(auth));
  }

  public boolean externallyManaged(Authentication auth) {
    return accounts.isExternallyManaged(requireAccount(auth).id());
  }

  public boolean hasPasskeys(Authentication auth) {
    return Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM user_credentials c JOIN user_entities u ON u.id=c.user_entity_user_id JOIN accounts a ON a.id=u.account_id WHERE a.username=?)",
            Boolean.class,
            auth.getName()));
  }

  public boolean administratorWelcome(Authentication auth) {
    var account = requireAccount(auth);
    return account.administrator()
        && Boolean.TRUE.equals(
            jdbc.queryForObject(
                "SELECT initial_administrator=? AND welcome_completed_at IS NULL FROM installation_state WHERE id=1",
                Boolean.class,
                account.id()));
  }

  @Transactional
  public void completeWelcome(Authentication auth) {
    var account = requireAccount(auth);
    jdbc.update(
        "UPDATE installation_state SET welcome_completed_at=now() WHERE initial_administrator=? AND welcome_completed_at IS NULL",
        account.id());
  }

  public List<CalendarStore.Collection> collections(Authentication auth) {
    return calendars.collections(requireAccount(auth).id());
  }

  public SharePage individualShares(Authentication auth, int page) {
    if (page < 0 || page > Integer.MAX_VALUE / 50)
      throw new IllegalArgumentException("Invalid sharing page");
    UUID actor = requireAccount(auth).id();
    var rows =
        jdbc.query(
            "SELECT c.id,c.name,a.username,m.permission,a.enabled FROM collection_members m JOIN collections c ON c.id=m.collection_id JOIN accounts a ON a.id=m.account_id WHERE c.owner_id=? ORDER BY c.id,a.id LIMIT 51 OFFSET ?",
            (rs, row) ->
                new IndividualShare(
                    rs.getObject(1, UUID.class),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getBoolean(5)),
            actor,
            page * 50);
    return new SharePage(rows.size() > 50 ? rows.subList(0, 50) : rows, page, rows.size() > 50);
  }

  public List<Credential> credentials(Authentication auth) {
    UUID actor = requireAccount(auth).id();
    return jdbc.query(
        "SELECT id,label,created_at,expires_at,revoked_at FROM dav_credentials WHERE account_id=? ORDER BY created_at DESC",
        (rs, row) ->
            new Credential(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getTimestamp(3).toInstant(),
                rs.getTimestamp(4).toInstant(),
                rs.getTimestamp(5) != null),
        actor);
  }

  public Credential credential(Authentication auth, UUID id) {
    var rows =
        jdbc.query(
            "SELECT label,created_at,expires_at,revoked_at FROM dav_credentials WHERE id=? AND account_id=?",
            (rs, row) ->
                new Credential(
                    id,
                    rs.getString(1),
                    rs.getTimestamp(2).toInstant(),
                    rs.getTimestamp(3).toInstant(),
                    rs.getTimestamp(4) != null),
            id,
            requireAccount(auth).id());
    if (rows.isEmpty())
      throw new org.busystack.caldav.storage.StoreException(
          org.busystack.caldav.storage.StoreException.Kind.NOT_FOUND);
    return rows.getFirst();
  }

  public List<UserView> users(Authentication auth) {
    requireAdministrator(auth);
    return jdbc.query(
        "SELECT id,username,display_name,administrator,enabled FROM accounts ORDER BY username",
        (rs, row) ->
            new UserView(
                rs.getObject(1, UUID.class),
                rs.getString(2),
                rs.getString(3),
                rs.getBoolean(4),
                rs.getBoolean(5)));
  }

  @Transactional
  public void provision(Authentication auth, String username, String displayName, String password) {
    RecentAuthentication.requireMfa(auth);
    requireAdministrator(auth);
    accounts.provision(username, displayName, password, false);
  }

  @Transactional
  public UUID disable(Authentication auth, UUID id) {
    RecentAuthentication.requireMfa(auth);
    // Lock in the same order in either direction; check the live actor after acquiring locks.
    var locked =
        jdbc.queryForList(
            "SELECT id FROM accounts WHERE (administrator AND enabled) OR id=? ORDER BY id FOR UPDATE",
            UUID.class,
            id);
    requireAdministrator(auth);
    UUID actor = sessions.assertForReset(auth).id();
    if (actor.equals(id))
      throw new AccessDeniedException("You cannot disable your own administrator account.");
    if (!locked.contains(id))
      throw new org.busystack.caldav.storage.StoreException(
          org.busystack.caldav.storage.StoreException.Kind.NOT_FOUND);
    var target = accounts.find(id);
    if (!target.enabled())
      throw new org.busystack.caldav.storage.StoreException(
          org.busystack.caldav.storage.StoreException.Kind.PRECONDITION);
    if (target.administrator() && locked.size() <= 1)
      throw new AccessDeniedException("At least one enabled administrator must remain.");
    accounts.disable(id);
    return actor;
  }

  public boolean digestEnabled() {
    return digestEnabled;
  }

  @Transactional
  public AccountService.IssuedCredential issue(Authentication auth, String label, int days) {
    return issue(auth, label, days, false);
  }

  private AccountService.IssuedCredential issue(
      Authentication auth, String label, int days, boolean digest) {
    RecentAuthentication.requireMfa(auth);
    if (days < 1 || days > 365)
      throw FormValidation.field("days", "Choose an expiration of 1–365 days.");
    UUID actor = requireAccount(auth).id();
    if (label == null
        || label.isBlank()
        || label.length() > 100
        || !org.busystack.caldav.xml.XmlCharacters.valid(label)
        || label.codePoints().anyMatch(Character::isISOControl))
      throw FormValidation.field(
          "label", "Use a credential label of 1–100 characters without control characters.");
    Instant expires = Instant.now().plusSeconds(days * 86400L);
    if (!digest) return accounts.issueDavCredential(actor, label, expires);
    if (!digestEnabled)
      throw new org.springframework.security.access.AccessDeniedException("Digest disabled");
    var issued = digests.issue(actor, label, expires);
    return new AccountService.IssuedCredential(
        issued.id(), issued.login(), issued.secret(), issued.expiresAt());
  }

  @Transactional
  public CredentialResult issue(
      Authentication auth, String label, int days, UUID intent, String context) {
    return issue(auth, label, days, intent, context, false);
  }

  @Transactional
  public CredentialResult issue(
      Authentication auth, String label, int days, UUID intent, String context, boolean digest) {
    RecentAuthentication.requireMfa(auth);
    var account = sessions.assertForReset(auth);
    var claim =
        intents.claim(account, intent, IssuanceIntents.Purpose.APPLICATION_PASSWORD, context);
    if (claim.consumed()) return new CredentialResult(null, claim.result());
    var issued = issue(auth, label, days, digest);
    audit.record(
        account.id(),
        org.busystack.dav.security.audit.SecurityAudit.Action.APPLICATION_PASSWORD_ISSUED,
        org.busystack.dav.security.audit.SecurityAudit.Outcome.SUCCESS,
        null);
    intents.consume(claim, issued.id());
    return new CredentialResult(issued, issued.id());
  }

  @Transactional
  public void revoke(Authentication auth, UUID credential) {
    RecentAuthentication.requireMfa(auth);
    UUID actor = requireAccount(auth).id();
    if (!Boolean.TRUE.equals(
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM dav_credentials WHERE id=? AND account_id=?)",
            Boolean.class,
            credential,
            actor)))
      throw new org.busystack.caldav.storage.StoreException(
          org.busystack.caldav.storage.StoreException.Kind.NOT_FOUND);
    accounts.revokeDav(actor, credential);
  }

  @Transactional
  public void createCollection(Authentication auth, String name, String component) {
    org.busystack.caldav.storage.DavMutationLock.shared(jdbc);
    RecentAuthentication.requireMfa(auth);
    calendars.createCollection(requireAccount(auth).id(), name, component);
  }

  @Transactional
  public void share(Authentication auth, UUID collection, String username, String permission) {
    org.busystack.caldav.storage.DavMutationLock.shared(jdbc);
    RecentAuthentication.requireMfa(auth);
    if (!java.util.Set.of("FREE_BUSY", "READ", "WRITE", "REVOKE").contains(permission))
      throw FormValidation.field(
          "permission", "Choose free/busy only, read-only, read and write, or remove the grant.");
    var member = accounts.find(username);
    if (member == null || (!member.enabled() && !"REVOKE".equals(permission)))
      throw FormValidation.field("username", "Enter the exact username of an active account.");
    calendars.share(
        requireAccount(auth).id(),
        collection,
        member.id(),
        "REVOKE".equals(permission) ? null : permission);
  }

  private AccountService.Account requireAccount(Authentication auth) {
    if (auth == null || !auth.isAuthenticated())
      throw new AccessDeniedException("Authentication required");
    sessions.assertCurrent(auth);
    var account = accounts.find(auth.getName());
    if (account == null || !account.enabled() || !accounts.isClientAccessCurrent(account.id()))
      throw new AccessDeniedException("Account unavailable");
    return account;
  }

  public void requireAdministrator(Authentication auth) {
    if (!requireAccount(auth).administrator())
      throw new AccessDeniedException("Administrator required");
  }

  private static UserView view(AccountService.Account account) {
    return new UserView(
        account.id(),
        account.username(),
        account.displayName(),
        account.administrator(),
        account.enabled());
  }
}
