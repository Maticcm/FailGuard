"""Provision and start one disposable, plugin-only FailGuard alpha cluster on Linux."""

import argparse
from contextlib import ExitStack, contextmanager
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import secrets
import shutil
import subprocess
import time
import uuid

from fixture_ports import free_port
from fixture_result import record_result
from gradle_ci import ROOT


PAPER = "2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364"
VELOCITY = "0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75"
CONNECTOR = "42604178b9e57ec08ee0035079961516f086e455d0141f0b22c6eff29fb2fff4"
PLAYER = "FailGuardProbe"
PLAYER_ID = uuid.UUID(bytes=hashlib.md5(f"OfflinePlayer:{PLAYER}".encode(), usedforsecurity=False).digest(), version=3)


def digest(path):
    with path.open("rb") as source:
        return hashlib.file_digest(source, "sha256").hexdigest()


def run(command, log, *, cwd=None, input_bytes=None, env=None, timeout=30, private_input=False, errors=None):
    with ExitStack() as stack:
        output = stack.enter_context(log.open("wb"))
        stderr = stack.enter_context(errors.open("wb")) if errors else subprocess.STDOUT
        subprocess.run(command, cwd=cwd, input=input_bytes, env=env, stdout=output,
                       stderr=subprocess.DEVNULL if private_input else stderr, check=True, timeout=timeout)


@contextmanager
def owned_process(command, directory, log, *, graceful=False, console=False, errors=None):
    with ExitStack() as stack:
        output = stack.enter_context(log.open("wb"))
        stderr = stack.enter_context(errors.open("wb")) if errors else subprocess.STDOUT
        process = stack.enter_context(subprocess.Popen(
            command, cwd=directory, stdin=subprocess.PIPE if console else subprocess.DEVNULL, stdout=output, stderr=stderr))
        try:
            yield process
        finally:
            if process.poll() is None:
                if graceful:
                    process.terminate()
                else:
                    process.kill()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=15)


def wait_for(process, log, *markers, timeout=120):
    end = time.monotonic() + timeout
    while time.monotonic() < end:
        text = log.read_text(encoding="utf-8", errors="replace")
        if process.poll() is not None or any(marker in text for marker in (
                "initialization refused", "replication startup refused", "Error occurred while enabling FailGuard")):
            raise RuntimeError(f"Installed process failed during startup; see {log}")
        if all(marker in text for marker in markers):
            return
        time.sleep(0.25)
    raise RuntimeError(f"Missing installed startup markers {markers}; see {log}")


def database_certificate(directory):
    log = directory / "certificates.log"
    run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "2",
         "-subj", "/CN=FailGuard disposable alpha fixture CA", "-keyout", "ca.key", "-out", "ca.pem"],
        log, cwd=directory)
    run(["openssl", "req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=127.0.0.1",
         "-keyout", "server.key", "-out", "server.csr"], log, cwd=directory)
    (directory / "server.ext").write_text("subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth\n")
    run(["openssl", "x509", "-req", "-in", "server.csr", "-CA", "ca.pem", "-CAkey", "ca.key",
         "-CAcreateserial", "-out", "server.pem", "-days", "2", "-extfile", "server.ext"], log, cwd=directory)


def identity(keytool, directory, name, key_algorithm, *, tls=False):
    password = directory / f"{name}.password"
    password.write_text(secrets.token_hex(24) + "\n", encoding="ascii")
    key_store = directory / f"{name}.p12"
    options = ["-alias", "local", "-keystore", str(key_store), "-storepass:file", str(password)]
    extensions = ["-ext", "SAN=ip:127.0.0.1", "-ext", "EKU=serverAuth,clientAuth"] if tls else []
    run([keytool, "-genkeypair", *options, "-storetype", "PKCS12", "-keyalg", key_algorithm,
         "-validity", "2", "-dname", f"CN=FailGuard alpha {directory.parent.parent.name}", *extensions],
        directory / f"{name}.log")
    certificate = directory / f"{name}-local.pem"
    run([keytool, "-exportcert", *options, "-rfc", "-file", str(certificate)], directory / f"{name}-export.log")
    return certificate


