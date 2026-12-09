# Testing

Run `./gradlew --no-daemon build` on Linux or `gradlew.bat --no-daemon build` on Windows with Java 25. Packaging tests open the real plugin artifacts and verify entry points, metadata and representative host API exclusions. This check is separate from JVM startup or gameplay compatibility.

Real game tests use isolated subprocesses with pinned server files, explicit EULA acceptance and synthetic clients. Use readiness signals, bounded deadlines, independent oracles and process cleanup. See the [plan](IMPLEMENTATION_PLAN.md) for the cluster/fault matrix and [roadmap](ROADMAP.md) for the current gate.


## Observed isolated smoke checks

After building, run these from the repository root with the verified upstream server JAR paths. Paper requires acceptance of the Minecraft EULA for the disposable fixture.

~~~powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/server-smoke.ps1 -Platform Velocity -ServerJar .local/velocity.jar
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools/server-smoke.ps1 -Platform Paper -ServerJar .local/paper.jar -AcceptMinecraftEula -TickProbe
~~~

Both startup checks passed on Windows with Java 25. The fixture creates a unique workspace, binds to loopback, checks actual readiness and unloads the test process in cleanup. It preserves logs under the ignored .local/smoke directory. It does not launch a connected cluster.
