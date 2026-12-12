"""Run connected Paper fixtures with pinned runtime and test-client dependencies."""

import argparse
import gzip
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import socket
import subprocess
import tarfile
import tempfile
import time
import threading
import uuid
import zipfile
from contextlib import ExitStack, contextmanager

import fault_schedule
from fixture_database_relay import database_relay
from fixture_ports import bind_loopback, free_port
from fixture_process import suspend_fixture
from fixture_result import record_result
from gradle_ci import build

ROOT = Path(__file__).resolve().parents[1]
PAPER_DIGEST = "2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364"
PAPER_URL = f"https://fill-data.papermc.io/v1/objects/{PAPER_DIGEST}/paper-26.3-273.jar"
VELOCITY_DIGEST = "0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75"
VELOCITY_URL = f"https://fill-data.papermc.io/v1/objects/{VELOCITY_DIGEST}/velocity-4.3.1-45.jar"
DATA_REVISION = "312f3cada17a7d9e2e1a1834fe26f17296163096"
DATA_DIGEST = "ebc54c6a833c98f3f00dc5c1ac92d35a83844c69879a73b7fdac3495fa5385d2"


def run(arguments, cwd, timeout, log):
    with log.open("wb") as output:
        subprocess.run(arguments, cwd=cwd, stdin=subprocess.DEVNULL, stdout=output,
                       stderr=subprocess.STDOUT, timeout=timeout, check=True)


def verify(file, expected):
    with file.open("rb") as stream:
        actual = hashlib.file_digest(stream, "sha256").hexdigest()
    if actual != expected:
        raise RuntimeError(f"Checksum mismatch: {file.name}")


def download(url, file, digest):
    cache_dir = os.environ.get("FAILGUARD_TEST_DOWNLOAD_CACHE")
    cache_entry = Path(cache_dir) / digest if cache_dir else None
    if cache_entry is not None and cache_entry.exists():
        shutil.copyfile(cache_entry, file)
        verify(file, digest)
        print(f"Fixture download cache hit: {file.name} sha256={digest}", flush=True)
        return
    run(["curl", "--fail", "--silent", "--show-error", "--location", "--max-time", "120",
         "--user-agent", "FailGuard integration (github.com/Maticcm/FailGuard)",
         "--output", str(file), url], file.parent, 130, file.with_suffix(".download.log"))
    verify(file, digest)
    if cache_entry is not None:
        cache_entry.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=cache_entry.parent, prefix=".download-", delete=False) as pending:
            staged = Path(pending.name)
        try:
            shutil.copyfile(file, staged)
            verify(staged, digest)
            try:
                # Publish a complete entry without replacing one another fixture may be using.
                os.link(staged, cache_entry)
            except FileExistsError:
                verify(cache_entry, digest)
        finally:
            staged.unlink(missing_ok=True)
        print(f"Fixture download cache filled: {file.name} sha256={digest}", flush=True)


def install_client(directory):
    directory.mkdir()
    for name in ("package.json", "package-lock.json"):
        shutil.copyfile(ROOT / "tools" / "connected-client" / name, directory / name)
    npm = "npm.cmd" if os.name == "nt" else "npm"
    run([npm, "ci", "--ignore-scripts", "--no-audit", "--no-fund"], directory, 180,
        directory / "npm.log")
    archive = directory / "data.tgz"
    download(f"https://codeload.github.com/suisarbre/minecraft-data/tar.gz/{DATA_REVISION}",
             archive, DATA_DIGEST)
    with tarfile.open(archive, "r:gz") as data:
        data.extractall(directory, filter="data")
    package = directory / "node_modules" / "minecraft-data"
    bundled_data = package / "minecraft-data"
    bundled_data.rename(package / "minecraft-data-baseline")
    (directory / f"minecraft-data-{DATA_REVISION}").rename(bundled_data)
    run(["node", str(package / "bin" / "generate_data.js")], directory, 30,
        directory / "generate.log")
    return directory / "node_modules" / "minecraft-protocol"


def wait_for_start(process, server_log, marker="", *, output_rejection=None):
    recovery = ("M6_PAPER_ARTIFACT_RECOVERY_VERIFIED",) if marker == "M6_RECOVERY_READY" else ()
    wait_for_log(process, server_log, "Done (", "FailGuard Paper loaded.", marker, *recovery,
                 output_rejection=output_rejection)


def wait_for_log(process, server_log, *markers, output_rejection=None):
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        output = server_log.read_text(encoding="utf-8", errors="replace")
        rejection = re.search(r"M6_OUTPUT_REJECTED cause=(\w+)", output)
        if (rejection and rejection[1] != output_rejection) or process.poll() is not None or any(failure in output for failure in (
                "Error occurred while enabling FailGuardNativeTransferProbe", "FAILGUARD_NATIVE_PROBE_FAIL", "M6_FIXTURE_FAILED")):
            raise RuntimeError(f"Fixture failed before reaching {markers}. See {server_log}")
        if all(marker in output for marker in markers):
            return
        time.sleep(0.25)
    raise RuntimeError(f"Timed out waiting for {markers}. See {server_log}")


def verify_output_rejection(process, log, cause):
    marker = f"M6_OUTPUT_REJECTED cause={cause}"
    wait_for_start(process, log, marker, output_rejection=cause)
    output = log.read_text(encoding="utf-8", errors="replace")
    if cause == "protocol":
        transition = re.search(rf"{marker} configuring=true packets=([1-9]\d*) bytes=([1-9]\d*)", output)
        if not transition:
            raise RuntimeError(f"Expected a native encoder transition with gameplay packets still held. See {log}")
        return
    sample = re.search(rf"{marker} attemptedBytes=(\d+) packets=(\d+) bytes=(\d+)",
                       output)
    if not sample:
        raise RuntimeError(f"Missing encoded hold metrics. See {log}")
    attempted, count, retained = map(int, sample.groups())
    byte_limit = 8 * 1024 * 1024
    valid = (count == 1024 and 0 < attempted <= byte_limit - retained if cause == "count"
             else count < 1024 and 0 <= byte_limit - retained < attempted)
    if not valid:
        raise RuntimeError(f"Rejected output at the wrong queue boundary. See {log}")


@contextmanager
def launch_paper(root, java, paper, runtime, direction, mode, snapshot=None, benchmark=False, properties=(),
                 forwarding_secret=None, quiet_terrain=False, database_url=None):
    work = root / (direction if mode == "connected" else f"{direction}-{mode}")
    plugins = work / "plugins"
    plugins.mkdir(parents=True)
    artifacts = [("paper", "FailGuard-Paper")]
    if mode != "fetch":
        artifacts.append(("testing", "FailGuard-NativeTransferProbe"))
    for project, artifact in artifacts:
        jar, = (ROOT / f"failguard-{project}" / "build" / "libs").glob(f"{artifact}-*.jar")
        destination = plugins / jar.name
        shutil.copyfile(jar, destination)
        if project == "paper":
            selected = next((value.split("=", 1)[1] for value in properties
                             if value.startswith("-Dfailguard.fixture.paperPluginDigest=")), None)
            if selected is not None:
                verify(destination, selected)
    port = free_port()
    (work / "eula.txt").write_text("eula=true\n", encoding="ascii")
    generator = ""
    if quiet_terrain:
        # A solid floor in a biome with no natural mob spawns isolates the receipt timeout.
        generator = "generator-settings=" + json.dumps({
            "biome": "minecraft:the_void", "features": False, "lakes": False,
            "layers": [{"block": "minecraft:bedrock", "height": 1}, {"block": "minecraft:stone", "height": 3}],
        }, separators=(",", ":")) + "\n"
    (work / "server.properties").write_text(
        f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nenforce-secure-profile=false\n"
        "white-list=true\nview-distance=3\nsimulation-distance=3\nlevel-type=minecraft:flat\nlevel-seed=9150\n" + generator,
        encoding="ascii")
    operator = {"uuid": "c71e422e-8688-3b05-a59b-6ca59170a5e9", "name": "FailGuardProbe"}
    whitelist = [operator]
    if mode == "fetch":
        (work / "ops.json").write_text(json.dumps([dict(operator, level=4, bypassesPlayerLimit=False)]),
                                      encoding="ascii")
        guest_id = uuid.UUID(bytes=hashlib.md5(b"OfflinePlayer:FailGuardGuest", usedforsecurity=False).digest(), version=3)
        whitelist.append({"uuid": str(guest_id), "name": "FailGuardGuest"})
        (work / "bukkit.yml").write_text("settings:\n  connection-throttle: -1\n", encoding="ascii")
    (work / "whitelist.json").write_text(json.dumps(whitelist), encoding="ascii")
    if forwarding_secret:
        config = work / "config"
        config.mkdir()
        (config / "paper-global.yml").write_text(
            f"proxies:\n  velocity:\n    enabled: true\n    online-mode: false\n    secret: '{forwarding_secret}'\n",
            encoding="ascii")
    server_log = work / "paper.log"
    command = [java, "-Xms256m", "-Xmx1g", "-Dterminal.jline=false", "-Dterminal.ansi=false", f"-DbundlerRepoDir={runtime}",
               f"-Dfailguard.fixture.mode={mode}",
               f"-Dfailguard.fixture.deposit={str(direction == 'deposit').lower()}",
               "-jar", str(paper), "--nogui"]
    if snapshot is not None:
        command[1:1] = ["-Dfailguard.fixture.progression=true", f"-Dfailguard.fixture.snapshot={snapshot}"]
    if benchmark:
        command.insert(1, "-Dfailguard.fixture.benchmark=true")
    command[1:1] = properties
    with server_log.open("wb") as output, subprocess.Popen(
            command, cwd=work, stdin=subprocess.PIPE if mode == "fetch" else subprocess.DEVNULL,
            stdout=output, stderr=subprocess.STDOUT, env=fixture_database_environment(database_url)) as paper_process:
        try:
            yield paper_process, server_log, port
        finally:
            paper_process.kill()
            paper_process.wait(timeout=15)


