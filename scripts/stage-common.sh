#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18235104078/zip > candidate.zip
echo 'a291fc394f30f6e59fb7546ce191ab62a8ece3f4202e33598ca36d3eec12166e  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '96623b181b275f867dc5ee82107490ee321fbd08'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
9cd129934f5bdf0ea080452db0a3a66c2f9e20b6e33ab2b2faec47900f7e9c3a  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
