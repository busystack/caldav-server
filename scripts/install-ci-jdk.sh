#!/usr/bin/env bash
set -euo pipefail

# Extract the exact immutable Temurin distribution used by the application image.
: "${RUNNER_TEMP:?RUNNER_TEMP must be set by the GitHub runner}"
: "${GITHUB_ENV:?GITHUB_ENV must be set by the GitHub runner}"
: "${GITHUB_PATH:?GITHUB_PATH must be set by the GitHub runner}"
jdk_image='eclipse-temurin:25.0.5.1_2-jdk-resolute@sha256:0b7981c0306dc94e3ecb33daa687a2c0f6f9b8f47b099c0b5f808e2cd84ebbd2'
jdk_directory=$(mktemp -d "${RUNNER_TEMP}/busystack-jdk.XXXXXXXX")
jdk_container=''
cleanup() {
  if [[ -n "$jdk_container" ]]; then
    docker container rm "$jdk_container" > /dev/null
  fi
}
trap cleanup EXIT

docker info > /dev/null
docker pull "$jdk_image"
jdk_container=$(docker container create --network none --entrypoint /bin/true "$jdk_image")
docker container cp "${jdk_container}:/opt/java/openjdk/." "$jdk_directory"
cleanup
jdk_container=''

python3 - "$jdk_directory" <<'PY'
from pathlib import Path
import subprocess
import sys

jdk = Path(sys.argv[1])
release = dict(line.split('=', 1) for line in (jdk / 'release').read_text().splitlines() if '=' in line)
expected = {
    'IMPLEMENTOR': 'Eclipse Adoptium',
    'IMPLEMENTOR_VERSION': 'Temurin-25.0.5.1+2',
    'JAVA_VERSION': '25.0.5.1',
    'JAVA_RUNTIME_VERSION': '25.0.5.1+2-LTS',
    'SEMANTIC_VERSION': '25.0.5.1+2',
    'IMAGE_TYPE': 'JDK',
}
for name, value in expected.items():
    if release.get(name, '').strip('"') != value:
        raise SystemExit(f'Unexpected pinned JDK release field: {name}')
result = subprocess.run([str(jdk / 'bin/java'), '-XshowSettings:properties', '-version'],
                        check=True, capture_output=True, text=True)
properties = dict(line.lstrip().split(' = ', 1) for line in result.stderr.splitlines() if ' = ' in line)
if properties.get('java.runtime.version') != expected['JAVA_RUNTIME_VERSION']:
    raise SystemExit('Pinned JDK executable does not match the selected runtime version')
if properties.get('java.vendor') != expected['IMPLEMENTOR']:
    raise SystemExit('Pinned JDK executable does not match the selected distribution')
subprocess.run([str(jdk / 'bin/javac'), '-version'], check=True)
print(f"Selected Eclipse Temurin {expected['SEMANTIC_VERSION']} from the pinned application JDK image")
PY

printf 'JAVA_HOME=%s\n' "$jdk_directory" >> "$GITHUB_ENV"
printf '%s\n' "$jdk_directory/bin" >> "$GITHUB_PATH"

# Only retry distribution bootstrap, before any package, test or promotion command.
# The wrapper always validates the repository's pinned ZIP checksum.
for delay in 0 10 30; do
  sleep "$delay"
  if JAVA_HOME="$jdk_directory" PATH="$jdk_directory/bin:$PATH" ./mvnw --version; then
    exit 0
  fi
done
echo "Could not bootstrap the pinned Maven distribution" >&2
exit 1
