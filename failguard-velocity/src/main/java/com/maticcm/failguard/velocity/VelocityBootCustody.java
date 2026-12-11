package com.maticcm.failguard.velocity;

import com.maticcm.failguard.database.ProxyBootStore;
import com.maticcm.failguard.storage.fs.LocalCustody;
import io.netty.channel.Channel;
import java.io.IOException;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/** Keeps one proxy boot's local custody while its frontend can serve the protected stream. */
public final class VelocityBootCustody {
    private final LocalCustody custody;
    private final ProxyBootStore.Proof proof;

    public static final class ReusedSession extends IllegalStateException {
        private ReusedSession() {
            super("A replacement proxy boot requires a fresh session");
        }
    }

    private VelocityBootCustody(LocalCustody custody, ProxyBootStore.Proof proof) {
        this.custody = custody;
        this.proof = proof;
    }

    static Optional<VelocityBootCustody> claim(DataSource database, Path directory, UUID stream, UUID session,
                                               PublicKey proxyKey, PrivateKey key) throws IOException, SQLException {
        LocalCustody custody;
        try {
            custody = LocalCustody.acquire(directory.resolve("proxy-" + stream + ".lock"));
        } catch (LocalCustody.Busy held) {
            return Optional.empty();
        }
        try {
            var boots = new ProxyBootStore(database, proxyKey);
            var predecessor = boots.current(stream).map(ProxyBootStore.Proof::session);
            if (predecessor.filter(session::equals).isPresent()) {
                throw new ReusedSession();
            }
            ProxyBootStore.Proof proof;
            try {
                proof = boots.claim(stream, session, predecessor, key);
            } catch (SQLException failure) {
                try {
                    var stored = boots.current(stream).filter(candidate -> candidate.session().equals(session)
                            && candidate.predecessor().equals(predecessor.orElse(session)));
                    if (stored.isPresent()) {
                        return Optional.of(new VelocityBootCustody(custody, stored.orElseThrow()));
                    }
                } catch (SQLException readback) {
                    failure.addSuppressed(readback);
                }
                throw failure;
            }
            return Optional.of(new VelocityBootCustody(custody, proof));
        } catch (SQLException | RuntimeException | Error failure) {
            try {
                custody.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    public ProxyBootStore.Proof proof() {
        return proof;
    }

    public boolean isValid() {
        return custody.isValid();
    }

    /** Caller first closes protected admissions. Failure retains custody until the JVM exits. */
    public synchronized void closeAfterFrontend(Channel frontend) throws IOException, InterruptedException {
        if (frontend != null) {
            if (frontend.eventLoop().inEventLoop()) {
                throw new IllegalStateException("Proxy custody must close on a worker");
            }
            var closed = frontend.close();
            if (!closed.await(5, TimeUnit.SECONDS) || !closed.isSuccess() || frontend.isOpen()) {
                throw new IOException("The protected frontend did not close before custody release");
            }
        }
        custody.close();
    }
}
