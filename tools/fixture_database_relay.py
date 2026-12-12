"""Inject connection loss on a single disposable fixture participant's MariaDB path."""

from contextlib import contextmanager
import selectors
import socket
import threading
from urllib.parse import urlsplit

from fixture_ports import bind_loopback

@contextmanager
def database_relay(jdbc_url, cut):
    endpoint = urlsplit(jdbc_url.removeprefix("jdbc:"))
    if endpoint.scheme != "mariadb" or endpoint.hostname != "127.0.0.1" or endpoint.port is None:
        raise ValueError("The MariaDB fault fixture requires an explicit IPv4 loopback endpoint")
    stopped = threading.Event()
    observed = cut.with_suffix(".observed")

    def blocked():
        if cut.exists():
            observed.touch()
            return True
        return False

    def forward(incoming):
        with socket.create_connection((endpoint.hostname, endpoint.port), timeout=1) as outgoing:
            incoming.settimeout(1)
            with selectors.DefaultSelector() as relay:
                relay.register(incoming, selectors.EVENT_READ, outgoing)
                relay.register(outgoing, selectors.EVENT_READ, incoming)
                while not stopped.is_set() and not blocked():
                    for key, _ in relay.select(timeout=0.2):
                        data = key.fileobj.recv(65536)
                        if not data:
                            return
                        key.data.sendall(data)

    with socket.socket() as listener:
        bind_loopback(listener)
        listener.listen(4)
        listener.settimeout(0.2)

        def serve():
            while not stopped.is_set():
                try:
                    accepted, _ = listener.accept()
                except TimeoutError:
                    continue
                with accepted:
                    if not blocked():
                        try:
                            forward(accepted)
                        except OSError:
                            # The JDBC participant observes the failed connection directly.
                            pass

        thread = threading.Thread(target=serve, name="fixture-database-relay", daemon=True)
        thread.start()
        try:
            routed = endpoint._replace(netloc=f"127.0.0.1:{listener.getsockname()[1]}")
            yield "jdbc:" + routed.geturl()
        finally:
            stopped.set()
            thread.join(timeout=3)
            if thread.is_alive():
                raise RuntimeError("Fixture database relay did not stop")
