# Recovery headroom admission

The local worker-group budget reads usable capacity on its staging filesystem and accounts for outstanding write reservations. Background reservations preserve both a safety floor and a separate recovery reserve. Required work may consume the recovery reserve while preserving the safety floor. The authoritative caller classifies required work. A worker holds its reservation through the write and releases it on completion or cancellation.

Reservations serialize within one shared local budget. Unavailable filesystem observations fail closed, and insufficient capacity or too many outstanding jobs denies admission. A new measurement reflects unrelated filesystem activity. This is admission accounting. Writes still need to handle a full disk or sudden capacity loss, and separate JVMs need coordination before using a shared budget. The component performs no deletion or reclamation.

## Verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified concurrent reservations against the same available bytes, recovery and safety floors, shrinking capacity, double-close handling and live filesystem capacity readback. Low-capacity cases used a test probe. Actual disk exhaustion and integration with staging, snapshot and journal retention remain open.
