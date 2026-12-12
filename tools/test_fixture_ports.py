import errno
import os
import socket
import unittest
from unittest.mock import patch

from fixture_ports import bind_loopback


class FixturePortsTest(unittest.TestCase):
    def test_explicit_range_never_falls_back_to_an_ephemeral_port(self):
        with socket.socket() as owner, socket.socket() as contender:
            owner.bind(("127.0.0.1", 0))
            port = owner.getsockname()[1]
            with patch.dict(os.environ, FAILGUARD_TEST_PORT_RANGE=f"{port}-{port}"):
                with self.assertRaises(OSError) as rejected:
                    bind_loopback(contender)
                self.assertEqual(errno.EADDRINUSE, rejected.exception.errno)

    def test_valid_range_binds_the_requested_loopback_port(self):
        with socket.socket() as reservation:
            with patch.dict(os.environ, FAILGUARD_TEST_PORT_RANGE="19000-19999"):
                port = bind_loopback(reservation)
            self.assertTrue(19000 <= port <= 19999)
            self.assertEqual(("127.0.0.1", port), reservation.getsockname())

    def test_invalid_ranges_are_rejected(self):
        for configured in ("", "2000", "21000-19000", "0-5000", "1000-65536"):
            with self.subTest(configured=configured), socket.socket() as listener:
                with patch.dict(os.environ, FAILGUARD_TEST_PORT_RANGE=configured):
                    with self.assertRaises(ValueError):
                        bind_loopback(listener)
