"""Validate the public roadmap and regenerate its two checked-in progress blocks."""

import argparse
from collections import Counter
from pathlib import Path
import re
import sys


ROOT = Path(__file__).resolve().parents[1]
START = "<!-- roadmap-progress:start -->"
END = "<!-- roadmap-progress:end -->"
STATUSES = ("[x]", "[ ]", "🟡", "🧪", "🔴")
FIELDS = (
    "Current development phase", "Current engineering milestone",
    "Latest verified test results", "Known blockers", "Production readiness",
)
HEADING = re.compile(r"^## (.+)$", re.MULTILINE)
ROW = re.compile(r"^\| ([A-Z]+-\d{2,}) \| (.*?) \| ([^|]+) \| ([^|]+) \|$")
LINK = re.compile(r"\[[^\]]+\]\(([^)]+)\)")


def parse(text, root):
    headings = list(HEADING.finditer(text))
    metadata = {}
    groups = {}
    ids = set()
    prefixes = set()
    for index, heading in enumerate(headings):
        title = heading.group(1)
        end = headings[index + 1].start() if index + 1 < len(headings) else len(text)
        block = text[heading.end():end].strip()
        if title == "Current verification":
            if metadata:
                raise ValueError("Duplicate Current verification section")
            entries = re.findall(r"^- \*\*(.+?)\*\*: (.+)$", block, re.MULTILINE)
            metadata = dict(entries)
            if tuple(metadata) != FIELDS or len(entries) != len(FIELDS):
                raise ValueError("Current verification must list each required metadata field in order")
            continue
        if title in groups:
            raise ValueError(f"Duplicate category: {title}")
        lines = block.splitlines()
        if lines[:2] != ["| ID | Status | Requirement | Evidence or remaining work |",
                         "| --- | --- | --- | --- |"] or len(lines) < 3:
            raise ValueError(f"{title} needs a nonempty requirement table")
        counts = Counter()
        category_prefix = None
        for line in lines[2:]:
            row = ROW.fullmatch(line)
            if row is None:
                raise ValueError(f"Invalid requirement row in {title}: {line}")
            identifier, status, requirement, evidence = row.groups()
            if identifier in ids or status not in STATUSES or not requirement.strip() or not evidence.strip():
                raise ValueError(f"Duplicate ID, invalid status or empty requirement/evidence: {identifier}")
            ids.add(identifier)
            prefix = identifier.split("-")[0]
            category_prefix = category_prefix or prefix
            if category_prefix != prefix:
                raise ValueError(f"{identifier} has another category's prefix")
            if status == "[x]":
                paths = [link.split("#", 1)[0] for link in LINK.findall(evidence)]
                if not any(path and (root / path).resolve().is_relative_to(root)
                           and (root / path).is_file() for path in paths):
                    raise ValueError(f"{identifier} needs a repository evidence link")
            counts[status] += 1
        if category_prefix in prefixes:
            raise ValueError(f"Shared category prefix: {category_prefix}")
        prefixes.add(category_prefix)
        groups[title] = counts
    if not metadata or not groups:
        raise ValueError("Roadmap requires current verification metadata and development categories")
    return metadata, groups


def progress(counts):
    total = sum(counts.values())
    return f"{100 * counts['[x]'] / total:.1f}%"


def render(metadata, groups):
    total = sum(groups.values(), Counter())
    done = total["[x]"]
    count = sum(total.values())
    filled = 20 * done // count
    bar = "█" * filled + "░" * (20 - filled)
    summary = (
        f"**Overall implementation progress** · `{bar}` **{progress(total)}**\n\n"
        f"**{done}/{count}** verified requirements · **{total['🟡']}** partial · "
        f"**{total['🧪']}** experimental · **{total['🔴']}** blocked · **{total['[ ]']}** not implemented"
    )
    table = [
        "| Category | Verified | Progress | 🟡 | 🧪 | 🔴 | Open |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for name, counts in groups.items():
        statuses = " | ".join(str(counts[status]) for status in ("🟡", "🧪", "🔴", "[ ]"))
        table.append(f"| {name} | {counts['[x]']}/{sum(counts.values())} | {progress(counts)} | {statuses} |")
    # Use absolute repository-relative paths in the source metadata so both root documents work.
    fields = "\n".join(f"- **{label}** · {value}" for label, value in metadata.items())
    readme = f"{summary}\n\n{fields}\n\n[View the complete Development Roadmap](ROADMAP.md)"
    return readme, summary + "\n\n" + "\n".join(table)


def replace(text, content, path):
    if text.count(START) != 1 or text.count(END) != 1:
        raise ValueError(f"{path.name} requires exactly one progress block")
    before, remainder = text.split(START)
    if END not in remainder:
        raise ValueError(f"Reversed progress markers in {path.name}")
    _, after = remainder.split(END)
    return f"{before}{START}\n{content}\n{END}{after}"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="fail if checked-in stats are stale")
    args = parser.parse_args()
    roadmap = ROOT / "ROADMAP.md"
    readme = ROOT / "README.md"
    try:
        source = roadmap.read_text(encoding="utf-8")
        metadata, groups = parse(source, ROOT)
        readme_progress, roadmap_progress = render(metadata, groups)
        stale = []
        for path, current, expected in (
            (readme, readme.read_text(encoding="utf-8"), readme_progress),
            (roadmap, source, roadmap_progress),
        ):
            updated = replace(current, expected, path)
            if updated != current:
                if args.check:
                    stale.append(path.name)
                else:
                    path.write_text(updated, encoding="utf-8", newline="\n")
        if stale:
            raise ValueError(f"Stale progress in {', '.join(stale)}. Run python tools/roadmap.py.")
    except (OSError, ValueError) as error:
        print(f"Roadmap validation failed: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
