package com.maticcm.failguard.paper;

import com.maticcm.failguard.common.diagnostics.FetchDisplay;
import com.maticcm.failguard.common.diagnostics.LocalStatus;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.papermc.paper.ServerBuildInfo;
import java.net.InetSocketAddress;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import javax.net.ssl.SSLContext;
import javax.sql.DataSource;
import org.bukkit.plugin.java.JavaPlugin;

public final class FailGuardPaper extends JavaPlugin {
    private long startedNanos;
    private PaperTransferPackets transferPackets;
    private PaperCheckpointCapture checkpointCapture;

    @Override
    public void onEnable() {
        startedNanos = System.nanoTime();
        saveDefaultConfig();
        var fetch = new PaperFetchCommand(this);
        var command = Objects.requireNonNull(getCommand("failguard"));
        command.setExecutor(fetch);
        command.setTabCompleter(fetch);
        showBootBanner();
        getLogger().info("FailGuard Paper loaded. Cluster protection is unavailable in this build.");
    }

    /**
     * Composes the replicated SQL decision for a pinned Paper runtime. Callers must acquire the
     * fence and hold protected effects until the serving route separately authorizes release.
     */
    public ProtectedCommitService protectedCommitService(DataSource database, SSLContext peerTls,
                                                          InetSocketAddress standby, PublicKey standbyProofKey) {
        requirePinnedPaper();
        return new ProtectedCommitService(database, peerTls, standby, standbyProofKey);
    }

    /** Composes the output fence for the pinned play encoder selected by the native adapter. */
    public EncodedOutputHold protectedOutputHold(Channel channel, ChannelHandler playEncoder) {
        requirePinnedPaper();
        return new EncodedOutputHold(getLogger(), channel, playEncoder);
    }

    public PaperReleaseService protectedReleaseService(DataSource database, UUID proxySession, PublicKey proxyKey) {
        requirePinnedPaper();
        return new PaperReleaseService(database, proxySession, proxyKey, getLogger());
    }

    public PaperRecoveryService protectedRecoveryService(DataSource database, PublicKey standbyKey,
                                                         PublicKey proxyKey, PrivateKey signingKey) {
        requirePinnedPaper();
        try {
            return new PaperRecoveryService(this, database, standbyKey, proxyKey, signingKey);
        } catch (ReflectiveOperationException | LinkageError incompatible) {
            throw new IllegalStateException("Pinned Paper recovery bindings are unavailable", incompatible);
        }
    }

    public PaperReplacementService protectedReplacementService(DataSource database, UUID stream, UUID originalProxy,
                                                               PublicKey proxyKey, PublicKey standbyKey) {
        requirePinnedPaper();
        return new PaperReplacementService(database, stream, originalProxy, proxyKey, standbyKey);
    }

    /**
     * Installs the pinned decoded ingress gate. A null output hold selects acknowledgement-only admission.
     * The owner thread must supply a channel already in the play protocol.
     */
    public ProtectedTransferInput installProtectedTransferInput(Channel channel, EncodedOutputHold output) {
        requirePinnedPaper();
        var packets = transferPackets();
        var pipeline = channel.pipeline();
        var decoder = pipeline.get("decoder");
        var connection = pipeline.get("packet_handler");
        if (!packets.decoder.isInstance(decoder) || !packets.connection.isInstance(connection)
                || (output != null && pipeline.context(output) == null)) {
            throw new IllegalStateException("Pinned Paper play pipeline is unavailable");
        }
        var input = new ProtectedTransferInput(getLogger(), channel, decoder, packets, output);
        pipeline.addBefore("packet_handler", "failguard-transfer-input", input);
        return input;
    }

    private synchronized PaperTransferPackets transferPackets() {
        if (transferPackets == null) {
            try {
                transferPackets = new PaperTransferPackets(getServer().getClass().getClassLoader());
            } catch (ReflectiveOperationException | LinkageError incompatible) {
                throw new IllegalStateException("Pinned Paper packet bindings are unavailable", incompatible);
            }
        }
        return transferPackets;
    }

    /** Qualifies the native capture bindings before admitting a protected operation. */
    public synchronized PaperCheckpointCapture checkpointCapture() {
        requirePinnedPaper();
        if (checkpointCapture == null) {
            try {
                checkpointCapture = new PaperCheckpointCapture(getServer().getClass().getClassLoader());
            } catch (ReflectiveOperationException | LinkageError incompatible) {
                throw new IllegalStateException("Pinned Paper checkpoint bindings are unavailable", incompatible);
            }
        }
        return checkpointCapture;
    }

    private void requirePinnedPaper() {
        var build = ServerBuildInfo.buildInfo();
        if (!isEnabled() || !build.brandId().equals(ServerBuildInfo.BRAND_PAPER_ID)
                || !build.minecraftVersionId().equals("26.3") || build.buildNumber().orElse(-1) != 273) {
            throw new IllegalStateException("Protected runtime requires stock Paper 26.3 build 273");
        }
    }

    LocalStatus localStatus() {
        return new LocalStatus(getPluginMeta().getVersion(), LocalStatus.Platform.PAPER,
                Duration.ofNanos(System.nanoTime() - startedNanos), getServer().getOnlinePlayers().size());
    }

    private void showBootBanner() {
        var console = getServer().getConsoleSender();
        var scheduler = getServer().getScheduler();
        console.sendMessage(FetchDisplay.bootPhase(false));
        scheduler.runTaskLater(this, () -> {
            var lines = FetchDisplay.boot(localStatus(), Runtime.version().feature());
            int middle = lines.size() / 2;
            lines.subList(0, middle).forEach(console::sendMessage);
            scheduler.runTaskLater(this, () -> {
                lines.subList(middle, lines.size()).forEach(console::sendMessage);
                scheduler.runTaskLater(this, () -> console.sendMessage(FetchDisplay.bootPhase(true)), 3);
            }, 3);
        }, 3);
    }
}
