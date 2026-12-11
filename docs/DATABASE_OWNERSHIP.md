# Database ownership dependency

## Signed packet release

`V005__release_permits.sql` holds the proxy's Ed25519 permission to release the exact committed operation on its current route. Issuance and readback use the ownership row lock. They require a live matching backend session, the current authoritative head, and the absence of a closure for that epoch. The signature also binds the proxy process identity and the mutation digest. A successful read does not fence later egress by itself. The actual frontend must still enforce route revocation before the successor becomes eligible.

## Signed recovery readiness

`V004__route_readiness.sql` records a recovering backend's signed readiness for one ownership epoch and one proxy process session. The proof binds the stream, owner session, proxy session, operation, tick and full BLAKE3 mutation digest. Readers verify the signature, live lease and exact committed head under the stream's ownership lock. Lease expiry, a changed head or a different proxy session invalidates readiness. Identical publication is idempotent while the proof remains eligible, and a lost SQL response is resolved by exact readback. The publisher must verify local restore before signing. Socket authority remains a separate serving fence.

The stock Paper fixture now checks its staged player files and live chest before publishing. Velocity consumes the proof and sets the route without the supervisor's readiness marker. Paper independently rechecks it in its async login event.

## Signed route closure

The guarded acquisition path accepts a closure only for the previous stream, epoch, backend owner session and expected Velocity process session. The proxy signs these fields with its pinned Ed25519 key after it closes the old frontend. MariaDB stores the proof in `V003__route_closures.sql`. The publishing transaction locks the recorded owner row and rejects stale or conflicting records. The acquisition takes that same row lock, verifies the proof, and then checks lease expiry before advancing the epoch. A closure receipt never grants authority through a live SQL lease.

The MariaDB tests cover missing proofs after lease expiry, wrong signing keys and process sessions, a valid proof with a live lease, stale publication, duplicate publication and exact readback after an ambiguous commit. Readback remains possible after ownership advances. The stock proxy fixture signs and publishes after closing the frontend and the Paper standby consumes that proof. The earlier lease-only API remains available for initial enrollment and tests scoped to database authority.

The standalone database module starts M4 with a versioned InnoDB ownership table and a JDBC store. A row is provisioned explicitly for each stream. A process creates a fresh session UUID. Acquisition compares the candidate's previously observed epoch and increments it only if the existing lease is vacant or expired. Renewal checks both the exact epoch and session. The store locks the stream's row in a transaction and samples UTC time in a separate statement after lock acquisition so lock wait time cannot extend a stale decision.

A SQLException during or after commit is an ambiguous outcome. Use a fresh connection to the authoritative database and compare the expected epoch and unique session UUID through serialized readback. A missing current lease permits no protected effect. Database availability, time stability, durable SQL configuration and independent fences at egress and other mutation sinks remain safety dependencies. The positive test of response ambiguity delegates a real SQL commit and then injects a JDBC exception. It does not simulate a network partition.

The standalone store now accepts a signed standby receipt, binds it to the full prepared mutation and checks current ownership, parent and operation identity under the same row lock. The marker is the authoritative commit head. Runtime admission, authenticated routing, outage policy, migrations and plugin integration remain open.

For isolated Windows testing use a verified portable MariaDB archive and run `powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/mariadb-ownership-smoke.ps1 -MariaDbHome <extracted-directory>`. The helper starts its own loopback MariaDB process and schema. On other platforms start a disposable MariaDB fixture, set the three `FAILGUARD_TEST_MARIADB_*` environment variables, and run `./gradlew :failguard-database:mariadbTest`.


The MariaDB 11.8.6 fixture sent a bounded prepare over TLS 1.3 with separate pinned fixture peers, first testing a connection interrupted during its request header. The standby forced its journal before signing the receipt. The source rejected a changed payload, committed the exact marker, and resolved an injected lost SQL response by reading the authoritative store. Reopening the journal reconciled and replayed the committed record once. The sockets used one test JVM, plus a separate MariaDB process. No game packets were released in this fixture.
## Separate simulation liveness

