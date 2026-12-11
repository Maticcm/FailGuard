"""Persist fixture command outcomes independently of the invoking terminal."""

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile


@contextmanager
def record_result(path):
    started = datetime.now(timezone.utc).isoformat()

    def write(state, code):
        body = {"schema": 1, "state": state, "exitCode": code, "startedAt": started,
                "finishedAt": datetime.now(timezone.utc).isoformat() if state == "finished" else None}
        path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as handle:
            handle.write(json.dumps(body) + "\n")
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(handle.name, path)

    write("running", None)
    try:
        yield
    except BaseException as failure:
        if isinstance(failure, SystemExit) and (failure.code is None or isinstance(failure.code, int)):
            code = failure.code or 0
        else:
            code = 130 if isinstance(failure, KeyboardInterrupt) else 1
        write("finished", code)
        raise
    else:
        write("finished", 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--result", required=True, type=Path)
    parser.add_argument("--detach", action="store_true", help="run under an independent supervisor and save a sibling log")
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    command = args.command[1:] if args.command[:1] == ["--"] else args.command
    if not command:
        parser.error("a command is required")
    if args.detach:
        result = args.result.resolve()
        if result.exists():
            parser.error("--detach requires a fresh result path")
        result.parent.mkdir(parents=True, exist_ok=True)
        supervisor = [sys.executable, str(Path(__file__).resolve()), "--result", str(result), "--", *command]
        options = ({"creationflags": subprocess.DETACHED_PROCESS | subprocess.CREATE_NEW_PROCESS_GROUP}
                   if os.name == "nt" else {"start_new_session": True})
        log = result.with_name(result.name + ".log")
        with log.open("xb") as output:
            process = subprocess.Popen(supervisor, stdin=subprocess.DEVNULL, stdout=output,
                                       stderr=subprocess.STDOUT, **options)
        print(f"Fixture supervisor PID {process.pid}. Result: {result}")
        return
    with record_result(args.result):
        code = subprocess.run(command, stdin=sys.stdin, stdout=sys.stdout, stderr=sys.stderr,
                              check=False).returncode
        raise SystemExit(code if code >= 0 else 128 - code)


if __name__ == "__main__":
    main()
