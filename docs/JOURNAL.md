# Local tick journal

The Java storage module is independently testable. It is not wired into either production plugin. A MariaDB coordinator still has to authenticate ownership and reconcile authoritative decisions. Calling local methods or possessing a larger epoch does not establish distributed authority.

A record binds stream UUID, operation UUID, fenced epoch, global tick and committed parent to a bounded immutable after-image. The versioned big-endian codec accepts up to 1 MiB of payload. Version 1 hashes each journal frame body with BLAKE3-256. Frame magic, size and complemented size precede the body. The journal binds its stream in epoch records. Epochs and attempted ticks increase, including aborted attempts. A tick may skip values, and the parent must exactly identify the current committed head. At most one operation has a pending decision. Retried operations must carry the original identity and bytes.

A local append returns after forcing contents and metadata. The journal reserves a terminal decision frame before accepting a prepare. On reopen it truncates a structurally incomplete tail and forces the surviving file before reporting recovered state. A malformed complete frame, digest mismatch, or invalid transition blocks recovery. If a valid complete append survives an ambiguous write, the recovered status governs retries. The caller must consult MariaDB for the authoritative commit outcome before writing a terminal decision to this replica. A recovered prepare carries no authority to release effects.

Replay returns ordered committed after-images following a known committed checkpoint. A caller must apply them as atomic replacements to an isolated generation, record its checkpoint, and publish only after validation. The storage module does not apply world changes. Local file locking avoids concurrent writers in one filesystem domain and the epoch check fences stale writes against the adopted local epoch. This does not qualify network filesystems, root directory entry durability for a newly created journal, power-loss behavior, distributed leasing, or compaction. Before a production durability acknowledgement, qualify the journal's parent directory provisioning and synchronization strategy. If committed bytes are absent, authoritative reconciliation must block activation.

The journal has a 64 MiB ceiling and an in-memory replay index. The worker serializes accepted I/O operations and rejects excess submissions without waiting. Its queue holds at most 32 operations plus the executing operation, with at most 1 MiB per queued mutation. Callers must dispatch expensive completion callbacks to a separate executor to avoid delaying journal progress.

## Local baseline

On Linux, a rejected second journal open used to close a second descriptor and release the first writer's operating-system lock. The journal now reserves the canonical parent path before opening its channel and rejects an active local file identity, including a hard-link alias. It retains the existing OS lock for exclusion across processes and preserves the journal file format. An independent child verifies that the lock stays held through both rejected opens and becomes available after close. The test passed under Ubuntu on WSL with the journal on the native Linux filesystem and on Windows.

Windows x64, Intel Core i7-7700, Temurin 25, local workspace volume. One process, one 4 KiB record at a time, 200 warmup iterations and 1,000 latency samples.

| Operation | P50 | P95 | P99 |
| --- | ---: | ---: | ---: |
| Encode, hash and decode | 37.3 µs | 106.7 µs | 146.6 µs |
| Prepare and force | 1.281 ms | 2.230 ms | 5.542 ms |
| Decision and force | 1.179 ms | 1.786 ms | 5.027 ms |

The codec allocated 17,520 bytes on average per measured iteration by JDK thread allocation accounting. Total retained heap and production tick overhead were outside this benchmark. Run `gradlew.bat :failguard-storage:journalBenchmark -PbenchmarkJournal=.local/new-benchmark.wal` with a fresh path.
## Real filesystem exhaustion

The isolated Linux fixture fills a private 2 MiB tmpfs after forcing a committed baseline. The next prepare appends a partial frame before the kernel rejects the write. The standby returns no durability receipt and its failed journal handle requires reopen. The test reopens while the filesystem is still full, compares the restored bytes to the exact baseline and verifies an empty pending slot. After space is reclaimed, the same mutation can be prepared and its receipt verifies against the signing identity. It remains pending until a separate authoritative decision.

```bash
journal_tmpfs=$(mktemp -d)
trap 'rmdir "$journal_tmpfs"' EXIT
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
unshare --user --map-root-user --mount --propagation private bash -c '
  set -eu
  mount -t tmpfs -o size=2m,nosuid,nodev,noexec tmpfs "$1"
  trap '\''umount "$1"'\'' EXIT
  FAILGUARD_TEST_JOURNAL_TMPFS="$1" ./gradlew --no-daemon :failguard-storage:test --tests "*TickJournalTest" --warning-mode fail
' _ "$journal_tmpfs"
```

Ubuntu on WSL with Temurin 25.0.1 passed all eight journal tests. A separate connected Paper case also exercises real exhaustion during standby prepare. Disk device failures and power loss require additional evidence. [Connected fixture](DISTRIBUTED_PAPER_FIXTURE.md#standby-journal-disk-exhaustion)
