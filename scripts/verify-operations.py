#!/usr/bin/env python3
"""Isolated packaged-application and database-recovery smoke test.

This does not qualify browser MFA, HTTPS/proxy deployment or CalDAV clients.
The entry point always checks same-version recovery, V9 restoration/upgrade and malformed
history rejection. Only randomly named Compose projects created here are removed.
"""

import argparse
import hashlib
import json
import os
import re
from ipaddress import IPv4Network
from pathlib import Path
import secrets
import subprocess
import tempfile
import urllib.error
import urllib.request


ROOT = Path(__file__).resolve().parent.parent


def sanitized_diagnostic(value, private_values, maximum=1200):
    """Bound failure-only diagnostics without emitting fixture credentials or terminal controls."""
    value = str(value)
    for private_value in private_values:
        if private_value:
            value = value.replace(private_value, "[redacted]")
    value = re.sub(r"\x1b\[[0-9;]*[A-Za-z]", "", value)
    value = re.sub(r"(?i)\b(?:Basic|Bearer)\s+[^\s,;]+", "[redacted-authorization]", value)
    value = re.sub(
        r"(?i)\b(authorization|password|client_secret|access_token|refresh_token|id_token)"
        r"\s*[:=]\s*(?:\"[^\"]*\"|'[^']*'|[^\s,;]+)",
        r"\1=[redacted]", value,
    )
    value = re.sub(r"[A-Za-z0-9_+/=-]{40,}", "[redacted-value]", value)
    value = "".join(character for character in value if character in "\n\r\t" or ord(character) >= 32)
    return value if len(value) <= maximum else value[:maximum] + "[truncated]"


def failure_state(state, private_values):
    health = state["State"].get("Health", {})
    configuration = state.get("Config", {}).get("Healthcheck", {})
    return {
        "status": state["State"]["Status"], "exitCode": state["State"]["ExitCode"],
        "oomKilled": state["State"]["OOMKilled"], "restarts": state["RestartCount"],
        "startedAt": state["State"].get("StartedAt"),
        "health": health.get("Status"), "failingStreak": health.get("FailingStreak"),
        "healthcheck": {key: configuration.get(key) for key in ("StartPeriod", "Interval", "Timeout", "Retries")},
        "healthLog": [{
            "start": attempt.get("Start"), "end": attempt.get("End"),
            "exitCode": attempt.get("ExitCode"),
            "output": sanitized_diagnostic(attempt.get("Output", ""), private_values, 1024),
        } for attempt in health.get("Log", [])[-5:]],
    }


def startup_diagnostics(logs, private_values):
    lines = [sanitized_diagnostic(line, private_values) for line in logs.splitlines()]
    startup = [line for line in lines if any(marker in line for marker in (
        "Starting BusyStackApplication", "Started BusyStackApplication", "HikariPool-",
        "Tomcat initialized", "Tomcat started", "Root WebApplicationContext",
    ))]
    migrations = [line for line in lines if any(marker in line for marker in (
        "Validated", "Successfully validated", "Current version of schema", "Migrating schema",
        "Successfully applied", "Schema ",
    ))]
    errors = [line for line in lines if any(marker in line for marker in (
        " ERROR ", "Caused by:", "APPLICATION FAILED", "Description:", "Reason:", "Action:",
    ))]
    return {"startupMilestones": startup[-8:], "lastMigrations": migrations[-8:], "errors": errors[-8:]}


def execute(command, environment, *, content=None, expected=0):
    result = subprocess.run(
        command,
        cwd=ROOT,
        env=environment,
        input=content,
        text=True,
        capture_output=True,
        timeout=300,
    )
    if result.returncode != expected:
        raise RuntimeError(
            f"Command {command[0:3]} returned {result.returncode}; "
            f"expected {expected}.\n{result.stdout}\n{result.stderr}"
        )
    return result.stdout.strip()


def development_environment(image):
    config = json.loads(execute(['docker', 'image', 'inspect', image], os.environ.copy()))[0]
    labels = config['Config']['Labels']
    return {'BUSYSTACK_APPLICATION_IMAGE': image, 'BUSYSTACK_BUILD_CONTEXT': str(ROOT / 'target/docker-context'),
            'BUSYSTACK_BUILD_VERSION': labels['org.opencontainers.image.version'],
            'BUSYSTACK_SOURCE_REVISION': labels['org.opencontainers.image.revision']}


def compose(environment, *arguments, content=None):
    return execute(["docker", "compose", *arguments], environment, content=content)


def sql(environment, statement):
    return compose(
        environment,
        "exec",
        "-T",
        "database",
        "psql",
        "--username",
        "postgres",
        "--dbname",
        "busystack",
        "--no-psqlrc",
        "--tuples-only",
        "--no-align",
        "--set",
        "ON_ERROR_STOP=1",
        content=statement,
    )


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def request(base, path):
    opener = urllib.request.build_opener(NoRedirect)
    try:
        response = opener.open(base + path, timeout=10)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        return response.status, response.headers, response.read()


