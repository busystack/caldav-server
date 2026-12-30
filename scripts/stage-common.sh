#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18240496509/zip > candidate.zip
echo '3eac451ed1e1a09e88dfd14c6e43e8c277e8e8e2a9ee8b74bf5254b43d1e0554  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '08ee45b88586a641107086427689118be68ba9c8'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
ce3b039c8356d25c330987eeb6c1ed6862e7095f3ee6185dd5d882c56f1ed467  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
