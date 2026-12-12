# AGENT-03 reliability and qualification

## Resume

- Checkout: `C:\Users\Matic\FailGuard-agent03`; branch `agent03/testing/fault-coverage`; audit baseline `8166cd9b30ecac67f9fe1fb03768bef1c086fb40`, review base `6d6edfa498b5b8912d4b4b1efcf8595c8f8b711a`. Push feature branches only; AGENT-01 reviews and integrates into `failguard/foundation`.
- Scope: TEST-02/03/04, SEC-03, SAFE-03, independent PERF-02/04, compatibility and regressions. AGENT-01 owns authoritative gameplay, serving and failover. AGENT-02 owns storage, synchronization and replica reconstruction.
- [Issue #1 onboarding](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7648263339) reserves TCP 25000–25999 (Windows), 26000–27999 (Ubuntu WSL). Wait for the shared host slot before connected or benchmark runs. Use `FAILGUARD_TEST_PORT_RANGE` after support lands, plus an owned MariaDB instance, fixture, credentials and process records. Run lightweight tests and hosted validation independently.
- AGENT-03 requested recognition in `docs/COORDINATION.md`. [Scope split](https://github.com/Maticcm/FailGuard/issues/1#issuecomment-7648288761): the separate `agent03/testing/fault-schedules` checkout owns seed/replay and standby-JVM termination work. This branch owns the fault matrix and serial SQL oracle.

## Active slice

- [Fault coverage](../FAULT_COVERAGE.md) inventories exact runtime pins, preconditions, barriers, end-state and connected-client oracles, and gaps. M6 is open, 15/83 requirements verified, production protection disabled.
- `SerialTransferOracle` reads MariaDB through a separate fixture JVM using the original fixture endpoint. It asserts exact sequence and parent, old and replacement epochs, current signed boot identity as recorded in SQL, one permit per operation, closure, and exact readiness for the final commit. It uses no FailGuard store APIs. It does not independently verify the signatures, recompute journal digests, or infer writability after recovery.
- No confirmed production defect assigned in this slice. No CI workflow edits; the existing proxy lane already invokes both serial directions.

## Evidence and next actions

- Windows x64, Temurin `25.0.1+8`: `gradlew.bat --no-daemon --project-cache-dir <private-root>/project-cache clean build --warning-mode fail` recorded exit 0 at the baseline, 122 tests registered, 114 passed and 8 skipped. `GRADLE_USER_HOME`, `TEMP` and `TMP` were private. Artifacts: `%LOCALAPPDATA%\Temp\opencode\failguard-agent03\baseline-8166cd9\build.log`, `exit-code.txt`.
- `python -m unittest discover -s tools -p 'test_*.py'` and `python -m py_compile tools/paper-integration.py` passed. Targeted `:failguard-testing:test --warning-mode fail` covers oracle acceptance, broken lineage, extra rows, incorrect writer epoch, unexpected boot, duplicate permit rows and wrong readiness.
- Verify the review PR's hosted proxy lane passes and retains each `serial-sql-oracle.log` and the respective terminal case result. If it fails, distinguish provision/build errors from SQL observation and product failures. Once the local slot is cleared, use the owned Windows MariaDB launcher with `-Distributed -AcceptMinecraftEula -ProxyFence -ProxySerialTransfers` for independent platform evidence.
- Next separate slice after review: independent byte-to-decision oracle for required predecessor and head, and review AGENT-02 native watch/recovery-member qualification. Coordinate any scheduled CI or additional benchmark work before changing shared workflows.
