# Dependency inventory

| Dependency | Use | Distribution review |
| --- | --- | --- |
| Temurin JDK 25 | Build and test toolchain | External toolchain, not bundled |
| Gradle 9.2.1 | Build and Wrapper | Wrapper distributed separately under upstream terms |
| Paper API 26.3 build 273 | Compile-only Paper interface | Review exact API, server and mappings terms before commercial distribution |
| Netty transport 4.2.16.Final | Compile-only output fence API pinned to the stock Paper runtime | Paper supplies Netty |
| Netty transport 4.2.19.Final | Compile-only route channel API pinned to Velocity build 45 | Velocity supplies Netty |
| Velocity API 4.3.1 | Compile-only API and metadata annotation processor | Review exact API and server license before proprietary distribution |
| Adventure API 5.2.0 | Compile-only diagnostics components and formatting tests | The shared renderer and logo use the host Adventure API. |
| JUnit 5.13.4 | Test-only | Not bundled |

Bouncy Castle bcprov-jdk18on 1.87 supplies BLAKE3 to the bundled storage module. Both plugin JARs include the upstream `META-INF/LICENSE.md` and the multi-release classes. The original signed-archive metadata applies to the upstream JAR and is excluded when repackaging.

MariaDB Connector/J 3.5.11 is pinned for the real MariaDB tests and packaged in the Paper and Velocity integration probes. This fixture-only maintenance update replaces 3.5.7. The shipped Paper service accepts a configured `DataSource`. The shipped Paper and Velocity JARs omit Connector/J. Commercial distribution requires per-version provenance, compatibility, license and vulnerability review of the packaged dependencies.

## Connected-client dependency qualification

From the repository root, run `python tools/qualify-client-dependencies.py --output <new-private-directory>` with Node and npm available. It uses the checked-in lockfile, skips dependency lifecycle scripts, and writes a CycloneDX SBOM, the raw npm advisory report, stderr logs, a summary with the lockfile SHA-256, and the terminal `result.json`. A finished exit 0 means the SBOM was generated and the registry reported no findings; 1 means the registry reported findings; 2 means the scan or SBOM generator failed or gave inconsistent output. A missing terminal record is unverified.

Both npm commands read the same private snapshot of the fixture inputs. The summary records the SHA-256 of those exact lockfile bytes. CycloneDX generation counts as valid only when the root and the full component name/version multiset agree with the snapshot, including repeated dependencies.

On Windows, npm `11.13.0` failed with `EINVALIDPURLTYPE` before the private fixture root had an explicit package name and version. The corrected metadata generated CycloneDX `1.5` with 76 components, with all non-root lock entries unchanged. The advisory scan recorded findings (terminal exit 1), separate from the successful SBOM command. The raw report needs applicability and remediation review. This SBOM lists the npm lockfile dependencies only; the fixture's separately downloaded protocol data and the Java release artifacts need separate provenance and qualification evidence.
