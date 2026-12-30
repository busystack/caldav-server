#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18236176434/zip > candidate.zip
echo 'ed8077cd9168d4dd897b25fd6b70b2b5ce1bcf2dea4975631a894db684bcf457  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '6fc20176cbbe1c15a7d1f407b092f6d56a6cd106'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
75dac064ad37606e1d66a3390bf99437f96e167c4d6bbdd06af0bea7e660f8bf  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
