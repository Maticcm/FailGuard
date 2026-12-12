# Testing

## Installed alpha acceptance

The acceptance target is one configured Velocity proxy, two configured stock Paper servers and one disposable MariaDB on reserved loopback ports. Install the two FailGuard artifacts in their normal plugin directories; load no FailGuard probe plugins. Preload the same exact approved deployment on both backends. Use a private synthetic player, one accessible single chest with seven tagged items and no other inventory contents, and a fresh cluster stream. Start the server JVMs through an owning supervisor and keep their startup commands, process identities, archive digests and terminal records. This recipe requires the installed experimental lifecycle and replica reconstruction. The current development foundation cannot complete it.

On Linux or Ubuntu WSL, the startup checkpoint can be reproduced without hand-configuring the disposable cluster. Use Java 25 with `keytool`, OpenSSL, a private MariaDB 11.8.6 binary distribution, and the pinned stock server JARs. Build the two installed FailGuard JARs from the candidate and pass them explicitly; the launcher installs no other plugins. Set `FAILGUARD_TEST_PORT_RANGE` to your reserved loopback range and use a new, short output path.

```text
python tools/installed-alpha.py --accept-minecraft-eula --paper-jar <paper.jar> --velocity-jar <velocity.jar> --paper-plugin <FailGuard-Paper.jar> --velocity-plugin <FailGuard-Velocity.jar> --artifact-revision <source-commit> --maria-home <private-11.8.6> --connector <mariadb-java-client-3.5.11.jar> --output <new-private-run-directory>
```

The launcher provisions the documented [alpha settings](ALPHA.md), database TLS, pinned peer identities and separate runtime/observer SQL grants. It verifies startup and the empty genesis state from the independent SQL connection, then reaps the processes it started. Treat the run directory as private: it contains disposable credentials and database data as well as result files.

On Ubuntu WSL, launcher `5576082` with the exact installed JARs built from `d151713` recorded exit 0 for startup and the separate SQL observer. Both Paper roles authenticated, the installed replica receiver started, and the observer read one owner at epoch 1, one signed proxy boot and no decisions. No gameplay action ran in this checkpoint.

With an installed gameplay candidate, add `--client-module <minecraft-protocol-dir>` to provision the configured single chest, wait for installed gameplay admission, and perform the first protected withdrawal. The launcher seeds the chest and one tagged stack with normal stock console commands. It then requires the external client's server-confirmed projection and an independently read SQL decision with the initial owner's permit. Startup-only candidates do not pass this mode.

With installed first-failover recovery available, add `--first-failover`. The launcher keeps the first client connected after the independent client and SQL confirm the withdrawal, then kills and reaps only the owned initial Paper JVM. The first client must disconnect after the kill. The launcher leaves the original writer down and waits for exact epoch-2 readiness and old-route closure in an independent SQL snapshot. A fresh client tries a quick-move on the read-only backend, and the same SQL decision and permits must survive unchanged. This mode does not imply the replacement has been rebuilt or that writes can resume.

Collect these phase directories in one new evidence root, in order:

1. `genesis`: start all configured processes normally and read the first owner and signed proxy boot from MariaDB. No gameplay decision exists. Do not initialize ownership from the test.
2. `first-write`: the external client withdraws the tagged stack. Its server-confirmed view and a separate SQL query must agree with the first committed operation under epoch 1.
3. `first-recovery`: abruptly kill and reap only the first Paper JVM, leave it down, and let the installed plugins detect loss and recover. A fresh client sees the tagged stack in the player inventory and tries the opposite quick-move during read-only recovery. Require unchanged state, no new SQL decision or release permit, signed closure for epoch 1 and exact readiness for the original head under epoch 2.
4. `second-write`: restart the original backend from its persistent role as an isolated replacement. Require that the installed authority report a started receiver for the current attempt, owner, epoch, head, replica identity and process custody, deployment and member set. A completed lineage download alone does not pass. The independent client deposits the original tagged stack; SQL must show one extending operation under epoch 2 with its own permit. The fresh verified prepare receipt must bind that exact new operation and digest to the current replica.
5. `second-recovery`: abruptly kill and reap only the epoch-2 Paper process. A fresh client on the same Velocity process must see the exact tagged stack in the chest, with empty player storage and cursor. The SQL observer must still see both unchanged commits, two signed route closures and readiness for the later commit under a new third owner.

Use the pinned protocol dependencies from the existing connected-client installation. This independent client sends normal protocol interactions and updates its view from server packets only. The first client records the exact stack representation to the private path used by every later client.

