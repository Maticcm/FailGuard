import json
from pathlib import Path
import subprocess
import sys
import tempfile
import time
import unittest

from fixture_result import record_result


class FixtureResultTest(unittest.TestCase):
    def test_persists_running_and_terminal_states(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "result.json"
            with record_result(path):
                state = json.loads(path.read_text(encoding="utf-8"))
                self.assertEqual(state["state"], "running")
                self.assertIsNone(state["exitCode"])
            state = json.loads(path.read_text(encoding="utf-8"))
            self.assertEqual((state["state"], state["exitCode"]), ("finished", 0))
            self.assertIsNotNone(state["finishedAt"])

    def test_command_exit_code_survives_without_console_output(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "result.json"
            result = subprocess.run(
                [sys.executable, str(Path(__file__).with_name("fixture_result.py")), "--result", str(path),
                 "--", sys.executable, "-c", "raise SystemExit(37)"],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)
            self.assertEqual(result.returncode, 37)
            self.assertEqual(json.loads(path.read_text(encoding="utf-8"))["exitCode"], 37)

    def test_abrupt_runner_exit_leaves_the_result_unknown(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "result.json"
            script = ("from fixture_result import record_result\n"
                      "import os, sys\nfrom pathlib import Path\n"
                      "with record_result(Path(sys.argv[1])):\n    os._exit(9)\n")
            result = subprocess.run([sys.executable, "-c", script, str(path)],
                                    cwd=Path(__file__).parent, check=False)
            self.assertEqual(result.returncode, 9)
            state = json.loads(path.read_text(encoding="utf-8"))
            self.assertEqual(state["state"], "running")
            self.assertIsNone(state["exitCode"])

    def test_detached_supervisor_records_exit_after_launcher_returns(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "result.json"
            subprocess.run(
                [sys.executable, str(Path(__file__).with_name("fixture_result.py")), "--detach", "--result",
                 str(path), "--", sys.executable, "-c",
                 "import time; time.sleep(0.25); print('durable child log'); raise SystemExit(19)"],
                stdout=subprocess.DEVNULL, check=True)
            deadline = time.monotonic() + 10
            while time.monotonic() < deadline:
                if path.exists():
                    state = json.loads(path.read_text(encoding="utf-8"))
                    if state["state"] == "finished":
                        self.assertEqual(state["exitCode"], 19)
                        self.assertIn("durable child log", path.with_name(path.name + ".log").read_text(encoding="utf-8"))
                        return
                time.sleep(0.05)
            self.fail("Detached supervisor did not record the child outcome")
