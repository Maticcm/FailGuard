# Testing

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

## Replay a distributed fault schedule

Generate a deterministic schedule (withdrawal and deposit for each supplied boundary in order):

```text
python tools/fault_schedule.py --boundary proxy-standby-crash --output standby-crash.json
```

Or sample boundaries, transfer directions and per-direction replication relay delays:

```text
python tools/fault_schedule.py --boundary after-commit --boundary proxy-process-stall --seed 19 --count 4 --delay-ms 40 --output mixed-faults.json
```

Run the saved plan against a disposable loopback MariaDB instance with the fixture environment, or let the Windows launcher provision its own database:

```text
python tools/paper-integration.py --accept-minecraft-eula --distributed --fault-schedule standby-crash.json
```

```powershell
& ./tools/mariadb-ownership-smoke.ps1 -MariaDbHome .local/mariadb-11.8.6-winx64 -Distributed -AcceptMinecraftEula -FaultSchedule standby-crash.json
```

The schedule uses the pinned Paper/client/Velocity setup. Every trial starts fresh Paper worlds and a new SQL stream. Trials run serially and stop on the first failure. Save `fault-schedule.json` from the run directory to replay its exact trial order; the recorded seed describes how it was generated. The schedule, run `result.json`, and each `trial-NN/distributed-*/result.json` establish what was selected, what started, and whether it finished. Keep the existing process and client logs alongside them. An absent trial result means the trial never recorded a start. The runner restricts schedules to 24 trials and 200 ms relay delay per direction. Database process termination and private tmpfs exhaustion use their existing dedicated supervisors.

Replay rejects duplicate JSON keys at every depth, including escape sequences that decode to an existing key. It validates the saved trial order without resampling the seed.

`proxy-standby-crash` is a deterministic fail-closed control. With one committed chest transfer, the old frontend revoked and the standby staged before publishing readiness, the runner kills and reaps only the standby JVM. The surviving primary must reject its stale drain and a fresh client must receive the proxy's explicit readiness denial. `standby-crash.json` records the kill boundary, owned process IDs and standby exit code. This case does not restart the standby or establish a second-failure recovery guarantee.

On Windows at `9aaa10f`, Temurin 25.0.1, stock Paper 26.3 build 273, stock Velocity 4.3.1 build 45, MariaDB 11.8.6 and the pinned client completed both scripted directions in the reserved loopback range `25000–25999`. Both case logs show a stale drain refused at epoch 2 and a fresh client's explicit readiness denial after standby termination. The supervisor, database launcher, run and both cases recorded exit 0.
