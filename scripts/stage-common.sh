#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18238028790/zip > candidate.zip
echo '858884a8d1a2f68294fbd3910fcd7bb85d1c9a8b26dceabaa4b494e2310d5364  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '3d56948f80992ee945dbce61f357064e24a3affb'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
038169066e7294379eb9e57e11afc6c7cd5aae44838c0edbedba4486d63f87fb  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
