# Dependency inventory

| Dependency | Use | Distribution review |
| --- | --- | --- |
| Temurin JDK 25 | Build and test toolchain | External toolchain, not bundled |
| Gradle 9.2.1 | Build and Wrapper | Wrapper distributed separately under upstream terms |
| Paper API 26.3 build 273 | Compile-only Paper interface | Review exact API, server and mappings terms before commercial distribution |
| Velocity API 4.3.1 | Compile-only API and metadata annotation processor | Review exact API and server license before proprietary distribution |
| Adventure API 5.2.0 | Compile-only diagnostics components and formatting tests | Paper and Velocity supply Adventure. The plugin JARs package the shared FailGuard renderer and SVG only. |
| JUnit 5.13.4 | Test-only | Not bundled |

No runtime libraries are shaded in the foundation. Candidate Connector/J, HikariCP, Netty, BLAKE3, Zstandard, protocol-client and adapter dependencies need per-version provenance, compatibility, license and vulnerability review before adoption.


Bouncy Castle bcprov-jdk18on 1.87 supplies BLAKE3 to the standalone storage module. Its published license and notices will need to accompany any future plugin packaging. It is not currently bundled in a plugin JAR.


MariaDB Connector/J 3.5.7 is pinned for the database integration fixture. It is not currently bundled in a plugin JAR.
