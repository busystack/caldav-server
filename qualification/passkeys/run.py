#!/usr/bin/env python3
"""Qualify actual browser WebAuthn/MFA over disposable localhost TLS on Linux."""

import argparse
import hashlib
import importlib.util
import json
import os
import re
from pathlib import Path
import secrets
import selectors
import socket
import ssl
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request
import proxy
import tls
import oidc
import recovery
import sharing_capacity


ROOT = Path(__file__).resolve().parents[2]
spec = importlib.util.spec_from_file_location("operations", ROOT / "scripts/verify-operations.py")
operations = importlib.util.module_from_spec(spec)
spec.loader.exec_module(operations)


def ready(base, ca, public_proxy=False, check_path=None, timeout=240):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        try:
            path = check_path or ("/login" if public_proxy else "/actuator/health/readiness")
            with tls.opener(ca).open(base + path, timeout=2) as response:
                if response.status == 200 and (public_proxy or check_path is not None or json.load(response)["status"] == "UP"):
                    return
        except urllib.error.HTTPError as error:
            if error.code != 503 and not (public_proxy and error.code in (502, 504)):
                raise
        except urllib.error.URLError as error:
            if isinstance(error.reason, ssl.SSLCertVerificationError):
                raise
        except (TimeoutError, ConnectionError):
            pass
        # Poll a concrete readiness condition with an explicit deadline.
        threading.Event().wait(0.25)
    raise RuntimeError("Packaged TLS endpoint did not become ready within " + str(timeout) + " seconds")


