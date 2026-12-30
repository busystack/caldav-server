#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18232858562/zip > candidate.zip
echo 'e9d4f567e07be9441a31b6559167eb3ce8c4a3585bbcaebf2ccc8ebef2194cf2  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '5d281db3b7bd5074cb1f6e68859c57c76b085a23'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
ec41010ea73a88a4b5ec4b1ac82f4556a8b8b718dde165ae60cf1cadbb188e47  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
254467c728a71ab1988d430c8ff35396a92fdcb1ae9e4306042b36e15e82f2b9  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
