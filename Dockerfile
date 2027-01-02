# Use python3 scripts/build-image.py to supply the verified Maven artifact.
FROM eclipse-temurin:25.0.5.1_2-jdk-resolute@sha256:0b7981c0306dc94e3ecb33daa687a2c0f6f9b8f47b099c0b5f808e2cd84ebbd2 AS runtime
# Keep the exact Temurin baseline and install the signed Resolute maintenance packages.
RUN apt-get -o Acquire::Retries=3 update -qq --error-on=any \
 && set -- \
    binutils=2.46-3ubuntu2.2 binutils-common=2.46-3ubuntu2.2 \
    bsdutils=1:2.41.3-3ubuntu2.4 \
    dpkg=1.23.7ubuntu1.1 gcc-16-base=16-20260322-1ubuntu1.1 \
    libbinutils=2.46-3ubuntu2.2 libblkid1=2.41.3-3ubuntu2.4 \
    libctf-nobfd0=2.46-3ubuntu2.2 libctf0=2.46-3ubuntu2.2 \
    libexpat1=2.7.4-1ubuntu0.6 libgcc-s1=16-20260322-1ubuntu1.1 \
    libgprofng0=2.46-3ubuntu2.2 libmount1=2.41.3-3ubuntu2.4 \
    libsframe3=2.46-3ubuntu2.2 libsmartcols1=2.41.3-3ubuntu2.4 \
    libssl3t64=3.5.5-1ubuntu3.8 libstdc++6=16-20260322-1ubuntu1.1 \
    libuuid1=2.41.3-3ubuntu2.4 libzstd1=1.5.7+dfsg-3ubuntu0.1 \
    login=1:4.16.0-2+really2.41.3-3ubuntu2.4 mount=2.41.3-3ubuntu2.4 \
    openssl=3.5.5-1ubuntu3.8 openssl-provider-legacy=3.5.5-1ubuntu3.8 \
    perl-base=5.40.1-7ubuntu0.7 rust-coreutils=0.10.0-1ubuntu2~26.04.2 \
    tar=1.35+dfsg-4ubuntu0.5 util-linux=2.41.3-3ubuntu2.4 \
    libc-bin=2.43-2ubuntu2.9 libc-gconv-modules-extra=2.43-2ubuntu2.9 \
    libc6=2.43-2ubuntu2.9 locales=2.43-2ubuntu2.9 \
    login.defs=1:4.17.4-2ubuntu3.2 passwd=1:4.17.4-2ubuntu3.2 \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --only-upgrade --no-install-recommends "$@" \
 && for pin do \
      test "$(dpkg-query -W -f='${Version}' "${pin%%=*}")" = "${pin#*=}" || exit 1; \
    done \
 && rm -rf /var/lib/apt/lists/*
ARG APPLICATION_VERSION
ARG SOURCE_REVISION
WORKDIR /opt/busystack
RUN ["/bin/bash", "-ec", "[[ ${APPLICATION_VERSION:-} =~ ^(0|[1-9][0-9]*)[.](0|[1-9][0-9]*)[.](0|[1-9][0-9]*)$ && ${SOURCE_REVISION:-} =~ ^[0-9a-f]{40}$ ]] || { echo 'Build with python3 scripts/build-image.py: valid Maven version and Git revision are required' >&2; exit 1; }"]
COPY .image-input/ /tmp/busystack-image-input/
RUN ["/bin/bash", "-ec", "cd /tmp/busystack-image-input; [[ ${APPLICATION_VERSION:-} =~ ^(0|[1-9][0-9]*)[.](0|[1-9][0-9]*)[.](0|[1-9][0-9]*)$ && ${SOURCE_REVISION:-} =~ ^[0-9a-f]{40}$ ]] || { echo 'Build with python3 scripts/build-image.py: valid Maven version and Git revision are required' >&2; exit 1; }; test \"$(cat version)\" = \"$APPLICATION_VERSION\"; test \"$(cat revision)\" = \"$SOURCE_REVISION\"; sha256sum --check SHA256SUMS; mkdir extracted; cd extracted; jar xf ../application.jar META-INF/MANIFEST.MF META-INF/maven/org.busystack/caldav-server/pom.properties; tr -d '\\r' < META-INF/MANIFEST.MF | grep -Fx \"Implementation-Version: $APPLICATION_VERSION\"; grep -Fx \"version=$APPLICATION_VERSION\" META-INF/maven/org.busystack/caldav-server/pom.properties; grep -Fx 'groupId=org.busystack' META-INF/maven/org.busystack/caldav-server/pom.properties; grep -Fx 'artifactId=caldav-server' META-INF/maven/org.busystack/caldav-server/pom.properties; cd ..; mv application.jar /opt/busystack/application.jar; mkdir /opt/busystack/licenses; mv LICENSE NOTICE THIRD-PARTY-NOTICES runtime-dependency-inventory.json third-party /opt/busystack/licenses/; rm -rf /tmp/busystack-image-input"]
LABEL org.opencontainers.image.title="BusyStack CalDAV Server" \
      org.opencontainers.image.description="Independent calendar and task server" \
      org.opencontainers.image.version="${APPLICATION_VERSION}" \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.source="https://github.com/busystack/caldav-server" \
      org.opencontainers.image.revision="${SOURCE_REVISION}"
ENV SERVER_ADDRESS=0.0.0.0
# The executable and notices are public artifacts, including for operator UID overrides.
RUN find /opt/busystack -type d -exec chmod 0755 {} + \
 && find /opt/busystack -type f -exec chmod 0644 {} + \
 && groupadd --gid 10001 busystack \
 && useradd --uid 10001 --gid 10001 --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin busystack \
 && chown -R 10001:10001 /opt/busystack
USER 10001:10001
EXPOSE 8080
# The shell only establishes private creation modes, then Java remains PID 1.
# Keep each argument separate so bootstrap/recovery arguments pass through unchanged.
ENTRYPOINT ["/bin/sh", "-ec", "umask 077; exec \"$@\"", "busystack", "java", "-XX:MaxRAMPercentage=40.0", "-XX:+ExitOnOutOfMemoryError", "-Djava.io.tmpdir=/tmp", "-jar", "/opt/busystack/application.jar"]
