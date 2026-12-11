# Performance evidence

## Live withdrawal commit

Two stock Paper 26.3 build 273 processes and MariaDB 11.8.6 ran on Windows x64 with Temurin 25.0.5.1+2, an Intel Core i7-7700 with four cores and eight logical processors, and 15.5 GiB installed memory. Each Paper process had a 1 GiB heap limit. A real protocol client submitted the scoped withdrawal. The primary committed the after-image and was killed while its output remained held. The standby independently verified the selected committed checkpoint and refused a new quick-move from the reconnecting client.

Run the Windows launcher with `-Distributed -AcceptMinecraftEula -Direction withdrawal -Boundary after-commit -TransportDelayMs 0` or change the delay to `40`. See the [fixture](DISTRIBUTED_PAPER_FIXTURE.md) for the corresponding portable command and disposable MariaDB environment.

| Observed measurement | Loopback | 40 ms delay per direction |
| --- | ---: | ---: |
| Live capture with item conservation check | 22.87 ms | 31.59 ms |
| Capture thread allocations | 2,407,880 bytes | 2,421,120 bytes |
| Whole Paper tick containing capture | 35.22 ms | 47.45 ms |
| Inventory event to worker start | 60.76 ms | 104.69 ms |
| Lease and connection setup | 6.57 ms | 24.82 ms |
| Load TLS identity and standby receipt key | 100.95 ms | 154.30 ms |
| Encode detached NBT | 0.54 ms | 0.85 ms |
| Connect, send, prepare and verify receipt | 79.37 ms | 376.83 ms |
| Standby journal preparation and receipt signing | 6.40 ms | 6.03 ms |
| Authoritative decision after receipt verification | 8.62 ms | 12.72 ms |
| Inventory event to confirmed SQL commit | 256 ms | 674 ms |
| Primary kill to verified read-only reconnect | 14.04 s | 13.42 s |

Each column is one cold transaction in fresh JVMs. The relay delays each TCP read forwarded in either direction. TLS setup and request framing can therefore incur several delay intervals in one operation. These numbers characterize the controlled relay. Geographic WAN behavior, live steady-state tick overhead, retained heap and garbage collection are still unqualified. The whole Paper tick includes the server's ordinary work. The separate [warmed detached samples](NATIVE_TRANSFER_EXPERIMENT.md#warmed-tick-thread-capture) cover a smaller capture path.

The local trial spent about 101 ms loading pinned credential material in the transaction worker. The delayed trial spent about 154 ms there and 377 ms in transport and receipt verification. Prepare signing and journal work on the standby took about 6 ms in each trial. The next comparison preloads immutable fixture credentials before admission and holds the receipt and SQL checks constant.

## Preloaded fixture credentials

The primary loads its TLS identity and standby receipt verification key before it enables admission. The transaction still establishes a TLS connection, authenticates the peer, verifies the receipt and records its SQL decision.

| Observed measurement | Loopback | 40 ms delay per direction |
| --- | ---: | ---: |
| Resolve preloaded credentials in the transaction worker | 0.028 ms | 0.026 ms |
| Connect, send, prepare and verify receipt | 98.46 ms | 349.17 ms |
| Inventory event to confirmed SQL commit | 181 ms | 421 ms |
| Primary kill to verified read-only reconnect | 13.87 s | 13.56 s |

These are repeat cold trials of the same connected withdrawal and recovery scenario. They verify the removal of per-transaction key loading and provide individual observed end-to-end times. Native capture in the same trials took 27.50 ms and 20.79 ms and allocated about 2.4 MB on the tick thread. The measurements still leave steady-state performance and live workload qualification open.

## TLS frame buffering

The bounded prepare protocol now buffers its request and signed receipt fields before flushing. The v1 layout, authentication and durability checks apply to both runs. The tests used pinned stock Velocity 4.3.1 build 45, the two Paper processes and the 40 ms per-direction relay. Both sets used preloaded credentials.

| Inventory event to SQL commit | Individual writes | Buffered frames |
| --- | ---: | ---: |
| Live route revocation | 482 ms | 436 ms |
| Full drain before crash | 475 ms | 489 ms |
| Partial drain before crash | 474 ms | 462 ms |

These six observations overlap and establish no repeatable end-to-end speedup. With buffered frames, the client saw the first effect 28 ms after verified authorization for the full drain and 1 ms after verification for the partial drain. The two abrupt crash recoveries verified in 13.38 s and 13.80 s. The separate receipt-loss and truncated-request controls verified safe refusal.
## Encoded output hold

The Windows stock-cluster full-drain fixture measured 23 queued payloads and 35,702 payload bytes at the withdrawal capture boundary, and 12 payloads and 29,210 bytes at the deposit boundary. Cumulative event-loop time spent copying and enqueueing those bytes was 0.492 ms and 0.423 ms respectively. The full drains released 31 and 29 payloads, with 0.537 ms and 0.531 ms of cumulative copying and enqueueing through drain time. Those counters exclude native encoding, downstream compression and flushing. The byte counts measure queued payload data. Promise, array, queue and allocator overhead require separate measurement, as do saturated queues and steady-state gameplay.

## Installed native checkpoint capture

The Windows serial-transfer control measured the installed Paper capture adapter from the tick-thread item conservation check through construction of the detached native checkpoint. Each direction used a fresh cluster. Sequence 2 ran on the same connection after sequence 1 completed. Compression occurred on the I/O worker.

| First transfer direction | Sequence 1 capture | Sequence 1 allocated bytes | Sequence 2 capture | Sequence 2 allocated bytes |
| --- | ---: | ---: | ---: | ---: |
| Withdrawal | 15.52 ms | 2,988,232 | 2.75 ms | 309,632 |
| Deposit | 18.41 ms | 2,980,384 | 3.28 ms | 333,512 |

These are individual connected samples. Representative steady-state tick impact, garbage collection and the capture budgets are still open. [Fixture](DISTRIBUTED_PAPER_FIXTURE.md)