@contextmanager
def launch_velocity(case, java, velocity, primary_port, standby_port, forwarding_secret, properties,
                    work_name="velocity", fixture=True, database_url=None):
    work = case / work_name
    plugins = work / "plugins"
    plugins.mkdir(parents=True)
    artifacts = [("velocity", "FailGuard-Velocity")]
    if fixture:
        artifacts.append(("testing", "FailGuard-ProxyProbe"))
    for project, artifact in artifacts:
        jar, = (ROOT / f"failguard-{project}" / "build" / "libs").glob(f"{artifact}-*.jar")
        shutil.copyfile(jar, plugins / jar.name)
    metrics = plugins / "bStats"
    metrics.mkdir()
    (metrics / "config.txt").write_text("enabled=false\n", encoding="ascii")
    port = free_port()
    (work / "forwarding.secret").write_text(forwarding_secret, encoding="ascii")
    (work / "velocity.toml").write_text(
        f'bind = "127.0.0.1:{port}"\nonline-mode = false\nforce-key-authentication = false\n'
        'config-version = "2.9"\nplayer-info-forwarding-mode = "modern"\nforwarding-secret-file = "forwarding.secret"\n'
        f'[servers]\nprimary = "127.0.0.1:{primary_port}"\nstandby = "127.0.0.1:{standby_port}"\n'
        'try = ["primary"]\n[forced-hosts]\n[advanced]\nlogin-ratelimit = 0\n'
        'failover-on-unexpected-server-disconnect = true\n', encoding="ascii")
    log = work / "velocity.log"
    command = [java, "-Xms128m", "-Xmx512m", *properties, "-jar", str(velocity)]
    with log.open("wb") as output, subprocess.Popen(
            command, cwd=work, env=fixture_database_environment(database_url), stdin=subprocess.PIPE,
            stdout=output, stderr=subprocess.STDOUT) as process:
        try:
            wait_for_log(process, log, "Listening on", "FailGuard Velocity loaded.")
            yield process, log, port
        finally:
            process.kill()
            process.wait(timeout=15)


def fixture_database_environment(database_url):
    if database_url is None:
        return None
    return {**os.environ, "FAILGUARD_TEST_MARIADB_URL": database_url}


def fixture_database_path(routes, cut):
    if cut is None:
        return None
    return routes.enter_context(database_relay(os.environ["FAILGUARD_TEST_MARIADB_URL"], cut))


def exercise(root, java, paper, runtime, client, direction, mode="connected", snapshot=None, benchmark=False):
    with launch_paper(root, java, paper, runtime, direction, mode, snapshot, benchmark) as (
            paper_process, server_log, port):
        if mode != "connected":
            marker = f"FAILGUARD_NATIVE_{mode.upper()}_PASS"
            wait_for_start(paper_process, server_log, marker)
            print(f"{direction} progression {mode} verified", flush=True)
            if benchmark:
                for line in server_log.read_text(encoding="utf-8", errors="replace").splitlines():
                    if "FAILGUARD_NATIVE_BENCHMARK" in line:
                        print(line, flush=True)
            return
        wait_for_start(paper_process, server_log)
        client_log = server_log.with_name("client.log")
        run(client_command(client, port, direction), server_log.parent, 35, client_log)
        if "FAILGUARD_CONNECTED_PASS" not in server_log.read_text(encoding="utf-8", errors="replace"):
            raise RuntimeError(f"Server oracle did not pass. See {server_log}")
        print(client_log.read_text(encoding="utf-8").strip(), flush=True)


def fetch_smoke(root, java, paper, velocity, runtime, client):
    with launch_paper(root, java, paper, runtime, "withdrawal", "fetch") as (process, log, port):
        wait_for_start(process, log, "Diagnostics ready")
        verify_console_fetch(process, log, "Paper backend", "failguard fetch")
        for role in ("guest", "operator"):
            run(["node", str(ROOT / "tools" / "connected-fetch-client.cjs"), str(client), str(port), role],
                log.parent, 30, log.with_name(f"fetch-{role}.log"))
        with launch_velocity(root, java, velocity, port, port, uuid.uuid4().hex, (),
                             work_name="velocity-fetch", fixture=False) as (proxy, proxy_log, _):
            verify_console_fetch(proxy, proxy_log, "Velocity proxy", "fg fetch")
    print("Fetch smoke verified Paper chat, permissions and completion, plus both stock consoles.", flush=True)


def verify_console_fetch(process, log, role, command):
    wait_for_log(process, log, "Diagnostics ready", role, "Initializing diagnostics", "Online players")
    process.stdin.write((command + "\n").encode("ascii"))
    process.stdin.flush()
    wait_for_log(process, log, "Replication latency", "No samples", "0 of 0 online", "Last failover")
    output = re.sub(r"\x1b\[[0-?]*[ -/]*[@-~]", "", log.read_text(encoding="utf-8", errors="replace"))
    if ("+++                 FailGuard" not in output or "Unconfigured" not in output or
            not output.index("Initializing diagnostics") < output.index("Online players") < output.index("Diagnostics ready")):
        raise RuntimeError(f"Boot sequence or fetch console output did not match. See {log}")


def client_command(client, port, direction, *extra):
    return ["node", str(ROOT / "tools" / "connected-transfer-client.cjs"), str(client), str(port),
            direction, *map(str, extra)]


def fixture_keys(java, root, proxy=False):
    keytool = str(Path(java).with_name("keytool")) if Path(java).is_absolute() else "keytool"
    password = "fixture-only"
    roles = (("primary", "EC"), ("standby", "Ed25519"))
    if proxy:
        roles += (("proxy", "Ed25519"),)
    for role, algorithm in roles:
        store = root / f"{role}.p12"
        cert = root / f"{role}.der"
        log = root / f"{role}-keys.log"
        run([keytool, "-genkeypair", "-noprompt", "-alias", "local", "-dname", f"CN={role}",
             "-keyalg", algorithm, "-ext", "SAN=ip:127.0.0.1", "-validity", "1",
             "-storetype", "PKCS12", "-keystore", str(store), "-storepass", password], root, 20, log)
        run([keytool, "-exportcert", "-alias", "local", "-keystore", str(store),
             "-storepass", password, "-file", str(cert)], root, 20, log)
        run([keytool, "-importcert", "-noprompt", "-alias", "peer", "-storetype", "PKCS12",
             "-keystore", str(root / f"{role}-cert.p12"), "-storepass", password,
             "-file", str(cert)], root, 20, log)


@contextmanager
def delayed_transport(target_port, delay_ms, response_cut=None, request_cut=None):
    if not delay_ms and response_cut is None and request_cut is None:
        yield target_port
        return
    # Forward TCP bytes without terminating either side's protocol.
    with socket.socket() as listener:
        bind_loopback(listener)
        listener.listen(1)
        listener.settimeout(0.25)
        stopped = threading.Event()

        def pump(source, target, cut=None):
            try:
                while not stopped.is_set():
                    try:
                        data = source.recv(65536)
                    except TimeoutError:
                        continue
                    if not data:
                        break
                    if stopped.wait(delay_ms / 1000):
                        break
                    if cut is not None and cut.exists():
                        cut.with_suffix(".observed").touch()
                        continue
                    target.sendall(data)
            except OSError:
                pass
            finally:
                if cut is None or not cut.exists():
                    try:
                        target.shutdown(socket.SHUT_WR)
                    except OSError:
                        pass

        def serve():
            while not stopped.is_set():
                try:
                    accepted, _ = listener.accept()
                    break
                except TimeoutError:
                    continue
                except OSError:
                    return
            else:
                return
            with accepted, socket.create_connection(("127.0.0.1", target_port), timeout=3) as upstream:
                accepted.settimeout(0.5)
                upstream.settimeout(0.5)
                response = threading.Thread(target=pump, args=(upstream, accepted, response_cut), daemon=True)
                response.start()
                pump(accepted, upstream, request_cut)
                response.join()

        thread = threading.Thread(target=serve, daemon=True)
        thread.start()
        try:
            yield listener.getsockname()[1]
        finally:
            stopped.set()
            thread.join(timeout=5)
            if thread.is_alive():
                raise RuntimeError("Fixture TCP relay did not stop")


