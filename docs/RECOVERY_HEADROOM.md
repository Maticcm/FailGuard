# Recovery headroom admission

The local worker-group budget reads usable capacity on its staging filesystem and accounts for outstanding write reservations. Background reservations preserve both a safety floor and a separate recovery reserve. Required work may consume the recovery reserve while preserving the safety floor. The authoritative caller classifies required work. A worker holds its reservation through the write. It reports cumulative space already allocated to its writes once that allocation appears in filesystem usable space. Only the remaining budget stays charged. Closing releases the remaining budget on completion or cancellation.

Reservations, allocation progress and filesystem observations serialize within one shared local budget. A configured required reservation count keeps that many slots available to required work when background admission saturates. Required work may use any free slot, subject to the same overall limit and the safety floor. The three-argument limits constructor keeps a shared pool for existing callers. Repeating the same cumulative progress is idempotent. Logical data length by itself does not establish physical allocation on a sparse, compressed or delayed-allocation filesystem. Unavailable filesystem observations fail closed, and insufficient capacity or too many outstanding jobs denies admission. A new measurement reflects unrelated filesystem activity. This is admission accounting. Writes still need to handle a full disk or sudden capacity loss, and separate JVMs need coordination before using a shared budget. The component performs no deletion or reclamation.

## Verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified concurrent reservations against the same available bytes, recovery and safety floors, shrinking capacity, double-close handling and live filesystem capacity readback. A deterministic probe distinguishes writes attributed to a reservation from unrelated disk use. The former reduce the remaining charge and preserve the available recovery reserve. Staging, snapshot and journal retention still need a shared worker integration.

The full suite also passed 39 tests, including 31 storage tests, with zero failures, errors or skips using a private 2 MiB Linux `tmpfs`. The test wrote 64 KiB, observed the actual change in kernel-reported usable capacity and verified that accounting for that write preserved the 128 KiB recovery reservation while background work remained open.

```bash
budget_tmpfs=$(mktemp -d)
trap 'rmdir "$budget_tmpfs"' EXIT
export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.gradle}"
unshare --user --map-root-user --mount --propagation private bash -c '
  set -e
  mount -t tmpfs -o size=2m,nosuid,nodev,noexec tmpfs "$1"
  trap '\''umount "$1"'\'' EXIT
  FAILGUARD_TEST_HEADROOM_TMPFS="$1" ./gradlew --no-daemon clean test --warning-mode fail
' _ "$budget_tmpfs"
```

The focused JDK 25 run used the same private mount command with `./gradlew --no-daemon :failguard-storage:test --tests '*RecoveryHeadroomTest' --warning-mode fail`. All seven cases passed, including filesystem allocation and two simultaneous background requests competing for the last optional slot. The required reservation was admitted and both classes remained within the total concurrency bound.