def provision_servers(root, args, ports, stream, password):
    secret = secrets.token_hex(32)
    configs = {}
    keytool = Path(args.java).with_name("keytool")
    if not keytool.is_absolute():
        keytool = shutil.which(keytool.name)
    for role in ("primary", "standby", "proxy"):
        directory = root / role
        configs[role] = config = directory / "plugins" / ("failguard" if role == "proxy" else "FailGuard")
        config.mkdir(parents=True)
        shutil.copyfile(args.velocity_plugin if role == "proxy" else args.paper_plugin,
                        directory / "plugins" / "FailGuard.jar")
        shutil.copyfile(root / "database" / "ca.pem", config / "database.pem")
        (config / "database.password").write_text(password + "\n", encoding="ascii")
        common = ("mode=experimental-single-chest\n"
                  f"role={role}\nstream={stream}\nplayer={PLAYER_ID}\n"
                  f"database.host=127.0.0.1\ndatabase.port={ports['database']}\n"
                  "database.schema=failguard_alpha\ndatabase.user=failguard_alpha\n")
        extra = (
            "primary=primary\nstandby=standby\n" if role == "proxy" else
            f"replication.host=127.0.0.1\nreplication.port={ports['replication']}\n")
        if args.client_module and role != "proxy":
            extra += "chest.world=world\nchest.x=1\nchest.y=-60\nchest.z=0\n"
            extra += f"deployment.sha256={digest(args.paper_plugin)}\n"
            extra += (f"lineage.host=127.0.0.1\nlineage.port={ports['lineage']}\n"
                      f"replica-listen.host=127.0.0.1\nreplica-listen.port={ports['reverse']}\n")
        (config / "alpha.properties").write_text(common + extra, encoding="ascii")
        if role == "proxy":
            (directory / "forwarding.secret").write_text(secret, encoding="ascii")
            (directory / "velocity.toml").write_text(
                f'bind = "127.0.0.1:{ports["proxy"]}"\nconfig-version = "2.9"\nonline-mode = false\n'
                'force-key-authentication = false\nplayer-info-forwarding-mode = "modern"\n'
                'forwarding-secret-file = "forwarding.secret"\n[servers]\n'
                f'primary = "127.0.0.1:{ports["primary"]}"\nstandby = "127.0.0.1:{ports["standby"]}"\n'
                'try = ["primary"]\n[forced-hosts]\n[advanced]\nlogin-ratelimit = 0\n'
                'failover-on-unexpected-server-disconnect = true\n', encoding="ascii")
        else:
            (directory / "eula.txt").write_text("eula=true\n", encoding="ascii")
            (directory / "server.properties").write_text(
                f'server-ip=127.0.0.1\nserver-port={ports[role]}\n'
                'online-mode=false\nenforce-secure-profile=false\nwhite-list=true\nview-distance=3\n'
                'simulation-distance=3\nlevel-type=minecraft:flat\nlevel-seed=9150\n', encoding="ascii")
            (directory / "whitelist.json").write_text(json.dumps([{"name": PLAYER, "uuid": str(PLAYER_ID)}]))
            global_config = directory / "config" / "paper-global.yml"
            global_config.parent.mkdir()
            global_config.write_text(f"proxies:\n  velocity:\n    enabled: true\n    online-mode: false\n    secret: '{secret}'\n")
    proxy_certificate = identity(keytool, configs["proxy"], "signing", "Ed25519")
    peer_certificates = {}
    replica_certificates = {}
    for role in ("primary", "standby"):
        peer_certificates[role] = identity(keytool, configs[role], "peer-tls", "EC", tls=True)
        replica_certificates[role] = identity(keytool, configs[role], "signing", "Ed25519")
        shutil.copyfile(proxy_certificate, configs[role] / "proxy-signing.pem")
    shutil.copyfile(peer_certificates["primary"], configs["standby"] / "peer-tls.pem")
    shutil.copyfile(peer_certificates["standby"], configs["primary"] / "peer-tls.pem")
    for role, replica in (("primary", "standby"), ("standby", "primary"), ("proxy", "standby")):
        shutil.copyfile(replica_certificates[replica], configs[role] / "replica-signing.pem")