def verify_proxy_fence(case, java, velocity, primary_runtime, standby_runtime, client, direction, forwarding_secret,
                       boundary, properties, tampered_restart, link_cut, authority_cut, database_url,
                       database_control=None, standby_crash=False):
    primary, primary_log, primary_port = primary_runtime
    standby, standby_log, standby_port = standby_runtime
    mode = {"proxy-fence": "hold", "proxy-stall": "hold", "proxy-process-stall": "hold",
            "proxy-link-partition": "link-hold", "proxy-database-outage": "hold", "shared-database-outage": "hold",
            "proxy-active-restart": "hold", "proxy-prefix-restart": "prefix", "proxy-drain": "drain",
            "proxy-preownership-restart": "hold", "proxy-preclosure-restart": "hold",
            "proxy-unreleased-restart": "hold", "proxy-serial-transfers": "serial",
            "proxy-prefix": "prefix",
            "proxy-rollback": "proxy-held", "proxy-ambiguous": "proxy-held",
            "proxy-ambiguous-database": "proxy-held", "proxy-rollback-database": "proxy-held",
            "proxy-restart": "proxy-held", "proxy-repeat-restart": "proxy-held"}[boundary]
    live_revocation = boundary == "proxy-fence"
    simulation_stall = boundary == "proxy-stall"
    process_stall = boundary == "proxy-process-stall"
    unreleased_restart = boundary == "proxy-unreleased-restart"
    active_restart = unreleased_restart or boundary in ("proxy-active-restart", "proxy-prefix-restart",
                                  "proxy-preownership-restart", "proxy-preclosure-restart")
    shared_database_outage = boundary == "shared-database-outage"
    rollback_database_crash = boundary == "proxy-rollback-database"
    database_decision_crash = boundary == "proxy-ambiguous-database" or rollback_database_crash
    live_primary = (live_revocation or simulation_stall or process_stall or active_restart
                    or link_cut is not None or authority_cut is not None)
    rollback = boundary == "proxy-rollback" or rollback_database_crash
    repeated_restart = boundary == "proxy-repeat-restart"
    restart_recovery = boundary == "proxy-restart" or repeated_restart
    before_release = mode == "proxy-held"
    pause_for_fault = (mode == "serial" or simulation_stall or process_stall or link_cut is not None
                       or authority_cut is not None or database_decision_crash)

    def pause_fixture_poll():
        (case / "pause-proxy-poll").touch(exist_ok=False)
        wait_for_log(proxy, proxy_log, "M6_FIXTURE_PROXY_POLL_PAUSED")

    def replacement(work_name, reuse_original_session=False):
        boot = properties
        if not reuse_original_session:
            boot = tuple(value for value in properties if not value.startswith("-Dfailguard.fixture.proxySession="))
            boot += (f"-Dfailguard.fixture.proxySession={uuid.uuid4()}",)
        return launch_velocity(case, java, velocity, primary_port, standby_port, forwarding_secret, boot,
                               work_name=work_name)

    if boundary == "proxy-restart" and not tampered_restart:
        changed_binary = case / "velocity-modified.jar"
        shutil.copyfile(velocity, changed_binary)
        with zipfile.ZipFile(changed_binary) as archive:
            timestamp = archive.getinfo("META-INF/MANIFEST.MF").header_offset + 10
        # Flip a bit in the local ZIP timestamp. The manifest, Java classes and length stay the same.
        with changed_binary.open("r+b") as stream:
            stream.seek(timestamp)
            old_timestamp, = stream.read(1)
            stream.seek(timestamp)
            stream.write(bytes([old_timestamp ^ 1]))
        with launch_velocity(case, java, changed_binary, primary_port, standby_port, forwarding_secret,
                             properties, work_name="velocity-unqualified") as (unqualified, log, port):
            wait_for_log(unqualified, log, "M6_PROXY_RUNTIME_REJECTED", "archive digest mismatch")
            run(client_command(client, port, direction, "denied-readiness"),
                case, 10, case / "proxy-unqualified-runtime-client.log")
            wait_for_log(unqualified, log, "M6_PROXY_READINESS_DENIED")

    with launch_velocity(case, java, velocity, primary_port, standby_port, forwarding_secret,
                         properties, database_url=database_url) as (
            proxy, proxy_log, port), ExitStack() as paused:
        wait_for_log(proxy, proxy_log, "M6_PROXY_BOOT_CLAIMED generation=1")
        if mode == "serial":
            pause_fixture_poll()
        item = case / "wire-item.dat"
        client_log = case / "primary-client.log"
        with client_log.open("wb") as output, subprocess.Popen(
                client_command(client, port, direction, mode, item),
                stdout=output, stderr=subprocess.STDOUT) as primary_client:
            try:
                if rollback_database_crash:
                    wait_for_start(primary, primary_log, "M6_BASELINE_COMMITTED")
                    wait_for_log(proxy, proxy_log, "M6_PROXY_RELEASE_GRANTED")
                    (case / "begin-open-sql-trial").touch(exist_ok=False)
                wait_for_start(primary, primary_log, "M6_CLIENT_CLICK_REJECTED scope=offered")
                wait_for_start(primary, primary_log, "M6_CLIENT_CLICK_ADMITTED rejectedWhileOffered=7")
                wait_for_start(primary, primary_log, "M6_CLIENT_CLICK_REJECTED scope=consumed held=true")
                if before_release:
                    if rollback:
                        wait_for_start(primary, primary_log, "M6_BASELINE_COMMITTED")
                    marker = {
                        "proxy-rollback": "M6_RECEIPT_VERIFIED", "proxy-ambiguous": "M6_SQL_REPLY_HELD",
                        "proxy-ambiguous-database": "M6_SQL_REPLY_HELD",
                        "proxy-rollback-database": "M6_SQL_TRANSACTION_OPEN",
                        "proxy-restart": "M6_COMMITTED", "proxy-repeat-restart": "M6_COMMITTED",
                    }[boundary]
                    wait_for_start(primary, primary_log, marker)
                    if boundary in ("proxy-ambiguous", "proxy-ambiguous-database", "proxy-rollback-database"):
                        sequence = 2 if rollback_database_crash else 1
                        contents = primary_log.read_text(encoding="utf-8", errors="replace")
                        start = f"M6_PAPER_ARTIFACT_COMMIT_STARTED sequence={sequence}"
                        if start not in contents.partition(marker)[0]:
                            raise RuntimeError(f"The shipped Paper service did not reach {marker}. See {primary_log}")
                    if primary_client.poll() is not None:
                        raise RuntimeError(f"Client disconnected while the transaction's effects were held. See {client_log}")
                    (case / "kill-held-primary").touch(exist_ok=False)
                    if database_decision_crash:
                        wait_for_log(proxy, proxy_log, "M6_PROXY_RELEASE_GRANTED")
                        pause_fixture_poll()
                        stalled = time.monotonic()
                        stop_fixture_database(database_control)
                        verify_closed_during_database_loss(case, None, proxy, proxy_log, port,
                                                           primary_runtime, standby_runtime, primary_client,
                                                           client, direction, True, database_control)
                else:
                    wait_for_start(primary, primary_log, "M6_COMMITTED")
                    if unreleased_restart:
                        wait_for_log(proxy, proxy_log, "M6_FIXTURE_RELEASE_WRITE_INTERRUPTED")
                    else:
                        wait_for_log(proxy, proxy_log, "[failguard]: M6_PROXY_RELEASE_GRANTED")
                if active_restart:
                    if mode == "prefix":
                        wait_for_start(primary, primary_log, "M6_PRIMARY_PREFIX")
                        wait_for_log(primary_client, client_log, "Committed prefix received:")
                        verify_release_order(primary_log, client_log, ["1"])
                        (case / "kill-after-prefix").touch(exist_ok=False)
                    else:
                        marker = ("M6_PRIMARY_HELD_WITHOUT_PERMIT" if unreleased_restart
                                  else "M6_PRIMARY_HELD_AFTER_AUTHORIZATION")
                        wait_for_start(primary, primary_log, marker)
                    verify_active_proxy_restart(proxy, replacement, primary_runtime, standby_runtime,
                                                primary_client, client, direction, item, boundary)
                    return
                if not live_primary and not before_release:
                    if mode == "prefix":
                        wait_for_start(primary, primary_log, "M6_PRIMARY_PREFIX")
                        wait_for_log(primary_client, client_log, "Committed prefix received:")
                        (case / "kill-after-prefix").touch(exist_ok=False)
                    else:
                        wait_for_start(primary, primary_log, "M6_PRIMARY_DRAINED")
                        wait_for_log(primary_client, client_log, f"Connected {direction} verified")
                    if boundary in ("proxy-drain", "proxy-serial-transfers"):
                        expected = ["1", "2"] if mode == "serial" else ["1"]
                        observed = re.findall(r"M6_PAPER_ARTIFACT_COMMITTED sequence=(\d+)\b",
                                              primary_log.read_text(encoding="utf-8", errors="replace"))
                        if observed != expected:
                            raise RuntimeError(f"Expected Paper artifact decisions {expected}, got {observed}. See {primary_log}")
                    if mode == "serial":
                        verify_serial_delivery(primary_log, proxy_log, client_log)
                    else:
                        verify_release_order(primary_log, client_log, ["1"])
                if not live_primary:
                    killed = time.monotonic()
                    primary.kill()
                    primary.wait(timeout=15)
                    if database_decision_crash:
                        if any(marker in primary_log.read_text(encoding="utf-8", errors="replace")
                               for marker in ("M6_COMMITTED", "M6_RELEASE_AUTHORIZED")):
                            raise RuntimeError(f"The primary resolved its commit before process death. See {primary_log}")
                    else:
                        wait_for_log(proxy, proxy_log, "M6_PROXY_PRIMARY_TRANSPORT_LOST")
                else:
                    wait_for_start(primary, primary_log, "M6_PRIMARY_HELD_AFTER_AUTHORIZATION")
                    if simulation_stall or process_stall or shared_database_outage:
                        wait_for_start(primary, primary_log, "[FailGuard] M6_PRIMARY_HEALTH_PUBLISHED")
                    if primary_client.poll() is not None:
                        raise RuntimeError(f"Client disconnected before an already authorized drain was held. See {client_log}")
                    if pause_for_fault:
                        pause_fixture_poll()
                    if authority_cut is not None:
                        stalled = time.monotonic()
                        if database_control is None:
                            authority_cut.touch(exist_ok=False)
                        else:
                            stop_fixture_database(database_control)
                        verify_closed_during_database_loss(case, authority_cut, proxy, proxy_log, port,
                                                           primary_runtime, standby_runtime, primary_client,
                                                           client, direction, shared_database_outage, database_control)
                    elif link_cut is not None:
                        wait_for_log(proxy, proxy_log, "[failguard]: M6_PROXY_ROUTE_HEARTBEAT_VERIFIED",
                                     "[failguard]: M6_PROXY_CLIENT_HEARTBEAT_REJECTED")
                        stalled = time.monotonic()
                        link_cut.touch(exist_ok=False)
                        wait_for_log(proxy, proxy_log, "M6_PROXY_PRIMARY_LINK_TIMED_OUT")
                        if not link_cut.with_suffix(".observed").exists() or (
                                "M6_PROXY_PRIMARY_TRANSPORT_LOST" in proxy_log.read_text(encoding="utf-8", errors="replace")):
                            raise RuntimeError(f"Expected a one-way cut while both sockets were open. See {proxy_log}")
                    elif simulation_stall or process_stall:
                        if process_stall:
                            wait_for_start(primary, primary_log, "M6_PRIMARY_OWNERSHIP_ROW_HELD")
                            paused.enter_context(suspend_fixture(primary))
                            signal = "M6_PROXY_PRIMARY_PROCESS_STALLED"
                        else:
                            wait_for_start(primary, primary_log, "M6_PRIMARY_SIMULATION_STALLED")
                            signal = "M6_PROXY_PRIMARY_SIMULATION_STALLED"
                        stalled = time.monotonic()
                        wait_for_log(proxy, proxy_log, signal)
                        if "M6_PROXY_PRIMARY_TRANSPORT_LOST" in proxy_log.read_text(encoding="utf-8", errors="replace"):
                            raise RuntimeError(f"Socket loss triggered recovery during the stall. See {proxy_log}")
                        if process_stall:
                            wait_for_start(standby, standby_log, "M6_STANDBY_CLOSURE_RETRY_TIMEOUT attempt=1")
                    else:
                        (case / "revoke-proxy-route").touch(exist_ok=False)
                wait_for_log(proxy, proxy_log, "M6_PROXY_ROUTE_REVOKED")
                if pause_for_fault:
                    evidence = proxy_log.read_text(encoding="utf-8", errors="replace")
                    if evidence.index("M6_FIXTURE_PROXY_POLL_PAUSED") > evidence.index("M6_PROXY_ROUTE_REVOKED"):
                        raise RuntimeError(f"Proxy closure preceded the paused probe control. See {proxy_log}")
                    if mode != "serial":
                        (case / "pause-proxy-poll").unlink()
                if primary_client.wait(timeout=10) != 0:
                    raise RuntimeError(f"Client observed an invalid result during route revocation. See {client_log}")
            finally:
                if primary_client.poll() is None:
                    primary_client.kill()
                    primary_client.wait(timeout=10)
        revoked = time.monotonic()
        if restart_recovery:
            verify_restart_after_staging(proxy, replacement, primary_log, standby_runtime, client, direction, item,
                                         tampered_restart, repeated_restart)
            return
        if live_revocation:
            run(client_command(client, primary_port, direction, "denied-direct"),
                case, 35, case / "direct-primary-client.log")
            wait_for_start(standby, standby_log, "M6_STAGED_ADMISSION_CLOSED")
            run(client_command(client, port, direction, "denied-readiness"),
                case, 10, case / "readiness-denial-client.log")
            wait_for_log(proxy, proxy_log, "M6_PROXY_READINESS_DENIED")
            if standby_crash:
                # The probe is parked before readiness; keep it parked through abrupt termination.
                if standby.poll() is not None:
                    raise RuntimeError(f"Standby exited before the scheduled termination. See {standby_log}")
                standby.kill()
                exit_code = standby.wait(timeout=15)
                if exit_code == 0:
                    raise RuntimeError(f"Standby exited normally at the scheduled kill. See {standby_log}")
                (case / "standby-crash.json").write_text(json.dumps({
                    "fault": "kill", "boundary": "M6_STAGED_ADMISSION_CLOSED",
                    "standbyPid": standby.pid, "standbyExitCode": exit_code,
                    "primaryPid": primary.pid, "proxyPid": proxy.pid,
                }) + "\n", encoding="utf-8")
                (case / "retry-stale-drain").touch(exist_ok=False)
                wait_for_start(primary, primary_log, "M6_REVOKED_DRAIN_REJECTED oldEpoch=1 currentEpoch=2")
                denial = case / "standby-crash-denial-client.log"
                run(client_command(client, port, direction, "denied-readiness"), case, 10, denial)
                if "Admission rejected: Recovered checkpoint is not ready" not in denial.read_text(encoding="utf-8"):
                    raise RuntimeError(f"Expected an explicit readiness rejection from the live proxy. See {denial}")
                if ("M6_RECOVERY_READY" in standby_log.read_text(encoding="utf-8", errors="replace")
                        or "M6_PROXY_STANDBY_ROUTE" in proxy_log.read_text(encoding="utf-8", errors="replace")
                        or primary.poll() is not None or proxy.poll() is not None):
                    raise RuntimeError(f"Expected staged standby death with no ready route. See {case}")
                print(f"{direction}: client refused after the staged standby was killed and reaped", flush=True)
                return
            (case / "resume-readiness").touch(exist_ok=False)
        wait_for_start(standby, standby_log, "M6_RECOVERY_READY")
        verify_recovered_source_tick(primary_log, standby_log, baseline=rollback, serial=mode == "serial")
        if live_primary:
            (case / "retry-stale-drain").touch(exist_ok=False)
            paused.close()
            wait_for_start(primary, primary_log, "M6_REVOKED_DRAIN_REJECTED oldEpoch=1 currentEpoch=2")
            if link_cut is not None and direction == "deposit":
                wait_for_log(primary, primary_log, "currentEpoch=2 closedLocalBackend=true")
        if simulation_stall:
            wait_for_start(primary, primary_log, "M6_PRIMARY_SIMULATION_RESUMED")
        if process_stall:
            wait_for_start(primary, primary_log, "M6_IDLE_OWNERSHIP_SESSION_EXPIRED")
        wait_for_log(proxy, proxy_log, "M6_PROXY_STANDBY_ROUTE")
        recovery_mode = "recover-serial" if mode == "serial" else "recover-baseline" if rollback else "recover"
        run(client_command(client, port, direction, recovery_mode, item), case, 35, case / "standby-client.log")
        wait_for_start(standby, standby_log, "M6_REPLAYED_TWICE")
        wait_for_start(standby, standby_log, "M6_CLIENT_CLICK_REJECTED scope=closed")
        if mode == "serial":
            (case / "pause-proxy-poll").unlink()
        if live_primary and primary.poll() is not None:
            raise RuntimeError("The old Paper process must stay alive through the proxy-fenced reconnect")
        if link_cut is not None:
            phase = f"cutting the {'Paper-to-proxy' if direction == 'withdrawal' else 'proxy-to-Paper'} lane"
            started = stalled
        elif database_decision_crash:
            phase = ("abrupt MariaDB termination with the SQL transaction open" if rollback_database_crash else
                     "abrupt MariaDB termination with the commit reply held")
            started = stalled
        elif authority_cut is not None:
            phase = ("abrupt MariaDB termination" if database_control is not None else
                     "cutting the database path to all participants" if shared_database_outage else
                     "cutting the proxy's database connection")
            started = stalled
        elif simulation_stall or process_stall:
            phase = "suspending the primary JVM" if process_stall else "observed simulation stall"
            started = stalled
        else:
            phase = {"hold": "route revocation", "drain": "post-drain crash", "prefix": "mid-drain crash",
                     "proxy-held": "crash before packet release", "serial": "crash after both committed drains"}[mode]
            started = revoked if live_revocation else killed
        elapsed = time.monotonic() - started
        print(f"{direction} proxy fence: independently checked in {elapsed:.2f}s after {phase}", flush=True)
        if live_revocation:
            proxy.kill()
            proxy.wait(timeout=15)

    if live_revocation:
        with replacement("velocity-restart") as (new_proxy, log, port):
            wait_for_log(new_proxy, log, "M6_PROXY_BOOT_SUCCESSOR generation=2")
            run(client_command(client, port, direction, "denied-readiness"),
                case, 10, case / "proxy-restart-client.log")
            wait_for_log(new_proxy, log, "M6_PROXY_READINESS_DENIED")
            if "M6_PROXY_STANDBY_ROUTE" in log.read_text(encoding="utf-8", errors="replace"):
                raise RuntimeError(f"Proxy successor admitted a route without fresh readiness. See {log}")
            if primary.poll() is not None or standby.poll() is not None:
                raise RuntimeError("Both backends must stay alive throughout the proxy restart")


