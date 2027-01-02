#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18437174035/zip > candidate.zip
echo 'be10114757a6ec3b8525b28f1eb8d3cf3caa417737b3d376f51188c941a734c2  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '239365f41091c84a80fcc4eefc5065950a5dc552'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
d3166abf422d66fd6bddcc60e901cd533f90a67e9ad70c9ecfc786d5d22246ad  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
