#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18453810386/zip > candidate.zip
echo '18cc8000144ff9b92911b9a3515e473e5465e7df4f3303383c5fa7576cc7b26d  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '7287aa4d85770344f384f1c10321a006a55c1a68'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
fc5be2cdffc86e1eb6fc56019084c85a19b70b330e378cf302949fd421d4806a  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