def stop_fixture_database(control):
    control.mkdir()
    request_database_action(control, "crash", "stopped")


def request_database_action(control, action, acknowledgement):
    (control / action).touch(exist_ok=False)
    deadline = time.monotonic() + 30
    while not (control / acknowledgement).is_file():
        if (control.parent / "failed").is_file():
            raise RuntimeError(f"Database fixture failed during {action}. See {control}")
        if time.monotonic() >= deadline:
            raise RuntimeError(f"Database fixture did not acknowledge {action}. See {control}")
        time.sleep(0.1)


def verify_closed_during_database_loss(case, cut, proxy, proxy_log, port, primary_runtime, standby_runtime,
                                       primary_client, client, direction, shared_database_outage, database_control):
    primary, primary_log, _ = primary_runtime
    standby, standby_log, _ = standby_runtime
    wait_for_log(proxy, proxy_log, "M6_PROXY_DATABASE_AUTHORITY_UNAVAILABLE")
    if (database_control is None and not cut.with_suffix(".observed").exists()) or primary_client.wait(timeout=10) != 0:
        raise RuntimeError(f"Expected database isolation and frontend closure with held effects. See {proxy_log}")
    run(client_command(client, port, direction, "denied-readiness"), case, 10, case / "database-outage-client.log")
    wait_for_log(proxy, proxy_log, "M6_PROXY_READINESS_DENIED")
    if shared_database_outage:
        wait_for_start(primary, primary_log, "M6_PRIMARY_DATABASE_UNAVAILABLE")
        wait_for_start(standby, standby_log, "M6_STANDBY_DATABASE_UNAVAILABLE")
    else:
        wait_for_start(standby, standby_log, "M6_EXPIRED_LEASE_STILL_FENCED")
        run(client_command(client, port, direction, "denied-readiness"),
            case, 10, case / "expired-unfenced-client.log")
    if ("M6_PROXY_ROUTE_REVOKED" in proxy_log.read_text(encoding="utf-8", errors="replace")
            or "M6_RECOVERY_READY" in standby_log.read_text(encoding="utf-8", errors="replace")):
        raise RuntimeError(f"A route was promoted without confirmed database authority. See {proxy_log}")
    if database_control is None:
        cut.unlink()
    else:
        request_database_action(database_control, "restart", "ready")
    if shared_database_outage:
        wait_for_log(standby, standby_log, "M6_STANDBY_DATABASE_RESTORED")


