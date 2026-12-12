"""Generate advisory and CycloneDX evidence for the test-only connected client."""

import argparse
from collections import Counter
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile

from fixture_result import record_result


CLIENT = Path(__file__).resolve().parent / "connected-client"


def npm_report(args, output, client):
    npm = "npm.cmd" if os.name == "nt" else "npm"
    with output.open("wb") as stdout, output.with_suffix(".stderr.log").open("wb") as stderr:
        try:
            result = subprocess.run([npm, *args], cwd=client, stdin=subprocess.DEVNULL,
                                    stdout=stdout, stderr=stderr, timeout=120, check=False)
        except (OSError, subprocess.TimeoutExpired) as failure:
            stderr.write(f"{type(failure).__name__}: {failure}\n".encode())
            return None, {}
    try:
        document = json.loads(output.read_text(encoding="utf-8"))
    except (ValueError, UnicodeError):
        document = {}
    return result.returncode, document if isinstance(document, dict) else {}


def audit_status(exit_code, report):
    metadata = report.get("metadata")
    counts = metadata.get("vulnerabilities") if isinstance(metadata, dict) else None
    total = counts.get("total") if isinstance(counts, dict) else None
    if "error" in report or type(total) is not int or total < 0:
        return "tool-error"
    if exit_code == 0 and total == 0:
        return "clean"
    if exit_code == 1 and total > 0:
        return "findings"
    return "tool-error"


def sbom_matches_lock(sbom, lock):
    root = sbom.get("metadata", {}).get("component", {})
    components = sbom.get("components")
    if (sbom.get("bomFormat") != "CycloneDX" or not isinstance(components, list) or not components
            or (root.get("name"), root.get("version")) != (lock["name"], lock["version"])):
        return False
    expected = Counter((entry.get("name", path.rsplit("node_modules/", 1)[-1]), entry["version"])
                       for path, entry in lock["packages"].items() if path)
    observed = Counter((entry["name"], entry["version"]) for entry in components)
    return expected == observed


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="new directory for qualification evidence")
    args = parser.parse_args()
    output = args.output.resolve()
    output.mkdir(parents=True, exist_ok=False)
    with record_result(output / "result.json"):
        lock = (CLIENT / "package-lock.json").read_bytes()
        with tempfile.TemporaryDirectory(prefix="client-input-", dir=output) as directory:
            # npm uses the project directory name for the CycloneDX root component.
            snapshot = Path(directory) / "failguard-connected-client"
            snapshot.mkdir()
            (snapshot / "package.json").write_bytes((CLIENT / "package.json").read_bytes())
            (snapshot / "package-lock.json").write_bytes(lock)
            sbom_code, sbom = npm_report(
                ["sbom", "--package-lock-only", "--ignore-scripts", "--sbom-format", "cyclonedx"],
                output / "client.cdx.json", snapshot)
            audit_code, audit = npm_report(
                ["audit", "--package-lock-only", "--ignore-scripts", "--audit-level=info", "--json"],
                output / "npm-audit.json", snapshot)
        status = audit_status(audit_code, audit)
        try:
            sbom_verified = sbom_code == 0 and sbom_matches_lock(sbom, json.loads(lock))
        except (AttributeError, KeyError, TypeError, ValueError):
            sbom_verified = False
        summary = {
            "schema": 1,
            "scope": "test-only connected client",
            "packageLockSha256": hashlib.sha256(lock).hexdigest(),
            "audit": {"status": status, "exitCode": audit_code},
            "sbom": {"valid": sbom_verified, "exitCode": sbom_code,
                     "components": len(sbom["components"]) if sbom_verified else None},
        }
        (output / "summary.json").write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
        print(f"Client dependency evidence: {output}")
        if not sbom_verified or status == "tool-error":
            raise SystemExit(2)
        if status == "findings":
            raise SystemExit(1)


if __name__ == "__main__":
    main()