def paper_command(java, jar, runtime):
    return [java, "-Xms256m", "-Xmx1g", "-Dterminal.jline=false", "-Dterminal.ansi=false",
            f"-DbundlerRepoDir={runtime}", "-jar", str(jar), "--nogui"]


def seed_world(root, args, runtime):
    template = root / "world-template"
    template.mkdir()
    for file in ("server.properties", "eula.txt"):
        shutil.copyfile(root / "primary" / file, template / file)
    log = template / "server.log"
    with owned_process(paper_command(args.java, args.paper_jar, runtime), template, log, console=True) as process:
        wait_for(process, log, "Done (")
        # Paper can finish startup before the nonpersistent spawn chunk is loaded.
        process.stdin.write(b"forceload add 1 0\n")
        process.stdin.flush()
        wait_for(process, log, "Marked chunk [0, 0]", timeout=10)
        deadline = time.monotonic() + 10
        while "Test passed" not in log.read_text(encoding="utf-8", errors="replace"):
            if process.poll() is not None or time.monotonic() >= deadline:
                raise RuntimeError(f"The stock console could not load the chest chunk; see {log}")
            process.stdin.write(b"execute if loaded 1 -60 0\n")
            process.stdin.flush()
            time.sleep(0.25)
        process.stdin.write(
            b"setworldspawn 0 -60 0\n"
            b"setblock 1 -60 0 minecraft:chest[facing=west]\n"
            b'item replace block 1 -60 0 container.0 with minecraft:diamond[minecraft:custom_name={text:"FailGuard alpha"}] 7\n')
        process.stdin.flush()
        wait_for(process, log, "Changed the block at 1, -60, 0", "Replaced 1 slot(s) at 1, -60, 0", timeout=10)
        process.stdin.write(b"stop\n")
        process.stdin.flush()
        if process.wait(timeout=45) != 0:
            raise RuntimeError(f"The stock world preparation process did not stop cleanly; see {log}")
    for role in ("primary", "standby"):
        shutil.copytree(template / "world", root / role / "world", ignore=shutil.ignore_patterns("session.lock"))


def start_database(resources, root, maria, port, password, observer):
    directory = root / "database"
    data = directory / "data"
    database_certificate(directory)
    install = maria / "scripts" / "mariadb-install-db"
    if not install.is_file():
        install = maria / "bin" / "mariadb-install-db"
    user = subprocess.check_output(["id", "-un"], text=True).strip()
    run([str(install), "--no-defaults", f"--basedir={maria}", f"--datadir={data}",
         "--auth-root-authentication-method=socket", f"--auth-root-socket-user={user}", "--skip-test-db"],
        directory / "install.log", timeout=60)
    address = directory / "maria.sock"
    # Keep the private socket path below the AF_UNIX address limit.
    if len(os.fsencode(address)) >= 104:
        raise ValueError("Choose a shorter private output path for the MariaDB socket")
    log = directory / "maria.log"
    process = resources.enter_context(owned_process([
        str(maria / "bin" / "mariadbd"), "--no-defaults", f"--basedir={maria}", f"--datadir={data}",
        f"--socket={address}", f"--pid-file={directory / 'maria.pid'}", "--bind-address=127.0.0.1",
        f"--port={port}", "--innodb-flush-log-at-trx-commit=1", "--require-secure-transport=ON",
        f"--ssl-cert={directory / 'server.pem'}", f"--ssl-key={directory / 'server.key'}",
        f"--ssl-ca={directory / 'ca.pem'}",
    ], directory, log, graceful=True))
    (directory / "owned.pid").write_text(f"{process.pid}\n", encoding="ascii")
    wait_for(process, log, "ready for connections")
    sql = f"""
        CREATE DATABASE failguard_alpha;
        CREATE USER 'failguard_alpha'@'127.0.0.1' IDENTIFIED BY '{password}' REQUIRE SSL;
        GRANT CREATE, SELECT, INSERT, UPDATE ON failguard_alpha.* TO 'failguard_alpha'@'127.0.0.1';
        CREATE USER 'failguard_observer'@'127.0.0.1' IDENTIFIED BY '{observer}' REQUIRE SSL;
        GRANT SELECT ON failguard_alpha.* TO 'failguard_observer'@'127.0.0.1';
    """
    run([str(maria / "bin" / "mariadb"), "--no-defaults", "--protocol=SOCKET", f"--socket={address}",
         f"--user={user}"], directory / "provision.log", input_bytes=sql.encode("ascii"), private_input=True)