def verify_active_proxy_restart(original, replacement, primary_runtime, standby_runtime, old_client,
                                client, direction, item, boundary):
    primary, primary_log, _ = primary_runtime
    standby, standby_log, _ = standby_runtime
    case = item.parent
    preownership_restart = boundary == "proxy-preownership-restart"
    preclosure_restart = boundary == "proxy-preclosure-restart"
    if old_client.poll() is not None:
        raise RuntimeError("The original proxy must have an active player before termination")
    started = time.monotonic()
    original.kill()
    original.wait(timeout=15)
    if old_client.wait(timeout=10) != 0:
        raise RuntimeError(f"The original client observed an invalid result. See {case / 'primary-client.log'}")
    with ExitStack() as boots:
        proxy, log, port = boots.enter_context(replacement("velocity-restart"))
        wait_for_log(proxy, log, "M6_PROXY_BOOT_SUCCESSOR")
        wait_for_log(proxy, log, "M6_FIXTURE_SUCCESSOR_WRITE_INTERRUPTED")
        run(client_command(client, port, direction, "denied-readiness"),
            case, 10, case / "active-restart-unready-client.log")
        wait_for_log(proxy, log, "M6_PROXY_READINESS_DENIED")
        if "M6_RECOVERY_READY" in standby_log.read_text(encoding="utf-8", errors="replace"):
            raise RuntimeError("The standby recovered before successor closure")
        if not preclosure_restart:
            (case / "restore-successor-write").touch(exist_ok=False)
            wait_for_log(proxy, log, "[failguard]: M6_PROXY_SUCCESSOR_ROUTE_CLOSED result=PUBLISHED")
            wait_for_start(standby, standby_log, "M6_STANDBY_SUCCESSOR_CLOSURE_VERIFIED")
        if preownership_restart or preclosure_restart:
            proxy.kill()
            proxy.wait(timeout=15)
            if preclosure_restart and "M6_PROXY_SUCCESSOR_ROUTE_CLOSED" in log.read_text(encoding="utf-8"):
                raise RuntimeError(f"Intermediate boot published closure before termination. See {log}")
            proxy, log, port = boots.enter_context(replacement("velocity-following-restart"))
            expected = ("M6_PROXY_BOOT_AWAITS_ORIGINAL_CLOSURE" if preclosure_restart
                        else "M6_PROXY_BOOT_AWAITS_INHERITED_CLOSURE")
            wait_for_log(proxy, log, expected)
            run(client_command(client, port, direction, "denied-readiness"),
                case, 10, case / "following-restart-unready-client.log")
            wait_for_log(proxy, log, "M6_PROXY_READINESS_DENIED")
            if preclosure_restart:
                wait_for_log(proxy, log, "M6_FIXTURE_SUCCESSOR_WRITE_INTERRUPTED")
                (case / "restore-successor-write").touch(exist_ok=False)
                wait_for_log(proxy, log, "[failguard]: M6_PROXY_SUCCESSOR_ROUTE_CLOSED result=PUBLISHED")
                wait_for_start(standby, standby_log, "M6_STANDBY_SUCCESSOR_CLOSURE_VERIFIED")
            else:
                wait_for_log(proxy, log, "[failguard]: M6_PROXY_SUCCESSOR_ROUTE_CLOSED result=ALREADY_CLOSED")
                (case / "verify-following-boot").touch(exist_ok=False)
                wait_for_start(standby, standby_log, "M6_STANDBY_FOLLOWING_BOOT_VERIFIED")
        wait_for_start(standby, standby_log, "M6_RECOVERY_READY")
        verify_recovered_source_tick(primary_log, standby_log)
        (case / "retry-stale-drain").touch(exist_ok=False)
        wait_for_start(primary, primary_log, "M6_REVOKED_DRAIN_REJECTED oldEpoch=1 currentEpoch=2")
        wait_for_log(proxy, log, "M6_PROXY_STANDBY_ROUTE")
        run(client_command(client, port, direction, "recover", item), case, 35, case / "standby-client.log")
        wait_for_log(standby, standby_log, "M6_REPLAYED_TWICE", "M6_CLIENT_CLICK_REJECTED scope=closed")
        if primary.poll() is not None:
            raise RuntimeError("The former primary must stay alive throughout recovery")
        elapsed = time.monotonic() - started
    print(f"{direction} read-only recovery verified {elapsed:.2f}s after the serving proxy died", flush=True)


def verify_restart_after_staging(original, replacement, primary_log, standby_runtime, client, direction, item,
                                 tampered, repeated):
    standby, standby_log, _ = standby_runtime
    case = item.parent
    wait_for_start(standby, standby_log, "M6_RESTART_RECOVERY_STAGED")
    with replacement("velocity-contender") as (contender, log, port):
        wait_for_log(contender, log, "M6_PROXY_CUSTODY_BUSY")
        run(client_command(client, port, direction, "denied-readiness"), case, 10, case / "proxy-contender-client.log")
        wait_for_log(contender, log, "M6_PROXY_READINESS_DENIED")
        if original.poll() is not None:
            raise RuntimeError("The original Velocity process must hold custody during contention")
    original.kill()
    original.wait(timeout=15)
    restarted = time.monotonic()
    if not repeated and not tampered:
        with replacement("velocity-reused-session", reuse_original_session=True) as (reused, log, port):
            wait_for_log(reused, log, "M6_PROXY_BOOT_REUSED")
            run(client_command(client, port, direction, "denied-readiness"),
                case, 10, case / "proxy-reused-session-client.log")
            wait_for_log(reused, log, "M6_PROXY_READINESS_DENIED")
    with ExitStack() as restarts:
        proxy, log, port = restarts.enter_context(replacement("velocity-restart"))
        wait_for_log(proxy, log, "M6_PROXY_BOOT_SUCCESSOR generation=2")
        wait_for_start(standby, standby_log, "M6_STANDBY_PROXY_BOOT_VERIFIED")
        run(client_command(client, port, direction, "denied-readiness"), case, 10, case / "proxy-restart-unready-client.log")
        wait_for_log(proxy, log, "M6_PROXY_READINESS_DENIED")
        if repeated:
            proxy.kill()
            proxy.wait(timeout=15)
            proxy, log, port = restarts.enter_context(replacement("velocity-restart-again"))
            wait_for_log(proxy, log, "M6_PROXY_BOOT_SUCCESSOR generation=3")
            run(client_command(client, port, direction, "denied-readiness"),
                case, 10, case / "proxy-second-restart-unready-client.log")
            wait_for_log(proxy, log, "M6_PROXY_READINESS_DENIED")
            if "M6_RECOVERY_READY" in standby_log.read_text(encoding="utf-8", errors="replace"):
                raise RuntimeError(f"The standby admitted gameplay before verifying the latest boot. See {standby_log}")
        if tampered == "pin":
            blob, = (standby_log.parent / "failguard-recovery" / "blobs").iterdir()
            payload = bytearray(blob.read_bytes())
            payload[-1] ^= 1
            blob.write_bytes(payload)
        elif tampered == "chest":
            (case / "damage-staged-chest").touch(exist_ok=False)
        elif tampered:
            tamper_staged_player(standby_log.parent, direction)
        (case / "verify-restart-readiness").touch(exist_ok=False)
        if tampered:
            target, failure = {
                "pin": ("pinned lineage", "Content object digest or length mismatch"),
                "chest": ("staged chest", "Staged chest differs from the committed checkpoint"),
                "player": ("staged file", "Staged native player files differ from the committed checkpoint"),
            }[tampered]
            if tampered == "chest":
                wait_for_log(standby, standby_log, "M6_STAGED_CHEST_DAMAGED")
            wait_for_log(standby, standby_log, "M6_STAGED_RECOVERY_REJECTED", failure)
            run(client_command(client, port, direction, "denied-readiness"),
                case, 10, case / "proxy-restart-tampered-client.log")
            if ("M6_RECOVERY_READY" in standby_log.read_text(encoding="utf-8", errors="replace")
                    or "M6_PROXY_STANDBY_ROUTE" in log.read_text(encoding="utf-8", errors="replace")):
                raise RuntimeError(f"Staged corruption opened a recovery route. See {standby_log}")
            print(f"{direction} restart: {target} corruption refused before client admission", flush=True)
            return
        if repeated:
            wait_for_start(standby, standby_log, "M6_STANDBY_LATEST_BOOT_VERIFIED")
        wait_for_start(standby, standby_log, "M6_RECOVERY_READY")
        verify_recovered_source_tick(primary_log, standby_log)
        wait_for_log(proxy, log, "M6_PROXY_STANDBY_ROUTE")
        run(client_command(client, port, direction, "recover", item), case, 35, case / "standby-client.log")
        wait_for_start(standby, standby_log, "M6_REPLAYED_TWICE")
        wait_for_log(standby, standby_log, "M6_CLIENT_CLICK_REJECTED scope=closed")
        elapsed = time.monotonic() - restarted
    interruption = "the first of two proxy deaths" if repeated else "the old proxy died"
    print(f"{direction} read-only recovery verified {elapsed:.2f}s after {interruption}", flush=True)


