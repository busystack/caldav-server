# Deployment with mutual TLS and isolated service traffic

In the extracted bundle set COMPOSE_FILE=compose.yaml:hardened.yaml and keep that value for initialization, service operations, backup and recovery. Use a dedicated Linux Docker host or equivalent isolated trust domain. The standard Compose file alone provides a local development network. Do not use it alone to meet the encrypted-backend and remote-audit profile.

The hardened file requires a recent Compose with !override support. Inspect docker compose config before startup. Keep bootstrap passwords in separate private files as documented for the base deployment. The application and one-off initialization process use a client certificate for PostgreSQL. Only the database container mounts bootstrap credentials. Never publish its port or bind its UNIX socket to the host.

1. Mount a dedicated directory in BUSYSTACK_PG_SERVER_DIR containing database-access.conf copied from the bundle, a certificate chain server.pem with DNS SAN database, server.key, and ca.pem that trusts only the client issuer for this deployment. Protect the private key as PostgreSQL-owned mode 0600 or root-owned mode 0640 with the database process group. The directory must be traversable by PostgreSQL. The only accepted network identity is the service certificate with CN busystack. Local UNIX socket access is trusted only within the isolated database container.
2. Set BUSYSTACK_PG_CLIENT_DIR to a separate directory with the database issuer ca.pem, client.pem with clientAuth and matching unencrypted PKCS8 DER client.pk8. Restrict access to the application UID 10001. Never mount a CA signing key into a container. Use short-lived credentials and private issuers for each service instance.
3. Supply BUSYSTACK_TLS_KEY_STORE, BUSYSTACK_TLS_PASSWORD_FILE and BUSYSTACK_TLS_CA as absolute paths to a server PKCS12, password file and PEM trust bundle for the canonical public HTTPS hostname. Use a dedicated hostname that supports one-year HSTS including all subdomains. If using a gateway, overwrite X-BusyStack-Client-IP, set BUSYSTACK_TRUSTED_EDGE_ADDRESS only for an exclusive gateway source and use verified HTTPS to the application. Never trust the shared IP of arbitrary clients routed through NAT.
4. Set BUSYSTACK_LOG_HOST to a separate collector host and port. Set BUSYSTACK_LOG_CA, BUSYSTACK_LOG_CERT and BUSYSTACK_LOG_KEY to absolute paths on the Docker daemon host. These are collector trust and mTLS client files. Only the host log driver needs access. Require append-only ingestion with immutability enforced by separate administrative credentials. Keep operator command output private. Monitor rejected authentication, recovery and privilege changes, forwarding failures and log silence. Exercise delivery and escalation, including an outage, before admitting traffic. Docker forwarding alone does not provide durable queuing across an outage.
5. The default network is internal. Run the ingress proxy on the private network or route the host gateway to the private application port with TLS verification. Keep the database off public networks. Do not rely on published ports for an internal network. Standalone use requires no public egress. For OIDC or S3, supply an additional gateway on that network forwarding only explicitly approved TLS destinations. Preserve certificate and hostname verification. Do not attach the application to an unrestricted network. Review access to the host and DNS in the host firewall.
6. Start the database, initialize the administrator using scripts/initialize.sh, then start the application. Check pg_stat_ssl for the application role, client DN and TLS version. Confirm the absence of plaintext and unauthenticated TCP access. Check application readiness with the configured CA and verify a benign failed login reaches the collector.

Rotate before certificate expiry and immediately following suspected exposure. Stage replacement certificates with a new dedicated issuer, overlap trust during cutover, reload PostgreSQL and recreate clients and log drivers, verify new sessions, remove the old issuer and drain existing connections. Require denial of the old client and a fresh encrypted connection from the new one. Change bootstrap passwords using psql's interactive password command in a protected terminal, then atomically replace the corresponding files and recreate the database container with the same persistent volume. Changing a bootstrap file alone does not rotate an existing database password. Preserve backups under access controls independent of the application and test restoration on isolated volumes.

## Credentials, sessions and authorization

The protected service and its access boundaries are the same with or without an identity provider. Use a different hostname and client registration for each service. Never host user-controlled pages, the identity provider or an unrelated application on the DAV hostname. All URLs emitted by the service originate from the configured public base and issuer. The trusted edge strips client forwarding headers. Cross-site browser writes are denied even with cached DAV authorization. Do not add credentialed CORS.