def checks(environment):
    address = compose(environment, "port", "application", "8080").splitlines()[0]
    base = "http://" + address
    for probe in ("readiness", "liveness"):
        status, _, body = request(base, "/actuator/health/" + probe)
        assert status == 200 and json.loads(body)["status"] == "UP"
    status, headers, _ = request(base, "/.well-known/caldav")
    assert status == 308
    assert headers["Location"] == "https://calendar.example.test/dav/"
    status, _, body = request(base, "/.well-known/oauth-authorization-server")
    assert status == 200
    assert json.loads(body)["issuer"] == "https://calendar.example.test"
    status, headers, _ = request(base, "/dav/")
    assert status == 401 and "Basic" in headers.get("WWW-Authenticate", "")
    application = compose(environment, "ps", "--quiet", "application")
    config = json.loads(
        execute(["docker", "inspect", application], environment)
    )[0]
    assert config["Config"]["User"] == "10001:10001"
    assert config["HostConfig"]["ReadonlyRootfs"]
    assert "ALL" in config["HostConfig"]["CapDrop"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", required=True)
    parser.add_argument("--baseline-image", help="Existing qualified internal baseline for actual replacement; not an older public release")
    parser.add_argument("--fixture-network-pool", type=IPv4Network, help="Available private /24 for disposable /28 fixture networks if Docker default pools are exhausted")
    args = parser.parse_args()
    if args.fixture_network_pool and (not args.fixture_network_pool.is_private or args.fixture_network_pool.prefixlen > 24):
        parser.error("--fixture-network-pool must be a private /24 or larger network")
    args.fixture_networks = (iter(args.fixture_network_pool.subnets(new_prefix=28))
                             if args.fixture_network_pool else None)
    if not args.image or any(character.isspace() for character in args.image):
        parser.error("--image must be a single Docker image reference")
    if args.baseline_image and any(character.isspace() for character in args.baseline_image):
        parser.error("--baseline-image must be a single Docker image reference")
    execute(["docker", "info"], os.environ.copy())
    args.image = execute(["docker", "image", "inspect", "--format", "{{.Id}}", args.image], os.environ.copy())
    if args.baseline_image:
        args.baseline_image = execute(["docker", "image", "inspect", "--format", "{{.Id}}", args.baseline_image], os.environ.copy())
    print("OPERATIONS_APPLICATION_IMAGE=" + args.image, flush=True)

    for initial_version in (None, "9"):
        verify(args, initial_version)


def verify(args, initial_version):
    print("OPERATIONS_PROFILE=" + ("same-version" if initial_version is None else "restore-V9-then-upgrade"), flush=True)
    fixture_networks = getattr(args, "fixture_networks", None)
    projects = []
    with tempfile.TemporaryDirectory(prefix="busystack-operations-") as directory:
        private = Path(directory)
        private.chmod(0o700)
        for name in ("database-password", "admin-password", "bootstrap-password", "recovery-password"):
            secret_file = private / name
            secret_file.write_text(secrets.token_urlsafe(32) + "\n")
            secret_file.chmod(0o600 if name in ("bootstrap-password", "recovery-password") else 0o444)
        baseline_image = getattr(args, "baseline_image", None) if initial_version is None else None
        initial_image = baseline_image or args.image
        override = private / "compose.override.yaml"
        override.write_text(
            "services:\n  application:\n"
            f"    image: {json.dumps(initial_image)}\n"
            "    ports: !override\n      - '127.0.0.1::8080'\n"
        )
        if fixture_networks:
            with override.open("a") as settings:
                settings.write("networks:\n  default:\n    ipam:\n      config:\n        - subnet: ${BUSYSTACK_QUALIFICATION_SUBNET:?fixture subnet required}\n")
        environment = os.environ.copy()
        if fixture_networks:
            environment["BUSYSTACK_QUALIFICATION_SUBNET"] = str(next(fixture_networks))
        environment.update(development_environment(initial_image))
        environment.update(
            COMPOSE_FILE=f"{ROOT / 'compose.yaml'}:{override}",
            COMPOSE_PROJECT_NAME="busystack-operations-" + secrets.token_hex(6),
            BUSYSTACK_DATABASE_PASSWORD_FILE=str(private / "database-password"),
            BUSYSTACK_POSTGRES_ADMIN_PASSWORD_FILE=str(private / "admin-password"),
            BUSYSTACK_PUBLIC_BASE_URL="https://calendar.example.test",
            BUSYSTACK_ISSUER="https://calendar.example.test",
            BUSYSTACK_ALLOW_INSECURE_LOCAL="false",
            BUSYSTACK_HTTP_PORT="8080",
            COMPOSE_PATH_SEPARATOR=":",
        )
        try:
            projects.append(environment.copy())
            compose(environment, "up", "-d", "--wait", "--wait-timeout", "120", "database")
            if initial_version is not None:
                # Create an historical schema, not a current initializer against missing
                # future security tables. This is explicitly a database fixture.
                # Use only the legacy migration stream from the exact image. A current
                # application startup must run through V19 before common adoption.
                assert initial_version == "9"
                compose(environment, "run", "--rm", "-T", "--no-deps",
                        "--entrypoint", "/bin/bash", "application", "-es", content="""
set -euo pipefail
cd "$(mktemp -d)"
jar xf /opt/busystack/application.jar BOOT-INF/lib BOOT-INF/classes/db/migration
cat > CreateV9.java <<'JAVA'
import java.nio.file.Files;
import java.nio.file.Path;
import org.flywaydb.core.Flyway;

class CreateV9 {
    public static void main(String[] args) throws Exception {
        var flyway = Flyway.configure()
                .dataSource(System.getenv("SPRING_DATASOURCE_URL"),
                        System.getenv("SPRING_DATASOURCE_USERNAME"),
                        Files.readString(Path.of("/run/secrets/spring.datasource.password")).strip())
                .locations("classpath:db/migration").target("9")
                .cleanDisabled(true).validateOnMigrate(true).load();
        flyway.migrate();
        if (!"9".equals(flyway.info().current().getVersion().getVersion()))
            throw new IllegalStateException("Expected a V9-only fixture");
    }
}
JAVA
java -cp 'BOOT-INF/classes:BOOT-INF/lib/*' CreateV9.java
""")
                sql(environment, "INSERT INTO accounts(id,username,display_name,password_hash,administrator) VALUES (gen_random_uuid(),'opsadmin','Operations Administrator','qualification-unusable-verifier',true);")
                print("OPERATIONS_V9_SCHEMA_ONLY_FIXTURE_NO_CURRENT_BOOTSTRAP", flush=True)
            else:
                compose(
                    environment,
                    "run",
                    "--rm",
                    "--no-deps",
                    "--user",
                    f"{os.getuid()}:{os.getgid()}",
                    "--volume",
                    f"{private / 'bootstrap-password'}:/bootstrap-password:ro",
                    "application",
                    "--spring.main.web-application-type=none",
                    "--busystack.bootstrap=true",
                    "--busystack.bootstrap-username=opsadmin",
                    "--busystack.bootstrap-password-file=/bootstrap-password",
                )
            print("OPERATIONS_SCHEMA_VERSIONS=" + sql(environment, "SELECT string_agg(version,',' ORDER BY installed_rank) FROM flyway_schema_history WHERE success AND version IS NOT NULL;"), flush=True)
            content = (
                "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n"
                "PRODID:-//BusyStack Operations Fixture//EN\r\n"
                "BEGIN:VEVENT\r\nUID:operations-recovery-fixture\r\n"
                "DTSTAMP:20261027T000000Z\r\nDTSTART:20261028T100000Z\r\n"
                "SUMMARY:Recovery verification\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n"
            ).encode()
            checksum = hashlib.sha256(content).hexdigest()
            # These are database-recovery fixtures, not issued protocol credentials.
            sql(
                environment,
                f"""BEGIN;
INSERT INTO accounts(id,username,display_name) VALUES ('22222222-2222-4222-8222-222222222222','opsreader','Operations Reader');
INSERT INTO collections(id,owner_id,name,component,revision) SELECT '11111111-1111-4111-8111-111111111111',id,'Operations fixture','VEVENT',1 FROM accounts WHERE username='opsadmin';
INSERT INTO collection_members(collection_id,account_id,permission) VALUES ('11111111-1111-4111-8111-111111111111','22222222-2222-4222-8222-222222222222','READ');
INSERT INTO calendar_resources(collection_id,name,uid,content,etag,revision) VALUES ('11111111-1111-4111-8111-111111111111','fixture.ics','operations-recovery-fixture',decode('{content.hex()}','hex'),'"{checksum}"',1);
INSERT INTO collection_changes(collection_id,revision,name,deleted) VALUES ('11111111-1111-4111-8111-111111111111',1,'fixture.ics',false);
INSERT INTO dav_credentials(id,account_id,label,verifier,expires_at) SELECT '33333333-3333-4333-8333-333333333333',id,'Operations fixture',password_hash,now()+interval '1 day' FROM accounts WHERE username='opsadmin';
INSERT INTO oauth2_registered_client(id,client_id,client_name,client_authentication_methods,authorization_grant_types,redirect_uris,scopes,client_settings,token_settings) VALUES ('operations-client','operations-client','Operations database fixture','none','authorization_code,refresh_token','http://127.0.0.1:59621/callback','dav','{{}}','{{}}');
INSERT INTO oauth_refresh_families(authorization_id,account_id,client_id,recovery_epoch,expires_at) SELECT 'operations-family',a.id,'operations-client',s.recovery_epoch,now()+interval '1 day' FROM accounts a CROSS JOIN system_state s WHERE username='opsadmin';
INSERT INTO oauth_refresh_tokens(token_hash,authorization_id,expires_at) VALUES (repeat('a',64),'operations-family',now()+interval '1 day');
INSERT INTO oauth2_authorization(id,registered_client_id,principal_name,authorization_grant_type) SELECT 'operations-grant','operations-client',id::text,'authorization_code' FROM accounts WHERE username='opsadmin';
INSERT INTO oauth2_authorization_consent(registered_client_id,principal_name,authorities) SELECT 'operations-client',id::text,'SCOPE_dav' FROM accounts WHERE username='opsadmin';
INSERT INTO user_entities(id,account_id,name,display_name) SELECT 'b3BlcmF0aW9ucw',id,'opsadmin','Operations Administrator' FROM accounts WHERE username='opsadmin';
INSERT INTO user_credentials(credential_id,user_entity_user_id,public_key,signature_count,uv_initialized,backup_eligible,public_key_credential_type,backup_state,label) VALUES ('b3BlcmF0aW9ucy1jcmVkZW50aWFs','b3BlcmF0aW9ucw',decode('00','hex'),0,true,false,'public-key',false,'Operations database fixture');
DO $fixture$ BEGIN
  IF to_regclass('public.external_identities') IS NOT NULL THEN
    INSERT INTO external_identities(issuer,subject,account_id,source,last_verified_at) VALUES ('https://identity.example.test/realms/operations','operations-subject','22222222-2222-4222-8222-222222222222','LINKED',now());
  END IF;
END; $fixture$;
DO $fixture$ BEGIN
  IF to_regclass('public.spring_session') IS NOT NULL THEN
    INSERT INTO spring_session(primary_id,session_id,creation_time,last_access_time,max_inactive_interval,expiry_time,principal_name) VALUES ('44444444-4444-4444-8444-444444444444','55555555-5555-4555-8555-555555555555',(extract(epoch FROM now())*1000)::bigint,(extract(epoch FROM now())*1000)::bigint,1800,(extract(epoch FROM now()+interval '30 minutes')*1000)::bigint,'opsadmin');
    INSERT INTO spring_session_attributes(session_primary_id,attribute_name,attribute_bytes) VALUES ('44444444-4444-4444-8444-444444444444','operations-database-fixture',decode('00','hex'));
    INSERT INTO account_recovery_codes(id,account_id,token_hash,recovery_epoch,expires_at) SELECT '66666666-6666-4666-8666-666666666666',a.id,repeat('b',64),s.recovery_epoch,now()+interval '1 day' FROM accounts a CROSS JOIN system_state s WHERE username='opsadmin';
    INSERT INTO webauthn_ceremonies(id,session_id,purpose,account_id,security_epoch,recovery_epoch,challenge_hash,expires_at) SELECT '77777777-7777-4777-8777-777777777777','55555555-5555-4555-8555-555555555555','AUTHENTICATE',a.id,a.security_epoch,s.recovery_epoch,repeat('c',64),now()+interval '1 hour' FROM accounts a CROSS JOIN system_state s WHERE username='opsadmin';
    INSERT INTO login_throttle(bucket_key,window_started,attempts,expires_at) VALUES (repeat('d',64),now(),1,now()+interval '1 hour');
  END IF;
END; $fixture$;
DO $fixture$ BEGIN
  IF to_regclass('public.dav_bindings') IS NOT NULL THEN
    INSERT INTO dav_bindings(home_id,path,display_name) SELECT id,'recovery-folder','Recovery folder ü' FROM accounts WHERE username='opsadmin';
    INSERT INTO dav_binding_properties(home_id,path,namespace,name,xml) SELECT id,'recovery-folder','urn:busystack:operations','preserved','<o:preserved xmlns:o="urn:busystack:operations">folder</o:preserved>' FROM accounts WHERE username='opsadmin';
    INSERT INTO dav_collection_properties(collection_id,namespace,name,xml) VALUES ('11111111-1111-4111-8111-111111111111','urn:busystack:operations','preserved','<o:preserved xmlns:o="urn:busystack:operations">collection</o:preserved>');
    INSERT INTO dav_resource_properties(collection_id,resource_name,namespace,name,xml) VALUES ('11111111-1111-4111-8111-111111111111','fixture.ics','urn:busystack:operations','preserved','<o:preserved xmlns:o="urn:busystack:operations">resource</o:preserved>');
  END IF;
END; $fixture$;
DO $fixture$ BEGIN
  IF to_regclass('public.sharing_groups') IS NOT NULL THEN
    INSERT INTO sharing_groups(id,name,created_by) SELECT '88888888-8888-4888-8888-888888888888','Operations group',id FROM accounts WHERE username='opsadmin';
    INSERT INTO sharing_group_members(group_id,account_id) VALUES ('88888888-8888-4888-8888-888888888888','22222222-2222-4222-8222-222222222222');
    INSERT INTO collection_group_members(collection_id,group_id,permission) VALUES ('11111111-1111-4111-8111-111111111111','88888888-8888-4888-8888-888888888888','WRITE');
    INSERT INTO dav_principals(id,kind) VALUES ('99999999-9999-4999-8999-999999999999','GROUP');
  END IF;
END; $fixture$;
DO $fixture$ BEGIN
  IF to_regclass('public.sync_continuations') IS NOT NULL THEN
    INSERT INTO sync_continuations(id,collection_id,account_id,generation,recovery_epoch,lower_revision,upper_revision,retention_floor,initial_sync,last_name)
SELECT 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',c.id,c.owner_id,c.generation,s.recovery_epoch,0,1,0,true,'' FROM collections c CROSS JOIN system_state s WHERE c.id='11111111-1111-4111-8111-111111111111';
  END IF;
END; $fixture$;
COMMIT;
""",
            )
            journal_checksum = None
            if initial_version is None and baseline_image is None:
                journal = (
                    "BEGIN:VCALENDAR\r\nVERSION:2.0\r\n"
                    "PRODID:-//BusyStack Operations Fixture//EN\r\n"
                    "BEGIN:VJOURNAL\r\nUID:operations-journal-fixture\r\n"
                    "DTSTAMP:20261125T000000Z\r\nDESCRIPTION;LANGUAGE=en:Journal entry\r\n"
                    "DESCRIPTION;LANGUAGE=fr:Entrée\r\nEND:VJOURNAL\r\nEND:VCALENDAR\r\n"
                ).encode()
                journal_checksum = hashlib.sha256(journal).hexdigest()
                sql(environment, f"""BEGIN;
INSERT INTO collections(id,owner_id,name,component,revision)
  SELECT '55555555-5555-4555-8555-555555555555',id,'Journal recovery fixture','VJOURNAL',1
  FROM accounts WHERE username='opsadmin';
INSERT INTO calendar_resources(collection_id,name,uid,content,etag,revision)
  VALUES ('55555555-5555-4555-8555-555555555555','journal.ics','operations-journal-fixture',
          decode('{journal.hex()}','hex'),'"{journal_checksum}"',1);
COMMIT;""")
            epoch = sql(environment, "SELECT recovery_epoch FROM system_state WHERE id=1;")
            initial_verifier = sql(environment, "SELECT password_hash FROM accounts WHERE username='opsadmin';")
            has_federation = sql(environment, "SELECT to_regclass('public.external_identities') IS NOT NULL;") == "t"
            has_groups = sql(environment, "SELECT to_regclass('public.sharing_groups') IS NOT NULL;") == "t"
            has_bindings = sql(environment, "SELECT to_regclass('public.dav_bindings') IS NOT NULL;") == "t"
            has_sessions = sql(environment, "SELECT to_regclass('public.spring_session') IS NOT NULL;") == "t"
            account_generation = sql(environment, "SELECT security_epoch FROM accounts WHERE username='opsadmin';") if has_sessions else None
            archive = private / "recovery.dump"
            if initial_version is not None:
                assert sql(environment, "SELECT max(version::integer) FROM flyway_schema_history WHERE version IS NOT NULL;") == "9"
                assert sql(environment, "SELECT to_regclass('public.sync_continuations') IS NULL;") == "t"
                execute(["./scripts/backup.sh", str(archive)], environment)
                print("OPERATIONS_V9_ARCHIVE_CREATED_BEFORE_CURRENT_STARTUP", flush=True)
            if baseline_image:
                compose(environment, "up", "-d", "--no-build", "--wait", "--wait-timeout", "240", "application")
                checks(environment)
                baseline_data = sql(environment, "SELECT encode(content,'hex') || etag FROM calendar_resources ORDER BY collection_id,name;")
                baseline_history = sql(environment, "SELECT json_agg(row_to_json(h) ORDER BY installed_rank) FROM flyway_schema_history h;")
                compose(environment, "stop", "application")
                override.write_text(override.read_text().replace(json.dumps(initial_image), json.dumps(args.image)))
                print("OPERATIONS_REPLACING_INTERNAL_BASELINE=" + baseline_image + "; corrected=" + args.image, flush=True)
            compose(environment, "up", "-d", "--no-build", "--wait", "--wait-timeout", "240", "application")
            checks(environment)
            if baseline_image:
                actual = execute(["docker", "inspect", "--format", "{{.Image}}", compose(environment, "ps", "--quiet", "application")], environment)
                assert actual == args.image
                assert sql(environment, "SELECT encode(content,'hex') || etag FROM calendar_resources ORDER BY collection_id,name;") == baseline_data
                upgraded_history = json.loads(sql(environment, "SELECT json_agg(row_to_json(h) ORDER BY installed_rank) FROM flyway_schema_history h;"))
                previous_history = json.loads(baseline_history)
                assert upgraded_history[:len(previous_history)] == previous_history
                assert [row['version'] for row in upgraded_history] == [str(n) for n in range(1, 20)]
                assert sql(environment, "SELECT initialized FROM installation_state WHERE id=1;") == "t"
                print("OPERATIONS_BASELINE_REPLACEMENT_PRESERVED_DATA_ETAGS_AND_PRIOR_MIGRATION_HISTORY_ADDED_V15_V16_V17_V18_V19", flush=True)
            compose(environment, "restart", "application")
            compose(environment, "up", "-d", "--no-build", "--wait", "--wait-timeout", "240", "application")
            checks(environment)
            if initial_version is None:
                sql(environment, """INSERT INTO browser_issuance_intents
                    (id,account_id,security_epoch,purpose,context,expires_at)
                    SELECT gen_random_uuid(),id,security_epoch,'APPLICATION_PASSWORD','generic:security',now()+interval '15 minutes'
                    FROM accounts WHERE username='opsadmin';""")
                assert sql(environment, "SELECT count(*) FROM browser_issuance_intents;") == "1"
                sql(environment, """INSERT INTO browser_flow_state(scope,section,payload,expires_at)
                    VALUES ('ops-browser-scope','journey','{}',now()+interval '15 minutes');""")
                assert sql(environment, "SELECT count(*) FROM browser_flow_state;") == "1"
                execute(["./scripts/backup.sh", str(archive)], environment)
            execute(["./scripts/backup.sh", str(archive)], environment, expected=2)
            compose(environment, "stop", "application")
            execute(["./scripts/restore.sh", str(archive)], environment, expected=2)

            restored = environment.copy()
            restored["COMPOSE_PROJECT_NAME"] += "-restore"
            if fixture_networks:
                restored["BUSYSTACK_QUALIFICATION_SUBNET"] = str(next(fixture_networks))
            projects.append(restored)
            compose(restored, "up", "-d", "--wait", "--wait-timeout", "120", "database")
            # An incomplete dump can have a matching checksum if it was transferred with
            # a freshly generated sidecar. The producer must exit before the final COMMIT.
            if initial_version is None:
                truncated = private / "truncated.dump"
                data = archive.read_bytes()
                truncated.write_bytes(data[:len(data)//2])
                sidecar = private / "truncated.dump.sha256"
                for candidate in (archive, truncated):
                    sidecar.write_text(hashlib.sha256(candidate.read_bytes()).hexdigest() + "  " + candidate.name + "\n")
                    failed = subprocess.run(["./scripts/restore.sh", str(truncated)], cwd=ROOT,
                        env=restored, text=True, capture_output=True, timeout=300)
                    assert failed.returncode != 0 and "Restored database" not in failed.stdout
                    assert sql(restored, "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema');") == "0"
                print("OPERATIONS_MISMATCHED_SIDECAR_AND_PARTIAL_DUMP_ROLLED_BACK", flush=True)
            execute(["./scripts/restore.sh", str(archive)], restored)
            if initial_version is None:
                assert sql(restored, "SELECT count(*) FROM browser_issuance_intents;") == "0"
                print("OPERATIONS_RESTORED_ISSUANCE_INTENTS_CLEARED", flush=True)
                assert sql(restored, "SELECT count(*) FROM browser_flow_state;") == "0"
                print("OPERATIONS_RESTORED_BROWSER_FLOWS_CLEARED", flush=True)
            if journal_checksum is not None:
                assert sql(restored, """SELECT c.component || '|' || encode(sha256(r.content),'hex')
                    || '|' || r.etag FROM calendar_resources r JOIN collections c ON c.id=r.collection_id
                    JOIN calendar_resource_versions v ON v.collection_id=r.collection_id
                        AND v.name=r.name AND v.revision=r.revision AND v.content=r.content AND v.etag=r.etag
                    JOIN dav_bindings b ON b.collection_id=c.id AND b.home_id=c.owner_id
                    WHERE r.uid='operations-journal-fixture';""") == (
                        f'VJOURNAL|{journal_checksum}|"{journal_checksum}"')
                print("OPERATIONS_JOURNAL_BYTES_ETAG_COMPONENT_HISTORY_AND_BINDING_PRESERVED", flush=True)
            if initial_version is not None:
                assert sql(restored, "SELECT max(version::integer) FROM flyway_schema_history WHERE version IS NOT NULL;") == "9"
                assert sql(restored, "SELECT count(*) FROM accounts WHERE enabled;") == "0"
                assert sql(restored, "SELECT (SELECT count(*) FROM dav_credentials)+(SELECT count(*) FROM spring_session)+(SELECT count(*) FROM user_credentials)+(SELECT count(*) FROM oauth2_authorization);") == "0"
                # Migrate only after V9 recovery invalidation. All users stay disabled during startup.
                compose(restored, "up", "-d", "--no-build", "--wait", "--wait-timeout", "240", "application")
                checks(restored)
                assert sql(restored, "SELECT count(*) FROM accounts WHERE enabled;") == "0"
                assert sql(restored, "SELECT string_agg(version,',' ORDER BY installed_rank) FROM flyway_schema_history WHERE success AND version IS NOT NULL;") == "1,2,3,4,5,6,7,8,9,10,11,12,13,14,15,16,17,18,19"
                compose(restored, "stop", "application")
                print("OPERATIONS_V9_INVALIDATION_THEN_STARTUP_UPGRADE_TO_V19_PASSED", flush=True)
            result = json.loads(
                sql(
                    restored,
                    """SELECT json_build_object(
'accounts',(SELECT count(*) FROM accounts),
'enabled_accounts',(SELECT count(*) FROM accounts WHERE enabled),
'owner',(SELECT a.username FROM accounts a JOIN collections c ON c.owner_id=a.id WHERE c.component='VEVENT'),
'permission',(SELECT permission FROM collection_members),
'content_sha256',(SELECT encode(sha256(content),'hex') FROM calendar_resources WHERE name='fixture.ics'),
'epoch',(SELECT recovery_epoch::text FROM system_state),
'credentials',(SELECT count(*) FROM dav_credentials),
'continuations',(SELECT count(*) FROM sync_continuations),
'versions',(SELECT count(*) FROM calendar_resource_versions),
'history_properties',(SELECT count(*) FROM calendar_resource_version_properties),
'registered_clients',(SELECT count(*) FROM oauth2_registered_client),
'grants',(SELECT count(*) FROM oauth2_authorization),
'consents',(SELECT count(*) FROM oauth2_authorization_consent),
'passkeys',(SELECT count(*) FROM user_credentials),
'active_families',(SELECT count(*) FROM oauth_refresh_families WHERE revoked_at IS NULL),
'history',(SELECT count(*) FROM collection_changes),
'tables_not_owned_by_app',(SELECT count(*) FROM pg_tables WHERE schemaname='public' AND tableowner <> 'busystack'));""",
                )
            )
            assert result["accounts"] == 2 and result["owner"] == "opsadmin"
            assert result["registered_clients"] == 1
            assert result["permission"] == "READ" and result["content_sha256"] == checksum
            assert result["epoch"] != epoch and result["history"] == 1
            assert result["continuations"] == 0
            assert result["versions"] == (2 if journal_checksum is not None else 1)
            assert result["history_properties"] == 1
            for key in ("enabled_accounts", "credentials", "grants", "consents", "passkeys", "active_families", "tables_not_owned_by_app"):
                assert result[key] == 0, key
            if has_federation:
                mapping = sql(restored, "SELECT issuer || '|' || subject || '|' || account_id::text || '|' || (last_verified_at < now() - interval '24 hours')::text FROM external_identities;")
                assert mapping == "https://identity.example.test/realms/operations|operations-subject|22222222-2222-4222-8222-222222222222|true"
            if has_groups:
                groups = json.loads(sql(restored, """SELECT json_build_object(
'name',(SELECT name FROM sharing_groups WHERE id='88888888-8888-4888-8888-888888888888'),
'creator',(SELECT a.username FROM sharing_groups g JOIN accounts a ON a.id=g.created_by WHERE g.id='88888888-8888-4888-8888-888888888888'),
'member',(SELECT a.username FROM sharing_group_members m JOIN accounts a ON a.id=m.account_id WHERE m.group_id='88888888-8888-4888-8888-888888888888'),
'permission',(SELECT permission FROM collection_group_members),
'effective_permission',(SELECT permission FROM collection_effective_members WHERE account_id='22222222-2222-4222-8222-222222222222'),
'retired_principal',(SELECT kind FROM dav_principals WHERE id='99999999-9999-4999-8999-999999999999'));"""))
                assert groups == {'name': 'Operations group', 'creator': 'opsadmin', 'member': 'opsreader', 'permission': 'WRITE', 'effective_permission': 'WRITE', 'retired_principal': 'GROUP'}
            if has_bindings:
                binding_data = json.loads(sql(restored, """SELECT json_build_object(
'bindings',(SELECT count(*) FROM dav_bindings),
'folder',(SELECT display_name FROM dav_bindings WHERE path='recovery-folder'),
'owner_path',(SELECT path FROM dav_bindings b JOIN accounts a ON a.id=b.home_id WHERE a.username='opsadmin' AND b.collection_id='11111111-1111-4111-8111-111111111111'),
'folder_xml',(SELECT xml FROM dav_binding_properties WHERE namespace='urn:busystack:operations'),
'collection_xml',(SELECT xml FROM dav_collection_properties WHERE namespace='urn:busystack:operations'),
'resource_xml',(SELECT xml FROM dav_resource_properties WHERE namespace='urn:busystack:operations'));"""))
                assert binding_data['bindings'] == (4 if journal_checksum is not None else 3)
                assert binding_data['folder'] == 'Recovery folder ü'
                assert binding_data['owner_path'] == '11111111-1111-4111-8111-111111111111'
                for key, value in [('folder_xml', 'folder'), ('collection_xml', 'collection'), ('resource_xml', 'resource')]:
                    assert binding_data[key] == '<o:preserved xmlns:o="urn:busystack:operations">' + value + '</o:preserved>'
            if has_sessions:
                assert sql(restored, "SELECT (SELECT count(*) FROM spring_session)+(SELECT count(*) FROM spring_session_attributes)+(SELECT count(*) FROM account_recovery_codes)+(SELECT count(*) FROM webauthn_ceremonies)+(SELECT count(*) FROM login_throttle);") == "0"
                assert sql(restored, "SELECT security_epoch FROM accounts WHERE username='opsadmin';") != account_generation
            assert sql(restored, "SELECT initialized AND code_verifier IS NULL FROM installation_state WHERE id=1;") == "t"
            print("OPERATIONS_RESTORED_INITIALIZATION_REMAINS_CLOSED", flush=True)
            compose(
                restored,
                "run", "--rm", "--no-deps", "--user", f"{os.getuid()}:{os.getgid()}",
                "--volume", f"{private / 'recovery-password'}:/recovery-password:ro", "application",
                "--spring.main.web-application-type=none", "--busystack.recover-account=true",
                "--busystack.recovery-username=opsadmin", "--busystack.recovery-password-file=/recovery-password",
            )
            assert sql(restored, "SELECT count(*) FROM accounts WHERE enabled;") == "1"
            assert sql(restored, "SELECT enabled FROM accounts WHERE username='opsadmin';") == "t"
            assert sql(restored, "SELECT password_hash FROM accounts WHERE username='opsadmin';") != initial_verifier
            if has_federation:
                external_arguments = ["run", "--rm", "--no-deps", "application",
                    "--spring.main.web-application-type=none", "--busystack.recover-external-account=true",
                    "--busystack.recovery-username=opsreader", "--busystack.recovery-issuer=https://identity.example.test/realms/operations"]
                execute(["docker", "compose", *external_arguments, "--busystack.recovery-subject=wrong-subject"], restored, expected=1)
                assert sql(restored, "SELECT enabled FROM accounts WHERE username='opsreader';") == "f"
                compose(restored, *external_arguments, "--busystack.recovery-subject=operations-subject")
                assert sql(restored, "SELECT enabled AND password_hash IS NULL FROM accounts WHERE username='opsreader';") == "t"
                assert sql(restored, "SELECT count(*) FROM accounts WHERE enabled;") == "2"
            compose(restored, "up", "-d", "--no-build", "--wait", "--wait-timeout", "240", "application")
            checks(restored)
            if initial_version is None:
                compose(environment, "stop", "application")
                negative_restores(environment, private, projects, fixture_networks)
            print("PASS: packaged startup, non-root/read-only runtime, probes, configured discovery/issuer, DAV challenge, restart, database backup/restore, data/ownership/share preservation, restored credential/grant invalidation, controlled local/external account recovery (including rejected external subject mismatch).")
            print("Not qualified here: interactive authentication, HTTP calendar/task content operations, HTTPS/proxy paths or independent clients.")
        except Exception:
            for created in reversed(projects):
                try:
                    private_values = [
                        file.read_text().strip() for file in private.iterdir()
                        if file.is_file() and "password" in file.name
                    ]
                    application = compose(created, "ps", "--all", "--quiet", "application")
                    if application:
                        state = json.loads(execute(["docker", "inspect", application], created))[0]
                        print("OPERATIONS_FAILURE_STATE=" + json.dumps(failure_state(state, private_values)), flush=True)
                    logs = compose(created, "logs", "--no-log-prefix", "--tail", "120", "application")
                    print("OPERATIONS_APPLICATION_DIAGNOSTICS=" + json.dumps(startup_diagnostics(logs, private_values)), flush=True)
                except (RuntimeError, ValueError, KeyError, subprocess.TimeoutExpired):
                    print("OPERATIONS_FAILURE_DIAGNOSTICS_UNAVAILABLE", flush=True)
            raise
        finally:
            for created in reversed(projects):
                compose(created, "down", "--volumes", "--remove-orphans", "--timeout", "10")


def negative_restores(source, private, projects, networks=None):
    """Malformed histories are restored only into new owned DBs, never started as applications."""
    assert "application" not in compose(source, "ps", "--status", "running", "--services").splitlines()
    original = sql(source, "SELECT json_agg(row_to_json(h) ORDER BY installed_rank) FROM flyway_schema_history h;")
    escaped = original.replace("'", "''")
    restore_history = "DELETE FROM flyway_schema_history; INSERT INTO flyway_schema_history SELECT * FROM json_populate_recordset(NULL::flyway_schema_history,'" + escaped + "'::json);"
    appended = "INSERT INTO flyway_schema_history(installed_rank,version,description,type,script,checksum,installed_by,execution_time,success) SELECT max(installed_rank)+1,{version},'Deliberate negative fixture','SQL','negative.sql',0,'busystack',0,true FROM flyway_schema_history;"
    cases = [
        ("future", appended.format(version="'20'"), "supports schema versions 1 through 19"),
        ("failed", "UPDATE flyway_schema_history SET success=false WHERE version='13';", "Failed migration history"),
        ("gap", "DELETE FROM flyway_schema_history WHERE version='6';", "Gap in migration history"),
        ("duplicate", appended.format(version="'13'"), "Duplicate migration versions"),
        ("missing-v1", "DELETE FROM flyway_schema_history WHERE version='1';", "Missing V1 migration history"),
    ]
    for schema, name, next_version in (
        ("dav_common_migrations", "identity", "2"),
        ("caldav_migrations", "CalDAV", "3"),
    ):
        table = schema + ".flyway_schema_history"
        mutation = appended.replace("flyway_schema_history", table).format(version="'" + next_version + "'")
        cases.append(("future-" + name.lower(), mutation, "Unsupported " + name + " migration history"))
    for label, mutation, message in cases:
        archive = private / ("invalid-" + label + ".dump")
        try:
            sql(source, mutation)
            execute(["./scripts/backup.sh", str(archive)], source)
        finally:
            if label.startswith("future-"):
                table = ("dav_common_migrations" if label == "future-identity" else "caldav_migrations") + ".flyway_schema_history"
                sql(source, "DELETE FROM " + table + " WHERE script='negative.sql';")
            else:
                sql(source, restore_history)
        target = source.copy()
        target["COMPOSE_PROJECT_NAME"] += "-negative-" + label
        if networks:
            target["BUSYSTACK_QUALIFICATION_SUBNET"] = str(next(networks))
        projects.append(target)
        compose(target, "up", "-d", "--wait", "--wait-timeout", "120", "database")
        result = subprocess.run(["./scripts/restore.sh", str(archive)], cwd=ROOT, env=target,
            text=True, capture_output=True, timeout=300)
        assert result.returncode != 0, label + " history incorrectly restored successfully"
        assert message in result.stderr, (label, result.stderr[-1000:])
        assert "Restored database, disabled all accounts" not in result.stdout
        assert "application" not in compose(target, "ps", "--status", "running", "--services").splitlines()
        # Nonempty targets are refused. A rejected restore must not leave an activated
        # account, credential, or even a partially restored schema behind.
        assert sql(target, "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema');") == "0"
        print("OPERATIONS_UNSUPPORTED_HISTORY_REJECTED=" + label + "; application remains stopped; no success message", flush=True)
        compose(target, "down", "--volumes", "--remove-orphans", "--timeout", "10")
        projects.remove(target)
    assert sql(source, "SELECT json_agg(row_to_json(h) ORDER BY installed_rank) FROM flyway_schema_history h;") == original


if __name__ == "__main__":
    main()
