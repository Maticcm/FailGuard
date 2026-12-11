# AGENT-01 lead engineering handoff

The Windows checkout is `D:\Projects\FailGuard`. Use `failguard/foundation` for integration. Fetch remote heads and check issue #1 before resuming so AGENT-02's synchronization and storage work stays independent. The migration resumed from `e241864` with a clean checkout and all eight foundation CI jobs passing. No published handoff branch was present. [Coordination](../COORDINATION.md) · [Migration notice](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7627309414)

The local pinned fixture uses Paper 26.3 build 273, Velocity 4.3.1 build 45, MariaDB 11.8.6 and JDK 25. On this host the ignored MariaDB distribution is `.local/mariadb-11.8.6-winx64`. The checked-in Windows launcher creates a disposable database for every run. Production protection remains off. [Testing](../TESTING.md)

The current M6 change lives in `LiveOutputHold`, `DistributedTransferFixture`, `RouteHeartbeatResponder` and the independent client in `tools/connected-transfer-client.cjs`. The event loop retains detached packet payloads before compression and framing. For each full drain the client checks the two values produced by repeated encoding of a mutable native payload. A prefix drain releases one payload and then the supervisor kills the primary. Keep route authority, verified durability and recovery eligibility tied to the exact selected head.

The storage merges are `a736447` (#30), `05da59c` (#29) and `ee9b0d8` (#28). The exact-generation pin is local. Review the proposed required member profile with AGENT-02 before adopting a shared staging receipt. [Integration and profile discussion](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7627357829)

Start the next increment by verifying fail-closed count and byte pressure with distinct controls and an independent connected client. Preserve the existing full drain, prefix crash, revoked drain and link controls. Then qualify repeated proxy death before standby ownership and recovery with a restored independent durability peer. Record exact commands and observed results before changing roadmap status. [Current evidence and open gates](../DEVELOPMENT_STATE.md)