def startup(args, root):
    if os.name != "posix" or not os.environ.get("FAILGUARD_TEST_PORT_RANGE"):
        raise ValueError("Use Linux or Ubuntu WSL with the owning FAILGUARD_TEST_PORT_RANGE")
    inputs = {
        "paper": (args.paper_jar, PAPER),
        "velocity": (args.velocity_jar, VELOCITY),
        "connector": (args.connector, CONNECTOR),
        "paperPlugin": (args.paper_plugin, None),
        "velocityPlugin": (args.velocity_plugin, None),
    }
    digests = {name: digest(file) for name, (file, _) in inputs.items()}
    for name, (_, expected) in inputs.items():
        if expected and digests[name] != expected:
            raise ValueError(f"{name} archive does not match the pinned SHA-256")
    stream = uuid.uuid4()
    ports = {role: free_port() for role in ("database", "primary", "standby", "proxy", "replication", "lineage", "reverse")}
    if len(set(ports.values())) != len(ports):
        raise RuntimeError("Port allocator repeated a configured listener")
    identity = {
        "stream": str(stream), "player": str(PLAYER_ID), "ports": ports, "sha256": digests,
        "runnerRevision": subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip(),
        "artifactRevision": args.artifact_revision, "platform": platform.platform(),
        "javaVersion": subprocess.check_output([args.java, "-version"], stderr=subprocess.STDOUT, text=True).strip(),
    }
    (root / "inputs.json").write_text(json.dumps(identity, indent=2) + "\n")
    password, observer = (secrets.token_hex(24) for _ in range(2))
    runtime = root / "paper-runtime"
    runtime.mkdir()
    run([args.java, "-Dpaperclip.patchonly=true", "-jar", str(args.paper_jar)], root / "bootstrap.log",
        cwd=runtime, timeout=180)
    (root / "database").mkdir()
    with ExitStack() as processes:
        start_database(processes, root, args.maria_home, ports["database"], password, observer)
        provision_servers(root, args, ports, stream, password)
        if args.client_module:
            seed_world(root, args, runtime)
        roles = {}
        commands = {}
        for role in ("primary", "standby", "proxy"):
            directory = root / role
            command = [args.java, "-Xms128m", "-Xmx512m", "-jar", str(args.velocity_jar)] if role == "proxy" else (
                paper_command(args.java, args.paper_jar, runtime))
            commands[role] = {"directory": str(directory), "argv": command}
            log = directory / "server.log"
            roles[role] = (processes.enter_context(owned_process(command, directory, log)), log)
        for role, (process, _) in roles.items():
            commands[role]["pid"] = process.pid
        (root / "processes.json").write_text(json.dumps(commands, indent=2) + "\n")
        wait_for(*roles["proxy"], "FAILGUARD_ALPHA_BOOT_AUTHENTICATED generation=1")
        wait_for(*roles["primary"], "FAILGUARD_ALPHA_WRITER_ACQUIRED epoch=1")
        wait_for(*roles["standby"], "FAILGUARD_ALPHA_REPLICA_RECEIVER_ACTIVE epoch=1")
        genesis = root / "genesis"
        genesis.mkdir()
        env = dict(os.environ, FAILGUARD_ALPHA_OBSERVER_USER="failguard_observer", FAILGUARD_ALPHA_OBSERVER_PASSWORD=observer)
        env["FAILGUARD_ALPHA_OBSERVER_URL"] = (
            f"jdbc:mariadb://127.0.0.1:{ports['database']}/failguard_alpha"
            f"?sslMode=verify-full&fallbackToSystemTrustStore=false&serverSslCert={root / 'database' / 'ca.pem'}"
            "&connectTimeout=3000&socketTimeout=5000"
        )
        with record_result(genesis / "sql-result.json"):
            sql_snapshot(args, stream, env, genesis / "sql.tsv")
        lines = (genesis / "sql.tsv").read_text().splitlines()
        if (len(lines) != 2 or not re.fullmatch(r"owner\t1\t[0-9A-F]{32}", lines[0])
                or not re.fullmatch(r"boot\t1\t[0-9A-F]{32}", lines[1])):
            raise RuntimeError("Expected one owner, one proxy boot and no decisions in the independent SQL snapshot")
        print(f"Installed startup and genesis verified; evidence: {root}", flush=True)
        if args.client_module:
            if args.first_failover:
                transfer_and_kill(args, root, roles, ports["proxy"], stream, env)
            else:
                first_write(args, root, roles, ports["proxy"], stream, env)