```text
python tools/fixture_result.py --result <phase>/client-result.json -- node tools/alpha-client.cjs <minecraft-protocol-dir> <proxy-port> <player-name> <side> <action> <private-item-file> > <phase>/client.json
```

In order, `<side> <action>` is `chest transfer`, `player readonly`, `player transfer`, `chest observe`. Use an independently provisioned `SELECT`-only account with the fixture database's qualified connection settings from `FAILGUARD_ALPHA_OBSERVER_URL`, `FAILGUARD_ALPHA_OBSERVER_USER` and `FAILGUARD_ALPHA_OBSERVER_PASSWORD`. The source-file observer uses Connector/J and produces a single consistent read-only SQL snapshot per phase.

```text
python tools/fixture_result.py --result <phase>/sql-result.json -- java --class-path <connector-j.jar> tools/alpha-sql.java <stream-uuid> > <phase>/sql.tsv
python tools/verify-alpha-acceptance.py <evidence-root>
```

The verifier cross-checks both independent evidence streams. It also requires the supervisor's `processes.json` and `kill.json` in both recovery phases (`role`, original `pid`, and SIGKILL `exitCode`). The second-write phase takes `replica.json` from the installed authority's live write gate and `receipt.json` from the verified prepare evidence. Both identify `owner`, `epoch`, `replica`, `custody`, and `attempt`. The gate adds `headTick`, `headOperation`, `headDigest`, `deployment`, and `memberSet`; the receipt adds `tick`, `operation`, and `digest` of the new decision. Use lowercase hexadecimal without UUID hyphens. The supervisor must derive these files from the actual run; a ledger or server log in isolation cannot establish acceptance. A complete run proves this synthetic single-chest profile only.

Connected runs write `result.json` in the run directory and each distributed case directory. The Windows smoke launchers record their enclosing command outcome in their fixture directory. CI uploads these records with the logs and test reports. A run passes only when its result records `state: finished` and `exitCode: 0`. A process that terminates before writing the final record leaves `state: running` and a null exit code. Use `python tools/fixture_result.py --detach --result path/to/result.json -- COMMAND` to run a qualification command independently of the terminal. The launch returns after starting the supervisor. Read the result and its sibling log for the command outcome.

The Gradle CI wrapper makes at most three attempts for Maven Central HTTP 429 or a temporary Paper Maven gateway failure. Each attempt is appended to the same build log. A different failure ends the command immediately.

On a shared development host set `FAILGUARD_TEST_PORT_RANGE` to the owning workstream's range before launching local fixtures. The PowerShell and Python launchers constrain backend, proxy, relay and MariaDB listener allocation to that range. A custom MariaDB supervisor can allocate its listener with `python tools/fixture_ports.py`. See the working directory and scheduling rules for concurrent agents. [Host coordination](COORDINATION.md#shared-windows-host)

For iterative local runs, keep your private Gradle user home and run the relevant tasks incrementally. Set `FAILGUARD_TEST_DOWNLOAD_CACHE` to a directory you own on a filesystem that supports hard links, such as NTFS. The connected fixture reuses only the pinned Paper JAR, Velocity JAR and client data archive by SHA-256. It copies each cache hit into the freshly created run and checks the copy before use. A checksum mismatch fails setup; remove the invalid entry from your own cache before retrying. Client installs, server runtime directories, worlds, databases and results still belong to each run.

On Windows with Python 3.12.10, three uncached samples had a 5.09 s median. In three empty-cache/warm-cache pairs, the medians were 3.29 s to fetch, verify and populate an empty cache and 0.13 s to copy and verify from a populated cache. Network fetch time varied. This measures archive acquisition only; Gradle, client installation, server startup, and gameplay timing are separate.

