import hashlib
import importlib.util
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


loader = importlib.util.spec_from_file_location("paper_fixture", Path(__file__).with_name("paper-integration.py"))
fixture = importlib.util.module_from_spec(loader)
loader.loader.exec_module(fixture)
PAYLOAD = b"pinned fixture bytes"
DIGEST = hashlib.sha256(PAYLOAD).hexdigest()


class FixtureDownloadCacheTest(unittest.TestCase):
    def test_verified_hit_skips_fetch_and_uses_private_copy(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cache = root / "cache"
            first = root / "first.jar"
            second = root / "second.jar"
            with (patch.dict(os.environ, {"FAILGUARD_TEST_DOWNLOAD_CACHE": str(cache)}),
                  patch.object(fixture, "run", side_effect=lambda *args: first.write_bytes(PAYLOAD)) as fetch):
                fixture.download("unused", first, DIGEST)
                first.write_bytes(b"fixture modified")
                fixture.download("unused", second, DIGEST)
            fetch.assert_called_once()
            self.assertEqual(second.read_bytes(), PAYLOAD)
            self.assertEqual((cache / DIGEST).read_bytes(), PAYLOAD)
            self.assertEqual(list(cache.iterdir()), [cache / DIGEST])

    def test_rejects_wrong_download_without_publishing(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cache = root / "cache"
            jar = root / "paper.jar"
            with (patch.dict(os.environ, {"FAILGUARD_TEST_DOWNLOAD_CACHE": str(cache)}),
                  patch.object(fixture, "run", side_effect=lambda *args: jar.write_bytes(b"wrong"))):
                with self.assertRaisesRegex(RuntimeError, "Checksum mismatch"):
                    fixture.download("unused", jar, DIGEST)
            self.assertFalse((cache / DIGEST).exists())

    def test_accepts_identical_concurrent_cache_publication(self):
        def publish_first(staged, destination):
            self.assertEqual(staged.read_bytes(), PAYLOAD)
            destination.write_bytes(PAYLOAD)
            raise FileExistsError(destination)

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cache = root / "cache"
            jar = root / "paper.jar"
            with (patch.dict(os.environ, {"FAILGUARD_TEST_DOWNLOAD_CACHE": str(cache)}),
                  patch.object(fixture, "run", side_effect=lambda *args: jar.write_bytes(PAYLOAD)),
                  patch.object(fixture.os, "link", side_effect=publish_first)):
                fixture.download("unused", jar, DIGEST)
            self.assertEqual(list(cache.iterdir()), [cache / DIGEST])

    def test_rejects_same_length_wrong_cache_hit_without_fetching(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            cache = root / "cache"
            cache.mkdir()
            (cache / DIGEST).write_bytes(b"x" * len(PAYLOAD))
            with (patch.dict(os.environ, {"FAILGUARD_TEST_DOWNLOAD_CACHE": str(cache)}),
                  patch.object(fixture, "run") as fetch):
                with self.assertRaisesRegex(RuntimeError, "Checksum mismatch"):
                    fixture.download("unused", root / "paper.jar", DIGEST)
            fetch.assert_not_called()
