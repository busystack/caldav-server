#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18241621973/zip > candidate.zip
echo '4392795a6ba5eee5d8d8b47af490de63ba7d6216787a1354d0978750b56041f5  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = '8e477a00b7f97ee2c2d1a61fb02f76a96cc9d15b'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
62aa575249e4f1e59079b96ef3aaad945491e40698c69e7dbbfa4025b7bf9c93  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
