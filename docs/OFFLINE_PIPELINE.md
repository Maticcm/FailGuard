# Offline deployment synchronization

`DeploymentPipeline` takes disposable, operator-controlled snapshot, staging and transfer roots. Run its synchronous calls on an I/O worker. The deployment controller supplies previous and selected manifest identities and the direct lineage. These identities cover deployment artifacts. Authoritative gameplay checkpoint selection and live activation stay on the serving path.

A durable reconciliation claim drives inventory and classification. Each included path needs an explicit digest approval and passes the stable snapshot reader. Missing or excluded approved content fails the claim without creating a tombstone. Removing a previously live member requires an explicit retirement and verified absence. Repository manifests are saved before reconciliation acknowledges work. Repeating a scan with the same membership reuses the previous manifest ID.

Discovery honors thread interruption throughout the filesystem walk and checks cancellation before publishing. Cancellation before publication returns the active reconciliation claim to pending work and preserves its dirty marker, including when the candidate snapshot is empty. The caller can retry with a fresh worker and the same approvals.

On Windows with JDK 25, `gradlew.bat --no-daemon --max-workers=2 :failguard-storage:test --tests '*FileInventoryTest' --tests '*NativeFilePolicyTest' --tests '*DeploymentPipelineTest' --tests '*ReconciliationTest' --warning-mode fail` recorded exit 0 with 21 tests, four platform or fixture skips and no failures or errors. The cancellation controls verify the preserved interrupt status, absence of any published manifest, and successful retry without a new watch request.

The receiver checks selected lineage before staging. Execution charges the download allowance only for missing chunks, before reading their transfer bytes. Existing sources are rehashed. The planner can reuse verified previous bytes and results of earlier preparation operations. Downloads use 64 KiB chunk identities and an exact whole-artifact digest, and reuse published chunks after interruption. Exhausting the allowance leaves any already verified chunks available for retry. The full generation is published only after integrity verification. The current source adapter reads directly from a local private snapshot. It validates the whole approved artifact before passing its first chunk to the receiver. Provider calls and filesystem publication are synchronous. Authenticated network transfer and working-set limits across concurrent deployments remain open.

Staging verifies each input and the complete published tree. New generations omit retired members and retain predecessor trees. The result carries the deployment manifest digest, immutable verified path-to-artifact descriptors and achieved durability. A fresh publication reports forced member files and a same-directory atomic move. Rechecking an existing generation reports integrity. The worker uses detached directories and leaves serving decisions to the coordinator. Directory persistence through power loss still needs qualification.

## Integrated verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon clean test --warning-mode fail` passed 57 tests with zero failures, errors or skips. This included 49 storage tests.

The integrated scenarios reconcile real private trees, exclude host and world files, verify exact approved content, reject a same-size transfer-source replacement, preserve a received out-of-order chunk, plan a zero-download revision with a rename and duplicate, require explicit retirement, and reject rollback to a stale installed head. Independent assertions compare files, lineage, retained predecessors and final bytes.

A child JVM ran the pipeline and was forcibly killed after its first chunk publication. No completed generation was visible. The test read the verified chunk set after the kill. A zero-byte retry refused the single missing byte and preserved the first chunk. A fresh pipeline instance completed with a one-byte allowance and independently verified the published bytes. The forced tests establish process-crash behavior. Power-loss validation and connected-cluster qualification remain open.

Review follow-up fixtures also drive reconciliation through an actual WatchService change and exercise directory-to-file and file-to-directory replacement while retaining older immutable trees. Both use the complete pipeline.

The native pipeline workflow runs `./gradlew --no-daemon :failguard-storage:test --tests '*DeploymentPipelineTest' --warning-mode fail` with JDK 25 on Linux and Windows. The fixtures use a physical temporary root before generating their private directories. All four cases passed on each hosted platform with zero failures, errors or skips at `76e2925`. Both platforms observed native watch events and a forcibly terminated receiver JVM. [Hosted run 48632721739](https://github.com/Maticcm/FailGuard/actions/runs/48632721739)

## Retained content reuse

A detached worker can take a caller-held read pin from an existing local catalog reference. The planner matches exact digest and length for eligible target artifacts, and spends no download budget on matching members. The pin verifies bytes before opening each source. Detached staging checks exact bytes and membership independently. The caller holds its temporary pin through publication. Closing the pin leaves the catalog's durable reference intact. A corrupt pin member stops publication. The caller may run again without retained reuse to plan a full transfer within its authorized budget.

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon clean test --warning-mode fail` passed 65 tests, including 57 storage tests, with zero failures, errors or skips. One integrated control stages two exact duplicate artifacts from one retained object with the source files removed and a zero download allowance. A same-length corrupted retained object prevented publication. The clean control verified both staged paths, independently rehashed the generation, and observed an empty transfer root and one still-retained catalog reference.

Hosted run [48633571767](https://github.com/Maticcm/FailGuard/actions/runs/48633571767) ran all five end-to-end cases on Linux and Windows at `d987527`, with zero failures, errors or skips. This includes Windows and Linux execution of the corrupt retained object and zero-budget reuse controls.

The targeted Linux JDK 25 run used `./gradlew --no-daemon :failguard-storage:test --tests '*DeploymentPipelineTest' --tests '*DeploymentTransferPlanTest' --warning-mode fail`. The out-of-order fixture uses one allowance across two distinct files and charges only their missing chunks. The dry-run planner still estimates complete downloads because it lacks verified receiver chunk observations. The synchronous execution allowance is separate from network rate and buffer credit.