| Principal or input | Permitted use | Denial boundary |
| --- | --- | --- |
| Anonymous | Setup with a private one-use operator code on a fresh system, public metadata and sign-in | No DAV content or authenticated mutation |
| Primary authentication | Continue the sign-in flow and register the first factor when eligible | No permission to manage resources or issue credentials |
| Primary plus verified passkey | Account operations and authorized management, subject to recent proof | No DAV access from browser cookies |
| Local administrator | Managed account, recovery and approved OAuth client functions | No implicit ownership or content read privilege on another account |
| DAV device secret | Basic client requests for the named account under HTTPS | Browser authentication, Digest and account management remain separate |
| Digest credential | Digest challenge and response over a TLS connector | Never accepted as a Basic or browser password |
| OAuth authorization code | One exchange by an approved public native client with the matching callback and verifier | Reject expiry, altered redirect, wrong verifier and replay |
| Opaque Bearer access | Scope and current grant plus the subject's current resource authority | No browser authentication or extension beyond a revoked family |
| Optional upstream identity | Verified issuer and subject mapped to a local account under current freshness policy | No implicit linking by email, no assignment of local roles from upstream claims |
| Disabled or revoked identity | Public unauthenticated resources only | Previously captured epochs, sessions, proofs, device credentials and refresh families cannot restore access |

Allow independent simultaneous browser sessions without a numerical account limit. Revoke an individual session from Sessions or use a full account reset. Sessions expire at the earlier of 30 idle minutes and eight hours since authentication. The sensitive-action window is ten minutes. Budget the idle window for abandoned workstations and the absolute window for a working shift. Require a new complete sign-in at the latter boundary. These limits do not terminate an upstream SSO session. Manage upstream logout, reauthentication and provider revocation separately. Disable local access immediately for an urgent withdrawal.

Local password selection requires 14 to 256 Unicode characters. A separate screen checks common breached values and obvious variations of BusyStack, WebDAV, CalDAV, CardDAV, admin, administrator and Keycloak. No network check occurs. Store generated device credentials in a trusted password manager and revoke lost devices. For an ordinary local change supply the current password and recent factors. Restore invalidates old access. Verify identity independently before operator-assisted re-enrollment. Never log or include a credential or an active session in a support report.

## Data, trust and operational verification

| Data | Classification and handling |
| --- | --- |
| Uploaded bytes, derived reports, revisions, tombstones, trash, addresses, calendar details and properties | Private user content. Apply the current resource ACL to each access. Encrypt persistent volumes and backups, exclude bodies and user-supplied names from diagnostics. Purge stored history under the applicable retention policy. |
| Principal IDs, membership, registration metadata, lock tokens and synchronization state | Access-controlled metadata. Expose only the authorized view. Do not treat a URL, object identifier or continuation token as sufficient authority. |
| Client secrets, session cookies, OAuth credentials, recovery codes, operator codes, password verifiers, signing and TLS keys | Restricted secrets. Permit only the intended process and owner to read them. Do not store them in URLs, application telemetry or release archives. Destroy short-lived bootstrap material after setup. |
| Diagnostics and the administrative event viewer | Restricted operational data even when pseudonymized. Limit access to authorized operators. Treat exported logs, object inventories, snapshots and test captures as sensitive. |
| Public discovery endpoints, service documentation, public certificates and published build digests | Public only after verifying the release identity and absent private environment values. |

Keep an inventory per installation with the endpoint, purpose, principal, issuer, algorithm, key ID, protected storage location, issuance and expiry, rotation owner, revocation procedure and last rehearsal. Record fingerprint and trust chain without copying secret bytes. Use a publicly trusted certificate for an Internet-facing origin. Qualify hostname and chain, expiry and negotiated TLS versions from an independent client. Use TLS 1.2 or 1.3 with authenticated encryption and a minimum 128-bit security target. Choose P-256 or stronger elliptic curves or RSA of at least 3072 bits for new server certificates. Coordinate leaf rotation with the public edge, database, optional provider, object store and log receiver. Check expiration daily with a renewal alert at least 30 days in advance, or earlier than halfway through a short certificate lifetime. Test CA rollover and rejected old credentials before production cutover.

Record the active destinations. Application diagnostics and committed account events go to process output and then to the authenticated collector. Database logs go through its separate Docker logging connection. The restricted security activity table keeps at most 10,000 entries for up to 30 days. There is no remote operator-console sink for initialization secrets. Keep gateway logs at the same protection level and exclude paths, request bodies, raw authorization headers, cookies, query strings and responses. Use a trusted time source. Review source continuity, time skew and drop counters. Inspect remote receiver authorization and denied attempts to alter a retained record. Retain incident evidence independently from application hosts, test recovery of the log archive, and set a documented retention period under local privacy rules. Do not restore revoked client access during an incident.

