import importlib.util
from pathlib import Path
import tempfile
import unittest
from uuid import UUID


loader = importlib.util.spec_from_file_location("paper_fixture", Path(__file__).with_name("paper-integration.py"))
fixture = importlib.util.module_from_spec(loader)
loader.loader.exec_module(fixture)


class SerialPrepareEvidenceTest(unittest.TestCase):
    def test_requires_exact_fixture_operations_and_matching_durable_digests(self):
        operations = (UUID(int=1), UUID(int=2))
        digests = ["ab" * 32, "cd" * 32]
        with tempfile.TemporaryDirectory() as directory:
            primary = Path(directory) / "primary.log"
            standby = Path(directory) / "standby.log"
            offered = [f"[log] M6_SERIAL_PREPARE_INPUT sequence={sequence} operation={operation} digest={digest}\n"
                       for sequence, (operation, digest) in enumerate(zip(operations, digests), start=1)]
            durable = [line.replace("_INPUT", "_DURABLE") for line in offered]
            primary.write_text("".join(offered), encoding="utf-8")
            standby.write_text("".join(durable), encoding="utf-8")
            self.assertEqual(fixture.verify_serial_prepares(primary, standby, operations), digests)
            for bad_standby in (durable[:1], durable * 2, list(reversed(durable)),
                                [durable[0], durable[1].replace(digests[1], "ef" * 32)]):
                standby.write_text("".join(bad_standby), encoding="utf-8")
                with self.assertRaises(RuntimeError):
                    fixture.verify_serial_prepares(primary, standby, operations)
            foreign = "".join(offered).replace(str(operations[1]), str(UUID(int=3)))
            primary.write_text(foreign, encoding="utf-8")
            standby.write_text(foreign.replace("_INPUT", "_DURABLE"), encoding="utf-8")
            with self.assertRaisesRegex(RuntimeError, "differs from fixture operation 2"):
                fixture.verify_serial_prepares(primary, standby, operations)