def certificates(directory, environment):
    password = directory / "server-password"
    password.write_text(secrets.token_urlsafe(32))
    password.chmod(0o444)
    execute = lambda arguments: operations.execute(["openssl", *arguments], environment)
    execute(["req", "-x509", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", str(directory / "ca.key"), "-out", str(directory / "ca.pem"), "-days", "2", "-subj", "/CN=BusyStack disposable browser CA", "-addext", "basicConstraints=critical,CA:TRUE", "-addext", "keyUsage=critical,keyCertSign,cRLSign"])
    execute(["req", "-new", "-newkey", "ec", "-pkeyopt", "ec_paramgen_curve:P-256", "-nodes", "-keyout", str(directory / "server.key"), "-out", str(directory / "server.csr"), "-subj", "/CN=localhost"])
    (directory / "extensions").write_text("subjectAltName=DNS:localhost,IP:127.0.0.1,DNS:app.busystack.test,DNS:idp.identity.test\nextendedKeyUsage=serverAuth\nkeyUsage=digitalSignature\nbasicConstraints=CA:FALSE\n")
    execute(["x509", "-req", "-in", str(directory / "server.csr"), "-CA", str(directory / "ca.pem"), "-CAkey", str(directory / "ca.key"), "-CAcreateserial", "-out", str(directory / "server.pem"), "-days", "2", "-sha256", "-extfile", str(directory / "extensions")])
    execute(["pkcs12", "-export", "-name", "server", "-inkey", str(directory / "server.key"), "-in", str(directory / "server.pem"), "-certfile", str(directory / "ca.pem"), "-out", str(directory / "server.p12"), "-passout", "file:" + str(password)])
    (directory / "server.p12").chmod(0o444)


APPLICATION = "/opt/busystack/application.jar"
PUBLISHED = {
    "0.1.0": "bff028ac0072134458710e22e63ce433f96d4fd2619b217049d619c998151792",
    "0.2.0": "3f06168b844ea13f2de1a1614f673051c23fbfd991e5f57744105b7f1bc434a5",
}


def check_running_jar(environment, expected):
    actual = operations.compose(environment, "exec", "-T", "application", "sha256sum", APPLICATION)
    if actual.split()[0] != expected:
        raise RuntimeError("Unexpected executable in running application")
    print("RUNNING_APPLICATION_SHA256=" + expected, flush=True)


def upgrade_accounts(environment, federated, migrated):
    """Bind each fixture account, epoch, registration, original public key and provider link."""
    local_format = "{pbkdf2-sha256-600k}%" if migrated else "$2%"
    identities = {}
    predicates = {
        "local": "a.username='browseradmin' AND a.administrator AND e.account_id IS NULL "
                 f"AND a.password_hash LIKE '{local_format}'"
    }
    if federated:
        predicates["federated"] = (
            f"a.username='{oidc.INTERNAL_USERNAME}' AND NOT a.administrator AND a.password_hash IS NULL "
            f"AND e.subject='{oidc.SUBJECT}' AND e.source='ALLOWLIST'"
        )
    for role, condition in predicates.items():
        # Do not read passwords, credential bytes or any identifiers into the transcript.
        value = operations.sql(environment, f"""
            SELECT encode(sha256(convert_to(jsonb_build_array(
                a.id, a.security_epoch, u.id, c.credential_id, encode(c.public_key,'hex'),
                e.issuer, e.subject, e.source)::text, 'UTF8')), 'hex')
            FROM accounts a JOIN user_entities u ON u.account_id=a.id
            JOIN user_credentials c ON c.user_entity_user_id=u.id
            LEFT JOIN external_identities e ON e.account_id=a.id
            WHERE a.enabled AND {condition};
        """)
        if not re.fullmatch("[0-9a-f]{64}", value):
            raise RuntimeError(f"Expected one {role} account and key with the required verifier and role")
        identities[role] = value
    return identities


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--application-image", required=True)
    parser.add_argument("--upgrade-from", choices=[*PUBLISHED, "pre-extraction"])
    parser.add_argument("--old-jar", type=Path, help="Historical executable mounted only for the first application")

    parser.add_argument("--browser-image", default="busystack-passkey-browser:qualification")
    parser.add_argument("--context-path", choices=("", "/team"), default="")
    parser.add_argument("--proxy", action="store_true", help="Use pinned Nginx HTTPS termination and the /team prefix")
    parser.add_argument("--oidc", action="store_true", help="Also qualify a real Keycloak login across distinct reserved test sites")
    parser.add_argument("--restore", action="store_true", help="Qualify actual HTTPS authentication, content and sync after restoring an older database")
    parser.add_argument("--groups", action="store_true", help="Require the V9 group-management and owner-sharing browser workflow")
    parser.add_argument("--portability-crash", action="store_true", help="Kill the owned application during an actual import transaction and verify rollback/restart/fresh import")
    parser.add_argument("--gnome", action="store_true", help="Also drive the installed GNOME connection wizard in an isolated home/DBus/private Xvfb session")
    parser.add_argument("--gnome-only", action="store_true", help="Target only real MFA, portal collection/credential setup and the native GNOME connection wizard")
    parser.add_argument("--workload", action="store_true", help="Measure the bounded independent-client workload during local HTTPS restoration")
    parser.add_argument("--clients", action="store_true", help="Run existing Python/native Thunderbird correctness profiles on the packaged server, without performance workload")
    parser.add_argument("--client-python", default=os.environ.get("BUSYSTACK_CLIENT_PYTHON", str(ROOT / ".client-venv/bin/python")))
    parser.add_argument("--evidence-directory", type=Path, default=ROOT / "target/qualification/portal-browser",
                        help="Parent directory for local browser qualification evidence")
    parser.add_argument("--workload-output", default=str(ROOT / "target/qualification/workload.json"))
    parser.add_argument("--strict-sync-depth", action="store_true", help="Use strict installation defaults instead of client compatibility")
    parser.add_argument("--thunderbird-binary", default=os.environ.get("BUSYSTACK_THUNDERBIRD_BINARY", str(ROOT / ".client-tools/thunderbird/thunderbird")))
    args = parser.parse_args()
    if bool(args.upgrade_from) != bool(args.old_jar):
        parser.error("--upgrade-from and --old-jar must be supplied together")
    if args.upgrade_from and (args.restore or args.gnome or args.gnome_only or args.portability_crash):
        parser.error("Run the ordinary upgrade independently of restore, GNOME and crash profiles")
    if args.gnome_only:
        if args.groups or args.oidc or args.restore or args.workload or args.clients or args.strict_sync_depth or args.portability_crash:
            parser.error("--gnome-only is a separate targeted setup profile; run full browser/security profiles independently")
        args.gnome = True
    if args.gnome and args.oidc:
        parser.error("The installed GNOME fixture uses localhost TLS, not the browser container's reserved OIDC hostnames")
    if args.clients and (not args.restore or args.oidc or args.strict_sync_depth):
        parser.error("--clients requires local --restore and the explicit client synchronization compatibility profile")
    if args.clients and (not Path(args.client_python).is_file() or not os.access(args.thunderbird_binary, os.X_OK)):
        parser.error("--clients requires the pinned Python environment and native Thunderbird binary")
    if args.workload and args.strict_sync_depth:
        parser.error("Independent client workload requires the explicit client sync accommodation; strict override has its own protocol checks")
    if args.workload and (not args.restore or args.oidc):
        parser.error("--workload requires the local --restore profile")
    if args.workload and not Path(args.client_python).is_file():
        parser.error("--workload requires the pinned independent-client Python environment")
    if args.workload and not os.access(args.thunderbird_binary, os.X_OK):
        parser.error("--workload requires the pinned native Thunderbird binary; use install-thunderbird.sh or --thunderbird-binary")
    if args.restore:
        args.proxy = True
    if args.oidc:
        args.proxy = True
    if args.proxy:
        args.context_path = "/team"
    if os.uname().sysname != "Linux":
        parser.error("This fixture requires Linux Docker host networking; it does not silently skip")
    for image in (args.application_image, args.browser_image):
        if not image or any(character.isspace() for character in image):
            parser.error("Image references must not contain whitespace")
    environment = os.environ.copy()
    environment.update(operations.development_environment(args.application_image))
    operations.execute(["docker", "info"], environment)
    args.application_image = operations.execute(["docker", "image", "inspect", "--format", "{{.Id}}", args.application_image], environment)
    args.browser_image = operations.execute(["docker", "image", "inspect", "--format", "{{.Id}}", args.browser_image], environment)
    print("BROWSER_APPLICATION_IMAGE=" + args.application_image, flush=True)
    print("BROWSER_FIXTURE_IMAGE=" + args.browser_image, flush=True)
    print("BROWSER_PROFILE=" + ("proxy-cross-site-oidc" if args.oidc else "proxy-team" if args.proxy else "embedded-tls" + args.context_path), flush=True)
    print("BROWSER_GROUP_WORKFLOW=" + ("required" if args.groups else "unexecuted"), flush=True)
    print("HTTPS_RESTORE_WORKFLOW=" + ("required" if args.restore else "unexecuted"), flush=True)
    print("DAV_SYNC_DEPTH_INPUT=" + ("strict installation defaults" if args.strict_sync_depth else "explicit true client compatibility"), flush=True)
    with tempfile.TemporaryDirectory(prefix="busystack-browser-") as temporary:
        directory = Path(temporary)
        directory.chmod(0o700)
        for name in ("database-password", "admin-password", "bootstrap-password", "restore-password", "reader-restore-password"):
            path = directory / name
            path.write_text(secrets.token_urlsafe(32) + "\n")
            path.chmod(0o600 if name in ("bootstrap-password", "restore-password", "reader-restore-password") else 0o444)
        certificates(directory, environment)
        with socket.socket() as listener:
            listener.bind(("127.0.0.1", 0))
            port = listener.getsockname()[1]
        hostname = "app.busystack.test" if args.oidc else "localhost"
        base = f"https://{hostname}:{port}{args.context_path}"
        override = directory / "compose.override.yaml"
        override.write_text(
            "services:\n  application:\n"
            f"    image: {json.dumps(args.application_image)}\n"
            f"    ports: !override\n      - '127.0.0.1:{port}:8443'\n"
            "    environment:\n      SERVER_PORT: '8443'\n      SERVER_SSL_ENABLED: 'true'\n"
            "      SERVER_SSL_KEY_STORE: file:/tls/server.p12\n      SERVER_SSL_KEY_STORE_TYPE: PKCS12\n"
            f"    volumes:\n      - {json.dumps(str(directory / 'server.p12') + ':/tls/server.p12:ro')}\n"
            "    secrets:\n      - source: test_keystore_password\n        target: server.ssl.key-store-password\n"
            "    healthcheck:\n      disable: true\n"
            f"secrets:\n  test_keystore_password:\n    file: {json.dumps(str(directory / 'server-password'))}\n"
        )
        if args.proxy:
            override.write_text(proxy.override(ROOT, directory, args.application_image, base, port))
        project = "busystack-browser-" + secrets.token_hex(6)
        browser_name = project + "-chromium"
        environment.update(
            COMPOSE_FILE=f"{ROOT / 'compose.yaml'}:{override}",
            COMPOSE_PROJECT_NAME=project,
            COMPOSE_PATH_SEPARATOR=":",
            BUSYSTACK_DATABASE_PASSWORD_FILE=str(directory / "database-password"),
            BUSYSTACK_POSTGRES_ADMIN_PASSWORD_FILE=str(directory / "admin-password"),
            BUSYSTACK_PUBLIC_BASE_URL=base,
            BUSYSTACK_ISSUER=base,
            BUSYSTACK_HTTP_PORT="8080",
            BUSYSTACK_ALLOW_INSECURE_LOCAL="false",
        )
        environment.pop("BUSYSTACK_DAV_ALLOW_SYNC_DEPTH_ONE", None)
        environment.pop("BUSYSTACK_DAV_REPAIR_LOCAL_OBSERVANCE_UNTIL", None)
        if not args.strict_sync_depth:
            environment["BUSYSTACK_DAV_ALLOW_SYNC_DEPTH_ONE"] = "true"
            environment["BUSYSTACK_DAV_REPAIR_LOCAL_OBSERVANCE_UNTIL"] = "true"
        issuer = None
        if args.oidc:
            operations.execute(["docker", "image", "inspect", oidc.IMAGE], environment)
            upstream_override, issuer = oidc.configure(
                ROOT, directory, base, operations.execute, environment)
            environment["COMPOSE_FILE"] += ":" + str(upstream_override)
        candidate_compose = environment["COMPOSE_FILE"]
        if args.upgrade_from:
            old = directory / "old.jar"
            old.write_bytes(args.old_jar.read_bytes())
            old.chmod(0o444)
            original = hashlib.sha256(old.read_bytes()).hexdigest()
            if args.upgrade_from in PUBLISHED and original != PUBLISHED[args.upgrade_from]:
                raise RuntimeError("Historical release checksum mismatch")
            candidate = operations.execute(["docker", "run", "--rm", "--entrypoint", "sha256sum",
                args.application_image, APPLICATION], environment).split()[0]
            if original == candidate:
                raise RuntimeError("Upgrade requires two different executables")
            print("UPGRADE_FROM=" + args.upgrade_from, flush=True)
            overlay = directory / "legacy.yaml"
            overlay.write_text("services:\n  application:\n    volumes:\n      - "
                + json.dumps(str(old) + ":" + APPLICATION + ":ro") + "\n")
            environment["COMPOSE_FILE"] += ":" + str(overlay)
        environments = [environment.copy()]
        checkpoint = recovery.Checkpoint(ROOT, directory, operations, base, oidc if args.oidc else None, issuer, environments) if args.restore else None
        if checkpoint is not None:
            if args.clients:
                checkpoint.clients = {"python": args.client_python, "thunderbird": args.thunderbird_binary,
                    "image": args.application_image}
            checkpoint.exchange.touch(mode=0o600)
            if args.workload:
                checkpoint.workload = {"python": args.client_python, "output": args.workload_output, "thunderbird": args.thunderbird_binary}
        evidence = args.evidence_directory.resolve() / project
        evidence.mkdir(parents=True, mode=0o700)
        browser = None
        sharing_load = None
        try:
            operations.compose(environment, "up", "-d", "--wait", "--wait-timeout", "120", "database")
            if args.oidc:
                operations.compose(environment, "up", "-d", "--no-build", "upstream")
                # The application may resolve trusted issuer metadata at startup; establish the
                # real provider readiness condition first, rather than depending on restart timing.
                ready(issuer, directory / "ca.pem", False, "/.well-known/openid-configuration", timeout=480)
                with tls.opener(directory / "ca.pem").open(issuer + "/.well-known/openid-configuration", timeout=10) as response:
                    assert json.load(response)["issuer"] == issuer
                print("UPSTREAM_HTTPS_METADATA_READY", flush=True)
            operations.compose(environment, "run", "--rm", "--no-deps", "--user", f"{os.getuid()}:{os.getgid()}", "--volume", f"{directory / 'bootstrap-password'}:/bootstrap-password:ro", "application", "--spring.main.web-application-type=none", "--busystack.bootstrap=true", "--busystack.bootstrap-username=browseradmin", "--busystack.bootstrap-password-file=/bootstrap-password")
            operations.compose(environment, "up", "-d", "--no-build", "application")
            if args.proxy:
                operations.compose(environment, "up", "-d", "--no-build", "--wait", "--wait-timeout", "240", "reverse-proxy")
            ready(base, directory / "ca.pem", args.proxy)
            if args.upgrade_from:
                check_running_jar(environment, original)
            tls.verify_profile(base, directory / "ca.pem")
            if args.proxy:
                proxy.verify(base, directory / "ca.pem")
            try:
                tls.opener().open(base + "/actuator/health/readiness", timeout=3)
            except urllib.error.URLError as error:
                assert isinstance(error.reason, ssl.SSLCertVerificationError)
            else:
                raise AssertionError("Disposable CA was unexpectedly trusted without isolated configuration")
            browser_command = ["docker", "run", "--rm", "--name", browser_name, "--network", "host", "--interactive", "--volume", f"{directory / 'ca.pem'}:/fixture/ca.pem:ro", "--volume", f"{directory / 'bootstrap-password'}:/fixture/password:ro", "--env", "BUSYSTACK_BROWSER_CA_FILE=/fixture/ca.pem", "--env", "BUSYSTACK_BROWSER_PASSWORD_FILE=/fixture/password", "--env", "BUSYSTACK_BROWSER_USERNAME=browseradmin", "--env", "BUSYSTACK_BROWSER_URL=" + base]
            if args.proxy:
                browser_command += ["--env", "BUSYSTACK_BROWSER_PROXY=true"]
            if args.oidc:
                browser_command += ["--add-host", "app.busystack.test:127.0.0.1", "--add-host", "idp.identity.test:127.0.0.1",
                    "--volume", f"{directory / 'upstream-password'}:/fixture/upstream-password:ro", "--env", "BUSYSTACK_BROWSER_OIDC=true",
                    "--env", "BUSYSTACK_UPSTREAM_USERNAME=" + oidc.USERNAME, "--env", "BUSYSTACK_FEDERATED_USERNAME=" + oidc.INTERNAL_USERNAME,
                    "--env", "BUSYSTACK_UPSTREAM_PASSWORD_FILE=/fixture/upstream-password"]
            browser_command += ["--env", "BUSYSTACK_SYNC_DEPTH_INPUT=" + ("strict installation defaults" if args.strict_sync_depth else "explicit true client compatibility"), "--env", "BUSYSTACK_SYNC_DEPTH_EXPECTED=" + ("false" if args.strict_sync_depth else "true")]
            if args.upgrade_from:
                browser_command += ["--env", "BUSYSTACK_UPGRADE_FROM=" + args.upgrade_from]
            if args.workload:
                browser_command += ["--env", "BUSYSTACK_BROWSER_CAPACITY=true"]
            if args.groups:
                browser_command += ["--env", "BUSYSTACK_BROWSER_GROUPS=true"]
            if args.portability_crash:
                browser_command += ["--env", "BUSYSTACK_PORTABILITY_CRASH=true"]
            if args.gnome:
                gnome_exchange = directory / "gnome-client.json"
                gnome_exchange.touch(mode=0o600)
                browser_command += ["--volume", f"{gnome_exchange}:/fixture/gnome-client.json:rw",
                    "--env", "BUSYSTACK_GNOME_EXCHANGE=/fixture/gnome-client.json"]
                if args.gnome_only:
                    browser_command += ["--env", "BUSYSTACK_GNOME_ONLY=true"]
            if checkpoint is not None:
                browser_command += ["--env", "BUSYSTACK_BROWSER_RESTORE=true", "--env", "BUSYSTACK_BROWSER_RECOVERY_FILE=/fixture/recovery.json",
                    "--env", "BUSYSTACK_BROWSER_RECOVERY_PASSWORD_FILE=/fixture/restore-password",
                    "--env", "BUSYSTACK_BROWSER_READER_PASSWORD_FILE=/fixture/reader-restore-password",
                    "--volume", f"{directory / 'reader-restore-password'}:/fixture/reader-restore-password:ro",
                    "--volume", f"{checkpoint.exchange}:/fixture/recovery.json:rw", "--volume", f"{directory / 'restore-password'}:/fixture/restore-password:ro"]
            browser_command += ["--volume", f"{evidence}:/evidence:rw", "--env", "BUSYSTACK_PORTAL_EVIDENCE=/evidence"]
            browser_command.append(args.browser_image)
            browser = subprocess.Popen(
                browser_command,
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                bufsize=0,
            )
            selector = selectors.DefaultSelector()
            selector.register(browser.stdout, selectors.EVENT_READ)
            pending = b""
            signals = set()
            retained_accounts = None
            retain_provider = args.oidc and args.upgrade_from in ("0.2.0", "pre-extraction")
            deadline = time.monotonic() + (1200 if args.restore else 600) + (240 if args.gnome else 0)
            password = (directory / "bootstrap-password").read_text().strip()
            while time.monotonic() < deadline:
                events = selector.select(timeout=1)
                if not events:
                    if browser.poll() is not None:
                        break
                    continue
                chunk = os.read(browser.stdout.fileno(), 8192)
                if not chunk:
                    break
                pending += chunk
                while b"\n" in pending:
                    raw, pending = pending.split(b"\n", 1)
                    line = raw.decode(errors="replace")
                    print(line.replace(password, "[redacted]"), flush=True)
                    signals.add(line)
                    if line == "READY_PORTABILITY_CRASH_ARM" and args.portability_crash:
                        operations.sql(environment, "CREATE FUNCTION qualification_import_pause() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.uid='interrupted-b' THEN PERFORM pg_sleep(30); END IF; RETURN NEW; END $$; CREATE TRIGGER qualification_import_pause BEFORE INSERT ON calendar_resources FOR EACH ROW EXECUTE FUNCTION qualification_import_pause();")
                        browser.stdin.write(b"PORTABILITY_CRASH_ARMED\n")
                        browser.stdin.flush()
                    elif line == "READY_PORTABILITY_CRASH_REQUESTED" and args.portability_crash:
                        stop = time.monotonic() + 45
                        while operations.sql(environment, "SELECT count(*) FROM pg_stat_activity WHERE wait_event='PgSleep' AND query LIKE 'INSERT INTO calendar_resources%';") != "1":
                            if time.monotonic() > stop:
                                raise RuntimeError("The real import did not reach the second-write interruption checkpoint")
                            threading.Event().wait(.25)
                        operations.compose(environment, "kill", "--signal", "SIGKILL", "application")
                        # DDL waits for the interrupted backend to release its transaction locks.
                        operations.sql(environment, "DROP TRIGGER qualification_import_pause ON calendar_resources; DROP FUNCTION qualification_import_pause();")
                        assert operations.sql(environment, "SELECT count(*) FROM calendar_resources WHERE uid IN ('interrupted-a','interrupted-b');") == "0"
                        operations.compose(environment, "up", "-d", "--no-build", "--wait", "--wait-timeout", "240", "application")
                        ready(base, directory / "ca.pem", args.proxy)
                        browser.stdin.write(b"PORTABILITY_CRASH_RESTARTED\n")
                        browser.stdin.flush()
                    elif line == "READY_PORTABILITY_CRASH_VERIFY" and args.portability_crash:
                        assert operations.sql(environment, "SELECT count(*) FROM calendar_resources WHERE uid IN ('interrupted-a','interrupted-b');") == "2"
                        (evidence / "portability-process-interruption.json").write_text(json.dumps({"imageId": args.application_image, "interruptedAt": "PostgreSQL second resource insert; first write was uncommitted", "signal": "SIGKILL", "resourcesAfterRollback": 0, "resourcesAfterFreshImport": 2, "pendingPreviewInvalidAfterRestart": True}, indent=2) + "\n")
                        browser.stdin.write(b"PORTABILITY_CRASH_VERIFIED\n")
                        browser.stdin.flush()
                    elif line == "READY_GNOME" and args.gnome:
                        gnome_fixture = json.loads(gnome_exchange.read_text())
                        gnome_fixture["ca"] = str(directory / "ca.pem")
                        gnome_fixture["displayImage"] = args.browser_image
                        gnome_exchange.write_text(json.dumps(gnome_fixture))
                        subprocess.run(["/usr/bin/python3", str(ROOT / "qualification/clients/gnome.py"),
                            "--fixture", str(gnome_exchange), "--output", str(evidence)], check=True, timeout=250)
                        gnome_exchange.write_text("{}")
                        browser.stdin.write(b"GNOME_VERIFIED\n")
                        browser.stdin.flush()
                    elif line == "READY_CAPACITY_SHARING" and checkpoint is not None and args.workload:
                        sharing_load = sharing_capacity.SharingCapacity(checkpoint, environment)
                        sharing_load.seed()
                        browser.stdin.write(b"CAPACITY_SHARING_SEEDED\n")
                        browser.stdin.flush()
                    elif line == "READY_CAPACITY_SHARING_CLEANUP" and sharing_load is not None:
                        sharing_load.finish()
                        browser.stdin.write(b"CAPACITY_SHARING_CLEANED\n")
                        browser.stdin.flush()
                    elif line == "READY_RESTORE_BACKUP" and checkpoint is not None:
                        checkpoint.backup(environment)
                        browser.stdin.write(b"BACKED_UP\n")
                        browser.stdin.flush()
                    elif line == "READY_RESTORE_APPLY" and checkpoint is not None:
                        environment = checkpoint.restore(environment)
                        ready(base, directory / "ca.pem", True)
                        browser.stdin.write(b"RESTORED\n")
                        browser.stdin.flush()
                    elif line == "READY_RESTORE_VERIFY" and checkpoint is not None:
                        checkpoint.verify()
                        browser.stdin.write(b"RESTORE_VERIFIED\n")
                        browser.stdin.flush()
                    elif line == "READY_RESTORE_REVOKED_READER_VERIFY" and checkpoint is not None:
                        checkpoint.verify_revoked_reader()
                        browser.stdin.write(b"RESTORE_REVOKED_READER_VERIFIED\n")
                        browser.stdin.flush()
                    elif line == "READY_UPGRADE" and args.upgrade_from:
                        if retain_provider:
                            assert "OLD_FEDERATED_BROWSER_AND_JOURNAL_CREATED" in signals
                        retained_accounts = upgrade_accounts(environment, retain_provider, False)
                        environment["COMPOSE_FILE"] = candidate_compose
                        operations.compose(environment, "up", "-d", "--no-build", "--no-deps", "--force-recreate", "application")
                        ready(base, directory / "ca.pem", args.proxy)
                        check_running_jar(environment, candidate)
                        if upgrade_accounts(environment, retain_provider, False) != retained_accounts:
                            raise RuntimeError("Replacement changed an account, key, epoch or external identity")
                        tls.verify_profile(base, directory / "ca.pem")
                        browser.stdin.write(b"UPGRADED\n")
                        browser.stdin.flush()
                    elif line == "READY_UPGRADE_ACCOUNTS" and args.upgrade_from:
                        if retain_provider:
                            assert "LIVE_UPGRADED_ORGANIZATION_SESSION_OWNER_KEY_JOURNAL_AND_ROLE_PASSED" in signals
                        assert "UPGRADED_LOCAL_PASSWORD_AND_ORIGINAL_PASSKEY_PASSED" in signals
                        if upgrade_accounts(environment, retain_provider, True) != retained_accounts:
                            raise RuntimeError("Reauthentication changed an account, key, epoch or external identity")
                        print("LIVE_ACCOUNT_VERIFIER_MIGRATION_WITH_STABLE_EPOCH_AND_KEY_PASSED", flush=True)
                        browser.stdin.write(b"UPGRADE_ACCOUNTS_VERIFIED\n")
                        browser.stdin.flush()
                    elif line == "READY_RESTART":
                        assert int(operations.sql(environment, "SELECT count(*) FROM user_credentials;")) == (2 if args.restore else 2 if args.oidc else 1)
                        operations.compose(environment, "restart", "application")
                        ready(base, directory / "ca.pem", args.proxy)
                        browser.stdin.write(b"RESTARTED\n")
                        browser.stdin.flush()
                    elif line == "READY_DISABLE":
                        username = oidc.INTERNAL_USERNAME if args.oidc else "browseradmin"
                        operations.sql(environment, "UPDATE accounts SET enabled=false WHERE username='" + username + "';")
                        assert operations.sql(environment, "SELECT count(*) FROM accounts WHERE NOT enabled AND username='" + username + "';") == "1"
                        browser.stdin.write(b"DISABLED\n")
                        browser.stdin.flush()
            selector.close()
            try:
                result = browser.wait(timeout=15)
            except subprocess.TimeoutExpired as error:
                raise RuntimeError("Browser qualification exceeded its deadline") from error
            assert result == 0, "Browser qualification failed"
            if args.upgrade_from:
                assert "READY_UPGRADE" in signals
                assert "READY_UPGRADE_ACCOUNTS" in signals
                assert ("LEGACY_PRIMARY_RETAINED_PROOF_REQUIRED_AND_KEY_REUSED_PASSED" if args.upgrade_from == "0.1.0"
                        else "EXISTING_PROOF_ACCEPTED_WITHOUT_REAUTHENTICATION_PASSED") in signals
                assert "UPGRADED_GRANT_ROTATION_REVOCATION_AND_DEVICE_INDEPENDENCE_PASSED" in signals
                assert "LIVE_UPGRADE_SESSION_PASSKEY_DEVICE_DATA_AND_VALIDATORS_PASSED" in signals
                assert "PERSISTED_BROWSER_SESSION_AFTER_RESTART_PASSED" in signals
            if args.gnome_only:
                assert "NATIVE_CONNECTION_SETUP_ONLY_PASSED" in signals
                print("PASS: targeted real MFA, portal collection/credential setup and native GNOME connection wizard. Recovery, OAuth, groups, restore and restart are unexecuted in this targeted profile.")
                return
            for expected in ("PASSWORD_PLUS_WEBAUTHN_AND_MUTATION_PASSED", "BROWSER_SINGLE_USE_PRIMARY_PLUS_RECOVERY_CODE_RESET_AND_FRESH_MFA_PASSED", "BROWSER_DAV_CREDENTIAL_ISSUANCE_DISPLAY_ONCE_AND_REVOCATION_PASSED", "BROWSER_S256_CONSENT_TOKEN_REFRESH_AND_GRANT_REVOCATION_PASSED", "BROWSER_CONSENT_WITHOUT_CSRF_REJECTED", "PERSISTED_PASSKEY_AFTER_RESTART_PASSED", "DISABLED_SESSION_AND_PASSKEY_PASSED"):
                assert expected in signals, expected
            if args.oidc:
                assert "CROSS_SITE_ORGANIZATION_PLUS_PASSKEY_AND_NONADMIN_PROVISIONING_PASSED" in signals
            if args.groups:
                assert "BROWSER_GROUP_MEMBERSHIP_UPDATE_DELETE_AND_OWNER_GRANTS_PASSED" in signals
            if args.portability_crash:
                assert "PORTABILITY_PROCESS_INTERRUPTION_ROLLBACK_RESTART_AND_FRESH_IMPORT_PASSED" in signals
            if args.restore:
                assert "HTTPS_RESTORE_OLD_ACCESS_REJECTED_FRESH_MFA_DAV_OAUTH_CONTENT_AND_SYNC_PASSED" in signals
                assert "HTTPS_RESTORE_SHARED_RECIPIENT_FRESH_MFA_READ_WRITE_DENIAL_AND_REVOCATION_PASSED" in signals
            print("PASS: trusted test-CA HTTPS, Chromium virtual CTAP2 enrollment/assertion, password+passkey MFA enforcement, session rotation, persistence across restart, disabled-session/passkey denial.")
        except Exception:
            # Coarse fixture liveness only: never print environment, request bodies or credentials.
            for service in ("application", "reverse-proxy") if args.proxy else ("application",):
                try:
                    identifiers = operations.compose(environment, "ps", "--all", "--quiet", service).splitlines()
                    if not identifiers:
                        raise RuntimeError("Fixture service unavailable")
                    state = json.loads(operations.execute(["docker", "inspect", identifiers[0]], environment))[0]
                    print("QUALIFICATION_SERVICE_STATE=" + json.dumps({
                        "service": service, "image": state["Image"],
                        "status": state["State"]["Status"], "running": state["State"]["Running"],
                        "oomKilled": state["State"]["OOMKilled"], "exitCode": state["State"]["ExitCode"],
                        "restartCount": state["RestartCount"],
                    }, sort_keys=True), flush=True)
                except (RuntimeError, subprocess.TimeoutExpired, ValueError, KeyError, IndexError):
                    print("QUALIFICATION_SERVICE_STATE_UNAVAILABLE=" + service, flush=True)
            try:
                with tls.opener(directory / "ca.pem").open(base + "/login", timeout=5) as diagnostic:
                    print("QUALIFICATION_HOST_LOGIN_STATUS=" + str(diagnostic.status), flush=True)
            except Exception as diagnostic_failure:
                print("QUALIFICATION_HOST_LOGIN_FAILURE=" + type(diagnostic_failure).__name__, flush=True)
            # Emit only sanitized error diagnostics from this disposable application, before cleanup.
            try:
                raw = operations.compose(environment, "logs", "--no-log-prefix", "--tail", "120", "application")
            except (RuntimeError, subprocess.TimeoutExpired):
                raw = ""
                print("APPLICATION_DIAGNOSTICS_UNAVAILABLE", flush=True)
            for name in ("bootstrap-password", "restore-password", "reader-restore-password", "server-password", "database-password", "admin-password", "upstream-password", "upstream-client-secret"):
                path = directory / name
                if path.exists():
                    value = path.read_text().strip()
                    if value: raw = raw.replace(value, "[redacted]")
            raw = re.sub(r"[A-Za-z0-9_+/=-]{40,}", "[redacted-value]", raw)
            raw = re.sub(r"([?&](?:code|state|code_challenge)=)[^&\s)\"]+", r"\1[redacted]", raw)
            if args.gnome:
                # Coarse native-client troubleshooting only; never retain paths, headers or bodies.
                from collections import Counter
                responses = Counter((method,status) for method,status in re.findall(
                    r"surface=dav method=([A-Z]+) status=(\d+|unavailable)",raw))
                (evidence / 'gnome-dav-response-summary.json').write_text(json.dumps([
                    {'method':method,'status':status,'count':count}
                    for (method,status),count in sorted(responses.items())],indent=2)+'\n')
            for line in raw.splitlines():
                if any(marker in line for marker in (" ERROR ", "Caused by:", "APPLICATION FAILED", "Description:", "Reason:", "Action:")):
                    print("APPLICATION_DIAGNOSTIC " + line, flush=True)
            raise
        finally:
            if sharing_load is not None:
                sharing_load.stop.set()
                if hasattr(sharing_load, "thread"):
                    sharing_load.thread.join(timeout=12)
            try:
                subprocess.run(["docker", "rm", "--force", browser_name], capture_output=True)
                if browser is not None and browser.poll() is None:
                    browser.wait(timeout=15)
            finally:
                try:
                    if checkpoint is not None: checkpoint.disconnect(environment)
                finally:
                    cleanup_errors = []
                    for created in reversed(environments):
                        try:
                            operations.compose(created, "down", "--volumes", "--remove-orphans", "--timeout", "10")
                        except (RuntimeError, subprocess.TimeoutExpired) as failure:
                            cleanup_errors.append(failure)
                    if cleanup_errors:
                        raise RuntimeError("A disposable qualification project could not be cleaned up") from cleanup_errors[0]


if __name__ == "__main__":
    main()
