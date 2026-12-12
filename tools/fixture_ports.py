"""Allocate IPv4 loopback fixture ports within an optional checkout-specific range."""

import errno
import os
import random
import re
import socket

_next_offset = {}


def bind_loopback(listener):
    configured = os.environ.get("FAILGUARD_TEST_PORT_RANGE")
    if configured is None:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]

    match = re.fullmatch(r"([0-9]{1,5})-([0-9]{1,5})", configured)
    if not match:
        raise ValueError("FAILGUARD_TEST_PORT_RANGE must be FIRST-LAST")
    first, last = map(int, match.groups())
    if not 1024 <= first <= last <= 65535:
        raise ValueError("The fixture range must be ordered and use ports 1024 through 65535")

    width = last - first + 1
    offset = _next_offset.get(configured)
    if offset is None:
        offset = random.randrange(width)
    for index in range(width):
        port = first + (offset + index) % width
        try:
            listener.bind(("127.0.0.1", port))
            _next_offset[configured] = (offset + index + 1) % width
            return port
        except OSError as failure:
            if failure.errno not in (errno.EADDRINUSE, errno.EACCES) and getattr(failure, "winerror", None) not in (10013, 10048):
                raise
    raise OSError(errno.EADDRINUSE, "All configured fixture ports are unavailable")


def free_port():
    with socket.socket() as reservation:
        return bind_loopback(reservation)


if __name__ == "__main__":
    print(free_port())
