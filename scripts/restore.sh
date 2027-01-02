#!/usr/bin/env bash
set -euo pipefail
umask 077

if [[ $# != 1 ]]; then
  printf 'Usage: %s ARCHIVE_PATH\nRestore requires a stopped application and an empty database.\n' "$0" >&2
  exit 2
fi
archive=$1
test -r "$archive"
test -r "$archive.sha256"
archive_directory=$(dirname -- "$archive")
archive_filename=$(basename -- "$archive")
# Compare the checksum of this archive, never a different filename in a sidecar.
(cd "$archive_directory" && sha256sum -- "$archive_filename" | cmp -s -- - "$archive_filename.sha256")
running=$(docker compose ps --status running --services)
while IFS= read -r service; do
  if [[ "$service" == application ]]; then
    printf 'Stop the application before restoring; database must remain running.\n' >&2
    exit 2
  fi
done <<< "$running"
table_count=$(docker compose exec -T database psql --username postgres --dbname busystack --no-psqlrc --tuples-only --no-align --set ON_ERROR_STOP=1 --command "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema');")
if [[ "$table_count" != 0 ]]; then
  printf 'Restore target is not empty. Use an isolated, newly initialized database; this script does not delete existing data.\n' >&2
  exit 2
fi
# Keep the restored credentials and their invalidation in one PostgreSQL transaction.
# Never send COMMIT if archive decoding fails, even after it has emitted valid SQL.
# EOF from a failed producer disconnects psql with the transaction still open.
restore_transaction() {
  printf 'BEGIN;\nSET LOCAL ROLE busystack;\n'
  docker compose exec -T database pg_restore --file=- --exit-on-error --no-owner --no-acl < "$archive" || return 1
  cat <<'SQL'

SET LOCAL search_path = pg_catalog, public;
DO $recovery$
DECLARE
  affected integer;
BEGIN
  IF to_regclass('public.flyway_schema_history') IS NULL THEN
    RAISE EXCEPTION 'Missing migration history; leave application stopped';
  END IF;
  IF EXISTS (SELECT 1 FROM flyway_schema_history WHERE success IS NOT TRUE) THEN
    RAISE EXCEPTION 'Failed migration history; leave application stopped and repair with the supported procedure';
  END IF;
  IF NOT EXISTS (SELECT 1 FROM flyway_schema_history WHERE version='1' AND success) THEN
    RAISE EXCEPTION 'Missing V1 migration history; leave application stopped';
  END IF;
  IF EXISTS (SELECT 1 FROM flyway_schema_history WHERE version IS NOT NULL AND version NOT IN ('1', '2', '3', '4', '5', '6', '7', '8', '9', '10', '11', '12', '13', '14', '15', '16', '17', '18', '19')) THEN
    RAISE EXCEPTION 'This recovery script supports schema versions 1 through 19 only; leave application stopped and update recovery procedure';
  END IF;
  IF EXISTS (SELECT version FROM flyway_schema_history WHERE version IS NOT NULL GROUP BY version HAVING count(*) <> 1) THEN
    RAISE EXCEPTION 'Duplicate migration versions; leave application stopped';
  END IF;
  IF (SELECT count(*) FROM flyway_schema_history WHERE version IS NOT NULL) <>
     (SELECT max(version::integer) FROM flyway_schema_history WHERE version IS NOT NULL) THEN
    RAISE EXCEPTION 'Gap in migration history; leave application stopped';
  END IF;
  -- Legacy backups can predate both additional migration streams. Once present,
  -- each must be a successful prefix we know how to invalidate.
  IF to_regnamespace('dav_common_migrations') IS NOT NULL THEN
    IF EXISTS (SELECT FROM dav_common_migrations.flyway_schema_history
               WHERE success IS NOT TRUE OR (version IS NULL AND type <> 'SCHEMA'))
       OR (SELECT array_agg(version::text ORDER BY installed_rank)
           FROM dav_common_migrations.flyway_schema_history WHERE version IS NOT NULL)
          IS DISTINCT FROM ARRAY['1'] THEN
      RAISE EXCEPTION 'Unsupported identity migration history; leave application stopped';
    END IF;
  END IF;
  IF to_regnamespace('caldav_migrations') IS NOT NULL THEN
    IF to_regnamespace('dav_common_migrations') IS NULL
       OR EXISTS (SELECT FROM caldav_migrations.flyway_schema_history
                  WHERE success IS NOT TRUE OR (version IS NULL AND type <> 'SCHEMA'))
       OR COALESCE((SELECT array_agg(version::text ORDER BY installed_rank)
                    FROM caldav_migrations.flyway_schema_history WHERE version IS NOT NULL),
                   ARRAY[]::text[]) NOT IN (ARRAY['1'], ARRAY['1','2']) THEN
      RAISE EXCEPTION 'Unsupported CalDAV migration history; leave application stopped';
    END IF;
  END IF;
  IF to_regclass('public.sync_continuations') IS NOT NULL THEN
    DELETE FROM sync_continuations;
  END IF;
  IF to_regclass('public.installation_state') IS NOT NULL THEN
    UPDATE installation_state SET code_verifier=NULL,expires_at=NULL,failed_attempts=0,
      initialized=initialized OR EXISTS(SELECT 1 FROM accounts),
      welcome_completed_at=CASE WHEN initialized THEN now() ELSE welcome_completed_at END;
  END IF;
  UPDATE system_state SET recovery_epoch = gen_random_uuid();
  GET DIAGNOSTICS affected = ROW_COUNT;
  IF affected <> 1 THEN
    RAISE EXCEPTION 'Expected exactly one system_state row';
  END IF;
  DELETE FROM dav_credentials;
  UPDATE accounts SET enabled = false;
  IF to_regclass('public.oauth_refresh_families') IS NOT NULL THEN
    UPDATE oauth_refresh_families SET revoked_at = COALESCE(revoked_at, now());
  END IF;
  IF to_regclass('public.oauth2_authorization') IS NOT NULL THEN
    DELETE FROM oauth2_authorization;
    DELETE FROM oauth2_authorization_consent;
  END IF;
  IF to_regclass('public.user_credentials') IS NOT NULL THEN
    DELETE FROM user_credentials;
    DELETE FROM user_entities;
  END IF;
  IF to_regclass('public.external_identities') IS NOT NULL THEN
    UPDATE external_identities SET last_verified_at = timestamptz '1970-01-01 00:00:00+00';
  END IF;
  IF to_regclass('public.browser_issuance_intents') IS NOT NULL THEN
    DELETE FROM browser_issuance_intents;
  END IF;
  IF to_regclass('public.browser_flow_state') IS NOT NULL THEN
    DELETE FROM browser_flow_state;
  END IF;
  IF to_regclass('public.spring_session') IS NOT NULL THEN
    DELETE FROM spring_session;
    DELETE FROM account_recovery_codes;
    DELETE FROM webauthn_ceremonies;
    DELETE FROM login_throttle;
    UPDATE accounts SET security_epoch = gen_random_uuid();
    INSERT INTO security_audit(action,outcome) VALUES ('DATABASE_RESTORE','SUCCESS');
  END IF;
END;
$recovery$;
COMMIT;
SQL
}
restore_transaction | docker compose exec -T database psql --username postgres --dbname busystack --no-psqlrc --quiet --set ON_ERROR_STOP=1
printf 'Restored database, disabled all accounts, changed recovery epoch, removed DAV credentials, passkeys and OAuth grants, and revoked refresh families.\n'
printf 'Keep every application instance stopped. Verify each user identity, then use the documented local or external offline account-recovery command to enable only that verified account. Later schemas require a reviewed recovery procedure.\n'
