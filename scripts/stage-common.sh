#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18450117030/zip > candidate.zip
echo '5b3a59cc8c5e571c323d5baa115482b89531321aa18fc43013095ac5e6acb5ec  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '2418747d41d95cbb6f8ec84960d68a56e4644b94'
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
