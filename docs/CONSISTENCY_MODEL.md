# Consistency model

Design pending implementation and proof. Assume one authoritative MariaDB with durable InnoDB commit and no rollback to an older lineage, trusted participants and qualified storage. A strict commit needs independent standby durability. A second failure before redundancy is restored lies outside the single-failure envelope. Missing or divergent committed data blocks activation.

## Invariants

1. Only the current fenced owner can advance the cluster head. Lease expiry and epoch checks run under the same row lock as head advancement. Ownership acquisition increments the epoch. A heartbeat is evidence of health.
2. Each successor binds cluster, parent, epoch, sequence, operation ID and payload digest. A committed marker references validated durable prepared bytes and eligible SQL changes made atomically with the marker.
3. An authoritative effect is released only with a verified decision and a valid independent serving fence. Every protected sink must honor that fence, including queued egress and third-party participants. Stock Paper egress and freeze/resume controls are open research gates.
4. Recovery verifies a complete committed chain from an eligible snapshot, reconstructs isolated state, then activates it exactly once by identity. Player, world and economy state form a consistency group when an operation crosses them.

```mermaid
stateDiagram-v2
    [*] --> Captured
    Captured --> Prepared
    Prepared --> Committed: Locked MariaDB transaction
    Prepared --> Aborted: Reconciled ineligible attempt
    Committed --> Released: Decision verified and serving fence valid
    Committed --> Recovered: Verified standby activation
    Released --> Recovered: Primary failure
```

| Interruption | Recovery rule |
| --- | --- |
| Capture incomplete or send interrupted | Discard incomplete bytes; reconstruct last committed cut |
| During standby append | Validate frame boundaries and digest; ignore torn uncommitted tail |
| After forced append, before receipt observed | Return the same receipt for an identical request; reject conflicting binding |
| After receipt, before SQL decision | Prepared remains invisible; exclusion by current authoritative epoch determines reclamation |
| During SQL COMMIT or response lost | Re-read by operation ID on the authoritative writer after serializing against the previous decision; hold egress while uncertain |
| After marker, before egress | Recover operation; client may have missed success and must resynchronize |
| After egress, before active observes failure | Recover committed state; discard outputs from stale serving epochs |
| During candidate activation | Keep routes disabled; recreate staged state from indexed verified checkpoints |
| Database unavailable or rolled back | Stop protected decisions and routing; a restored DB needs explicit lineage reconciliation |

Pin prepared payloads until the decision can no longer commit or an independently recoverable checkpoint supersedes them. A timeout alone cannot release a pin. Restore and replay must operate on isolated generations so a crash halfway through applying after-images cannot expose partial state. A newer head or different deployment identity invalidates readiness. Model lease expiry during locks and safety during clock jumps, pauses, partitions, and stale buffered release before implementing a production serving fence.


The local journal and database ownership admission have standalone tests and participate in the scoped connected egress fixture. A row-based ownership token and a locally forced journal record must be correlated with an authoritative commit marker and independent serving fence before protected release.


An authenticated standby receipt and a locked MariaDB marker now have a combined standalone fixture. Receipt signatures bind stream, operation, epoch, tick, predecessor and BLAKE3 hash of the full encoded record. A recovered local prepare becomes replayable only after an exact matching authoritative decision. A separate serving fence still governs release.


An offline candidate can now verify its complete local prefix against MariaDB while holding replacement ownership. It checks every local marker and payload digest, rejects an incomplete or divergent prefix, and only aborts an absent prepare after its epoch is fenced out. A matching authoritative marker promotes a prepared record exactly once. The result is a detached replay plan. The caller must stop journal admission before reconciliation and verify a serving fence independently after applying the plan.


The two-Paper fixture keeps primary egress parked and uses process-death confirmation as the independent crash fence. Before reopening admission, the standby materializes the verified SQL checkpoint as native player data, advancements and chest state. Production release requires independent client-route revocation, including during partitions. Local ownership readback followed by an asynchronous flush has a check/use race.

The connected stale-owner control holds a signed receipt while the standby acquires a newer epoch. The original process stays alive and MariaDB rejects its commit. The output hold remains armed. This verifies database fencing through the connected gameplay path. A separate route owner must still fence writes from an old primary that already has a committed packet batch.