def tamper_staged_player(standby, direction):
    players = standby / "world" / "players"
    if direction == "withdrawal":
        staged, = (players / "advancements").glob("*.json")
        changed = b"{}"
    else:
        staged, = (players / "data").glob("*.dat")
        changed = gzip.compress(b"\x0a\x00\x00\x00")  # Empty named root compound.
    if staged.read_bytes() == changed:
        raise RuntimeError(f"The negative control did not change {staged}")
    staged.write_bytes(changed)


def verify_release_order(primary_log, client_log, sequences):
    primary = primary_log.read_text(encoding="utf-8", errors="replace")
    client = client_log.read_text(encoding="utf-8", errors="replace")
    authorized = re.findall(r"M6_RELEASE_AUTHORIZED sequence=(\d+)\b", primary)
    observed = re.findall(r"(Release witness received|Committed effect observed) sequence=(\d+)\b", client)
    expected = [(event, sequence) for sequence in sequences
                for event in ("Release witness received", "Committed effect observed")]
    if authorized != sequences or observed != expected:
        raise RuntimeError(f"Each effect batch requires its matching release witness first. See {client_log}")


def verify_serial_delivery(primary_log, proxy_log, client_log):
    primary = primary_log.read_text(encoding="utf-8", errors="replace")
    proxy = proxy_log.read_text(encoding="utf-8", errors="replace")
    client = client_log.read_text(encoding="utf-8", errors="replace")
    release_marker = "[failguard]: M6_PROXY_RELEASE_GRANTED sequence="
    permits = re.findall(re.escape(release_marker) + r"(\d+)", proxy)
    paused = proxy.find("M6_FIXTURE_PROXY_POLL_PAUSED")
    if paused < 0 or paused > proxy.find(release_marker):
        raise RuntimeError(f"The serial permit preceded the paused fixture poll. See {proxy_log}")
    verified = re.findall(r"Serial transfer verified sequence=(\d+)", client)
    decisions = re.findall(r"(M6_PAPER_ARTIFACT_COMMITTED|M6_SQL_REPLY_LOST|M6_SQL_DECISION_READBACK) sequence=(\d+)",
                           primary)
    if decisions != [("M6_PAPER_ARTIFACT_COMMITTED", "1"), ("M6_SQL_REPLY_LOST", "2"),
                     ("M6_SQL_DECISION_READBACK", "2"), ("M6_PAPER_ARTIFACT_COMMITTED", "2")]:
        raise RuntimeError(f"Second transfer did not reconcile the lost SQL reply. See {primary_log}")
    if (permits != ["1", "2"] or verified != permits
            or primary.count("M6_CLIENT_CLICK_REJECTED scope=offered") != 2
            or primary.count("M6_CONSUMED_BATCH_REJECTED sequence=1") != 1
            or re.findall(r"M6_CLIENT_CLICK_ADMITTED rejectedWhileOffered=(\d+)\b", primary) != ["7", "7"]
            or primary.count("M6_CLIENT_CLICK_REJECTED scope=consumed held=true") != 2):
        raise RuntimeError(f"Each transfer requires its own input rejections and signed permit. See {client_log}")
    verify_release_order(primary_log, client_log, permits)


def verify_recovered_source_tick(primary_log, standby_log, *, baseline=False, serial=False):
    source = primary_log.read_text(encoding="utf-8", errors="replace")
    restored = standby_log.read_text(encoding="utf-8", errors="replace")
    expected_kind = "baseline" if baseline else "transfer"
    expected = re.findall(rf"M6_CAPTURE_PROVENANCE kind={expected_kind} paperTick=(-?\d+)", source)
    if baseline:
        speculative = re.findall(r"M6_CAPTURE_PROVENANCE kind=transfer paperTick=(-?\d+)", source)
        if len(speculative) != 1 or speculative == expected:
            raise RuntimeError(f"Expected a distinct uncommitted capture. See {primary_log}")
    observed = re.findall(r"M6_RECOVERY_PROVENANCE paperTick=(-?\d+) sequence=(\d+) epoch=(\d+)", restored)
    if serial:
        captures = re.findall(r"M6_CAPTURE_PROVENANCE kind=transfer paperTick=(-?\d+) sequence=(\d+)", source)
        if ([sequence for _, sequence in captures] != ["1", "2"]
                or int(captures[1][0]) <= int(captures[0][0])
                or observed != [(captures[1][0], "2", "1")]):
            raise RuntimeError(f"Recovery did not select the second distinct serial checkpoint. See {standby_log}")
        return
    if len(expected) != 1 or observed != [(expected[0], "1", "1")]:
        raise RuntimeError(f"Recovered checkpoint did not carry the original Paper tick. See {primary_log} and {standby_log}")


def distributed_case(root, java, paper, runtime, client, direction, boundary, delay_ms, velocity=None,
                     tampered_restart=False, database_control_root=None, journal_directory=None):
    label = boundary
    standby_crash = boundary == "proxy-standby-crash"
    if standby_crash:
        boundary = "proxy-fence"
    if tampered_restart:
        label += "-tampered" if tampered_restart == "player" else f"-{tampered_restart}-tampered"
    if database_control_root is not None and boundary == "shared-database-outage":
        label = f"{boundary}-process-crash"
    database_control = (database_control_root / f"request-{uuid.uuid4()}"
                        if database_control_root is not None else None)
    case = root / f"distributed-{direction}-{label}"
    case.mkdir()
    with record_result(case / "result.json"):
        run_distributed_case(case, java, paper, runtime, client, direction, boundary, delay_ms,
                             velocity, tampered_restart, database_control, journal_directory, standby_crash)


