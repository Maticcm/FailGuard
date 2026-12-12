package com.maticcm.failguard.paper;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.maticcm.failguard.common.diagnostics.FetchDisplay;
import com.maticcm.failguard.common.diagnostics.LocalStatus;
import com.maticcm.failguard.database.AlphaSettings;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.papermc.paper.ServerBuildInfo;
import java.net.InetSocketAddress;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import javax.net.ssl.SSLContext;
import javax.sql.DataSource;
import net.kyori.adventure.text.Component;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class FailGuardPaper extends JavaPlugin implements Listener {
    private final AtomicLong completedTicks = new AtomicLong();
    private long startedNanos;
    private PaperTransferPackets transferPackets;
    private PaperCheckpointCapture checkpointCapture;
    private PaperSimulationHealth health;
    private volatile PaperAlphaReplication alphaReplication;
    private boolean stopping;
    private volatile boolean alphaConfigured;

    @Override
    public void onEnable() {
        startedNanos = System.nanoTime();
        saveDefaultConfig();
        var fetch = new PaperFetchCommand(this);
        var command = Objects.requireNonNull(getCommand("failguard"));
        command.setExecutor(fetch);
        command.setTabCompleter(fetch);
        var directory = getDataFolder().toPath();
        alphaConfigured = !Files.notExists(directory.resolve(AlphaSettings.FILE), LinkOption.NOFOLLOW_LINKS);
        getServer().getPluginManager().registerEvents(this, this);
        if (alphaConfigured) {
            getServer().getScheduler().runTaskAsynchronously(this, () -> initializeAlpha(directory));
        }
        showBootBanner();
        getLogger().info("FailGuard Paper loaded. Cluster protection is unavailable in this build.");
    }

    private void initializeAlpha(java.nio.file.Path directory) {
        try {
            requirePinnedPaper();
            var settings = AlphaSettings.load(directory).orElseThrow();
            if (settings.role().equals("proxy")) {
                throw new IOException("Expected a Paper role");
            }
            var database = settings.openDatabase();
            getLogger().info("FAILGUARD_ALPHA_DATABASE_AUTHENTICATED role=" + settings.role());
            if (settings.hasReplicationEndpoint()) {
                var replication = new PaperAlphaReplication(this, settings, database);
                synchronized (this) {
                    if (!stopping) {
                        alphaReplication = replication;
                        replication.start();
                    }
                }
            }
        } catch (Exception failure) {
            getLogger().warning("FailGuard alpha Paper initialization refused ("
                    + failure.getClass().getSimpleName() + ")");
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void gateConfiguredAlpha(AsyncPlayerPreLoginEvent event) {
        var replication = alphaReplication;
        if (alphaConfigured && (replication == null || !replication.canAdmit(event.getUniqueId()))) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    Component.text("FailGuard experimental cluster is not ready"));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void countCompletedTick(ServerTickEndEvent event) {
        completedTicks.incrementAndGet();
        var replication = alphaReplication;
        var gameplay = replication == null ? null : replication.gameplay();
        if (gameplay != null) {
            gameplay.tick(event);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void alphaJoin(PlayerJoinEvent event) {
        if (alphaConfigured) {
            var replication = alphaReplication;
            var gameplay = replication == null ? null : replication.gameplay();
            if (gameplay == null) {
                event.getPlayer().kick();
            } else {
                gameplay.join(event.getPlayer());
            }
        }
    }

    @EventHandler
    public void alphaQuit(PlayerQuitEvent event) {
        var replication = alphaReplication;
        var gameplay = replication == null ? null : replication.gameplay();
        if (gameplay != null) {
            gameplay.quit(event.getPlayer());
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void alphaClick(InventoryClickEvent event) {
        if (alphaConfigured) {
            var replication = alphaReplication;
            var gameplay = replication == null ? null : replication.gameplay();
            if (gameplay == null) {
                event.setCancelled(true);
            } else {
                gameplay.click(event);
            }
        }
    }

    /** Starts liveness publication after the active runtime acquires its exact fence. */
    public synchronized void startProtectedSimulationHealth(DataSource database, Fence owner) {
        requirePinnedPaper();
        if (stopping || health != null) {
            throw new IllegalStateException("Protected simulation health is already configured or stopping");
        }
        health = new PaperSimulationHealth(database, owner, completedTicks::get, getLogger());
    }

    @Override
    public synchronized void onDisable() {
        stopping = true;
        if (alphaReplication != null) {
            alphaReplication.close();
            alphaReplication = null;
        }
        stopProtectedSimulationHealth();
    }

    synchronized void stopProtectedSimulationHealth() {
        if (health != null) {
            health.close();
            health = null;
        }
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

    /** Installs liveness replies on the protected play pipeline paired with this output hold. */
    public void installProtectedRouteHeartbeat(Channel channel, EncodedOutputHold output) {
        requirePinnedPaper();
        var pipeline = channel.pipeline();
        if (output.channel() != channel || pipeline.context(output) == null
                || !transferPackets().connection.isInstance(pipeline.get("packet_handler"))) {
            throw new IllegalStateException("Pinned Paper heartbeat pipeline is unavailable");
        }
        try {
            var heartbeat = new PaperRouteHeartbeat(getServer().getClass().getClassLoader(), output);
            pipeline.addBefore("packet_handler", "failguard-route-heartbeat", heartbeat);
        } catch (ReflectiveOperationException | LinkageError incompatible) {
            throw new IllegalStateException("Pinned Paper heartbeat bindings are unavailable", incompatible);
        }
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