Review vulnerability advisories weekly and component updates at least monthly. For actively exploited or critical findings, contain within 24 hours and fix within 72 hours. Resolve high severity within seven days, medium within 30 days and low within 90 days. Triage unknown severity within one business day. Track each finding with an accountable owner, affected coordinates and image digest, reachability, remediation and re-verification. Fail release checks on an unavailable feed or blocked severity. A remediation deadline does not exempt a component from a stricter build rule.

## Public HTTPS request limits

Expose only a trusted HTTPS proxy on a dedicated hostname. The hardened
profile accepts ordinary HTTP/1.1 at the gateway and uses HTTP/1.1 to
the application. Leave the HTTP/2 and HTTP/3 listeners disabled unless
their separate framing paths have been qualified. Keep the current
supported server and gateway releases. Never join raw request headers,
copy a client-supplied Transfer-Encoding or Content-Length into the
upstream configuration, or enable arbitrary connection upgrades. Let
the gateway parse each request and generate its own upstream framing.
Only an exclusive gateway may supply X-BusyStack-Client-IP.

Use the socket peer as the rate key. Allow 30 requests per second per
address, a burst of 120 and 24 simultaneous requests. Reject oversized
bursts and excess concurrency with 429. These controls complement login
throttling, body limits, authorization and service-specific budgets. A
trusted NAT may aggregate many devices under one key. Size and test its
allocation before admitting traffic. Use separate shared-memory zone
names for different services. Watch for sustained rejections, resource
saturation, malformed requests and a missing upstream. Do not log URLs
that may contain private names, OAuth codes or login state.

The following configuration belongs inside nginx's http context. Replace
the public name, certificate files and upstream address with the dedicated
deployment's values. The trusted upstream certificate must cover the DNS
name supplied to proxy_ssl_name. Serve the public service from the origin
root. For a prefix deployment limit the proxy location to that prefix,
deny the prefixed actuator paths as well, route the service discovery URLs
and preserve the original request target.

```nginx
limit_req_zone $binary_remote_addr zone=caldav_requests:2m rate=30r/s;
limit_conn_zone $binary_remote_addr zone=caldav_connections:1m;
server {
    listen 443 ssl;
    server_name caldav.example.org;
    ssl_certificate /etc/tls/public.pem;
    ssl_certificate_key /etc/tls/private.key;
    ssl_protocols TLSv1.2 TLSv1.3;
    server_tokens off;
    access_log off;
    gzip off;
    client_max_body_size 65m;
    client_header_timeout 10s;
    client_body_timeout 120s;
    proxy_read_timeout 660s;
    proxy_request_buffering off;
    proxy_buffering off;
    proxy_ssl_server_name on;
    proxy_ssl_name caldav.example.org;
    proxy_ssl_verify on;
    proxy_ssl_trusted_certificate /etc/tls/backend-ca.pem;
    limit_req zone=caldav_requests burst=120 nodelay;
    limit_req_status 429;
    limit_conn caldav_connections 24;
    limit_conn_status 429;
    proxy_http_version 1.1;
    proxy_hide_header Content-Security-Policy;
    proxy_hide_header Referrer-Policy;
    add_header Content-Security-Policy "default-src 'self'; frame-ancestors 'none'; object-src 'none'; base-uri 'none'" always;
    add_header Referrer-Policy no-referrer always;
    proxy_hide_header Strict-Transport-Security;
    proxy_hide_header X-Content-Type-Options;
    add_header Strict-Transport-Security "max-age=31536000; includeSubDomains" always;
    add_header X-Content-Type-Options nosniff always;
    proxy_set_header Host caldav.example.org;
    proxy_set_header Connection "";
    proxy_set_header Forwarded "";
    proxy_set_header X-BusyStack-Client-IP $remote_addr;
    proxy_set_header X-Forwarded-For "";
    proxy_set_header X-Forwarded-Host "";
    proxy_set_header X-Forwarded-Proto "";
    proxy_set_header X-Forwarded-Prefix "";
    location = /actuator { return 404; }
    location ^~ /actuator/ { return 404; }
    location ^~ /dav/ { client_max_body_size 1m; proxy_pass https://application:8080; }
    location / { proxy_pass https://application:8080; }
}
```

Run nginx -t with the installed trust material. Check a normal page, a
redirect and a denied path for a single copy of each protection header.
Exercise the quota with an isolated test source and ensure a different
source can still issue requests. Keep the public origin and redirects
fixed regardless of forwarded client headers.

Use a 65 MiB upper bound for calendar preview and a 1 MiB cap for
DAV writes. The root and subpath loopback examples in the bundle set
these per-route limits for an isolated host. Replace their loopback
transport with the verified TLS configuration above for the encrypted
backend profile.
