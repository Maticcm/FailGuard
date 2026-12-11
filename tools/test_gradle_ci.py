from pathlib import Path
from subprocess import CompletedProcess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from gradle_ci import build


class GradleRetryTest(unittest.TestCase):
    def test_retries_rate_limit_then_stops_on_compiler_failure(self):
        requests = iter([
            b"Could not GET 'https://repo.maven.apache.org/maven2/example.pom'. Received status code 429\n",
            b"Compiler failed: cannot find symbol\n",
        ])

        def gradle(*args, stdout, **kwargs):
            stdout.write(next(requests))
            return CompletedProcess(args, 1)

        with TemporaryDirectory() as directory:
            log = Path(directory) / "build.log"
            with patch("gradle_ci.subprocess.run", side_effect=gradle) as command, patch("gradle_ci.time.sleep") as delay:
                with self.assertRaises(RuntimeError):
                    build(["test"], log)
            self.assertEqual(command.call_count, 2)
            self.assertEqual(delay.call_count, 1)
            self.assertIn("Compiler failed", log.read_text(encoding="utf-8"))
