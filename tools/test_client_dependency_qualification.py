import importlib.util
from pathlib import Path
import unittest


spec = importlib.util.spec_from_file_location(
    "client_dependency_qualification", Path(__file__).with_name("qualify-client-dependencies.py"))
qualification = importlib.util.module_from_spec(spec)
spec.loader.exec_module(qualification)


class ClientDependencyQualificationTest(unittest.TestCase):
    def test_distinguishes_advisories_from_failed_or_incomplete_scans(self):
        cases = [
            (0, {"metadata": {"vulnerabilities": {"total": 0}}}, "clean"),
            (1, {"metadata": {"vulnerabilities": {"total": 5}}}, "findings"),
            (1, {"error": {"code": "E503"}}, "tool-error"),
            (1, {"metadata": {"vulnerabilities": {"total": 0}}}, "tool-error"),
            (0, {"metadata": {"vulnerabilities": {"total": 5}}}, "tool-error"),
            (0, {}, "tool-error"),
            (None, {}, "tool-error"),
        ]
        for exit_code, report, expected in cases:
            with self.subTest(exit_code=exit_code, report=report):
                self.assertEqual(qualification.audit_status(exit_code, report), expected)

    def test_sbom_requires_exact_root_and_locked_component_multiset(self):
        root = {"name": "fixture", "version": "0.0.0"}
        package = {"name": "@fixture/codec", "version": "1.2.3"}
        lock = {**root, "packages": {"": root, "node_modules/@fixture/codec": {"version": "1.2.3"},
                                    "node_modules/outer/node_modules/@fixture/codec": {"version": "1.2.3"}}}
        sbom = {"bomFormat": "CycloneDX", "metadata": {"component": root}, "components": [package, package]}
        self.assertTrue(qualification.sbom_matches_lock(sbom, lock))
        self.assertFalse(qualification.sbom_matches_lock({**sbom, "components": [package]}, lock))
        self.assertFalse(qualification.sbom_matches_lock(
            {**sbom, "components": [package, {**package, "version": "4.5.6"}]}, lock))
        self.assertFalse(qualification.sbom_matches_lock(
            {**sbom, "metadata": {"component": {**root, "name": "another-fixture"}}}, lock))
