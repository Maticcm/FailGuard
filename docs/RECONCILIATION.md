# Durable reconciliation triggers

The storage module provides a local dirty-work marker and bounded WatchService polling. Both run on workers. A single deployment root has one private reconciliation state directory outside the watched tree. Exclusive local file-lock custody keeps multiple processes from clearing each other's work.

Startup always schedules a scan. If the preceding process left an unfinished marker, the next scan also records a restart reason. In-flight changes are coalesced into a second request. A failed scan requeues its reasons, and an obsolete claim cannot clear a later scan. The successful caller completes its claim only after publishing reconciled revisions.

The watcher registers directories within specified depth, directory-count and traversal limits. It observes create, modify and delete hints, refreshes after directory changes or lost coverage, and reports overflows or scan limits as broad reconciliation requests. Poll calls bound processed keys and events. Periodic scans remain mandatory because watcher coverage can be incomplete. Individual event paths and sequences are advisory. A complete inventory and manifest comparison must establish deletion; authoritative revisions and tombstones remain integration work.

A dirty marker is forced before work begins and cleared after completion. The process-kill test exercises restart with pending work. Startup revalidation also covers cases where the marker is missing. Power-loss/filesystem qualification and native Windows watch behavior remain open.

The poller keeps a signalled key until the dirty queue accepts its broad scan request. If writing the marker fails, the next poll retries the same key before draining its events. A failed registration refresh is also retried. Periodic full scans still cover events the OS never delivers.

## Verification

On Zorin OS 18.2 with JDK 25, `./gradlew --no-daemon :failguard-storage:test --warning-mode fail` verified actual Linux WatchService file creation, new directories, atomic replacement and deletion, as well as periodic recovery with coverage limits. Queue controls exercise coalescing, a request during an in-flight scan, retry, stale-claim refusal and a forcibly terminated child JVM with an unfinished claim.

The full storage suite also verified that a duplicate open in one JVM leaves custody held against an independent child JVM. This uses the shared lock-path reservation from PR #19.

On native Windows with JDK 25, `gradlew.bat --no-daemon --max-workers=2 :failguard-storage:test --tests '*ReconciliationTest' --tests '*DeploymentPipelineTest' --warning-mode fail` recorded exit 0 for 11 storage cases with no skips. Before the fix, the new native regression failed after removing the invalid marker: the already delivered directory-create hint did not schedule a scan. With the fix, retry persists work without a new event or a periodic scan, then observes a file created inside the newly watched directory.
