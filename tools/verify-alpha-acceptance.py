"""Verify the single-chest alpha's independent SQL and client evidence."""

import argparse
from collections import defaultdict
import json
from pathlib import Path
import re


PHASES = ("genesis", "first-write", "first-recovery", "second-write", "second-recovery")
CLIENT_STEPS = {
    "first-write": ("transfer", "chest", "player"),
    "first-recovery": ("readonly", "player", "player"),
    "second-write": ("transfer", "player", "chest"),
    "second-recovery": ("observe", "chest", "chest"),
}
SQL_FIELDS = {
    "owner": (int, 32),
    "decision": (int, int, int, 32, 64),
    "boot": (int, 32),
    "permit": (32, 32),
    "closure": (int, 32, 32),
    "readiness": (int, 32, 32, 32, int, 64),
}


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def read_sql(path):
    rows = defaultdict(list)
    for line in path.read_text(encoding="utf-8").splitlines():
        kind, *fields = line.split("\t")
        require(kind in SQL_FIELDS and len(fields) == len(SQL_FIELDS[kind]), f"Invalid SQL row in {path.name}")
        values = []
        for field, converter in zip(fields, SQL_FIELDS[kind]):
            if converter is int:
                values.append(int(field))
            else:
                require(re.fullmatch(rf"[0-9a-fA-F]{{{converter}}}", field), f"Invalid SQL identity in {path.name}")
                values.append(field.lower())
        rows[kind].append(tuple(values))
    return rows


def require_finished(path):
    terminal = json.loads(path.read_text(encoding="utf-8"))
    require(terminal.get("state") == "finished" and type(terminal.get("exitCode")) is int
            and terminal["exitCode"] == 0, f"{path.name} did not finish successfully in {path.parent.name}")


def verify(evidence):
    owners = {}
    boot = None
    decisions = []
    for phase, epoch, count in zip(PHASES, (1, 1, 2, 2, 3), (0, 1, 1, 2, 2)):
        stage = evidence / phase
        require_finished(stage / "sql-result.json")
        rows = read_sql(stage / "sql.tsv")
        require(len(rows["owner"]) == 1 and rows["owner"][0][0] == epoch, f"Wrong owner epoch at {phase}")
        session = rows["owner"][0][1]
        if epoch not in owners:
            require(session not in owners.values(), f"Reused owner session at {phase}")
            owners[epoch] = session
        require(owners[epoch] == session, f"Owner unexpectedly changed at {phase}")
        require(len(rows["boot"]) == 1 and rows["boot"][0][0] == 1, f"Expected one live proxy boot at {phase}")
        boot = boot or rows["boot"][0][1]
        require(rows["boot"] == [(1, boot)], f"Unexpected proxy restart at {phase}")

        require(len(rows["decision"]) == count, f"Unexpected committed decision count at {phase}")
        require(rows["decision"][:len(decisions)] == decisions, f"Committed lineage changed at {phase}")
        decisions = rows["decision"]
        parent = 0
        for origin, (tick, predecessor, decision_epoch, operation, _) in enumerate(decisions, start=1):
            require(decision_epoch == origin and predecessor == parent and tick > parent,
                    f"Unexpected committed lineage at {phase}")
            parent = tick
        require(len({operation for _, _, _, operation, _ in decisions}) == count, f"Repeated operation at {phase}")
        expected_permits = sorted((operation, boot) for _, _, _, operation, _ in decisions)
        require(sorted(rows["permit"]) == expected_permits, f"Unexpected release permits at {phase}")
        require(rows["closure"] == [(old, owners[old], boot) for old in range(1, epoch)],
                f"Missing or mismatched old-route closure at {phase}")
        if phase in ("first-recovery", "second-recovery"):
            tick, _, _, operation, digest = decisions[-1]
            require([row for row in rows["readiness"] if row[0] == epoch]
                    == [(epoch, session, boot, operation, tick, digest)], f"Wrong recovered readiness at {phase}")
        if phase in CLIENT_STEPS:
            client = json.loads((stage / "client.json").read_text(encoding="utf-8"))
            require_finished(stage / "client-result.json")
            require(tuple(client.get(field) for field in ("action", "initialSide", "confirmedSide"))
                    == CLIENT_STEPS[phase] and client.get("schema") == 1, f"Wrong client projection at {phase}")
            if phase == "first-recovery":
                require(client.get("holdWindowMs") == 2000, "Missing read-only write attempt evidence")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("evidence", type=Path)
    args = parser.parse_args()
    try:
        verify(args.evidence)
    except (OSError, ValueError, TypeError) as failure:
        parser.exit(1, f"Alpha acceptance failed: {failure}\n")
    print("Verified two fenced decisions, two ownership transfers, and four client projections.")


if __name__ == "__main__":
    main()
