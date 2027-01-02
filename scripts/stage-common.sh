#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18438138506/zip > candidate.zip
echo '6579ed9a8416060551418432daea182d470d8c66a8dcf0adc442c78324d3effb  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = 'dcbcfc2f062ce4cf6e13fa0472644fe94a1245b4'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
83eeff8bfa9019a5b8068f6e01947e91418730f9c091ca69c1c776b0c84f38ae  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
