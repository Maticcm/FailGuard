"""Run a fixture build and retry known transient dependency download responses."""

import argparse
import os
from pathlib import Path
import random
import re
import subprocess
import time
from fixture_result import record_result

ROOT = Path(__file__).resolve().parents[1]
PAPER_GATEWAY_ERROR = re.compile(r"https://repo\.papermc\.io/.*Received status code 50[234]")
MAVEN_RATE_LIMIT = re.compile(r"https://repo\.maven\.apache\.org/maven2/.*Received status code 429\b")


def build(tasks, log, timeout=240):
    wrapper = ROOT / ("gradlew.bat" if os.name == "nt" else "gradlew")
    log.parent.mkdir(parents=True, exist_ok=True)
    for attempt in range(1, 4):
        with log.open("ab") as output:
            start = output.tell()
            result = subprocess.run([str(wrapper), "--no-daemon", *tasks], cwd=ROOT, stdin=subprocess.DEVNULL,
                                    stdout=output, stderr=subprocess.STDOUT, timeout=timeout)
        with log.open("rb") as evidence_log:
            evidence_log.seek(start)
            evidence = evidence_log.read().decode("utf-8", errors="replace")
        if result.returncode == 0:
            return
        tail = evidence.splitlines()[-80:]
        rate_limited = any(MAVEN_RATE_LIMIT.search(line) for line in tail)
        gateway_error = any(PAPER_GATEWAY_ERROR.search(line) for line in tail)
        if attempt == 3 or not (rate_limited or gateway_error):
            raise RuntimeError(f"Gradle exited with {result.returncode}. See {log}")
        reason = "Maven Central rate limit" if rate_limited else "Paper Maven gateway error"
        print(f"{reason}. Retrying Gradle ({attempt + 1}/3).", flush=True)
        time.sleep(15 * attempt + random.uniform(0, 5) if rate_limited else 5 * attempt)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--log", type=Path, required=True)
    parser.add_argument("tasks", nargs="+")
    args = parser.parse_args()
    try:
        with record_result(args.log.with_suffix(".result.json")):
            build(args.tasks, args.log)
    finally:
        if args.log.exists():
            print(args.log.read_text(encoding="utf-8", errors="replace"))


if __name__ == "__main__":
    main()
