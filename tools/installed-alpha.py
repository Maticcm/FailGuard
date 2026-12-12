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


def run(command, log, *, cwd=None, input_bytes=None, env=None, timeout=30, private_input=False):
    with log.open("wb") as output:
        subprocess.run(command, cwd=cwd, input=input_bytes, env=env, stdout=output,
                       stderr=subprocess.DEVNULL if private_input else subprocess.STDOUT, check=True, timeout=timeout)


@contextmanager
def owned_process(command, directory, log, *, graceful=False):
    with log.open("wb") as output, subprocess.Popen(command, cwd=directory, stdin=subprocess.DEVNULL,
                                                    stdout=output, stderr=subprocess.STDOUT) as process:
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


def wait_for(process, log, *markers):
    end = time.monotonic() + 120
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
        (config / "alpha.properties").write_text(common + (
            "primary=primary\nstandby=standby\n" if role == "proxy" else
            f"replication.host=127.0.0.1\nreplication.port={ports['replication']}\n"), encoding="ascii")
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
    for role in ("primary", "standby"):
        peer_certificates[role] = identity(keytool, configs[role], "peer-tls", "EC", tls=True)
        identity(keytool, configs[role], "signing", "Ed25519")
        shutil.copyfile(proxy_certificate, configs[role] / "proxy-signing.pem")
    shutil.copyfile(peer_certificates["primary"], configs["standby"] / "peer-tls.pem")
    shutil.copyfile(peer_certificates["standby"], configs["primary"] / "peer-tls.pem")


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
    ports = {role: free_port() for role in ("database", "primary", "standby", "proxy", "replication")}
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
        roles = {}
        commands = {}
        for role in ("primary", "standby", "proxy"):
            directory = root / role
            jar = args.velocity_jar if role == "proxy" else args.paper_jar
            command = [args.java, "-Xms256m", "-Xmx1g", "-Dterminal.jline=false", "-Dterminal.ansi=false"]
            if role != "proxy":
                command.append(f"-DbundlerRepoDir={runtime}")
            command += ["-jar", str(jar)] + ([] if role == "proxy" else ["--nogui"])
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
            run([args.java, "--class-path", str(args.connector), str(ROOT / "tools" / "alpha-sql.java"), str(stream)],
                genesis / "sql.tsv", env=env)
        lines = (genesis / "sql.tsv").read_text().splitlines()
        if (len(lines) != 2 or not re.fullmatch(r"owner\t1\t[0-9A-F]{32}", lines[0])
                or not re.fullmatch(r"boot\t1\t[0-9A-F]{32}", lines[1])):
            raise RuntimeError("Expected one owner, one proxy boot and no decisions in the independent SQL snapshot")
        print(f"Installed startup and genesis verified; evidence: {root}", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--accept-minecraft-eula", action="store_true", required=True)
    parser.add_argument("--java", default="java")
    parser.add_argument("--artifact-revision", help="source revision supplied by the artifact builder")
    for flag in ("paper-jar", "velocity-jar", "paper-plugin", "velocity-plugin", "maria-home", "connector", "output"):
        parser.add_argument(f"--{flag}", type=lambda path: Path(path).resolve(), required=True)
    args = parser.parse_args()
    os.umask(0o077)
    args.output.mkdir()
    with record_result(args.output / "result.json"):
        startup(args, args.output)


if __name__ == "__main__":
    main()
