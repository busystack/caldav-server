# Runtime dependency advisory checks

The [qualification index](../evidence/README.md) identifies version-specific verification and archived historical results.

Generate the runtime CycloneDX inventory with `./mvnw package`, then run:

```sh
python3 -m unittest discover -s qualification/security -p 'test_*.py'
python3 scripts/check-advisories.py
```

The required CI gate reads resolved Maven group/artifact/version coordinates from the generated JSON and queries the official [OSV batch API](https://google.github.io/osv.dev/post-v1-querybatch/). It sends public dependency coordinates only. It follows each query's pagination independently, verifies complete result cardinality, rejects nonadvancing pagination, and bounds response sizes and page counts. Feed/configuration errors return exit 2 and an error report; any returned advisory returns exit 1. Exit 0 means the API returned no advisories for those exact queried versions at the recorded time. It does not mean the code is certified safe or that the database knows every vulnerability.

`target/osv-runtime-advisories.json` records the inventory SHA-256, coordinates, completeness/page metadata, advisory identifiers and timestamp. Non-Maven components are counted separately; this check covers the Maven runtime graph, not container operating-system packages or application-code review. The job does not use an advisory-service account, secret, cached green result or a network-error bypass.

The positive control is inventory data for `org.apache.logging.log4j:log4j-core:2.14.1`. It does not download, execute or add that dependency to the application. It must return exit 1 and include the known Log4j advisory identifier `GHSA-jfh8-c2jp-5v3q`; an API error or an arbitrary nonzero exit is insufficient. Run it explicitly with:

```sh
python3 scripts/check-advisories.py \
  --sbom qualification/security/positive-control.cdx.json \
  --output target/osv-positive-control.json
```

The gate's unit tests cover partial pagination, missing results, repeated tokens, feed errors, detected advisories and empty inventories. CI runs the real positive control and the current application inventory, and retains the reports.

## Additional NVD audit

CI additionally invokes pinned OWASP Dependency-Check Maven 13.0.0 if an `NVD_API_KEY` secret is configured. This is additional coverage; OSV is the required advisory gate. A missing key is reported as an unexecuted NVD audit, not a passed NVD audit. When invoked, NVD errors or CVSS scores at least 7 fail its step. OSS Index is explicitly disabled because that source needs a separate credential.

Earlier unauthenticated NVD attempts failed during feed initialization and did
not produce a passing audit. Their diagnostics remain in the historical archive.
A working configured feed is required for this optional additional check.

## Required final-container OS package scan

After building the final source image, run `python3 scripts/check-container-advisories.py --image busystack-caldav:ci`. The runner downloads **Trivy 0.76.1** from its official release, verifies archive SHA-256 `c7cbe3137fb8a48a17574bede3dd6beb16742d1e9772929940fc90082c39d9c0`, then scans only the locally identified Docker image's OS packages. It records immutable image identity/labels, scanner version, complete package inventory, all reported findings, feed timestamps, database and raw-report hashes. The feed must be no more than 48 hours old and identify actual OS packages; update failures or missing output fail with exit 2. HIGH, CRITICAL and UNKNOWN findings fail with exit 1, including unfixed vulnerabilities. Missing or unrecognized severity fails closed; lower recognized severities remain visible for disposition. The scanner receives an empty private config/ignore file, all standard severities and explicit ignore-unfixed=false, with TRIVY_* shell overrides removed; no package exclusion or advisory suppression is used.

This coverage concerns Ubuntu OS packages, distinct from the required Maven advisory gate. It is not an analysis of application source or a complete vulnerability analysis of manually installed JDK binaries. CI retains raw OS inventory/findings and the separate scan summary; a failed advisory download is never recorded as a clean scan. Trivy's own version source is the [official release](https://github.com/aquasecurity/trivy/releases/tag/v0.76.1).

### Runtime packages during a Trivy publication interruption

The gate requires a Trivy scan of the final image with data no older than 48 hours. A failed download, unrecognized operating system, future timestamp, missing inventory or missing severity cannot qualify the image. A successfully downloaded but expired database remains recorded as expired. Its raw scan is retained, any blocking finding vetoes qualification, and previously reported package and CVE pairs must still be accounted for.

For Ubuntu 26.04 only, an expired aggregate requires a second scan through the same pinned Trivy binary. The check builds a fresh Ubuntu database with the checksum-pinned [upstream Trivy database builder](https://github.com/aquasecurity/trivy-db/commit/8a064435ed27c67866dd1f10396f93b31b7bf368) and the [Canonical OSV feed](https://documentation.ubuntu.com/security/security-updates/osv/). The gate checks the vendor snapshot publication time independently of the database build time. It rejects incomplete archives, unknown ranges, changed databases, missing prior findings and inconsistent package inventories. The conversion uses source-package names, complete distribution versions including epochs, and Ubuntu severity. An open vendor range is treated as potentially vulnerable even when triage is pending. Separate Ubuntu Pro variants do not supply fixes to the standard runtime image.

This verification step requires temporary storage and HTTPS access to Canonical, the Go distribution and module services, GitHub and the Trivy registry. The downloaded compiler and builder are checksum pinned, run outside the application, and are discarded. Their source identities and the feed and report hashes appear in the verification receipt. No extra service or toolchain is needed in a deployed application.
