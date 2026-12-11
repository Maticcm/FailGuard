package com.maticcm.failguard.velocity;

import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.RouteReleaseStore;
import com.maticcm.failguard.storage.CommittedHead;
import io.netty.channel.Channel;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;

/** Publishes a signed permit for the exact current head while the caller's serving route is open. */
public final class VelocityReleaseService {
    private final RouteReleaseStore permits;
    private final PrivateKey signingKey;

    VelocityReleaseService(DataSource database, UUID proxySession, PublicKey proxyKey, PrivateKey signingKey) {
        this.permits = new RouteReleaseStore(database, proxySession, proxyKey);
        this.signingKey = Objects.requireNonNull(signingKey);
    }

    /** Caller supplies the currently admitted frontend, its paired backend and that route's owner fence. */
    public Optional<CommittedHead> grant(Channel frontend, Channel backend, Fence owner,
                                        Optional<CommittedHead> previous) throws SQLException {
        if (frontend.eventLoop().inEventLoop() || backend.eventLoop().inEventLoop()) {
            throw new IllegalStateException("Release authorization requires an I/O worker");
        }
        if (frontend == backend || !frontend.isActive() || !backend.isActive()) {
            return Optional.empty();
        }
        return permits.grantCurrentHead(owner, signingKey, previous);
    }
}
