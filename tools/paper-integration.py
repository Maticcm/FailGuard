"""Run connected Paper fixtures with pinned runtime and test-client dependencies."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tarfile
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
PAPER_DIGEST = "2279e4e07120679c8847eee24565b37494b8189b7fd9f33767a3757f2f041364"
PAPER_URL = f"https://fill-data.papermc.io/v1/objects/{PAPER_DIGEST}/paper-26.3-273.jar"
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
    run(["curl", "--fail", "--silent", "--show-error", "--location", "--max-time", "120",
         "--user-agent", "FailGuard integration (github.com/Maticcm/FailGuard)",
         "--output", str(file), url], file.parent, 130, file.with_suffix(".download.log"))
    verify(file, digest)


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


def wait_for_start(process, server_log):
    deadline = time.monotonic() + 120
    while time.monotonic() < deadline:
        output = server_log.read_text(encoding="utf-8", errors="replace")
        if process.poll() is not None or "Error occurred while enabling FailGuardNativeTransferProbe" in output:
            raise RuntimeError(f"Paper failed to start. See {server_log}")
        if "Done (" in output and "FailGuard Paper loaded." in output:
            return
        time.sleep(0.25)
    raise RuntimeError(f"Paper startup timed out. See {server_log}")


def exercise(root, java, paper, runtime, client, direction):
    work = root / direction
    plugins = work / "plugins"
    plugins.mkdir(parents=True)
    for project, artifact in (("paper", "FailGuard-Paper"), ("testing", "FailGuard-NativeTransferProbe")):
        jar, = (ROOT / f"failguard-{project}" / "build" / "libs").glob(f"{artifact}-*.jar")
        shutil.copyfile(jar, plugins / jar.name)
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    (work / "eula.txt").write_text("eula=true\n", encoding="ascii")
    (work / "server.properties").write_text(
        f"server-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nenforce-secure-profile=false\n"
        "white-list=true\nview-distance=3\nsimulation-distance=3\nlevel-type=minecraft:flat\nlevel-seed=9150\n",
        encoding="ascii")
    (work / "whitelist.json").write_text(json.dumps([
        {"uuid": "c71e422e-8688-3b05-a59b-6ca59170a5e9", "name": "FailGuardProbe"}
    ]), encoding="ascii")
    server_log = work / "paper.log"
    command = [java, "-Xms256m", "-Xmx1g", f"-DbundlerRepoDir={runtime}",
               "-Dfailguard.fixture.mode=connected",
               f"-Dfailguard.fixture.deposit={str(direction == 'deposit').lower()}",
               "-jar", str(paper), "--nogui"]
    with server_log.open("wb") as output, subprocess.Popen(
            command, cwd=work, stdin=subprocess.DEVNULL, stdout=output, stderr=subprocess.STDOUT) as paper_process:
        try:
            wait_for_start(paper_process, server_log)
            client_log = work / "client.log"
            run(["node", str(ROOT / "tools" / "connected-transfer-client.cjs"), str(client), str(port),
                 direction], work, 35, client_log)
            if "FAILGUARD_CONNECTED_PASS" not in server_log.read_text(encoding="utf-8", errors="replace"):
                raise RuntimeError(f"Server oracle did not pass. See {server_log}")
            print(client_log.read_text(encoding="utf-8").strip(), flush=True)
        finally:
            paper_process.kill()
            paper_process.wait(timeout=15)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--accept-minecraft-eula", action="store_true", required=True)
    parser.add_argument("--paper-jar", type=Path)
    parser.add_argument("--output", type=Path, default=ROOT / "build" / "integration")
    args = parser.parse_args()
    args.output.mkdir(parents=True, exist_ok=True)
    root = Path(tempfile.mkdtemp(prefix="paper-", dir=args.output.resolve()))
    print(f"Fixture logs: {root}", flush=True)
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
    wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    run([str(wrapper), "--no-daemon", ":failguard-paper:jar", ":failguard-testing:nativeProbeJar",
         f"-PnativePaperHome={runtime}", "--warning-mode", "fail"], ROOT, 240, root / "gradle.log")
    client = install_client(root / "client")
    for direction in ("withdrawal", "deposit"):
        exercise(root, java, paper, runtime, client, direction)


if __name__ == "__main__":
    main()
