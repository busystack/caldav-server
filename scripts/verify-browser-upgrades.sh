#!/usr/bin/env bash
set -euo pipefail
umask 077
: "${1:?Supply the candidate application image}"
old=5d20fbd3a1378a3aeca27ad4a2d9e43b10d3987c
dir=$(mktemp -d)
trap 'rm -rf -- "$dir"' EXIT
for version in 0.1.0 0.2.0; do
  name=caldav-server-$version.jar
  gh release download "v$version" --repo busystack/caldav-server --pattern "$name" --dir "$dir"
  # run.py verifies the published digest before mounting or executing these bytes.
  env -u GH_TOKEN python3 qualification/passkeys/run.py --application-image "$1" \
    --upgrade-from "$version" --old-jar "$dir/$name" --strict-sync-depth
done
unset GH_TOKEN
printf 'REBUILT_SOURCE=%s\n' "$old"
git diff --exit-code "$old" HEAD -- src/main/resources/db/migration
mkdir "$dir/old"
git archive "$old" | tar -x -C "$dir/old"
(cd "$dir/old" && ./mvnw -B -ntp -DskipTests package)
python3 qualification/passkeys/run.py --application-image "$1" --upgrade-from pre-extraction \
  --old-jar "$dir/old/target/caldav-server-0.2.1.jar" --groups
