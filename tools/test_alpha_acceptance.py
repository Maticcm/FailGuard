import importlib.util
import json
from pathlib import Path
import tempfile
import unittest


loader = importlib.util.spec_from_file_location("alpha_acceptance", Path(__file__).with_name("verify-alpha-acceptance.py"))
alpha = importlib.util.module_from_spec(loader)
loader.loader.exec_module(alpha)


class AlphaAcceptanceTest(unittest.TestCase):
    def test_requires_two_stable_commits_owned_by_different_sessions(self):
        boot = "a" * 32
        owners = ["b" * 32, "c" * 32, "d" * 32]
        operations = ["e" * 32, "f" * 32]
        digests = ["0" * 64, "1" * 64]
        with tempfile.TemporaryDirectory() as directory:
            evidence = Path(directory)
            (evidence / "processes.json").write_text('{"primary":{"pid":123},"standby":{"pid":456}}', encoding="utf-8")
            for phase, epoch, count in zip(alpha.PHASES, (1, 1, 2, 2, 3), (0, 1, 1, 2, 2)):
                stage = evidence / phase
                stage.mkdir()
                rows = [("owner", epoch, owners[epoch - 1]), ("boot", 1, boot)]
                for index in range(count):
                    rows += [
                        ("decision", index + 1, index, index + 1, operations[index], digests[index]),
                        ("permit", operations[index], boot),
                    ]
                for index in range(epoch - 1):
                    rows.append(("closure", index + 1, owners[index], boot))
                if phase in ("first-recovery", "second-recovery"):
                    rows.append(("readiness", epoch, owners[epoch - 1], boot, operations[count - 1],
                                 count, digests[count - 1]))
                    kill = {"role": "primary", "pid": 123} if phase == "first-recovery" else {"role": "standby", "pid": 456}
                    (stage / "kill.json").write_text(json.dumps({**kill, "exitCode": -9}), encoding="utf-8")
                if phase == "second-write":
                    rebuilt = {"owner": owners[1], "epoch": 2, "replica": "3" * 32,
                               "custody": "4" * 32, "attempt": "5" * 32}
                    (stage / "replica.json").write_text(json.dumps({
                        **rebuilt, "headTick": 1, "headOperation": operations[0], "headDigest": digests[0],
                        "deployment": "6" * 64, "memberSet": "7" * 64,
                    }), encoding="utf-8")
                    (stage / "receipt.json").write_text(json.dumps({
                        **rebuilt, "tick": 2, "operation": operations[1], "digest": digests[1],
                    }), encoding="utf-8")
                (stage / "sql.tsv").write_text(
                    "".join("\t".join(map(str, row)) + "\n" for row in rows), encoding="utf-8")
                (stage / "sql-result.json").write_text('{"state":"finished","exitCode":0}', encoding="utf-8")
                if phase in alpha.CLIENT_STEPS:
                    action, initial, confirmed = alpha.CLIENT_STEPS[phase]
                    (stage / "client.json").write_text(json.dumps({
                        "schema": 1, "action": action, "initialSide": initial, "confirmedSide": confirmed,
                        "holdWindowMs": 2000,
                    }), encoding="utf-8")
                    (stage / "client-result.json").write_text(
                        '{"state":"finished","exitCode":0}', encoding="utf-8")
            alpha.verify(evidence)
            cases = (
                ("second-recovery/sql.tsv", lambda body: body.replace(digests[0], "2" * 64), "lineage changed"),
                ("second-write/sql.tsv", lambda body: body.replace(f"owner\t2\t{owners[1]}",
                                                                   f"owner\t2\t{owners[0]}"), "Owner unexpectedly"),
                ("first-recovery/client-result.json", lambda _: '{"state":"running","exitCode":null}', "did not finish"),
                ("second-recovery/client.json", lambda body: body.replace('"confirmedSide": "chest"',
                                                                         '"confirmedSide": "player"'), "Wrong client"),
                ("second-recovery/kill.json", lambda body: body.replace("456", "123"), "Missing owned JVM termination"),
                ("second-write/receipt.json", lambda body: body.replace("5" * 32, "8" * 32), "different attempt"),
            )
            for file, mutate, reason in cases:
                with self.subTest(file=file):
                    path = evidence / file
                    good = path.read_text(encoding="utf-8")
                    path.write_text(mutate(good), encoding="utf-8")
                    with self.assertRaisesRegex(ValueError, reason):
                        alpha.verify(evidence)
                    path.write_text(good, encoding="utf-8")
