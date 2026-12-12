"""Generate or load a bounded, replayable schedule for the distributed fixture."""

import argparse
from itertools import product
import json
from pathlib import Path
import random


DIRECT = (
    "before-prepare", "before-durability", "interrupted-prepare", "before-receipt",
    "receipt-return-partition", "after-prepare", "baseline-rollback", "ambiguous-commit",
    "after-commit", "hold-count-budget", "hold-byte-budget", "hold-protocol-transition",
)
PROXY = (
    "proxy-fence", "proxy-serial-transfers", "proxy-rollback", "proxy-ambiguous",
    "proxy-stall", "proxy-process-stall", "proxy-link-partition", "proxy-database-outage",
    "shared-database-outage", "proxy-active-restart", "proxy-prefix-restart",
    "proxy-repeat-restart", "proxy-preownership-restart", "proxy-preclosure-restart",
    "proxy-unreleased-restart", "proxy-standby-crash",
)
DIRECTIONS = ("withdrawal", "deposit")
MAX_TRIALS = 24
MAX_DELAY_MS = 200
MAX_SEED = 2**64 - 1


def bounded_integer(value, minimum, maximum):
    return type(value) is int and minimum <= value <= maximum


def unique_object(pairs):
    fields = {}
    for key, value in pairs:
        if key in fields:
            raise ValueError(f"Duplicate fault schedule field: {key!r}")
        fields[key] = value
    return fields


def load_schedule(path):
    with path.open("rb") as source:
        body = source.read(16 * 1024 + 1)
    if len(body) > 16 * 1024:
        raise ValueError("Fault schedule exceeds 16 KiB")
    schedule = json.loads(body, object_pairs_hook=unique_object)
    if (not isinstance(schedule, dict) or set(schedule) != {"schema", "seed", "trials"}
            or type(schedule["schema"]) is not int or schedule["schema"] != 1
            or (schedule["seed"] is not None and not bounded_integer(schedule["seed"], 0, MAX_SEED))
            or not isinstance(schedule["trials"], list) or not 1 <= len(schedule["trials"]) <= MAX_TRIALS):
        raise ValueError("Expected schedule schema 1 with a seed or null and 1–24 ordered trials")
    for index, trial in enumerate(schedule["trials"], start=1):
        if (not isinstance(trial, dict) or set(trial) != {"boundary", "direction", "delayMs"}
                or trial["boundary"] not in DIRECT + PROXY or trial["direction"] not in DIRECTIONS
                or not bounded_integer(trial["delayMs"], 0, MAX_DELAY_MS)):
            raise ValueError(f"Invalid boundary, direction or delay in trial {index}")
    return schedule


def generate_schedule(boundaries, seed, count, max_delay_ms):
    pairs = list(product(dict.fromkeys(boundaries), DIRECTIONS))
    if seed is None:
        selected = [(boundary, direction, max_delay_ms) for boundary, direction in pairs]
        if len(selected) > MAX_TRIALS:
            raise ValueError(f"Select at most {MAX_TRIALS // len(DIRECTIONS)} deterministic boundaries")
    else:
        rng = random.Random(seed)
        selected = [(*rng.choice(pairs), rng.randint(0, max_delay_ms)) for _ in range(count)]
    return {
        "schema": 1,
        "seed": seed,
        "trials": [{"boundary": boundary, "direction": direction, "delayMs": delay}
                   for boundary, direction, delay in selected],
    }


def write_schedule(path, schedule):
    with path.open("x", encoding="utf-8") as output:
        json.dump(schedule, output, indent=2)
        output.write("\n")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--boundary", action="append", required=True, choices=DIRECT + PROXY)
    parser.add_argument("--seed", type=int)
    parser.add_argument("--count", type=int, help="randomized trial count (default: 4)")
    parser.add_argument("--delay-ms", type=int, default=0,
                        help="fixed per-direction delay; with --seed, maximum sampled delay")
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if (args.seed is not None and not bounded_integer(args.seed, 0, MAX_SEED)
            or args.count is not None and (args.seed is None or not bounded_integer(args.count, 1, MAX_TRIALS))
            or not bounded_integer(args.delay_ms, 0, MAX_DELAY_MS)):
        parser.error("Use a uint64 seed, 1–24 randomized trials and 0–200 ms delay")
    try:
        schedule = generate_schedule(args.boundary, args.seed, args.count or 4, args.delay_ms)
        write_schedule(args.output, schedule)
    except (OSError, ValueError) as failure:
        parser.error(str(failure))


if __name__ == "__main__":
    main()
