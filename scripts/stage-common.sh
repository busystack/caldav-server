#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18232673610/zip > candidate.zip
echo '88d1446c9cbe71382f00030494d6d693931c8485e639221bd766dfbebb7e4edf  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = 'df6f0c70fc73c2b13b113b9161a5f159348b99a8'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
2ebcb9e4b5144502ac84d14b0696e70d285de2aac0eed8d72a550418e3f4c36b  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
254467c728a71ab1988d430c8ff35396a92fdcb1ae9e4306042b36e15e82f2b9  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
echo "BUSYSTACK_DAV_STAGE=$stage" >> "$GITHUB_ENV"
echo "MAVEN_OPTS=-Dmaven.repo.local=$cache" >> "$GITHUB_ENV"
echo "BUSYSTACK_DAV_CACHE=$cache" >> "$GITHUB_ENV"