def run_distributed_case(case, java, paper, runtime, client, direction, boundary, delay_ms,
                         velocity, tampered_restart, database_control, journal_directory, standby_crash=False):
    fixture_keys(java, case, proxy=velocity is not None)
    artifact, = (ROOT / "failguard-paper" / "build" / "libs").glob("FailGuard-Paper-*.jar")
    with artifact.open("rb") as installed:
        artifact_digest = hashlib.file_digest(installed, "sha256").hexdigest()
    transport_port = free_port()
    forwarding_secret = uuid.uuid4().hex if velocity else None
    properties = (
        f"-Dfailguard.fixture.directory={case}", f"-Dfailguard.fixture.boundary={boundary}",
        f"-Dfailguard.fixture.stream={uuid.uuid4()}",
        f"-Dfailguard.fixture.paperPluginDigest={artifact_digest}",
    )
    if velocity:
        proxy_session = uuid.uuid4()
        properties += (f"-Dfailguard.fixture.proxySession={proxy_session}",)
        if boundary == "proxy-preclosure-restart":
            properties += (f"-Dfailguard.fixture.originalProxySession={proxy_session}",)
    marker = {
        "before-prepare": "M6_CLICK_HELD",
        "before-durability": "M6_STANDBY_READ_REQUEST",
        "interrupted-prepare": "M6_INCOMPLETE_REQUEST_REJECTED",
        "before-receipt": "M6_STANDBY_DURABLE",
        "receipt-return-partition": "M6_STANDBY_DURABLE",
        "after-prepare": "M6_RECEIPT_VERIFIED",
        "baseline-rollback": "M6_RECEIPT_VERIFIED",
        "standby-disk-full": "M6_STANDBY_DISK_FULL",
        "stale-owner": "M6_RECEIPT_VERIFIED",
        "ambiguous-commit": "M6_SQL_REPLY_HELD",
        "after-commit": "M6_COMMITTED",
        "hold-count-budget": "M6_COMMITTED",
        "hold-byte-budget": "M6_COMMITTED",
        "hold-protocol-transition": "M6_COMMITTED",
        "proxy-fence": "M6_COMMITTED",
        "proxy-drain": "M6_COMMITTED",
        "proxy-prefix": "M6_COMMITTED",
        "proxy-rollback": "M6_RECEIPT_VERIFIED",
        "proxy-ambiguous": "M6_SQL_REPLY_HELD",
        "proxy-ambiguous-database": "M6_SQL_REPLY_HELD",
        "proxy-rollback-database": "M6_SQL_TRANSACTION_OPEN",
        "proxy-stall": "M6_COMMITTED",
        "proxy-process-stall": "M6_COMMITTED",
        "proxy-link-partition": "M6_COMMITTED",
        "proxy-database-outage": "M6_COMMITTED",
        "shared-database-outage": "M6_COMMITTED",
        "proxy-active-restart": "M6_COMMITTED",
        "proxy-prefix-restart": "M6_COMMITTED",
        "proxy-preownership-restart": "M6_COMMITTED",
        "proxy-preclosure-restart": "M6_COMMITTED",
        "proxy-unreleased-restart": "M6_COMMITTED",
        "proxy-serial-transfers": "M6_COMMITTED",
        "proxy-restart": "M6_COMMITTED",
        "proxy-repeat-restart": "M6_COMMITTED",
    }[boundary]
    response_cut = case / "receipt-lane-cut" if boundary == "receipt-return-partition" else None
    output_rejection = {"hold-count-budget": "count", "hold-byte-budget": "bytes",
                        "hold-protocol-transition": "protocol"}.get(boundary)
    link_cut = case / "proxy-backend-cut" if boundary == "proxy-link-partition" else None
    shared_cut = case / "shared-database-cut" if boundary == "shared-database-outage" else None
    authority_cut = case / "proxy-database-cut" if boundary == "proxy-database-outage" else shared_cut
    quiet_terrain = (response_cut is not None or link_cut is not None
                     or authority_cut is not None or journal_directory is not None)
    standby_properties = properties + (f"-Dfailguard.fixture.transportPort={transport_port}",)
    if journal_directory is not None:
        standby_properties += (f"-Dfailguard.fixture.journal={Path(journal_directory) / 'standby.wal'}",)
    with ExitStack() as database_routes, delayed_transport(
            transport_port, delay_ms, response_cut) as primary_transport, launch_paper(
            case, java, paper, runtime, direction, "distributed-standby",
            forwarding_secret=forwarding_secret, quiet_terrain=quiet_terrain,
            database_url=fixture_database_path(database_routes, shared_cut if database_control is None else None),
            properties=standby_properties) as (
            standby, standby_log, standby_port):
        wait_for_start(standby, standby_log, "M6_STANDBY_READY")
        with launch_paper(case, java, paper, runtime, direction, "distributed-primary",
                          forwarding_secret=forwarding_secret, quiet_terrain=quiet_terrain,
                          database_url=fixture_database_path(database_routes, shared_cut if database_control is None else None),
                          properties=properties + (f"-Dfailguard.fixture.transportPort={primary_transport}",)) as (
                primary, primary_log, primary_port):
            wait_for_start(primary, primary_log, "M6_PRIMARY_READY")
            if velocity:
                with delayed_transport(primary_port, 0, link_cut if direction == "withdrawal" else None,
                                       link_cut if direction == "deposit" else None) as routed_port:
                    database_url = fixture_database_path(database_routes, authority_cut if database_control is None else None)
                    verify_proxy_fence(case, java, velocity, (primary, primary_log, routed_port),
                                       (standby, standby_log, standby_port), client, direction, forwarding_secret,
                                       boundary, properties, tampered_restart, link_cut, authority_cut, database_url,
                                       database_control, standby_crash=standby_crash)
                return
            item = case / "wire-item.dat"
            client_log = case / "primary-client.log"
            with client_log.open("wb") as output, subprocess.Popen(
                    client_command(client, primary_port, direction, "hold", item),
                    stdout=output, stderr=subprocess.STDOUT) as primary_client:
                try:
                    if boundary == "baseline-rollback":
                        wait_for_start(primary, primary_log, "M6_BASELINE_NATIVE_FORMAT_VERIFIED")
                    wait_for_start(primary, primary_log, "M6_CLIENT_CLICK_REJECTED scope=offered", output_rejection=output_rejection)
                    wait_for_start(primary, primary_log, "M6_CLIENT_CLICK_ADMITTED rejectedWhileOffered=7",
                                   output_rejection=output_rejection)
                    wait_for_start(primary, primary_log, "M6_CLIENT_CLICK_REJECTED scope=consumed held=true",
                                   output_rejection=output_rejection)
                    if boundary in ("before-durability", "interrupted-prepare", "before-receipt",
                                    "receipt-return-partition", "standby-disk-full"):
                        wait_for_start(standby, standby_log, marker)
                    else:
                        wait_for_start(primary, primary_log, marker, output_rejection=output_rejection)
                    if output_rejection:
                        verify_output_rejection(primary, primary_log, output_rejection)
                        if primary_client.wait(timeout=10) != 0 or primary.poll() is not None:
                            raise RuntimeError(f"Expected client closure with the Paper JVM still alive. See {client_log}")
                    if journal_directory is not None:
                        wait_for_start(primary, primary_log, "M6_PRIMARY_NO_STORAGE_RECEIPT")
                        run(client_command(client, standby_port, direction, "denied"),
                            case, 10, case / "standby-unready-client.log")
                        if primary_client.poll() is not None:
                            raise RuntimeError(f"Client disconnected before the disk-failure control killed Paper. See {client_log}")
                    if response_cut is not None:
                        response_cut.touch(exist_ok=False)
                        wait_for_start(standby, standby_log, "M6_STANDBY_RECEIPT_SENT")
                        wait_for_start(primary, primary_log, "M6_RECEIPT_RETURN_TIMED_OUT")
                        if not response_cut.with_suffix(".observed").exists() or primary_client.poll() is not None:
                            raise RuntimeError(f"Return-lane interruption was not observed with a live client. See {client_log}")
                    if boundary == "stale-owner":
                        (case / "promote-live-primary").touch(exist_ok=False)
                        wait_for_start(standby, standby_log, "M6_UNCOMMITTED_REJECTED")
                        wait_for_start(primary, primary_log, "M6_STALE_REJECTED")
                        if primary_client.poll() is not None:
                            raise RuntimeError(f"Client disconnected before stale-owner rejection. See {client_log}")
                    crashed = time.monotonic()
                    primary.kill()
                    primary.wait(timeout=15)
                    if primary_client.wait(timeout=10) != 0:
                        raise RuntimeError(f"Primary client observed an invalid result. See {client_log}")
                finally:
                    if primary_client.poll() is None:
                        primary_client.kill()
                        primary_client.wait(timeout=10)
        (case / "primary-killed").touch(exist_ok=False)
        baseline_rollback = boundary in ("baseline-rollback", "standby-disk-full")
        if not output_rejection and not baseline_rollback and boundary not in ("after-commit", "ambiguous-commit"):
            wait_for_start(standby, standby_log, "M6_UNCOMMITTED_REJECTED")
            run(client_command(client, standby_port, direction, "denied"),
                case, 35, case / "standby-client.log")
        else:
            wait_for_start(standby, standby_log, "M6_RECOVERY_READY")
            verify_recovered_source_tick(primary_log, standby_log, baseline=baseline_rollback)
            mode = "recover-baseline" if baseline_rollback else "recover"
            run(client_command(client, standby_port, direction, mode, item),
                case, 35, case / "standby-client.log")
            wait_for_start(standby, standby_log, "M6_REPLAYED_TWICE")
            wait_for_start(standby, standby_log, "M6_CLIENT_CLICK_REJECTED scope=closed")
        print(f"{direction} {boundary}: independently checked in {time.monotonic() - crashed:.2f}s after kill",
              flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--accept-minecraft-eula", action="store_true", required=True)
    parser.add_argument("--paper-jar", type=Path)
    parser.add_argument("--velocity-jar", type=Path)
    parser.add_argument("--fetch", action="store_true", help="test boot logs and the shipped diagnostics command")
    parser.add_argument("--proxy-fence", action="store_true", help="test live route revocation with stock Velocity")
    parser.add_argument("--proxy-drain", action="store_true", help="also crash during and after client-verified delivery")
    parser.add_argument("--proxy-serial-transfers", action="store_true",
                        help="verify two separately committed transfers on one route before crashing Paper")
    parser.add_argument("--proxy-decisions", action="store_true", help="run crashes before commit and after an ambiguous commit")
    parser.add_argument("--proxy-stall", action="store_true", help="run recovery after a main-thread stall")
    parser.add_argument("--proxy-process-stall", action="store_true", help="run recovery after suspending the entire JVM")
    parser.add_argument("--proxy-link-partition", action="store_true", help="run recovery after one-way backend link loss")
    parser.add_argument("--proxy-database-outage", action="store_true", help="run recovery after proxy database loss")
    parser.add_argument("--shared-database-outage", action="store_true", help="run recovery after all participants lose MariaDB")
    parser.add_argument("--database-crash-control", type=Path,
                        help="use a disposable database supervisor instead of dropping the shared network paths")
    parser.add_argument("--ambiguous-database-crash", action="store_true",
                        help="restart disposable MariaDB while the primary has no SQL commit reply")
    parser.add_argument("--rollback-database-crash", action="store_true",
                        help="restart disposable MariaDB with an open, uncommitted gameplay transaction")
    parser.add_argument("--proxy-restart", action="store_true", help="run recovery across a proxy JVM restart")
    parser.add_argument("--proxy-repeat-restart", action="store_true", help="kill two proxies during staged recovery")
    parser.add_argument("--proxy-active-restart", action="store_true", help="kill the proxy while its primary is serving")
    parser.add_argument("--proxy-prefix-restart", action="store_true", help="kill the proxy after that client sees one committed effect")
    parser.add_argument("--proxy-preownership-restart", action="store_true",
                        help="kill the successor after durable closure and before standby ownership")
    parser.add_argument("--proxy-preclosure-restart", action="store_true",
                        help="kill the successor before durable closure")
    parser.add_argument("--proxy-unreleased-restart", action="store_true",
                        help="restart the original proxy after a commit without a release permit")
    parser.add_argument("--proxy-restart-tampered", action="store_true",
                        help="restart the proxy and verify refusal of tampered staged player state")
    parser.add_argument("--proxy-restart-pin-tampered", action="store_true",
                        help="restart the proxy and verify refusal of a corrupted pinned recovery member")
    parser.add_argument("--proxy-restart-chest-tampered", action="store_true",
                        help="restart the proxy and verify refusal of a changed staged chest")
    parser.add_argument("--progression", action="store_true", help="also test detached progression replay")
    parser.add_argument("--output", type=Path, default=ROOT / "build" / "integration")
    parser.add_argument("--benchmark", action="store_true", help="sample warmed detached capture on separate ticks")
    parser.add_argument("--distributed", action="store_true", help="run separated Paper crash and recovery cases")
    boundaries = ("receipt-return-partition", "after-commit", "ambiguous-commit", "after-prepare",
                  "before-receipt", "before-prepare", "stale-owner", "baseline-rollback",
                  "before-durability", "interrupted-prepare", "hold-count-budget", "hold-byte-budget",
                  "hold-protocol-transition")
    parser.add_argument("--boundary", action="append", choices=boundaries + ("standby-disk-full",))
    parser.add_argument("--journal-tmpfs", type=Path,
                        help="include standby-disk-full using a private 2 MiB Linux tmpfs")
    parser.add_argument("--direction", action="append", choices=("withdrawal", "deposit"))
    parser.add_argument("--transport-delay-ms", type=int, default=0, help="delay each replication TCP direction")
    parser.add_argument("--fault-schedule", type=Path, help="replay an exact ordered distributed fault schedule")
    args = parser.parse_args()
    schedule = None
    if args.fault_schedule is not None:
        standalone = {"accept_minecraft_eula", "distributed", "paper_jar", "velocity_jar", "output", "fault_schedule"}
        if not args.distributed or any(value != parser.get_default(name)
                                       for name, value in vars(args).items() if name not in standalone):
            parser.error("--fault-schedule requires --distributed and replaces the other scenario selectors")
        try:
            schedule = fault_schedule.load_schedule(args.fault_schedule)
        except (OSError, ValueError) as failure:
            parser.error(str(failure))
    direct_boundaries = args.boundary or (boundaries + ("standby-disk-full",) if args.journal_tmpfs else boundaries)
    disk_full = "standby-disk-full" in direct_boundaries
    if disk_full != (args.journal_tmpfs is not None) or (disk_full and (not args.distributed or args.proxy_fence)):
        parser.error("standby-disk-full requires --distributed and --journal-tmpfs")
    if disk_full:
        args.journal_tmpfs = args.journal_tmpfs.resolve()
        if not args.journal_tmpfs.is_dir() or any(args.journal_tmpfs.iterdir()):
            parser.error("--journal-tmpfs must be an empty fixture mount")
    if args.database_crash_control is not None:
        args.database_crash_control = args.database_crash_control.resolve()
        if not (args.shared_database_outage or args.ambiguous_database_crash or args.rollback_database_crash) or (
                not args.database_crash_control.is_dir()):
            parser.error("--database-crash-control requires a database crash case and an active fixture supervisor")
    if (args.ambiguous_database_crash or args.rollback_database_crash) and args.database_crash_control is None:
        parser.error("Database decision crash cases require --database-crash-control")
    if args.proxy_fence and (not args.distributed or args.boundary):
        parser.error("--proxy-fence requires --distributed and selects its own case")
    if args.proxy_drain and not args.proxy_fence:
        parser.error("--proxy-drain requires --proxy-fence")
    if args.proxy_serial_transfers and not args.proxy_fence:
        parser.error("--proxy-serial-transfers requires --proxy-fence")
    if args.proxy_decisions and (not args.proxy_fence or args.proxy_drain):
        parser.error("--proxy-decisions requires --proxy-fence and selects its own case")
    if (args.proxy_stall or args.proxy_process_stall) and (not args.proxy_fence or args.proxy_drain):
        parser.error("Proxy stall fixtures require --proxy-fence and select their own cases")
    if (args.proxy_link_partition or args.proxy_database_outage or args.shared_database_outage
            or args.ambiguous_database_crash or args.rollback_database_crash) and (
            not args.proxy_fence or args.proxy_drain):
        parser.error("Proxy loss fixtures require --proxy-fence and select their own cases")
    if (args.proxy_restart or args.proxy_repeat_restart or args.proxy_restart_tampered or args.proxy_restart_pin_tampered
            or args.proxy_restart_chest_tampered or args.proxy_active_restart or args.proxy_prefix_restart
            or args.proxy_preownership_restart
            or args.proxy_preclosure_restart or args.proxy_unreleased_restart) and (
            not args.proxy_fence or args.proxy_drain):
        parser.error("Proxy restart fixtures require --proxy-fence and select their own cases")
    if not 0 <= args.transport_delay_ms <= 200:
        parser.error("--transport-delay-ms must be between 0 and 200")
    if args.benchmark:
        args.progression = True
    args.output.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="paper-", dir=args.output.resolve()))
    print(f"Fixture logs: {root}", flush=True)
    with record_result(root / "result.json"):
        if schedule is not None:
            fault_schedule.write_schedule(root / "fault-schedule.json", schedule)
        run_fixtures(args, root, direct_boundaries, schedule)


