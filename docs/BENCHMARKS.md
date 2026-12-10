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