def sql_snapshot(args, stream, observer_environment, output):
    run([args.java, "--class-path", str(args.connector), str(ROOT / "tools" / "alpha-sql.java"), str(stream)],
        output, env=observer_environment, errors=output.with_suffix(".stderr.log"))
    return output.read_text().splitlines()


def client_command(args, root, port, before, action):
    return ["node", str(ROOT / "tools" / "alpha-client.cjs"), str(args.client_module), str(port),
            PLAYER, before, action, str(root / "expected-item.bin")]


def verify_client(evidence, before, action, after):
    result = json.loads((evidence / "client.json").read_text())
    if (result.get("action"), result.get("initialSide"), result.get("confirmedSide")) != (action, before, after):
        raise RuntimeError(f"The independent client did not verify {action}: {evidence}")


def client_step(args, root, evidence, port, before, action, after):
    with record_result(evidence / "client-result.json"):
        run(client_command(args, root, port, before, action),
            evidence / "client.json", timeout=30, errors=evidence / "client.stderr.log")
    verify_client(evidence, before, action, after)


def first_write(args, root, roles, port, stream, observer_environment):
    wait_for(*roles["proxy"], "FAILGUARD_ALPHA_PROXY_ADMISSION")
    wait_for(*roles["primary"], "FAILGUARD_ALPHA_GAMEPLAY_ADMISSION epoch=1 writable=true")
    evidence = root / "first-write"
    evidence.mkdir()
    client_step(args, root, evidence, port, "chest", "transfer", "player")
    verify_first_write(args, root, stream, observer_environment, evidence)


def verify_first_write(args, root, stream, observer_environment, evidence):
    with record_result(evidence / "sql-result.json"):
        after = sql_snapshot(args, stream, observer_environment, evidence / "sql.tsv")
    before = (root / "genesis" / "sql.tsv").read_text().splitlines()
    decisions = [row.split("\t") for row in after if row.startswith("decision\t")]
    permits = [row.split("\t") for row in after if row.startswith("permit\t")]
    if (len(after) != 4 or len(decisions) != 1 or len(permits) != 1
            or [row for row in after if row.startswith(("owner\t", "boot\t"))] != before):
        raise RuntimeError(f"Expected one protected decision and permit under the unchanged initial owner and boot: {evidence}")
    decision, = decisions
    _, tick, parent, epoch, operation, digest_value = decision
    if int(tick) < 1 or (parent, epoch) != ("0", "1") or not re.fullmatch(r"[0-9A-F]{64}", digest_value):
        raise RuntimeError(f"Unexpected first protected decision: {evidence}")
    if permits != [["permit", operation, before[-1].split("\t")[-1]]]:
        raise RuntimeError(f"First protected decision has no permit for the initial proxy boot: {evidence}")
    print(f"Installed first protected withdrawal and SQL decision verified; evidence: {evidence}", flush=True)
    return decision