`V006__simulation_health.sql` stores a process sequence and completed simulation tick against the exact stream, owner session and epoch. Publishing requires the live fenced owner and uses database time. A higher process sequence refreshes process liveness. A higher completed tick on a fresh process sequence refreshes simulation liveness. Replayed samples refresh neither. Observations join the currently recorded ownership identity.

Health publication leaves the lease and commit head alone. Staleness can trigger a revocation workflow, which still needs independent route closure and recovery proof. The MariaDB test verifies replay, a live process with frozen simulation progress, restored progress and an expired or superseded owner.
## Proxy boot succession

`V007__proxy_boot.sql` stores a signed generation, proxy session and predecessor for a stream. The stream row serializes replacement claims. A claim binds the previous verified session and requires the pinned proxy signing identity. Repeating an exact claim returns the existing proof. The unique session constraint prevents a historical process identity from receiving a new generation and reusing its readiness.

Readiness publication and lookup validate the latest signed boot under the same stream lock as the owner and commit head. When the stream has a recorded boot, only that session can publish or read eligible readiness. Readiness for a previous session stays in the database with its original identity and is ineligible as soon as the boot advances. If the checkpoint still matches, the backend can publish a fresh signature for the replacement session. The standalone profiles without boot custody retain the existing session-bound proof behavior.

`V008__proxy_successor_closures.sql` records a distinct proof from the current signed successor. Its caller must establish exclusive same-host frontend custody and the departure of the predecessor. Under the ownership lock, publication requires the exact recorded owner, the verified immediate boot link and the predecessor's signed release permit for the current committed head. The closure signs the owner, both proxy sessions, boot generation, tick, operation and commit digest. Exact retry and authoritative readback resolve lost responses. Direct acquisition requires the current closure-recorded boot and an expired lease. The separate one-restart path checks the signed historical boot that published closure and its signed direct successor under the same ownership lock. The selected owner and committed head must still match. A bare boot claim or a jump of more than one generation cannot authorize this path.

A boot change fences predecessor release permits. The current bounded profile allows a successor to serve its verified read-only view. New commit decisions under a closed epoch are rejected even before lease expiry. An exact durable decision can still be read back. Apply the full V001 through V008 migration set for these stores. The [connected fixture](DISTRIBUTED_PAPER_FIXTURE.md) verifies that a successor can use this proof after the old proxy dies with a connected player and a held release.

The suspended-primary fixture configures four-second MariaDB idle transaction limits on its source JDBC sessions. InnoDB can retain a row lock while the JVM is frozen between SQL statements. The server closes such a fixture session and releases its transaction independently of the plugin. Velocity reads committed telemetry for the recorded route without waiting for that row, then closes the frontend before attempting the fenced closure transaction. A timeout keeps the closure pending and admission closed. Production pooling and qualification of session timeout settings are still required. [MariaDB transaction timeouts](https://mariadb.com/docs/server/reference/sql-statements/transactions/transaction-timeouts) · [Connector/J session variables](https://mariadb.com/docs/connectors/mariadb-connector-j/about-mariadb-connector-j#sessionvariables)

The caller must hold exclusive custody for the entire lifetime of its routes. The database row supplies authenticated boot continuity. Standby readiness and eligible gameplay ownership are independently verified.

## Committed checkpoint reference

`CommitStore.committedHead` reads an immutable `CommittedHead` under the stream lock. The reference binds the stream, committed epoch, tick, operation and BLAKE3 digest of the canonical mutation. A missing SQL decision yields an empty reference. Route release and successor closure use the same identity. Synchronization can use it to identify an exact checkpoint. Retention pinning, deployment identity and current serving authority each have their own checks. [Workstream contract](COORDINATION.md#shared-contracts)
