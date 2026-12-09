# Distributed Paper crash fixture

The fixture connects a pinned Minecraft 26.3 client to two separate stock Paper 26.3 build 273 processes and uses a shared MariaDB schema. Its fixture plugin and ephemeral credentials are scoped to loopback integration testing. The production Paper and Velocity artifacts do not contain this path.

The primary enrolls a single synthetic account under a MariaDB lease. The client waits for an ordered in-band input marker after initial menu projection. Paper intercepts the real quick-move event and arms a bounded outbound hold on the connection event loop. The tick thread verifies item conservation and captures inventory, chest slots, cursor, recipe state and advancement progress. The I/O worker serializes the detached image, sends it over mutual TLS, verifies the standby journal's signed receipt and calls the existing fenced SQL commit store. An ambiguous SQL response requires authoritative readback.

The supervisor kills and reaps the actual primary before enabling the standby to seek replacement ownership. When a committed image exists, the standby reconciles the journal with MariaDB and stages the player data, advancement file and chest before accepting a new login. Stock Paper loads the staged native files before its first player inventory projection. The client checks that inventory projection, chest slots, item components and cursor independently. It also observes the recovered recipe and advancement packets. The server verifies exact native progression and slot snapshots. The runner kills before prepare, after the standby forces the journal but before receipt delivery, after receipt but before SQL commit, after SQL commits but before the primary sees the JDBC result, and after confirmed commit. The first three cases leave this bootstrap fixture without a committed checkpoint and reject player admission.

The stale-owner control keeps the primary process and its client connection alive after a signed prepare receipt. The supervisor lets the standby acquire a newer epoch while the primary waits with output held. The original process then attempts to commit the exact signed receipt. MariaDB rejects the old epoch, the standby reconciles the abandoned prepare, and the client checks for escaped inventory and progression effects until process termination. The empty bootstrap still denies standby admission.

Two inbound delivery controls run before durability. One sends the full authenticated request, parks the receiver immediately before journal preparation, and abruptly kills the primary. The other sends a valid v1 request header and half the mutation bytes over mutual TLS, then closes the outgoing stream. The receiver rejects the incomplete body and verifies that the journal has no pending or committed gameplay record. The supervisor subsequently kills the primary and verifies refused admission. The interrupted stream is a controlled transport cut followed by process death.

The baseline rollback cases commit the starting inventory, chest and progression before prompting the client to click. The standby records this committed baseline only after an authoritative MariaDB readback. The client's transfer extends that checkpoint and reaches a signed durable prepare. The supervisor then kills the primary before the new SQL decision. Recovery aborts the later prepare and checks the committed head through two journal reconciliations. The recovering client compares the first inventory, chest and item components against the pre-click state. The server independently compares native slots, cursor and progression with the committed baseline.

The route-revocation fixture adds stock Velocity 4.3.1 build 45 with modern forwarding. An isolated proxy test plugin closes the old frontend and publishes signed closure to MariaDB. Paper verifies the pinned proxy key and session under the ownership lock before acquiring a new epoch. The standby checks its staged player files and live chest against the committed checkpoint, then signs readiness for that exact head and proxy session. Velocity verifies the proof before opening the standby route. Paper checks readiness again before admission. In the live-primary case, the independent client verifies refusal while staging is complete but readiness is unpublished. Direct login and late epoch 1 packet drain are also refused. The client then reconnects through the same proxy. The scope is a single test account and a forced reconnect.

The packet-drain cases use the same proxy route. Velocity polls for the committed head while the live frontend is assigned to the primary and publishes a signed release permit. Paper verifies the exact permit, live ownership, head and closure status before scheduling its event-loop drain. No supervisor marker authorizes release. The connected client records the wire order and the first gameplay effect, which the runner compares to Paper's verification time on the same host. The full-drain case kills and reaps the primary after client confirmation of the transfer. The prefix case flushes one queued packet and leaves the rest held. The runner kills the primary after the client observes that packet. Each case then verifies the committed outcome after a new client connection.

Run with Java 25, Python, Node.js and the disposable MariaDB environment variables used by the existing database tests.