def transfer_and_kill(args, root, roles, port, stream, observer_environment):
    wait_for(*roles["proxy"], "FAILGUARD_ALPHA_PROXY_ADMISSION")
    wait_for(*roles["primary"], "FAILGUARD_ALPHA_GAMEPLAY_ADMISSION epoch=1 writable=true")
    write = root / "first-write"
    write.mkdir()
    evidence = root / "first-recovery"
    evidence.mkdir()
    with record_result(write / "client-result.json"), owned_process(
            client_command(args, root, port, "chest", "transfer") + ["hold"], root, write / "client.json",
            errors=write / "client.stderr.log") as client:
        wait_for(client, write / "client.json", '"waitingForFault":true')
        verify_client(write, "chest", "transfer", "player")
        decision = verify_first_write(args, root, stream, observer_environment, write)
        primary, _ = roles["primary"]
        if primary.poll() is not None or client.poll() is not None:
            raise RuntimeError("The initial writer and its client must both be alive at the scheduled kill")
        primary.kill()
        code = primary.wait(timeout=15)
        (evidence / "kill.json").write_text(json.dumps({"role": "primary", "pid": primary.pid, "exitCode": code}) + "\n")
        if code != -9 or client.wait(timeout=15) != 0:
            raise RuntimeError("Expected SIGKILL for the owned writer followed by the confirmed client's disconnect")
    first_recovery(args, root, roles, port, stream, observer_environment, decision, evidence)


def first_recovery(args, root, roles, port, stream, observer_environment, decision, evidence):
    _, tick, _, _, operation, digest_value = decision
    before = (root / "genesis" / "sql.tsv").read_text().splitlines()
    previous_owner, boot = [line.split("\t")[-1] for line in before]
    deadline = time.monotonic() + 120

    def verified(rows):
        fields = [line.split("\t") for line in rows]
        active = [row for row in fields if row[0] == "owner"]
        if len(active) != 1 or active[0][1] != "2" or active[0][-1] == previous_owner:
            return False
        expected = [
            active[0], ["boot", "1", boot], decision, ["permit", operation, boot],
            ["closure", "1", previous_owner, boot],
            ["readiness", "2", active[0][-1], boot, operation, tick, digest_value],
        ]
        return sorted(fields) == sorted(expected)

    with record_result(evidence / "readiness-result.json"):
        while time.monotonic() < deadline:
            if roles["standby"][0].poll() is not None or roles["proxy"][0].poll() is not None:
                raise RuntimeError("A surviving process exited before first recovery")
            rows = sql_snapshot(args, stream, observer_environment, evidence / "waiting-sql.tsv")
            if verified(rows):
                break
            time.sleep(0.5)
        else:
            raise RuntimeError(f"No exact signed replacement readiness appeared after the first kill: {evidence}")
    client_step(args, root, evidence, port, "player", "readonly", "player")
    with record_result(evidence / "sql-result.json"):
        if not verified(sql_snapshot(args, stream, observer_environment, evidence / "sql.tsv")):
            raise RuntimeError("Authority changed across the independent read-only attempt")
    print(f"Installed first failover verified the read-only checkpoint; evidence: {evidence}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--accept-minecraft-eula", action="store_true", required=True)
    parser.add_argument("--java", default="java")
    parser.add_argument("--artifact-revision", help="source revision supplied by the artifact builder")
    parser.add_argument("--client-module", type=lambda path: Path(path).resolve(),
                        help="pinned minecraft-protocol directory; request the first protected chest transfer")
    parser.add_argument("--first-failover", action="store_true", help="kill the initial owner and verify read-only recovery")
    for flag in ("paper-jar", "velocity-jar", "paper-plugin", "velocity-plugin", "maria-home", "connector", "output"):
        parser.add_argument(f"--{flag}", type=lambda path: Path(path).resolve(), required=True)
    args = parser.parse_args()
    if args.first_failover and not args.client_module:
        parser.error("--first-failover requires --client-module")
    os.umask(0o077)
    args.output.mkdir()
    with record_result(args.output / "result.json"):
        startup(args, args.output)


if __name__ == "__main__":
    main()