def run_fixtures(args, root, direct_boundaries, schedule=None):
    paper = args.paper_jar.resolve() if args.paper_jar else root / "paper.jar"
    if args.paper_jar:
        verify(paper, PAPER_DIGEST)
    else:
        download(PAPER_URL, paper, PAPER_DIGEST)
    java = shutil.which("java")
    if os.environ.get("JAVA_HOME"):
        java = str(Path(os.environ["JAVA_HOME"]) / "bin" / "java")
    if not java:
        raise RuntimeError("Java 25 is required")
    runtime = root / "runtime"
    runtime.mkdir()
    run([java, "-Dpaperclip.patchonly=true", "-jar", str(paper)], runtime, 180, root / "bootstrap.log")
    paper_tasks = [":failguard-paper:jar"]
    if not args.fetch:
        paper_tasks += [":failguard-testing:nativeProbeJar", f"-PnativePaperHome={runtime}"]
    build(paper_tasks + ["--warning-mode", "fail"], root / "gradle.log")
    velocity = None
    use_proxy = args.proxy_fence or (schedule is not None and
                                     any(trial["boundary"] in fault_schedule.PROXY for trial in schedule["trials"]))
    if use_proxy or args.fetch:
        velocity = args.velocity_jar.resolve() if args.velocity_jar else root / "velocity.jar"
        if args.velocity_jar:
            verify(velocity, VELOCITY_DIGEST)
        else:
            download(VELOCITY_URL, velocity, VELOCITY_DIGEST)
        proxy_tasks = [":failguard-velocity:jar"]
        if use_proxy:
            proxy_tasks += [":failguard-testing:proxyProbeJar", f"-PnativeVelocityJar={velocity}"]
        build(proxy_tasks + ["--warning-mode", "fail"], root / "proxy-gradle.log")
    client = install_client(root / "client")
    if args.fetch:
        fetch_smoke(root, java, paper, velocity, runtime, client)
        return
    if schedule is not None:
        for index, trial in enumerate(schedule["trials"], start=1):
            trial_root = root / f"trial-{index:02}"
            trial_root.mkdir()
            boundary = trial["boundary"]
            distributed_case(trial_root, java, paper, runtime, client, trial["direction"], boundary,
                             trial["delayMs"], velocity=velocity if boundary in fault_schedule.PROXY else None)
        return
    for direction in args.direction or ("withdrawal", "deposit"):
        if args.proxy_fence:
            recovery_cases = ()
            if args.proxy_decisions:
                recovery_cases = ("proxy-rollback", "proxy-ambiguous")
            if args.proxy_stall:
                recovery_cases += ("proxy-stall",)
            if args.proxy_process_stall:
                recovery_cases += ("proxy-process-stall",)
            if args.proxy_link_partition:
                recovery_cases += ("proxy-link-partition",)
            if args.proxy_database_outage:
                recovery_cases += ("proxy-database-outage",)
            if args.shared_database_outage:
                recovery_cases += ("shared-database-outage",)
            if args.ambiguous_database_crash:
                recovery_cases += ("proxy-ambiguous-database",)
            if args.rollback_database_crash:
                recovery_cases += ("proxy-rollback-database",)
            if args.proxy_restart:
                recovery_cases += ("proxy-restart",)
            if args.proxy_repeat_restart:
                recovery_cases += ("proxy-repeat-restart",)
            if args.proxy_active_restart:
                recovery_cases += ("proxy-active-restart",)
            if args.proxy_prefix_restart:
                recovery_cases += ("proxy-prefix-restart",)
            if args.proxy_preownership_restart:
                recovery_cases += ("proxy-preownership-restart",)
            if args.proxy_preclosure_restart:
                recovery_cases += ("proxy-preclosure-restart",)
            if args.proxy_unreleased_restart:
                recovery_cases += ("proxy-unreleased-restart",)
            drain_cases = ("proxy-fence", "proxy-drain", "proxy-prefix") if args.proxy_drain else ("proxy-fence",)
            tampering = (args.proxy_restart_tampered or args.proxy_restart_pin_tampered
                         or args.proxy_restart_chest_tampered)
            proxy_cases = recovery_cases or (() if tampering else drain_cases)
            if args.proxy_serial_transfers:
                proxy_cases = (*proxy_cases, "proxy-serial-transfers") if args.proxy_drain or recovery_cases else (
                    "proxy-serial-transfers",)
            for boundary in proxy_cases:
                distributed_case(root, java, paper, runtime, client, direction, boundary, args.transport_delay_ms,
                                 velocity=velocity, database_control_root=(
                                     args.database_crash_control if boundary in ("shared-database-outage",
                                                                                 "proxy-ambiguous-database",
                                                                                 "proxy-rollback-database") else None))
            for enabled, target in ((args.proxy_restart_tampered, "player"), (args.proxy_restart_pin_tampered, "pin"),
                                    (args.proxy_restart_chest_tampered, "chest")):
                if enabled:
                    distributed_case(root, java, paper, runtime, client, direction, "proxy-restart",
                                     args.transport_delay_ms, velocity=velocity, tampered_restart=target)
            continue
        if args.distributed:
            for boundary in direct_boundaries:
                with ExitStack() as case_resources:
                    journal_directory = None
                    if boundary == "standby-disk-full":
                        journal_directory = case_resources.enter_context(
                            tempfile.TemporaryDirectory(prefix="journal-", dir=args.journal_tmpfs))
                    distributed_case(root, java, paper, runtime, client, direction, boundary, args.transport_delay_ms,
                                     journal_directory=journal_directory)
            continue
        exercise(root, java, paper, runtime, client, direction)
        if args.progression:
            snapshot = root / f"{direction}.nbt"
            for mode in ("source", "destination"):
                exercise(root, java, paper, runtime, client, direction, mode, snapshot,
                         benchmark=args.benchmark and mode == "source")


if __name__ == "__main__":
    main()
