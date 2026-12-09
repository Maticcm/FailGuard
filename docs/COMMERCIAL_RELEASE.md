# Commercial release preparation

## Proposed offer and clearance

The proposed price is approximately €19.99 for a one-time purchase. A paid launch requires the owner's authorization and a confirmed basis for distribution. The Minecraft EULA's **Using mods** section includes tools and plugins in its definition and restricts selling or making money from them. The separate Usage Guidelines discuss server operation and distributing original plugins. Confirm any applicable permission for this specific third-party plugin before accepting payment. Review upstream API and mapping licenses, redistribution notices, tax and refunds, support terms, and customer privacy separately. [Minecraft EULA](https://www.minecraft.net/en-us/eula#using-mods) · [Minecraft Usage Guidelines](https://www.minecraft.net/en-us/usage-guidelines)

## Proposed license and artifacts

- Issue a signed perpetual entitlement tied to a generated cluster UUID. Use controlled reissue for replacement infrastructure. Keep the signing private key with the release operator and ship only verification keys. Define how purchased versions, optional updates and support are handled in the sale terms.
- Put entitlement checks at setup and authorized administrative transitions. An already authorized cluster must finish commitment, replay and emergency recovery offline even if its download account or issuer is unreachable. The game loop and failure path use local operation state.
- Authenticate downloads and sign the final Paper and Velocity JARs and their checksums. Publish an artifact manifest with pinned upstream compatibility, an SBOM, notices and verification instructions. Keep a reproducible canonical build. Optional customer-specific builds can add a non-personal receipt identifier and retain an auditable relationship to the canonical artifact.
- Preserve entry points, plugin descriptors, runtime annotations, event methods, service descriptors and host-accessible reflective names through any transformation. Keep mapping files private for diagnostics. Qualify startup and gameplay against the exact transformed and signed artifacts before using them in a release.

Production keys, entitlement implementation and restricted release jobs require an authorized private repository. The public development build currently contains no commercial activation.

## Java 25 tooling evidence

| Candidate | Observed result | Remaining work |
| --- | --- | --- |
| ProGuard 7.8.2 | Verified the publisher's ZIP SHA-256, compiled a small program with `javac --release 25`, processed it with ProGuard and ran its major-version-69 output with `java -Xverify:all`. It printed the expected value. Guardsquare first documents Java 25 in 7.8. | Candidate for a private build-time trial. Preserve exact Paper and Velocity linkage with explicit keep rules. Test stock startup, gameplay, failover, diagnostics and signed reproducibility. Review distribution implications for the pinned tooling. |
| Skidfuscator Community 2.0.11 | The release JAR's bundled `org.objectweb.asm.ClassReader` rejected the same input with `Unsupported class file major version 69`. `javap` showed a ceiling of 68 in that parser. | Keep this release outside the Java 25 pipeline. Recheck a newer release using an isolated sample before considering product artifacts. |

The probes tested class-file compatibility. Product compatibility and performance remain unmeasured. Compare matched untouched, renamed and optimized builds under the same runtime and workload, then examine startup, cold and steady-state tick time, allocation, end-to-end commit latency and recovery. Remove any transformation that changes linkage, observability or replay semantics. [ProGuard release notes](https://www.guardsquare.com/manual/releasenotes) · [ProGuard 7.8.2](https://github.com/Guardsquare/proguard/releases/tag/v7.8.2) · [Skidfuscator Community releases](https://github.com/skidfuscatordev/skidfuscator-java-obfuscator/releases) · [Java 25 class-file specification](https://docs.oracle.com/javase/specs/jvms/se25/html/jvms-4.html)
