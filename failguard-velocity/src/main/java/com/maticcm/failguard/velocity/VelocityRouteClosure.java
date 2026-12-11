package com.maticcm.failguard.velocity;

import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.RouteClosureStore;
import com.maticcm.failguard.database.SqlFailures;
import io.netty.channel.Channel;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

/** Once a route is withdrawn, closes its frontend and retains its exact proof until MariaDB accepts it. */
public final class VelocityRouteClosure {
    public enum Publication { IDLE, RETRY, PUBLISHED }

    private final RouteClosureStore closures;
    private final OwnershipStore ownership;
    private final UUID proxySession;
    private final PrivateKey key;
    private RouteClosureStore.Proof pending;

    VelocityRouteClosure(DataSource source, UUID proxySession, PublicKey verificationKey, PrivateKey key) {
        this.closures = new RouteClosureStore(source, proxySession, verificationKey);
        this.ownership = new OwnershipStore(source);
        this.proxySession = proxySession;
        this.key = Objects.requireNonNull(key);
    }

    /** Caller first removes the exact route from admission and stops authorizing its release permits. */
    public synchronized void revoke(Channel frontend, UUID stream, long epoch, Fence knownOwner)
            throws InterruptedException, SQLException, GeneralSecurityException {
        Objects.requireNonNull(frontend);
        if (frontend.eventLoop().inEventLoop() || pending != null) {
            throw new IllegalStateException("Route closure requires a worker and no pending closure");
        }
        var closed = frontend.close();
        if (!closed.await(5, TimeUnit.SECONDS) || !closed.isSuccess() || frontend.isOpen()) {
            throw new IllegalStateException("Could not close the old client socket");
        }
        var owner = knownOwner == null ? ownership.recordedOwner(stream).orElseThrow() : knownOwner;
        if (!owner.stream().equals(stream) || owner.epoch() != epoch) {
            throw new IllegalStateException("The closed frontend does not match the recorded owner");
        }
        pending = RouteClosureStore.sign(owner, proxySession, key);
    }

    public synchronized Publication publishPending() throws SQLException {
        if (pending == null) {
            return Publication.IDLE;
        }
        try {
            // A prior attempt may have committed even if both JDBC replies were lost.
            if (!closures.hasPublished(pending)) {
                closures.publish(pending);
            }
        } catch (SQLException failure) {
            if (SqlFailures.connectionUnavailable(failure) || failure instanceof SQLTimeoutException) {
                return Publication.RETRY;
            }
            throw failure;
        }
        pending = null;
        return Publication.PUBLISHED;
    }
}
