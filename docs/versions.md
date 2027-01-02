# Dependency and distribution baseline

The versions below describe the maintained build and runtime inputs. Maven's application `project.version` is the single application-version authority. [Qualification records](../qualification/evidence/README.md) identify actual verified source and artifacts; third-party licenses remain independent of the project license.

| Component | Selected version | Source and license |
| --- | --- | --- |
| BusyStack DAV common | 0.1.0 | [Source](https://github.com/busystack/dav-server-common/tree/7287aa4d85770344f384f1c10321a006a55c1a68), [stage verification](https://github.com/busystack/caldav-server/blob/release/v0.2.1/scripts/stage-common.sh), Apache-2.0 |
| Eclipse Temurin OpenJDK | 25.0.5.1+2, Java 25 LTS | [Adoptium release](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.5.1%2B2), [OpenJDK license](https://openjdk.org/legal/gplv2+ce.html): GPL-2.0 with Classpath Exception |
| Maven | 3.9.12 | [Maven release history](https://maven.apache.org/docs/history.html): Apache-2.0 |
| Maven Wrapper | 3.3.4 | [Wrapper](https://maven.apache.org/wrapper/): Apache-2.0; distribution and SHA-256 pinned in `.mvn/wrapper/maven-wrapper.properties` |
| Spring Boot | 4.1.4 | [Published parent](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-starter-parent/4.1.4/), [requirements](https://docs.spring.io/spring-boot/system-requirements.html): Apache-2.0 |
| Spring Security | 7.1.4 | Managed by [Boot BOM](https://repo.maven.apache.org/maven2/org/springframework/boot/spring-boot-dependencies/4.1.4/spring-boot-dependencies-4.1.4.pom): Apache-2.0 |
| Spring Session JDBC/core | 4.1.2 | Boot BOM, Apache-2.0, [published metadata and prior versions](third-party-licenses.md) |
| Spring Framework | 7.0.12 | Boot BOM: Apache-2.0 |
| Embedded Tomcat | 11.0.30; Jakarta Servlet 6.1 | Boot BOM: Apache-2.0 |
| PostgreSQL server | 18.6 | [Supported releases](https://www.postgresql.org/support/versioning/), [license](https://www.postgresql.org/about/licence/): PostgreSQL License |
| PostgreSQL JDBC | 42.7.15 | Boot BOM; [license](https://jdbc.postgresql.org/about/license/): BSD-2-Clause |
| Flyway | 12.4.0 | Boot BOM; [Community source](https://github.com/flyway/flyway): Apache-2.0 for the required core and PostgreSQL modules |
| iCal4j | 4.4.0, official unmodified artifact | [Published artifact](https://repo.maven.apache.org/maven2/org/mnode/ical4j/ical4j/4.4.0/), [source](https://github.com/ical4j/ical4j): BSD-3-Clause |
| Testcontainers | 2.0.5 | Boot BOM; [source](https://github.com/testcontainers/testcontainers-java): MIT; test scope only |
| JUnit Jupiter | 6.0.3 | Boot BOM; EPL-2.0; test scope only |
| Playwright / bundled Chromium | 1.61.1 / 149.0.7827.55 | [Playwright](https://playwright.dev/): Apache-2.0; Chromium contains separately licensed components; test-only browser fixture |
| Nginx | 1.30.6 stable | [Official download](https://nginx.org/en/download.html), [license](https://nginx.org/LICENSE): BSD-2-Clause; optional test proxy, not an additional default service |
| Keycloak | 26.8.4 | [Official download](https://www.keycloak.org/downloads): Apache-2.0; optional test fixture only |
| OWASP Dependency-Check Maven | 13.0.0 | [Published artifact](https://repo.maven.apache.org/maven2/org/owasp/dependency-check-maven/13.0.0/), [configuration](https://dependency-check.github.io/DependencyCheck/dependency-check-maven/configuration.html): Apache-2.0; CI tool only |

The Boot dependency-management baseline selects framework versions together. No Spring Framework or Spring Security version is independently overridden. Boot 4.1.4 supports Java 17 through 27 and Servlet 6.1; Java 25 is the application toolchain requirement. Java's LTS classification follows the [Java support roadmap](https://www.oracle.com/java/technologies/java-se-support-roadmap.html).

The former modified iCal4j implementation copies and patch payloads have been removed. Official parser interfaces and application-owned adapters are described in [parser integration](ical4j-parser-patch.md), [timezone integration](ical4j-timezone-patch.md) and [calendar semantics](calendar-semantics.md). Exact official runtime JAR hashes are locked in `qualification/distribution/runtime-artifacts.json`.

The Maven JVM timezone is pinned to UTC in `.mvn/jvm.config`, using the [supported Maven JVM options file](https://maven.apache.org/configure.html#jvm-options). Spring Boot 4.1.2 repackage otherwise emitted timezone-dependent NTFS extra timestamp fields despite a fixed `project.build.outputTimestamp`: the host UTC−07 and container UTC JARs had identical entry bytes/order but different ZIP metadata. UTC removes that environment difference without modifying archive bytes with a custom tool. Exact final host/container SHA256 comparison belongs to the packaged qualification record.

Build plugins and formatting tools are explicitly versioned in [pom.xml](../pom.xml). `./mvnw package` generates `target/classes/META-INF/sbom/application.cdx.json`, a CycloneDX inventory of runtime dependencies and their declared licenses, which is included in the application artifact. This is evidence for review, an inventory of upstream declarations, with reviewed conclusions and actual notice delivery recorded in the third-party license document. The embedded SBOM identifies each exact runtime Maven module with its group/name/version, package URL and declared license. Inspect it directly with `unzip -p target/caldav-server-@VERSION@.jar META-INF/sbom/application.cdx.json`; this avoids a second stale dependency inventory. Bedework and its probes stay under `investigation/protocol` and are absent from the application runtime dependency graph. The final image OS packages have a separate pinned Trivy scan; their inventory/feed/image evidence is distinct from Maven advisories.

## Container pins

The Dockerfiles and Compose file use immutable registry digests, with descriptive version tags:

| Image | Digest |
| --- | --- |
| `eclipse-temurin:25.0.5.1_2-jdk-resolute` (Linux AMD64) | `sha256:d1b500f1a2a8e2cb1b0fa84e21c4a52963050cbd46b8a53fcb6a8eec0f57675f` |
| `mcr.microsoft.com/playwright:v1.61.1-noble` | `sha256:5b8f294aff9041b7191c34a4bab3ac270157a28774d4b0660e9743297b697e48` |
| `nginx:1.30.6-alpine` | `sha256:47928bf67eb62a1863cb08d9ecb52d3e704304ba614eaee17884204677702951` |
| `quay.io/keycloak/keycloak:26.8.1` | `sha256:a78d6b79572168cb25886b80a8b5b8d4ed4390743e3eecb810538683e209dd6b` |
| `testcontainers/ryuk:0.14.0` | `sha256:7c1a8a9a47c780ed0f983770a662f80deb115d95cce3e2daa3d12115b8cd28f0` |
| `postgres:18.6` | `sha256:edb0c08dc33befd0262ab3b5cf1c4f3f8cfd8b09e88c05b45adee29d6761ddb6` |

Residual qualification on 2026-10-29 found HIGH [CVE-2026-111497](https://ubuntu.com/security/notices/USN-8956-1) in the previous official Temurin image (`libbrotli1` 1.2.0-3build1). A subsequent official image supplied Ubuntu’s fixed 1.2.0-3ubuntu0.1 package with Temurin 25.0.4.1+1. Those scans and later Temurin 25.0.5+8 qualification remain historical evidence.

The current official Temurin image includes `apt` and `libapt-pkg7.0` at Ubuntu's fixed 3.2.1ubuntu0.1 version. The application, CI installer and optional Keycloak fixture take Java from this same digest. The Java executable SHA-256 is `119be7dc09c11c805f4face21d268d4b05f807a56d5c6fca1956fc35f6d2c35b`. [Ubuntu security notice USN-8996-1](https://ubuntu.com/security/notices/USN-8996-1)

The runtime `Dockerfile` in the source repository pins 33 binary package versions
from the signed Ubuntu Resolute repositories. The maintenance set covers
the C runtime, locale and account utilities, binutils, C++ support,
[OpenSSL](https://ubuntu.com/security/notices/USN-9466-1),
[util-linux](https://ubuntu.com/security/notices/USN-9444-1),
[Perl](https://ubuntu.com/security/notices/USN-9884-1), Expat, Zstandard,
dpkg, tar and coreutils. APT selects the matching target-specific
binutils dependency. The build verifies every explicit version against
the installed package database and fails if a pin is missing or differs.

Review the current Ubuntu notices and rescan the final image after any
pin or base change. Distinguish rows with a fixed package available
from rows still awaiting a vendor fix. Preserve the complete scanner
inventory and assess the exposure of each remaining component under
the deployed profile.

The supported developer build runs the Maven wrapper with the selected JDK and passes the verified JAR to Docker. The runtime image uses the same pinned Temurin release; no Maven builder image is needed.

The Keycloak fixture copies the pinned official distribution onto the pinned Temurin JDK for a consistent test runtime. No Keycloak application code is changed. The production deployment does not contain Keycloak. Browser certificate tooling is pinned to Ubuntu `libnss3-tools=2:3.98-1ubuntu0.3`; generated certificates and trust databases exist only in disposable private fixture directories.

CI installs the exact JDK from the pinned Temurin image through `scripts/install-ci-jdk.sh`, validates its release/runtime version and exports it for Maven. No JDK or third-party application code is patched.

CI actions use immutable Git commit references in [ci.yml](../.github/workflows/ci.yml). Updating a digest or dependency is a reviewed repository change followed by the required suites; pins do not remove the need to apply security updates.

## Common library qualification

The prepublication build uses the exact staged Maven POM and JAR from
[common run 53267153554](https://github.com/busystack/dav-server-common/actions/runs/53267153554).
The JAR SHA-256 is `fc5be2cdffc86e1eb6fc56019084c85a19b70b330e378cf302949fd421d4806a`.
CI uses separate directories for the downloaded repository and an empty
consumer cache. A build against a sibling checkout or a previously installed
artifact cannot qualify a release. Follow the
[release procedure](https://github.com/busystack/caldav-server/blob/release/v0.2.1/docs/development/releasing.md#prepublication-builds-for-common-010)
for published-package resolution and qualification of the integrated commit.

## Project license and distribution

The owner selected Apache License 2.0. The source, executable JAR and image deliver the project license and applicable notices independently of third-party licenses. See [reviewed inventory and artifact checks](third-party-licenses.md).