In baseline rollback, the second prepare can extend the starting checkpoint only after the standby confirms its decision in MariaDB and records that decision in the journal. During recovery the second prepare lacks a matching SQL marker and its epoch has been superseded. Recovery retains the first checkpoint and verifies the same committed prefix on replay. A safe reconnect projects the committed pre-click state.

The same checkpoint selection runs through Velocity for two pre-release primary crashes. An undecided prepare leaves the starting checkpoint authoritative. An executed SQL COMMIT with a lost JDBC result advances it. The reconnecting client sees only the checkpoint selected by authoritative readback after independent route closure.

In the stock Velocity fixture, the proxy owns admission and the frontend channel. After completed frontend closure it publishes a signed receipt. Paper requires that proof to acquire replacement ownership. After staging and verifying the native checkpoint, Paper signs readiness for its live epoch and the current proxy session. Both hosts check that proof before admitting the recovered client. The old Paper process can remain alive. The fixture measures forced reconnect. Production still needs qualification under partitions, stalls and proxy restarts.

The shipped release services keep writes parked until the signed prepare and MariaDB decision complete and Velocity signs the exact head for delivery on its current frontend route. Paper verifies this release together with live ownership and the absence of closure. Each release consumes the exact bound packet batch on the connection event loop. The original signed permit can remain SQL-valid while the next batch is held. A replay of the consumed batch cannot drain it. In a check/use race, independently closing the old frontend prevents those packets from reaching a successor connection. Loss of a partially delivered batch leaves the SQL decision intact. Recovery verifies the committed state before admitting the reconnecting client.

The bounded input offer is consumed on the connection event loop before the authorized click is forwarded. A duplicate with the same menu revision and parameters is refused with the output gate still armed. This excludes repeated inputs in the one-operation fixture. General multi-operation input and menu sequencing still need qualification.

The bounded capture records the source Paper tick with its detached state. The signed durability receipt and SQL decision bind the digest of that payload. Recovery validates the original source tick alongside the durable sequence and ownership epoch. Tick-end observation provides the timing of the captured inventory, container and progression state. Complete simulation coverage and safe continuation across arbitrary native mutations remain separate gates.

The bounded input authorization is scoped to one decoded quick-move. The Paper tick thread publishes the exact menu identity and revision to the connection event loop before telling the client it may act. The event loop consumes the authorization and arms egress before forwarding the gameplay packet. The recovered read-only connection has no such authorization. This bounds connected input in the test. Autonomous simulation and external effect sinks remain outside this control.

A parked batch can lose its release eligibility even after it obtains a valid permit. The live route control pauses after Paper verifies that permit. Velocity revokes epoch 1's frontend and the standby acquires epoch 2. Paper verifies the former permit no longer authorizes delivery and checks that its old backend connection is closed. The already committed batch remains recoverable through the successor.

The authenticated prepare receiver invokes its journal handler only after the complete body passes framing and mutation decoding. The connected fixture tests both an authenticated frame with a truncated body and a valid request parked before the journal handler appends. Neither leaves a pending gameplay record or authorizes admission.

The return-path partition test writes a real signed receipt after the force and drops its encrypted stream. The primary leaves the connection's authoritative output held after its receipt deadline. During recovery only MariaDB can establish a commit decision. The forced but undecided prepare cannot become authoritative.

The signed route closure store verifies the source owner and expected proxy session under the ownership row lock. Guarded acquisition requires both that proof and an expired lease. A live proxy must publish the receipt only after withdrawing the old route and completing the frontend close. Credential rotation and proxy restart behavior still require qualification.

Loss of the established backend channel is a trigger to revoke the route. It carries no authority to promote the standby. The pinned Velocity adapter observes the backend event before the normal connection handler tears down the frontend, then completes the same frontend-close proof on its worker. A fresh proxy boot cannot reuse the previous boot's readiness. It requires its own verified route recovery; until then the fixture denies connections.

Process heartbeat and simulation progress have separate timestamps. A fresh process sample with the same completed simulation tick leaves the simulation age unchanged. A replayed sequence leaves both ages unchanged. The ownership row serializes publication by the current owner. These observations can initiate fencing. Route closure and readiness still decide whether the recovered backend can accept the client.