```text
python tools/paper-integration.py --accept-minecraft-eula --distributed
python tools/paper-integration.py --accept-minecraft-eula --distributed --proxy-fence
python tools/paper-integration.py --accept-minecraft-eula --distributed --proxy-fence --proxy-drain
```

On Windows the existing MariaDB launcher provisions a private fixture schema and accepts `-Distributed -AcceptMinecraftEula`. It expects a checksum-matching `.local/paper.jar`, plus `.local/velocity.jar` when run with `-ProxyFence`. The portable runner can download both pinned JARs. CI retains diagnostic logs and excludes TLS key stores, forwarding secrets and staged player files.

## Remaining M6 safety gate

The direct crash fixture holds the primary packet batch through process death. The supervisor's process-death confirmation fences that recovery. The stale-owner control exercises SQL rejection with a live primary and parked output. In the Velocity fixture the signed release, closure and readiness decisions need no supervisor authority. The supervisor still requests revocation and controls the deliberate crash points. Production needs independent failure detection and qualification during partitions and restarts. Frontend closure before the successor takes ownership remains essential because Paper can pause between verifying a permit and flushing.

The recovered fixture serves a read-only chest view because no replacement replication peer exists after the kill. General gameplay resumption, release under an authenticated epoch-bound proxy permit, controlled transport loss and the complete live fault matrix remain open. The primary's SQL ownership check alone has a race with later writes. In the fixture, the supervisor orders route revocation before opening the successor route.


## Local evidence

In the two commit cases on Windows, input-to-SQL-commit took 282 ms for withdrawal and 276 ms for deposit. The primary held 15 and 2 outbound objects respectively at the capture boundary. Kill-to-client-verified recovery took 13.45 s and 13.20 s respectively, including lease expiry. These are individual loopback observations, with no WAN delay configured.


Two additional kill points run through the same fixture in both directions. Before receipt delivery, the standby logs only after the forced journal completes and suppresses the response until the primary dies. For the ambiguous SQL result, the fixture delegates JDBC COMMIT to MariaDB, then holds the return to Paper until the supervisor kills it. Recovery reads the authoritative SQL decision under replacement ownership. Both pre-receipt cases refused admission. Both ambiguous cases recovered the committed snapshot.

A withdrawal with a loopback TCP relay injecting 40 ms per direction measured 571 ms from input to SQL commit and 15.52 s from kill to independent verification. The corresponding earlier loopback trial measured 282 ms and 13.45 s. This single injected-delay trial includes handshake and request timing and does not establish a WAN distribution or production TPS.

Baseline rollback on Windows took 12.94 s for withdrawal and 13.37 s for deposit from primary kill to verification by the recovering client. Both trials include waiting for the original lease to expire. These are fixture observations of read-only reconnect.

Both Velocity cases with the direct-login negative control took 13.61 s from observed route revocation to independently verified read-only reconnect. The original process stayed alive through both reconnects. Observed input-to-commit times were 258 ms for withdrawal and 307 ms for deposit.

In the six-case proxy run, withdrawal and deposit full-drain crashes recovered in 13.22 s and 13.21 s. Mid-drain crashes recovered in 13.55 s and 13.22 s after the clients observed exactly one slot update. The primary held 40 and 30 remaining outbound objects in those two prefix cases. The full withdrawal emitted two slot updates around the chat announcement, 12 recipe-book updates and one advancement update. The deposit emitted two slot updates. Input-to-commit in the four drain cases ranged from 251 to 284 ms. These are individual loopback trials that include lease expiry in the recovery interval.

After switching to signed promotion, the withdrawal proxy suite passed with 40 ms of injected delay in each encrypted replication direction. Input-to-commit took 630 ms for live revocation, 577 ms for full drain and 567 ms for partial drain. The read-only client verified recovery 13.29 s after observed live revocation, 12.47 s after the post-drain crash and 12.95 s after the mid-drain crash. The three cases ran on a single Windows host during other fixture work. These are individual injected-delay observations. They provide no percentile estimate or evidence of live TPS overhead.