Hosted MariaDB and connected Paper jobs wait for the successful build, which seeds the Gradle dependency cache before the matrix starts. The three jobs use one cache key based on the Gradle dependency files, wrapper properties and launcher. [GitHub Actions dependencies](https://docs.github.com/en/actions/reference/workflows-and-actions/workflow-syntax#jobsjob_idneeds) · [Pinned cache action](https://github.com/actions/setup-java/blob/b6effb05e454b25005698d916606bdc6ffcbf961/README.md#caching-packages-dependencies)

Run `./gradlew --no-daemon build` on Linux or `gradlew.bat --no-daemon build` on Windows with Java 25. Packaging tests open the real plugin artifacts and verify entry points, metadata and representative host API exclusions. This check is separate from JVM startup or gameplay compatibility.

Real game tests use isolated subprocesses with pinned server files, explicit EULA acceptance and synthetic clients. Use readiness signals, bounded deadlines, independent oracles and process cleanup. See the [plan](IMPLEMENTATION_PLAN.md) for the cluster/fault matrix and [roadmap](ROADMAP.md) for the current gate.


## Observed isolated smoke checks

After building, run these from the repository root with the verified upstream server JAR paths. Paper requires acceptance of the Minecraft EULA for the disposable fixture.

~~~powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/server-smoke.ps1 -Platform Velocity -ServerJar .local/velocity.jar
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/server-smoke.ps1 -Platform Paper -ServerJar .local/paper.jar -AcceptMinecraftEula -TickProbe
~~~

Both startup checks passed on Windows with Java 25. The fixture creates a unique workspace, binds to loopback, checks actual readiness and unloads the test process in cleanup. It preserves logs under the ignored .local/smoke directory. It does not launch a connected cluster.


The portable connected fixture requires Python 3.12+, Java 25, Node.js, npm and curl. Run python tools/paper-integration.py --accept-minecraft-eula to download the pinned Paper runtime or add --paper-jar for a checksum-verified local copy. The runner creates independent disposable stock Paper instances for the two transfer directions and writes diagnostic logs under build/integration. CI also runs the Gradle mariadbTest task against a disposable MariaDB 11.8.6 service and retains test reports, logs and development JARs for seven days.


The distributed crash fixture uses python tools/paper-integration.py --accept-minecraft-eula --distributed with the MariaDB fixture environment. The Linux workflow supplies a disposable database for this run. See DISTRIBUTED_PAPER_FIXTURE.md for the protected envelope and remaining gates.

The receipt-return partition is the first default Paper crash case. It uses a flat biome without natural mob spawns to exercise the receipt deadline and the 1,024-object output bound predictably. The runner preserves the outbound packet counts at the deadline in the primary log.

## Fetch diagnostics

Run `python tools/paper-integration.py --accept-minecraft-eula --fetch` with the same prerequisites. Use `--paper-jar` and `--velocity-jar` to point to checksum-verified local runtimes. The runner loads the two shipped plugin JARs. It checks ordered startup logs and fetch output in both consoles. An independent Paper client checks the permission denial, tab completion, alias and live online-player count. The Gradle build also checks layout, branding, uptime, completion and that both JARs carry the same SVG without bundling Adventure.

The connected crash fixture records live capture, allocation, tick time, prepare and commit phases in the server logs. See the [benchmarks](BENCHMARKS.md) for the controlled trial settings and how to interpret the sample.

## Local-first verification

Compile and run unit, MariaDB and connected Paper/Velocity checks locally for affected paths. Use incremental Gradle builds and reuse checksum-verified dependency downloads and immutable stock fixture resources. Keep build outputs, runtime directories, temporary data and disposable databases private to the owning workstream. Reuse an observed result only when the tested code, fixture inputs, platform and relevant dependency identities still match. Record the tested commit, any local changes, exact command, platform and terminal machine-readable results with the handoff.

Push verified integration checkpoints to `failguard/foundation`. Use a workstream branch or draft pull request for intermediate changes. Draft pull requests skip hosted qualification jobs. Marking a pull request ready for review and updating a ready pull request run the full hosted build, MariaDB and connected matrix, plus the native jobs whose path filters match. Integration branch pushes still run the full matrix. Dispatch applicable workflows manually for independent Linux verification and for exact milestone and release candidates. Record the tested revision and terminal results from those runs. Explicit dispatches get their own concurrency group. An active integration run can finish while the newest pending push waits. [GitHub Actions pull request events](https://docs.github.com/en/actions/reference/workflows-and-actions/events-that-trigger-workflows#pull_request) · [GitHub Actions concurrency](https://docs.github.com/en/actions/how-tos/write-workflows/choose-when-workflows-run/control-workflow-concurrency)

The hosted stock-server matrix isolates the two Paper transfer directions, the Velocity delivery suite, the Velocity decision, backend fault and database-loss suites, and two restart lanes. The database lane covers loss of only the proxy connection, loss of all three participant connections and abrupt restarts of its disposable MariaDB service container with a confirmed commit, a withheld reply and an open transaction. The staged restart lane runs intact and altered checkpoints and kills two proxies during one staged recovery. The release restart lane kills the serving proxy before a permit, with a verified release held and after one delivered packet. It also kills the first replacement on either side of durable closure. Each lane provisions a disposable database and has a 15-minute timeout.
