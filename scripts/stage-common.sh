#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18236608200/zip > candidate.zip
echo 'cba6061a747ce49431a32461360bdb60acc04820c22a327aba128b53db724591  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = 'a98c938118c568756d0f6a1fe337025653cebc24'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
ac2ac9744cf7a24fd00d25dd39f8cc20d7aabaabef67424633ca879d23cd0af7  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
