#!/usr/bin/env bash
set -euo pipefail
# Qualify a specific CI artifact with an empty, independent Maven cache.
: "${RUNNER_TEMP:?}" "${GITHUB_ENV:?}"
stage=$(mktemp -d "$RUNNER_TEMP/busystack-stage.XXXXXXXX")
cache=$(mktemp -d "$RUNNER_TEMP/busystack-consumer.XXXXXXXX")
cd "$stage"
gh api repos/busystack/dav-server-common/actions/artifacts/18448521210/zip > candidate.zip
echo 'd0b2a3fa3c3a4780c816aa25bf07c3a9b028b324c57ac33aff00c758adf4f5f6  candidate.zip' | sha256sum --check
unzip -q candidate.zip
test "$(cat SOURCE)" = 'b9f359ef43dc97730ca0be9632a323a8dfbd6061'
sha256sum --check SHA256SUMS
sha256sum --check <<'EXPECTED'
2a58baaa20baf40b72aa46055559d73192a5a30c4df7d660235207e29cfb3c03  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.jar
3afd8f29bff976a00bc9d429814308dfa0e5dcf5a6a07cc9b4c6f1bb21e0e3c1  org/busystack/dav-server-common/0.1.0/dav-server-common-0.1.0.pom
EXPECTED
{
  echo "BUSYSTACK_DAV_STAGE=$stage"
  echo "MAVEN_OPTS=-Dmaven.repo.local=$cache"
  echo "BUSYSTACK_DAV_CACHE=$cache"
} >> "$GITHUB_ENV"
