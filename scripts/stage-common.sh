#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18242098319/zip > candidate.zip
echo 'ebdd91cfef3a6306ef47d49190869a42ce41dbca79a6cd8ebd2b08381893dcc2  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '8bd31e5efa8bface599d3eb2ead24e9a0a33f3f4'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
98bf11f5d6aa7b45354778ba44cf37d18e5ce7fee105d25978ac0e17fb90de8d  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
