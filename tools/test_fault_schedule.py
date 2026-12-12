import importlib.util
import json
from pathlib import Path
import tempfile
from types import SimpleNamespace
import unittest
from unittest.mock import patch

import fault_schedule


loader = importlib.util.spec_from_file_location("paper_fixture", Path(__file__).with_name("paper-integration.py"))
fixture = importlib.util.module_from_spec(loader)
loader.loader.exec_module(fixture)


class FaultScheduleTest(unittest.TestCase):
    def test_explicit_matrix_preserves_order_and_both_directions(self):
        schedule = fault_schedule.generate_schedule(["after-commit", "proxy-standby-crash"], None, None, 18)
        self.assertEqual(schedule["trials"], [
            {"boundary": "after-commit", "direction": "withdrawal", "delayMs": 18},
            {"boundary": "after-commit", "direction": "deposit", "delayMs": 18},
            {"boundary": "proxy-standby-crash", "direction": "withdrawal", "delayMs": 18},
            {"boundary": "proxy-standby-crash", "direction": "deposit", "delayMs": 18},
        ])

    def test_seed_and_expanded_plan_survive_round_trip(self):
        boundaries = ["after-commit", "proxy-process-stall"]
        schedule = fault_schedule.generate_schedule(boundaries, 19, 8, 40)
        self.assertEqual(schedule, fault_schedule.generate_schedule(boundaries, 19, 8, 40))
        self.assertNotEqual(schedule["trials"], fault_schedule.generate_schedule(boundaries, 20, 8, 40)["trials"])
        self.assertEqual(len(schedule["trials"]), 8)
        self.assertTrue(all(0 <= trial["delayMs"] <= 40 for trial in schedule["trials"]))
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "schedule.json"
            fault_schedule.write_schedule(path, schedule)
            self.assertEqual(fault_schedule.load_schedule(path), schedule)
            with self.assertRaises(FileExistsError):
                fault_schedule.write_schedule(path, schedule)

    def test_loader_rejects_bad_schema_unbounded_and_unsupported_trials(self):
        plan = fault_schedule.generate_schedule(["after-commit"], None, None, 0)
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "schedule.json"
            for field, value in (("delayMs", True), ("delayMs", 201), ("direction", "both"),
                                 ("boundary", "standby-disk-full"), ("boundary", "database-process-crash")):
                with self.subTest(field=field, value=value):
                    trial = {**plan["trials"][0], field: value}
                    path.write_text(json.dumps({**plan, "trials": [trial]}), encoding="utf-8")
                    with self.assertRaises(ValueError):
                        fault_schedule.load_schedule(path)
            for invalid in ({**plan, "schema": True}, {**plan, "trials": plan["trials"] * 13},
                            {**plan, "seed": -1}, {**plan, "trials": []}):
                path.write_text(json.dumps(invalid), encoding="utf-8")
                with self.assertRaises(ValueError):
                    fault_schedule.load_schedule(path)
            path.write_bytes(b" " * (16 * 1024 + 1))
            with self.assertRaises(ValueError):
                fault_schedule.load_schedule(path)

    def test_mixed_schedule_runs_each_trial_in_order_with_isolated_case_roots(self):
        plan = fault_schedule.generate_schedule(["after-commit", "proxy-standby-crash"], None, None, 0)
        plan["trials"].append(plan["trials"][0])
        args = SimpleNamespace(paper_jar=None, velocity_jar=None, fetch=False, proxy_fence=False)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            with (patch.object(fixture, "download"), patch.object(fixture.shutil, "which", return_value="java"),
                  patch.object(fixture, "run"), patch.object(fixture, "build") as build,
                  patch.object(fixture, "install_client", return_value="client"),
                  patch.object(fixture, "distributed_case") as exercise):
                fixture.run_fixtures(args, root, (), plan)
            self.assertEqual(build.call_count, 2)
            self.assertEqual([call.args[0].name for call in exercise.call_args_list],
                             [f"trial-{index:02}" for index in range(1, 6)])
            self.assertEqual([call.args[5:7] for call in exercise.call_args_list],
                             [(trial["direction"], trial["boundary"]) for trial in plan["trials"]])
            self.assertEqual([call.kwargs["velocity"] for call in exercise.call_args_list],
                             [None, None, root / "velocity.jar", root / "velocity.jar", None])

    def test_rejects_duplicate_keys_before_schema_validation_at_any_depth(self):
        trial = '{"boundary":"after-commit","direction":"deposit","delayMs":0}'
        plans = (
            (f'{{"schema":2,"schema":1,"seed":null,"trials":[{trial}]}}', "schema"),
            (f'{{"schema":1,"seed":null,"seed":7,"trials":[{trial}]}}', "seed"),
            (f'{{"schema":1,"seed":null,"trials":[],"trials":[{trial}]}}', "trials"),
            (r'{"schema":1,"seed":null,"trials":[{"boundary":"after-prepare","boundary":"after-commit",'
             r'"direction":"deposit","delayMs":0}]}', "boundary"),
            (f'{{"schema":1,"seed":null,"trials":[{trial.replace("0}", "0,\"delayMs\":0}")}]}}', "delayMs"),
            (r'{"schema":1,"seed":null,"trials":[{"boundary":"after-commit","direction":"deposit",'
             r'"\u0064irection":"withdrawal","delayMs":0}]}', "direction"),
            (f'{{"schema":1,"seed":null,"trials":[{trial}],"extra":{{"nested":[{{"key":1,"key":2}}]}}}}',
             "key"),
        )
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "schedule.json"
            for body, key in plans:
                with self.subTest(key=key):
                    path.write_text(body, encoding="utf-8")
                    with self.assertRaisesRegex(ValueError, f"Duplicate fault schedule key: {key!r}"):
                        fault_schedule.load_schedule(path)
