#!/usr/bin/env bash
set -euo pipefail
umask 077
old=5d20fbd3a1378a3aeca27ad4a2d9e43b10d3987c
db=upgrade-$(openssl rand -hex 10)
dir=$(mktemp -d)
cleanup() {
  docker rm --force --volumes "$db" >/dev/null 2>&1 || true
  rm -rf -- "$dir"
}
trap cleanup EXIT
mkdir "$dir/old" "$dir/before" "$dir/after"
git archive "$old" | tar -x -C "$dir/old"
git diff --exit-code "$old" HEAD -- src/main/resources/db/migration
(cd "$dir/old" && ./mvnw -B -ntp -DskipTests package)
jar_name=$(python3 scripts/release_version.py --source-sha "$GITHUB_SHA" --format jar)
old_jar=$(realpath "$dir/old/target/$jar_name")
current_jar=$(realpath "target/$jar_name")
sha256sum "$old_jar" "$current_jar"
(cd "$dir/before" && jar xf "$old_jar" BOOT-INF)
(cd "$dir/after" && jar xf "$current_jar" BOOT-INF)
fixture() {
  local classes="$dir/$1" main=$2 package=$3
  local cp="$classes/BOOT-INF/classes:$classes/BOOT-INF/lib/*"
  javac -proc:none -cp "$cp" -d "$classes/probe" "qualification/upgrade/$main.java"
  java -Xmx256m -cp "$classes/probe:$cp" "org.busystack.$package.security.oidc.$main" "$dir/data"
}
POSTGRES_PASSWORD=$(openssl rand -hex 32)
export POSTGRES_PASSWORD
docker run -d --name "$db" --publish 127.0.0.1::5432 -e POSTGRES_PASSWORD \
  postgres:18.6@sha256:edb0c08dc33befd0262ab3b5cf1c4f3f8cfd8b09e88c05b45adee29d6761ddb6 >/dev/null
for ((i=0;i<60;i++)); do
  if docker exec "$db" pg_isready -h 127.0.0.1 -U postgres >/dev/null; then break; fi
  sleep 1
done
endpoint=$(docker port "$db" 5432/tcp)
export SPRING_DATASOURCE_URL="jdbc:postgresql://$endpoint/postgres"
export SPRING_DATASOURCE_USERNAME=postgres SPRING_DATASOURCE_PASSWORD=$POSTGRES_PASSWORD
fixture before WriteV19 caldav
fixture after ReadAdopted dav