The simulation-stall fixture keeps the process heartbeat live while the tick thread is parked after verifying a release permit. The whole-process fixture suspends the JVM at the same authorized drain boundary and stops both health samples. The proxy uses its independent backend channel and the separate heartbeat ages to initiate signed closure. Health age is a detection input. The verified frontend closure and the ownership transaction provide authority to recover. The resumed primary observes the advanced epoch and the closed connection. The previously committed checkpoint remains recoverable through the standby.

The proxy restart fixture establishes process custody with an exclusive file lock on its private local directory. After completing closure and staging, the replacement proxy must hold custody and record a signed immediate successor to the original session. The standby verifies that successor, compares its staged native state again and publishes readiness for the new boot at the existing recovered epoch. A missing proof, lock contention or failed readback leaves the route closed. File custody requires the same stable lock file and cooperating proxy processes on one host. Cross-host custody and restart while an authoritative frontend is still serving remain open.

A live socket alone cannot establish that its peer remains reachable in both directions. The backend partition fixture uses a bounded non-gameplay round trip over the exact backend connection. A timeout only triggers revocation. The proxy still closes the frontend and publishes signed closure, and the standby still requires the authoritative head and its own readiness. The stale primary independently rejects its old release and closes its socket if the asymmetric cut hid the proxy's disconnect.

The database can also verify a successor closure, distinct from a closure issued by the former proxy. A successor must have independent exclusive custody and binds its signed proof to the recorded owner, its immediate predecessor and the exact head that predecessor was permitted to serve. MariaDB checks these under the ownership lock. The old release becomes ineligible after a boot change. A new boot alone supplies no closure or readiness. After closure, the old owner can read existing decisions and cannot commit a new head.

For streams with boot custody, eligibility also requires the readiness proof's proxy session to match the latest verified boot. Publication and readback check the boot under the same lock as the ownership and committed head. Starting a replacement process invalidates the previous session's admission proof even when the owner and checkpoint stay unchanged.

Once standby ownership is established, two successive proxy deaths can leave the same staged checkpoint closed to admission. The standby renews that lease while waiting. Before publishing readiness it verifies the next signed boot and compares the staged player files and live chest against the committed state. This path keeps the earlier ownership decision. A restarted proxy cannot obtain admission from the previous boot's readiness.

For the scoped proxy database-loss case, the admitted route records the exact owner used for its release permit. Failed authority readback withdraws and closes the frontend. The proxy can retain a signed closure proof in memory while its own database path is unavailable. The standby cannot use the proof until MariaDB durably accepts it against the recorded owner. The proxy retries connection failures with admission closed and requires matching standby readiness after publication. If the proxy process dies before publication, this in-memory proof is lost and the fixture remains fenced.

If Paper also loses its database path, the standby retains the forced journal and suspends the recovery decision until MariaDB is reachable. SQL connection failures cause a bounded delay before one worker retries. Errors outside the connection failure class still fail closed. Loss of connectivity alone carries no commit or abort decision.

A suspended client can leave an SQL transaction idle while it still owns the locked stream row. Committed process telemetry is advisory and remains readable for the already authorized owner. Velocity can close its frontend from that signal and retain the signed closure while the ownership row is unavailable. The standby may retry a timed-out closure read within the fixture's attempt limit. Admission stays closed until authoritative closure publication and fresh standby readiness. The fixture's MariaDB session limits bound idle transactions. SQL lock expiry supplies no promotion authority on its own.

The shared database process-loss fixture verifies this path after abrupt MariaDB termination and InnoDB recovery from the same data directory. The old committed head survives the restart. The proxy still requires its verified frontend closure, and staging uses that same head before reconnect. The tested boundary is a confirmed SQL decision with the release still held.

The paired decision trial parks the source before the real JDBC COMMIT response reaches its caller. The proxy can see the persisted decision independently, yet Paper does not release a held packet. After MariaDB crashes, the proxy closes the frontend and refuses another client. The supervisor restarts the database and kills the original source without delivering its reply. The standby verifies the decision and replays the journal through the same admission checks. This trial covers ambiguity with a durable decision.

The complementary trial starts with a durable checkpoint, forces a second journal prepare and inserts its SQL marker in a transaction held before JDBC COMMIT. After the database restarts, InnoDB rolls back the open transaction. Recovery checks the first committed head and reconciles the journal twice under replacement ownership. The client verifies the earlier inventory and container contents. Both trials require the proxy to close admission during database loss.
