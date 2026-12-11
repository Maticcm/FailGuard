package com.maticcm.failguard.testing.nativeprobe;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.OwnershipStore;
import com.maticcm.failguard.database.ProxyBootStore;
import com.maticcm.failguard.database.RouteClosureStore;
import com.maticcm.failguard.database.RouteSuccessorStore;
import com.maticcm.failguard.database.SimulationHealthStore;
import com.maticcm.failguard.database.SqlFailures;
import com.maticcm.failguard.paper.EncodedOutputHold;
import com.maticcm.failguard.paper.FailGuardPaper;
import com.maticcm.failguard.paper.PaperCheckpointCapture;
import com.maticcm.failguard.paper.PaperReleaseService;
import com.maticcm.failguard.paper.PaperRecoveryService;
import com.maticcm.failguard.paper.ProtectedTransferInput;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.PrepareProtocol;
import com.maticcm.failguard.storage.StandbyPrepare;
import com.maticcm.failguard.storage.TickJournal;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog;
import com.maticcm.failguard.storage.sync.ArtifactPath;
import com.maticcm.failguard.storage.sync.DeploymentManifest;
import com.maticcm.failguard.storage.sync.InventoryPolicy;
import io.netty.channel.Channel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.SQLRecoverableException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import javax.sql.DataSource;
import net.kyori.adventure.text.Component;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.DiscardedPayload;
import net.minecraft.network.protocol.game.ClientboundStartConfigurationPacket;
import net.minecraft.network.protocol.game.ClientboundSystemChatPacket;
import net.minecraft.network.protocol.game.ClientboundSetExperiencePacket;
import net.minecraft.resources.Identifier;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import org.bukkit.Material;
import org.bukkit.craftbukkit.block.CraftBlock;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.mariadb.jdbc.MariaDbDataSource;

/** Distributed integration fixture with primary gameplay output held through termination. */
final class DistributedTransferFixture implements Listener, AutoCloseable {
    private static final String CLIENT = "FailGuardProbe";
    private static final Duration LEASE = Duration.ofSeconds(10);
    private static final Duration STALE_TEST_LEASE = Duration.ofMillis(1500);
    private static final long NBT_LIMIT = 1024 * 1024L;
    private static final int PREPARE_REQUEST_V1 = 0x46475031;

    private record PendingCapture(ServerPlayer player, Channel channel, long inputNanos, long sequence, boolean deposit) { }

    private final JavaPlugin plugin;
    private final ExecutorService io;
    private final boolean standby;
    private final boolean deposit = Boolean.getBoolean("failguard.fixture.deposit");
    private final UUID stream = UUID.fromString(System.getProperty("failguard.fixture.stream"));
    private final String proxySession = System.getProperty("failguard.fixture.proxySession");
    private final Path directory = Path.of(System.getProperty("failguard.fixture.directory"));
    private final Path recoveryWorld;
    private final String boundary = System.getProperty("failguard.fixture.boundary");
    private final boolean standbyDiskFull = "standby-disk-full".equals(boundary);
    private final Path journalPath = Path.of(System.getProperty("failguard.fixture.journal",
            directory.resolve("standby.wal").toString()));
    private final boolean rollbackDatabaseCrash = "proxy-rollback-database".equals(boundary);
    private final boolean rollbackFixture = "baseline-rollback".equals(boundary)
            || "proxy-rollback".equals(boundary) || rollbackDatabaseCrash || standbyDiskFull;
    private final boolean ambiguousDatabaseCrash = "proxy-ambiguous-database".equals(boundary);
    private final boolean ambiguousCommit = "ambiguous-commit".equals(boundary)
            || "proxy-ambiguous".equals(boundary) || ambiguousDatabaseCrash;
    private final boolean stallFixture = "proxy-stall".equals(boundary);
    private final boolean processStallFixture = "proxy-process-stall".equals(boundary);
    private final boolean linkPartitionFixture = "proxy-link-partition".equals(boundary);
    private final boolean databaseOutageFixture = "proxy-database-outage".equals(boundary);
    private final boolean sharedOutageFixture = "shared-database-outage".equals(boundary)
            || ambiguousDatabaseCrash || rollbackDatabaseCrash;
    private final boolean prefixRestartFixture = "proxy-prefix-restart".equals(boundary);
    private final boolean preownershipRestart = "proxy-preownership-restart".equals(boundary);
    private final boolean preclosureRestart = "proxy-preclosure-restart".equals(boundary);
    private final boolean unreleasedRestart = "proxy-unreleased-restart".equals(boundary);
    private final boolean serialTransfers = "proxy-serial-transfers".equals(boundary);
    private final boolean activeRestartFixture = "proxy-active-restart".equals(boundary)
            || prefixRestartFixture || preownershipRestart || preclosureRestart || unreleasedRestart;
    private final boolean repeatedRestart = "proxy-repeat-restart".equals(boundary);
    private final int transportPort = Integer.getInteger("failguard.fixture.transportPort");
    private volatile boolean ready;
    private volatile CompoundTag recovered;
    private volatile OwnershipStore.Fence owner;
    private PaperRecoveryService.Admission admission;
    private ChestBlockEntity chest;
    private boolean clicked;
    private int offeredSlot;
    private long serialSequence = 1;
    private record ReleasedBatch(OwnershipStore.Fence owner, TickMutation mutation, EncodedOutputHold.Batch batch) { }
    private ReleasedBatch firstSerialRelease;
    private boolean baselineReady;
    private PendingCapture pendingCapture;
    private EncodedOutputHold gate;
    private PaperCheckpointCapture checkpointCapture;
    private SSLContext primaryTls;
    private PublicKey standbyProofKey;
    private final ScheduledExecutorService healthWorker;
    private final AtomicLong completedTicks = new AtomicLong();
    private final CountDownLatch recoveryStop = new CountDownLatch(1);
    private final CountDownLatch resumeSimulation = new CountDownLatch(1);
    private long heartbeatSequence;
    private boolean healthDatabaseUnavailable;

    DistributedTransferFixture(JavaPlugin plugin, ExecutorService io, boolean standby) {
        this.plugin = plugin;
        this.io = io;
        this.standby = standby;
        healthWorker = !standby && (stallFixture || processStallFixture || sharedOutageFixture)
                ? Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("failguard-fixture-health").factory())
                : null;
        var server = ((org.bukkit.craftbukkit.CraftServer) plugin.getServer()).getServer();
        recoveryWorld = server.getWorldPath(LevelResource.PLAYER_DATA_DIR).getParent().getParent();
        io.execute(standby ? this::runStandby : this::preparePrimary);
    }

    private void preparePrimary() {
        try {
            var database = database();
            try (var connection = database.getConnection(); var statement = connection.createStatement()) {
                for (String migration : new String[] {
                        "V001__ownership.sql", "V002__committed_ticks.sql", "V003__route_closures.sql",
                        "V004__route_readiness.sql", "V005__release_permits.sql", "V006__simulation_health.sql",
                        "V007__proxy_boot.sql", "V008__proxy_successor_closures.sql"}) {
                    try (InputStream input = Objects.requireNonNull(
                            CommitStore.class.getResourceAsStream("/db/" + migration), migration)) {
                        statement.execute(new String(input.readAllBytes(), StandardCharsets.UTF_8));
                    }
                }
                try (var insert = connection.prepareStatement("INSERT INTO failguard_ownership_v1 (stream_id) VALUES (?)")) {
                    insert.setBytes(1, ByteBuffer.allocate(16).putLong(stream.getMostSignificantBits())
                            .putLong(stream.getLeastSignificantBits()).array());
                    insert.executeUpdate();
                }
            }
            primaryTls = identity("primary");
            standbyProofKey = keys("standby-cert").getCertificate("peer").getPublicKey();
            if (healthWorker != null) {
                var health = new SimulationHealthStore(database);
                healthWorker.scheduleWithFixedDelay(() -> publishHealth(health), 0, 200, TimeUnit.MILLISECONDS);
            }
            ready = true;
            plugin.getLogger().info("M6_PRIMARY_READY");
        } catch (Exception failure) {
            fail(failure);
        }
    }

    private void publishHealth(SimulationHealthStore health) {
        var current = owner;
        long tick = completedTicks.get();
        if (current == null || tick == 0) {
            return;
        }
        try {
            health.publish(current, ++heartbeatSequence, tick);
            healthDatabaseUnavailable = false;
        } catch (java.sql.SQLException failure) {
            boolean lostConnection = (sharedOutageFixture || processStallFixture)
                    && SqlFailures.connectionUnavailable(failure);
            boolean timedOutDuringStall = processStallFixture && failure instanceof java.sql.SQLTimeoutException;
            if (lostConnection || timedOutDuringStall) {
                if (!healthDatabaseUnavailable) {
                    healthDatabaseUnavailable = true;
                    plugin.getLogger().info("M6_PRIMARY_DATABASE_UNAVAILABLE");
                }
            } else {
                fail(failure);
            }
        }
    }

    @Override
    public void close() {
        ready = false;
        recoveryStop.countDown();
        resumeSimulation.countDown();
        if (healthWorker != null) {
            healthWorker.shutdownNow();
        }
    }

    @EventHandler
    public void admit(AsyncPlayerPreLoginEvent event) {
        if (!CLIENT.equals(event.getName()) || !ready) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("Recovery fixture is closed"));
            return;
        }
        try {
            var owners = new OwnershipStore(database());
            if (!standby) {
                owner = owners.tryAcquire(stream, UUID.randomUUID(), 0, LEASE).orElseThrow();
            } else {
                if (!Objects.requireNonNull(admission).allows(event.getUniqueId())) {
                    throw new IllegalStateException("Standby lost recovery readiness before admission");
                }
            }
        } catch (Exception failure) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER, Component.text("Fixture admission denied"));
            fail(failure);
        }
    }

    @EventHandler
    public void join(PlayerJoinEvent event) {
        ServerPlayer player = ((CraftPlayer) event.getPlayer()).getHandle();
        try {
            Channel channel = player.connection.connection.channel;
            var installed = (FailGuardPaper) plugin.getServer().getPluginManager().getPlugin("FailGuard");
            Objects.requireNonNull(installed);
            FixtureOutputControls outputControls = null;
            if (!standby) {
                checkpointCapture = installed.checkpointCapture();
                if (checkpointCapture.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                    throw new IllegalStateException("Checkpoint capture was not loaded from the Paper plugin");
                }
                if (!(channel.pipeline().get(EncodedOutputHold.ENCODER) instanceof PacketEncoder<?> encoder)) {
                    throw new IllegalStateException("Pinned Paper packet encoder is unavailable");
                }
                gate = installed.protectedOutputHold(channel, encoder);
                if (gate.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                    throw new IllegalStateException("Output hold was not loaded from the Paper plugin");
                }
                outputControls = new FixtureOutputControls(channel, gate);
                channel.pipeline().addBefore(EncodedOutputHold.ENCODER, "failguard-output-hold", gate);
                channel.pipeline().addBefore(EncodedOutputHold.ENCODER, "failguard-fixture-controls", outputControls);
                if ("proxy-prefix".equals(boundary) || prefixRestartFixture) {
                    channel.pipeline().addAfter(EncodedOutputHold.ENCODER, "failguard-fixture-prefix",
                            outputControls.tracePrefix());
                }
            }
            var packetHandler = Objects.requireNonNull(channel.pipeline().context(player.connection.connection));
            if (!standby && linkPartitionFixture) {
                channel.pipeline().addBefore(packetHandler.name(), "failguard-fixture-route-heartbeat",
                        new RouteHeartbeatResponder(Objects.requireNonNull(outputControls)));
            }
            var input = installed.installProtectedTransferInput(channel, standby ? null : gate);
            if (input.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                throw new IllegalStateException("Input gate was not loaded from the Paper plugin");
            }
            if (!standby) {
                var block = (CraftBlock) event.getPlayer().getLocation().add(1, 0, 0).getBlock();
                block.setType(Material.CHEST, false);
                chest = (ChestBlockEntity) player.level().getBlockEntity(block.getPosition());
                event.getPlayer().getInventory().clear();
                var diamonds = ItemStack.of(Material.DIAMOND, 7);
                diamonds.editMeta(meta -> meta.customName(Component.text("Transferred component")));
                if (deposit) {
                    event.getPlayer().getInventory().setItem(9, diamonds);
                } else {
                    chest.setItem(0, org.bukkit.craftbukkit.inventory.CraftItemStack.asNMSCopy(diamonds));
                }
            }
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                try {
                    player.openMenu(chest).orElseThrow();
                    if (standby) {
                        DistributedTransferState.restoreCursor(player, recovered.getCompound("state").orElseThrow());
                        var observed = DistributedTransferState.capture(player, chest);
                        if (!observed.equals(recovered.getCompound("state").orElseThrow())) {
                            throw new IllegalStateException("Recovered state differs from the committed snapshot");
                        }
                        player.getRecipeBook().sendInitialRecipeBook(player);
                        player.getAdvancements().flushDirty(player, false);
                        plugin.getLogger().info("M6_REPLAYED_TWICE");
                    } else {
                        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                            player.containerMenu.broadcastFullState();
                            if (rollbackFixture) {
                                try {
                                    DistributedTransferState.verifyCounts(player, chest, !deposit);
                                    int sourceTick = plugin.getServer().getCurrentTick();
                                    long snapshotStarted = System.currentTimeMillis();
                                    var baseline = checkpointCapture.capture(player, chest, sourceTick);
                                    var reference = "baseline-rollback".equals(boundary)
                                            ? new BaselineReference(captureReferenceBaseline(player, sourceTick),
                                                    snapshotStarted, System.currentTimeMillis()) : null;
                                    plugin.getLogger().info("M6_CAPTURE_PROVENANCE kind=baseline paperTick=" + sourceTick);
                                    io.execute(() -> commit(baseline, reference, System.nanoTime(), true, 1, channel, null));
                                } catch (Exception failure) {
                                    fail(failure);
                                    channel.close();
                                }
                            } else {
                                signalInputReady(player);
                            }
                        }, 3);
                    }
                } catch (Exception error) {
                    fail(error);
                    channel.close();
                }
            }, 20);
        } catch (Exception failure) {
            fail(failure);
            player.connection.connection.channel.close();
        }
    }

    private void signalInputReady(ServerPlayer player) {
        Channel channel = player.connection.connection.channel;
        var input = Objects.requireNonNull(channel.pipeline().get(ProtectedTransferInput.class));
        int menu = player.containerMenu.containerId;
        int state = player.containerMenu.getStateId();
        int slot = transferSlot(player);
        offeredSlot = slot;
        var ready = new ClientboundSystemChatPacket(
                net.minecraft.network.chat.Component.literal("FAILGUARD_INPUT_READY"), false);
        channel.eventLoop().execute(() -> {
            try {
                input.offerClick(menu, state, slot);
                channel.writeAndFlush(ready);
            } catch (RuntimeException failure) {
                channel.close();
                fail(failure);
            }
        });
    }

    private boolean transferDeposits() {
        return serialTransfers && serialSequence == 2 ? !deposit : deposit;
    }

    private int transferSlot(ServerPlayer player) {
        int start = transferDeposits() ? 27 : 0;
        if (!serialTransfers || serialSequence == 1) {
            return start;
        }
        int end = transferDeposits() ? player.containerMenu.slots.size() : 27;
        for (int slot = start; slot < end; slot++) {
            if (!player.containerMenu.getSlot(slot).getItem().isEmpty()) {
                return slot;
            }
        }
        throw new IllegalStateException("The released transfer left no item for the next operation");
    }

    private CompoundTag captureReferenceBaseline(ServerPlayer player, int sourceTick) {
        var snapshot = new CompoundTag();
        snapshot.putInt("sourceTick", sourceTick);
        snapshot.put("state", DistributedTransferState.capture(player, chest));
        snapshot.putLong("chestPosition", chest.getBlockPos().asLong());
        var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, player.registryAccess());
        NbtUtils.addCurrentDataVersion(output);
        player.saveWithoutId(output);
        snapshot.put("playerData", output.buildResult());
        snapshot.putString("advancementFile", NativeProgression.nativeSave(player));
        return snapshot;
    }

    private record BaselineReference(CompoundTag checkpoint, long started, long finished) {
        void verify(CompoundTag shipped) {
            var expected = checkpoint.copy();
            var actual = shipped.copy();
            for (var candidate : new CompoundTag[] {expected, actual}) {
                var player = candidate.getCompound("playerData").orElseThrow();
                removeSaveTimestamp(player, "bukkit", "lastPlayed");
                removeSaveTimestamp(player, "Paper", "LastSeen");
            }
            if (!expected.equals(actual)) {
                var keys = new java.util.TreeSet<>(expected.keySet());
                keys.addAll(actual.keySet());
                keys.removeIf(key -> Objects.equals(expected.get(key), actual.get(key)));
                throw new IllegalStateException("Shipped checkpoint differs from the native baseline fields " + keys);
            }
        }

        private void removeSaveTimestamp(CompoundTag player, String namespace, String name) {
            var metadata = player.getCompound(namespace).orElseThrow();
            long timestamp = metadata.getLong(name).orElseThrow();
            if (timestamp < started || timestamp > finished) {
                throw new IllegalStateException("Native save timestamp outside capture window: " + namespace + "." + name);
            }
            metadata.remove(name);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void click(InventoryClickEvent event) {
        if (standby || clicked || chest == null || (rollbackFixture && !baselineReady)
                || !(event.getView().getTopInventory() instanceof org.bukkit.craftbukkit.inventory.CraftInventory view)
                || view.getInventory() != chest || event.getClick() != ClickType.SHIFT_LEFT
                || event.getRawSlot() != offeredSlot) {
            event.setCancelled(true);
            return;
        }
        clicked = true;
        var player = ((CraftPlayer) event.getWhoClicked()).getHandle();
        if ("proxy-prefix".equals(boundary) || prefixRestartFixture) {
            player.connection.send(new ClientboundSetExperiencePacket(0, 0, 0));
        }
        long sequence = rollbackFixture ? 2 : serialSequence;
        pendingCapture = new PendingCapture(player, player.connection.connection.channel, System.nanoTime(),
                sequence, transferDeposits());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void captureTickEnded(ServerTickEndEvent event) {
        var pending = pendingCapture;
        pendingCapture = null;
        if (pending != null) {
            captureAtTickBoundary(pending, event.getTickNumber(), event.getTickDuration());
        }
        if (healthWorker != null) {
            completedTicks.incrementAndGet();
        }
    }

    private void captureAtTickBoundary(PendingCapture pending, int sourceTick, double tickBeforeCaptureMillis) {
        Channel channel = pending.channel();
        try {
            long allocationStart = NativeTransferProbe.allocatedBytes();
            long captureStart = System.nanoTime();
            DistributedTransferState.verifyCounts(pending.player(), chest, pending.deposit());
            var snapshot = checkpointCapture.capture(pending.player(), chest, sourceTick);
            long captureElapsed = System.nanoTime() - captureStart;
            long capturedBytes = NativeTransferProbe.allocatedBytes() - allocationStart;
            long inputNanos = pending.inputNanos();
            long sequence = pending.sequence();
            plugin.getLogger().info("M6_LIVE_CAPTURE nanos=" + captureElapsed + " bytes=" + capturedBytes);
            plugin.getLogger().info("M6_CAPTURE_TICK tick=" + sourceTick + " beforeCaptureMillis=" + tickBeforeCaptureMillis);
            plugin.getLogger().info("M6_CAPTURE_PROVENANCE kind=transfer paperTick=" + sourceTick
                    + " sequence=" + sequence);
            channel.eventLoop().execute(() -> {
                try {
                    if ("proxy-drain".equals(boundary) && !queueMutationControl(channel)) {
                        return;
                    }
                    var hold = Objects.requireNonNull(channel.pipeline().get(EncodedOutputHold.class));
                    var batch = hold.bindBatch(sequence);
                    plugin.getLogger().info("M6_CLICK_HELD " + hold.metrics());
                    if (!"before-prepare".equals(boundary)) {
                        io.execute(() -> commit(snapshot, null, inputNanos, false, sequence, channel, batch));
                    }
                } catch (RuntimeException failure) {
                    fail(failure);
                    channel.close();
                }
            });
        } catch (Exception failure) {
            fail(failure);
            channel.close();
        }
    }

    private boolean queueMutationControl(Channel channel) {
        var id = Identifier.fromNamespaceAndPath("failguard", "fixture_encoded_hold");
        byte[] source = {37};
        var packet = new ClientboundCustomPayloadPacket(new DiscardedPayload(id, source));
        int before = gate.size();
        channel.write(packet);
        source[0] = 73;
        channel.write(packet);
        source[0] = 0;
        if (gate.size() != before + 2) {
            fail(new IllegalStateException("Mutation control did not reach the encoded hold synchronously"));
            channel.close();
            return false;
        }
        return true;
    }

    private void commit(PaperCheckpointCapture.Checkpoint snapshot, BaselineReference reference, long inputNanos,
                        boolean baseline, long sequence, Channel channel, EncodedOutputHold.Batch batch) {
        try {
            long workerStarted = System.nanoTime();
            var database = database();
            var owners = new OwnershipStore(database);
            var fence = Objects.requireNonNull(owner);
            if (serialTransfers && sequence == 2) {
                verifyConsumedBatch(database, channel);
            }
            Duration prepareLease = "stale-owner".equals(boundary) ? STALE_TEST_LEASE : LEASE;
            if (!owners.renew(fence, prepareLease)) {
                throw new IllegalStateException("Primary lost ownership before prepare");
            }
            long leaseRenewed = System.nanoTime();
            var tls = Objects.requireNonNull(primaryTls);
            var proofKey = Objects.requireNonNull(standbyProofKey);
            long credentialsResolved = System.nanoTime();
            var payload = new ByteArrayOutputStream();
            snapshot.writeCompressed(payload);
            if (reference != null) {
                reference.verify(NbtIo.readCompressed(new ByteArrayInputStream(payload.toByteArray()),
                        NbtAccounter.create(NBT_LIMIT)));
                plugin.getLogger().info("M6_BASELINE_NATIVE_FORMAT_VERIFIED");
            }
            if (standbyDiskFull && !baseline) {
                // Force the trial frame to need a new filesystem page even after NBT compression.
                byte[] padding = new byte[16 * 1024];
                new Random(0).nextBytes(padding);
                var pressured = NbtIo.readCompressed(new ByteArrayInputStream(payload.toByteArray()),
                        NbtAccounter.create(NBT_LIMIT));
                pressured.putByteArray("fixtureDiskPressurePadding", padding);
                payload.reset();
                NbtIo.writeCompressed(pressured, payload);
            }
            var mutation = new TickMutation(stream, UUID.randomUUID(), fence.epoch(), sequence, sequence - 1,
                    payload.toByteArray());
            long payloadEncoded = System.nanoTime();
            long receiptVerified;
            long committed;
            if (serialTransfers || "proxy-drain".equals(boundary) || ambiguousCommit || rollbackDatabaseCrash) {
                DataSource decisionSource = database;
                if (ambiguousCommit || (rollbackDatabaseCrash && !baseline)) {
                    decisionSource = interceptCommit(database, connection -> {
                        if (rollbackDatabaseCrash) {
                            plugin.getLogger().info("M6_SQL_TRANSACTION_OPEN");
                        } else {
                            connection.commit();
                            plugin.getLogger().info("M6_SQL_REPLY_HELD");
                        }
                        new CountDownLatch(1).await(12, TimeUnit.SECONDS);
                        throw new SQLException("Fixture did not terminate primary");
                    });
                } else if (serialTransfers && sequence == 2) {
                    decisionSource = loseCommitReply(database, sequence);
                }
                var installed = (FailGuardPaper) plugin.getServer().getPluginManager().getPlugin("FailGuard");
                var service = Objects.requireNonNull(installed).protectedCommitService(
                        decisionSource, tls, new InetSocketAddress("127.0.0.1", transportPort), proofKey);
                if (service.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                    throw new IllegalStateException("Protected commit service was not loaded from the Paper plugin");
                }
                plugin.getLogger().info("M6_PAPER_ARTIFACT_COMMIT_STARTED sequence=" + sequence);
                var timing = service.commit(fence, mutation);
                receiptVerified = timing.receiptVerifiedNanos();
                committed = timing.committedNanos();
                plugin.getLogger().info("M6_PAPER_ARTIFACT_COMMITTED sequence=" + sequence);
            } else {
                try (var socket = (SSLSocket) tls.getSocketFactory().createSocket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", transportPort), 3000);
                    var parameters = socket.getSSLParameters();
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                    socket.setSSLParameters(parameters);
                    if ("interrupted-prepare".equals(boundary)) {
                        sendTruncatedPrepare(socket, mutation);
                        return;
                    }
                    DurabilityReceipt receipt;
                    try {
                        receipt = PrepareProtocol.send(socket, mutation, proofKey);
                    } catch (EOFException closedWithoutReceipt) {
                        if (!standbyDiskFull || baseline) {
                            throw closedWithoutReceipt;
                        }
                        plugin.getLogger().info("M6_PRIMARY_NO_STORAGE_RECEIPT");
                        return;
                    } catch (java.net.SocketTimeoutException timeout) {
                        if (!"receipt-return-partition".equals(boundary)
                                || !Files.exists(directory.resolve("receipt-lane-cut"))) {
                            throw timeout;
                        }
                        channel.eventLoop().execute(() -> plugin.getLogger().info("M6_RECEIPT_RETURN_TIMED_OUT "
                                + gate.metrics()));
                        return;
                    }
                    receiptVerified = System.nanoTime();
                    if (!baseline) {
                        plugin.getLogger().info("M6_RECEIPT_VERIFIED");
                        if ("after-prepare".equals(boundary) || (rollbackFixture && !rollbackDatabaseCrash)) {
                            return;
                        }
                    }
                    var commits = new CommitStore(database, proofKey);
                    if ("stale-owner".equals(boundary)) {
                        awaitMarker("replacement-elected");
                        try {
                            commits.commit(fence, mutation, receipt);
                        } catch (IllegalStateException stale) {
                            if (!"Commit attempted without current ownership".equals(stale.getMessage())) {
                                throw stale;
                            }
                            plugin.getLogger().info("M6_STALE_REJECTED");
                            return;
                        }
                        throw new IllegalStateException("A stale live owner committed");
                    }
                    try {
                        commits.commit(fence, mutation, receipt);
                    } catch (java.sql.SQLException failure) {
                        if (commits.decide(mutation) != CommitStore.Outcome.COMMITTED) {
                            throw failure;
                        }
                    }
                }
                committed = System.nanoTime();
            }
            if (baseline) {
                plugin.getLogger().info("M6_BASELINE_COMMITTED");
                if (rollbackDatabaseCrash) {
                    awaitMarker("begin-open-sql-trial");
                }
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    var player = plugin.getServer().getPlayerExact(CLIENT);
                    if (player != null && ((CraftPlayer) player).getHandle().connection.connection.channel == channel) {
                        baselineReady = true;
                        signalInputReady(((CraftPlayer) player).getHandle());
                    }
                });
            } else {
                plugin.getLogger().info("M6_COMMIT_PHASE_MICROS inputToWorker=" + micros(workerStarted - inputNanos)
                        + " renew=" + micros(leaseRenewed - workerStarted)
                        + " credentials=" + micros(credentialsResolved - leaseRenewed)
                        + " encodeNbt=" + micros(payloadEncoded - credentialsResolved)
                        + " prepareAndVerify=" + micros(receiptVerified - payloadEncoded)
                        + " decision=" + micros(committed - receiptVerified));
                plugin.getLogger().info("M6_COMMITTED millis="
                        + TimeUnit.NANOSECONDS.toMillis(committed - inputNanos));
                switch (boundary) {
                    case "proxy-fence", "proxy-drain", "proxy-prefix", "proxy-stall", "proxy-process-stall",
                         "proxy-link-partition", "proxy-database-outage", "shared-database-outage",
                         "proxy-active-restart", "proxy-prefix-restart", "proxy-preownership-restart",
                         "proxy-preclosure-restart", "proxy-serial-transfers" ->
                            requestDrain(database, owners, fence, mutation, channel, batch);
                    case "proxy-unreleased-restart" ->
                            awaitRestartWithoutPermit(database, owners, fence, mutation, channel);
                    case "hold-count-budget", "hold-byte-budget" ->
                            channel.eventLoop().execute(() -> queuePressureControl(channel));
                    case "hold-protocol-transition" ->
                            channel.writeAndFlush(ClientboundStartConfigurationPacket.INSTANCE);
                    default -> { }
                }
            }
        } catch (Exception failure) {
            fail(failure);
        }
    }

    private void awaitRestartWithoutPermit(MariaDbDataSource database, OwnershipStore owners,
                                           OwnershipStore.Fence owner, TickMutation mutation, Channel channel)
            throws Exception {
        var release = releaseService(database);
        if (release.allows(owner, mutation, channel)) {
            throw new IllegalStateException("The committed mutation already has a release permit");
        }
        plugin.getLogger().info("M6_PRIMARY_HELD_WITHOUT_PERMIT");
        awaitStaleDrain(owners, release, owner, mutation, channel);
    }

    private void queuePressureControl(Channel channel) {
        var id = Identifier.fromNamespaceAndPath("failguard", "fixture_hold_pressure");
        boolean byteControl = "hold-byte-budget".equals(boundary);
        int payloadBytes = byteControl ? 256 * 1024 : 1;
        var packet = new ClientboundCustomPayloadPacket(new DiscardedPayload(id, new byte[payloadBytes]));
        int attempts = byteControl ? 33 : 1025;
        for (int attempt = 0; attempt < attempts; attempt++) {
            var write = channel.write(packet);
            if (write.isDone() && !write.isSuccess()) {
                return;
            }
        }
        fail(new IllegalStateException("Output pressure control did not reject a write"));
        channel.close();
    }

    private static long micros(long nanos) {
        return TimeUnit.NANOSECONDS.toMicros(nanos);
    }

    private static void sendTruncatedPrepare(SSLSocket socket, TickMutation mutation) throws java.io.IOException {
        socket.setEnabledProtocols(new String[] {"TLSv1.3"});
        socket.setSoTimeout(5000);
        socket.startHandshake();
        var encoded = MutationCodec.encode(mutation);
        var output = new DataOutputStream(socket.getOutputStream());
        output.writeInt(PREPARE_REQUEST_V1);
        output.writeInt(encoded.length);
        output.write(encoded, 0, encoded.length / 2);
        output.flush();
        socket.shutdownOutput();
    }

    private void requestDrain(MariaDbDataSource database, OwnershipStore owners, OwnershipStore.Fence fence,
                              TickMutation mutation, Channel channel, EncodedOutputHold.Batch batch) throws Exception {
        var release = releaseService(database);
        if ("proxy-fence".equals(boundary) || stallFixture || processStallFixture || linkPartitionFixture
                || databaseOutageFixture || sharedOutageFixture || (activeRestartFixture && !prefixRestartFixture)) {
            // Pause at the check/use boundary with the real release permit already verified.
            release.awaitPermit(fence, mutation, channel);
            plugin.getLogger().info("M6_PRIMARY_HELD_AFTER_AUTHORIZATION");
            if (stallFixture) {
                plugin.getServer().getScheduler().runTask(plugin, this::stallSimulation);
            }
            if (processStallFixture) {
                holdOwnershipTransaction(database, fence);
            }
            awaitStaleDrain(owners, release, fence, mutation, channel);
            return;
        }
        boolean prefix = "proxy-prefix".equals(boundary) || prefixRestartFixture;
        var hold = Objects.requireNonNull(channel.pipeline().get(EncodedOutputHold.class));
        var controls = Objects.requireNonNull(channel.pipeline().get(FixtureOutputControls.class));
        release.release(fence, mutation, Objects.requireNonNull(batch), prefix ? controls::firstEffectPrefix : () -> 0,
                () -> controls.writeReleaseWitness(mutation.tick()))
                .addListener(result -> {
            if (!result.isSuccess()) {
                fail(new IllegalStateException("Protected transfer batch could not be flushed", result.cause()));
                channel.close();
                return;
            }
            String marker = prefix ? "M6_PRIMARY_PREFIX" : "M6_PRIMARY_DRAINED";
            plugin.getLogger().info(marker + " drained=" + result.getNow() + " remaining " + hold.metrics()
                    + " sequence=" + mutation.tick());
            if (serialTransfers) {
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    try {
                        finishSerialStep(channel, mutation.tick());
                    } catch (RuntimeException failure) {
                        fail(failure);
                        channel.close();
                    }
                });
            }
        });
        if (serialTransfers && mutation.tick() == 1) {
            firstSerialRelease = new ReleasedBatch(fence, mutation, batch);
        }
        if (prefixRestartFixture) {
            awaitStaleDrain(owners, release, fence, mutation, channel);
        }
    }

    private void verifyConsumedBatch(MariaDbDataSource database, Channel channel) throws Exception {
        var first = Objects.requireNonNull(firstSerialRelease);
        var release = releaseService(database);
        if (!release.allows(first.owner(), first.mutation(), channel)) {
            throw new IllegalStateException("First serial permit must still be valid before the next commit");
        }
        var retry = release.release(first.owner(), first.mutation(), first.batch(), () -> 0, () -> {
            throw new IllegalStateException("A consumed batch reached the encoder again");
        });
        if (!(retry.cause() instanceof IllegalStateException stale) || !"Release batch is stale".equals(stale.getMessage())) {
            throw new IllegalStateException("A valid permit could be reused for a consumed batch");
        }
        plugin.getLogger().info("M6_CONSUMED_BATCH_REJECTED sequence=1");
    }

    private PaperReleaseService releaseService(MariaDbDataSource database) throws Exception {
        var installed = (FailGuardPaper) plugin.getServer().getPluginManager().getPlugin("FailGuard");
        var release = Objects.requireNonNull(installed).protectedReleaseService(database, UUID.fromString(proxySession),
                keys("proxy-cert").getCertificate("peer").getPublicKey());
        if (release.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
            throw new IllegalStateException("Release verifier was not loaded from the Paper plugin");
        }
        return release;
    }

    private void finishSerialStep(Channel channel, long released) {
        var player = plugin.getServer().getPlayerExact(CLIENT);
        if (player == null || !channel.isActive()) {
            return;
        }
        var handle = ((CraftPlayer) player).getHandle();
        if (handle.connection.connection.channel != channel || released != serialSequence) {
            fail(new IllegalStateException("Released transfer does not match the live serial session"));
            channel.close();
            return;
        }
        handle.sendSystemMessage(net.minecraft.network.chat.Component.literal("FAILGUARD_TRANSFER_RELEASED_" + released));
        if (released == 1) {
            clicked = false;
            serialSequence = 2;
            signalInputReady(handle);
        }
    }

    private void holdOwnershipTransaction(MariaDbDataSource database, OwnershipStore.Fence fence) throws Exception {
        try (var connection = database.getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("""
                    SELECT ownership_epoch FROM failguard_ownership_v1 WHERE stream_id = ? FOR UPDATE
                    """)) {
                lock.setQueryTimeout(5);
                lock.setBytes(1, ByteBuffer.allocate(16).putLong(stream.getMostSignificantBits())
                        .putLong(stream.getLeastSignificantBits()).array());
                try (var row = lock.executeQuery()) {
                    if (!row.next() || row.getLong(1) != fence.epoch()) {
                        throw new IllegalStateException("Expected the old owner's row for process-stall injection");
                    }
                }
            }
            plugin.getLogger().info("M6_PRIMARY_OWNERSHIP_ROW_HELD");
            awaitMarker("retry-stale-drain", Duration.ofSeconds(25));
            if (connection.isValid(1)) {
                throw new IllegalStateException("The suspended owner's idle SQL transaction was not disconnected");
            }
            plugin.getLogger().info("M6_IDLE_OWNERSHIP_SESSION_EXPIRED");
        }
    }

    private void awaitStaleDrain(OwnershipStore owners, PaperReleaseService release, OwnershipStore.Fence fence,
                                 TickMutation mutation, Channel channel) throws Exception {
        try {
            awaitMarker("retry-stale-drain", Duration.ofSeconds(25));
        } finally {
            resumeSimulation.countDown();
        }
        var current = owners.current(stream).orElseThrow();
        if (current.epoch() <= fence.epoch() || release.allows(fence, mutation, channel)) {
            throw new IllegalStateException("Former owner was not fenced from the revoked route");
        }
        channel.eventLoop().execute(() -> verifyRevokedDrain(channel, fence.epoch(), current.epoch()));
    }

    private void stallSimulation() {
        // Deliberate fault injection on the disposable simulation thread. Health I/O keeps running.
        plugin.getLogger().info("M6_PRIMARY_SIMULATION_STALLED");
        try {
            if (!resumeSimulation.await(25, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Stalled fixture was never resumed");
            }
            plugin.getLogger().info("M6_PRIMARY_SIMULATION_RESUMED");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (IllegalStateException failure) {
            fail(failure);
        }
    }

    private void verifyRevokedDrain(Channel channel, long oldEpoch, long currentEpoch) {
        String marker = "M6_REVOKED_DRAIN_REJECTED oldEpoch=" + oldEpoch + " currentEpoch=" + currentEpoch;
        if (channel.isActive()) {
            if (!linkPartitionFixture) {
                fail(new IllegalStateException("The revoked Velocity backend connection is still open"));
                return;
            }
            // A one-way cut may hide the proxy's close from this process. Discard the held output locally.
            channel.close().addListener(result -> {
                if (!result.isSuccess() || channel.isOpen()) {
                    fail(new IllegalStateException("Could not close the locally fenced backend route", result.cause()));
                    return;
                }
                plugin.getLogger().info(marker + " closedLocalBackend=true");
            });
        } else {
            plugin.getLogger().info(marker);
        }
    }

    private void runStandby() {
        try (var journal = TickJournal.open(journalPath, stream, TickJournal.DEFAULT_LIMIT);
                var listener = (SSLServerSocket) identity("standby").getServerSocketFactory()
                        .createServerSocket(transportPort, 1, InetAddress.getLoopbackAddress())) {
            journal.adoptEpoch(1);
            listener.setNeedClientAuth(true);
            listener.setSoTimeout(200);
            var credentials = keys("standby");
            var key = (java.security.PrivateKey) credentials.getKey("local", password());
            var proofKey = credentials.getCertificate("local").getPublicKey();
            var database = database();
            var commits = new CommitStore(database, proofKey);
            UUID proxyIdentity = proxySession == null ? null : UUID.fromString(proxySession);
            PublicKey proxyKey = proxyIdentity == null ? null : keys("proxy-cert").getCertificate("peer").getPublicKey();
            var closures = proxyIdentity == null ? null : new RouteClosureStore(database, proxyIdentity,
                    proxyKey);
            var boots = proxyKey == null ? null : new ProxyBootStore(database, proxyKey);
            var target = new StandbyPrepare(journal, key);
            plugin.getLogger().info("M6_STANDBY_READY");
            String recoveryTrigger = "stale-owner".equals(boundary) ? "promote-live-primary" : "primary-killed";
            var standbyOwnership = new OwnershipStore(database);
            boolean expiredLeaseChallenged = false;
            boolean standbyDatabaseUnavailable = false;
            int closureTimeouts = 0;
            RouteSuccessorStore successorClosure = null;
            UUID servingProxy = proxyIdentity;
            while (true) {
                if (activeRestartFixture) {
                    if (journal.pending().isPresent()) {
                        var boot = preclosureRestart
                                ? Objects.requireNonNull(boots).current(stream).filter(proof -> proof.generation() == 3)
                                        .orElse(null)
                                : currentSuccessor(Objects.requireNonNull(boots), Objects.requireNonNull(proxyIdentity));
                        if (boot != null) {
                            var successor = switch (boundary) {
                                case "proxy-preclosure-restart" -> RouteSuccessorStore.afterInterruptedSuccession(
                                        database, proxyIdentity, boot.session(), proxyKey);
                                case "proxy-unreleased-restart" -> RouteSuccessorStore.afterUnreleasedCommit(
                                        database, proxyIdentity, boot.session(), proxyKey);
                                default -> new RouteSuccessorStore(database, proxyIdentity, boot.session(), proxyKey);
                            };
                            if (successor.isClosed(stream, 1)) {
                                successorClosure = successor;
                                servingProxy = boot.session();
                                plugin.getLogger().info("M6_STANDBY_SUCCESSOR_CLOSURE_VERIFIED");
                                if (preownershipRestart) {
                                    awaitMarker("verify-following-boot");
                                    servingProxy = awaitProxySuccessor(boots, boot.session());
                                    if (!successor.isClosedOnFollowingBoot(stream, 1, servingProxy)) {
                                        throw new IllegalStateException("Current proxy boot cannot use the recorded closure");
                                    }
                                    plugin.getLogger().info("M6_STANDBY_FOLLOWING_BOOT_VERIFIED");
                                }
                                break;
                            }
                        }
                    }
                } else {
                    try {
                        boolean recover = canBeginRecovery(closures, journal, recoveryTrigger);
                        if (standbyDatabaseUnavailable) {
                            plugin.getLogger().info("M6_STANDBY_DATABASE_RESTORED");
                            standbyDatabaseUnavailable = false;
                        }
                        if (recover) {
                            break;
                        }
                    } catch (java.sql.SQLException failure) {
                        if (processStallFixture && failure instanceof SQLTimeoutException && closureTimeouts < 3) {
                            closureTimeouts++;
                            plugin.getLogger().info("M6_STANDBY_CLOSURE_RETRY_TIMEOUT attempt=" + closureTimeouts);
                        } else if (!sharedOutageFixture || !SqlFailures.connectionUnavailable(failure)) {
                            throw failure;
                        } else if (!standbyDatabaseUnavailable) {
                            standbyDatabaseUnavailable = true;
                            plugin.getLogger().info("M6_STANDBY_DATABASE_UNAVAILABLE");
                        }
                        Thread.sleep(200);
                        continue;
                    }
                }
                if (databaseOutageFixture && !expiredLeaseChallenged && journal.pending().isPresent()
                        && Files.exists(directory.resolve("proxy-database-cut")) && standbyOwnership.current(stream).isEmpty()) {
                    if (Objects.requireNonNull(closures).tryAcquireAfterClose(stream, UUID.randomUUID(), 1, LEASE).isPresent()) {
                        throw new IllegalStateException("Expired lease bypassed signed route closure");
                    }
                    expiredLeaseChallenged = true;
                    plugin.getLogger().info("M6_EXPIRED_LEASE_STILL_FENCED");
                }
                try (var socket = (SSLSocket) listener.accept()) {
                    PrepareProtocol.serve(socket, mutation -> {
                        if ((rollbackFixture || serialTransfers) && mutation.parent() == 1) {
                            confirmBaseline(journal, commits);
                            if (standbyDiskFull) {
                                rejectOnFullJournal(target, mutation);
                            }
                        }
                        if ("before-durability".equals(boundary)) {
                            requireEmptyJournal(journal);
                            plugin.getLogger().info("M6_STANDBY_READ_REQUEST");
                            awaitMarker("primary-killed");
                            throw new ReceiptInterrupted();
                        }
                        long preparing = System.nanoTime();
                        var receipt = target.prepare(mutation);
                        plugin.getLogger().info("M6_STANDBY_PREPARE_MICROS elapsed=" + micros(System.nanoTime() - preparing));
                        if ("receipt-return-partition".equals(boundary)) {
                            plugin.getLogger().info("M6_STANDBY_DURABLE");
                            awaitMarker("receipt-lane-cut");
                        }
                        if ("before-receipt".equals(boundary)) {
                            plugin.getLogger().info("M6_STANDBY_DURABLE");
                            awaitMarker("primary-killed");
                            throw new ReceiptInterrupted();
                        }
                        return receipt;
                    });
                    if ("receipt-return-partition".equals(boundary)) {
                        plugin.getLogger().info("M6_STANDBY_RECEIPT_SENT");
                    }
                } catch (JournalFull expected) {
                    awaitMarker("primary-killed");
                    break;
                } catch (ReceiptInterrupted expected) {
                    break;
                } catch (EOFException incomplete) {
                    if (!"interrupted-prepare".equals(boundary) || !"Incomplete prepare message".equals(incomplete.getMessage())) {
                        throw incomplete;
                    }
                    requireEmptyJournal(journal);
                    plugin.getLogger().info("M6_INCOMPLETE_REQUEST_REJECTED");
                    awaitMarker("primary-killed");
                    break;
                } catch (java.net.SocketTimeoutException retry) {
                    if (Thread.currentThread().isInterrupted()) {
                        return;
                    }
                }
            }
            var session = UUID.randomUUID();
            long expiry = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
            while (System.nanoTime() < expiry) {
                var lifetime = Duration.ofSeconds(30);
                java.util.Optional<OwnershipStore.Fence> acquired;
                if (successorClosure != null) {
                    acquired = preownershipRestart
                            ? successorClosure.tryAcquireOnFollowingBoot(stream, session, 1, lifetime, servingProxy)
                            : successorClosure.tryAcquireAfterClose(stream, session, 1, lifetime);
                } else if (closures != null) {
                    acquired = closures.tryAcquireAfterClose(stream, session, 1, lifetime);
                } else {
                    acquired = standbyOwnership.tryAcquire(stream, session, 1, lifetime);
                }
                if (acquired.isPresent()) {
                    var replay = recoverJournal(commits, acquired.get(), journal);
                    if (replay.isEmpty()) {
                        if ("stale-owner".equals(boundary)) {
                            Files.createFile(directory.resolve("replacement-elected"));
                        }
                        plugin.getLogger().info("M6_UNCOMMITTED_REJECTED");
                        return;
                    }
                    if (rollbackFixture && (commits.head(stream) != 1 || replay.getFirst().tick() != 1)) {
                        throw new IllegalStateException("Recovery departed from the committed baseline");
                    }
                    var checkpoint = replay.getLast();
                    recovered = NbtIo.readCompressed(new ByteArrayInputStream(checkpoint.payload()),
                            NbtAccounter.create(NBT_LIMIT));
                    int sourceTick = recovered.getInt("sourceTick").orElseThrow();
                    plugin.getLogger().info("M6_RECOVERY_PROVENANCE paperTick=" + sourceTick
                            + " sequence=" + checkpoint.tick() + " epoch=" + checkpoint.epoch());
                    var installed = (FailGuardPaper) plugin.getServer().getPluginManager().getPlugin("FailGuard");
                    var recovery = Objects.requireNonNull(installed).protectedRecoveryService(database, proofKey,
                            proxyKey, key);
                    if (recovery.getClass().getClassLoader() != installed.getClass().getClassLoader()) {
                        throw new IllegalStateException("Standby recovery was not loaded from the Paper plugin");
                    }
                    String deployment = selectRecoveryDeployment(installed);
                    Path catalogDirectory = recoveryWorld.toAbsolutePath().normalize().getParent()
                            .resolve("failguard-recovery");
                    Files.createDirectories(catalogDirectory);
                    try (var catalog = ContentCatalog.open(catalogDirectory, 4096,
                            TickMutation.MAX_PAYLOAD_BYTES + 64, TickJournal.DEFAULT_LIMIT);
                            var staged = recovery.stage(acquired.get(), replay, deployment, catalog, recoveryWorld)) {
                        stageChest();
                        owner = acquired.get();
                        if ("proxy-restart".equals(boundary) || repeatedRestart) {
                            plugin.getLogger().info("M6_RESTART_RECOVERY_STAGED");
                            var bootStore = Objects.requireNonNull(boots);
                            servingProxy = awaitProxySuccessor(bootStore, Objects.requireNonNull(proxyIdentity));
                            plugin.getLogger().info("M6_STANDBY_PROXY_BOOT_VERIFIED");
                            if (repeatedRestart) {
                                awaitRepeatedRestartReadiness(standbyOwnership);
                                servingProxy = awaitProxySuccessor(bootStore, servingProxy);
                                plugin.getLogger().info("M6_STANDBY_LATEST_BOOT_VERIFIED");
                            } else {
                                awaitMarker("verify-restart-readiness");
                            }
                        }
                        if (servingProxy != null && "proxy-fence".equals(boundary)) {
                            plugin.getLogger().info("M6_STAGED_ADMISSION_CLOSED");
                            awaitMarker("resume-readiness");
                        }
                        try {
                            admission = staged.verifyAndPublish(servingProxy, this::verifyStagedChest);
                        } catch (PaperRecoveryService.VerificationFailure invalid) {
                            if ("proxy-restart".equals(boundary) || repeatedRestart) {
                                plugin.getLogger().log(java.util.logging.Level.WARNING,
                                        "M6_STAGED_RECOVERY_REJECTED", invalid);
                                return;
                            }
                            throw invalid;
                        }
                        plugin.getLogger().info("M6_PAPER_ARTIFACT_RECOVERY_VERIFIED sequence=" + checkpoint.tick());
                        listener.close();
                        ready = true;
                        plugin.getLogger().info("M6_RECOVERY_READY");
                        try {
                            recoveryStop.await();
                        } catch (InterruptedException stopped) {
                            if (recoveryStop.getCount() != 0) {
                                throw stopped;
                            }
                        } finally {
                            ready = false;
                        }
                    }
                    return;
                }
                Thread.sleep(100);
            }
            throw new IllegalStateException("Replacement ownership did not become available");
        } catch (Exception failure) {
            fail(failure);
        }
    }

    private String selectRecoveryDeployment(FailGuardPaper installed) throws Exception {
        Path artifact = Path.of(installed.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        int limit = 32 * 1024 * 1024;
        byte[] bytes;
        try (var input = Files.newInputStream(artifact)) {
            bytes = input.readNBytes(limit + 1);
        }
        var hex = HexFormat.of();
        String selected = Objects.requireNonNull(System.getProperty("failguard.fixture.paperPluginDigest"));
        if (bytes.length > limit || !selected.equals(hex.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))) {
            throw new IllegalStateException("Installed Paper artifact differs from the fixture deployment selection");
        }
        var member = new DeploymentManifest.Artifact(InventoryPolicy.Category.PLUGIN_JAR,
                hex.formatHex(MutationCodec.blake3(bytes)), bytes.length);
        return DeploymentManifest.create(stream, stream, 0,
                Map.of(new ArtifactPath("plugins/" + artifact.getFileName()), member), null).id();
    }

    private void rejectOnFullJournal(StandbyPrepare target, TickMutation mutation)
            throws IOException, GeneralSecurityException {
        int capacity = 2 * 1024 * 1024;
        var space = Files.getFileStore(journalPath);
        if (!"tmpfs".equals(space.type()) || space.getTotalSpace() != capacity) {
            throw new IOException("Storage fault requires a private 2 MiB tmpfs");
        }
        Path pressure = journalPath.resolveSibling("test-pressure");
        long baselineBytes = Files.size(journalPath);
        try {
            Files.write(pressure, new byte[capacity], StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            throw new IllegalStateException("Storage pressure did not fill the fixture mount");
        } catch (IOException full) {
            if (space.getUsableSpace() != 0 || !Files.isRegularFile(pressure)) {
                throw full;
            }
        }
        try {
            target.prepare(mutation);
        } catch (IOException refused) {
            long written = Files.size(journalPath) - baselineBytes;
            if (written <= 0 || space.getUsableSpace() != 0) {
                throw refused;
            }
            plugin.getLogger().info("M6_STANDBY_DISK_FULL partialBytes=" + written);
            throw new JournalFull(refused);
        }
        throw new IllegalStateException("Standby signed a receipt on the exhausted filesystem");
    }

    private List<TickMutation> recoverJournal(CommitStore commits, OwnershipStore.Fence replacement,
                                              TickJournal journal) throws IOException, SQLException {
        if (!standbyDiskFull) {
            return reconcileJournal(commits, replacement, journal);
        }
        journal.close();
        try (var reopened = TickJournal.open(journalPath, stream, TickJournal.DEFAULT_LIMIT)) {
            if (reopened.pending().isPresent() || Files.getFileStore(journalPath).getUsableSpace() != 0) {
                throw new IllegalStateException("Expected a repaired journal on the exhausted filesystem");
            }
            return reconcileJournal(commits, replacement, reopened);
        }
    }

    private List<TickMutation> reconcileJournal(CommitStore commits,
            OwnershipStore.Fence replacement, TickJournal journal) throws IOException, SQLException {
        var replay = commits.recover(replacement, journal);
        int expected = serialTransfers ? 2 : 1;
        if ((!replay.isEmpty() || serialTransfers)
                && (replay.size() != expected || !replay.equals(commits.recover(replacement, journal)))) {
            throw new IllegalStateException("Unexpected committed prefix");
        }
        return replay;
    }

    private static final class JournalFull extends IOException {
        private JournalFull(IOException cause) {
            super(cause);
        }
    }

    private UUID awaitProxySuccessor(ProxyBootStore bootStore, UUID predecessor) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        while (System.nanoTime() < deadline) {
            var current = currentSuccessor(bootStore, predecessor);
            if (current != null) {
                return current.session();
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("Replacement proxy boot was never verified");
    }

    private ProxyBootStore.Proof currentSuccessor(ProxyBootStore boots, UUID predecessor)
            throws java.sql.SQLException {
        var current = boots.current(stream).orElseThrow();
        if (current.session().equals(predecessor)) {
            return null;
        }
        if (!current.predecessor().equals(predecessor)) {
            throw new IllegalStateException("Unexpected proxy boot succession");
        }
        return current;
    }

    private void awaitRepeatedRestartReadiness(OwnershipStore owners) throws Exception {
        Path verify = directory.resolve("verify-restart-readiness");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
        do {
            if (!owners.renew(Objects.requireNonNull(owner), LEASE)) {
                throw new IllegalStateException("Staged recovery lost its ownership while admission was held");
            }
            if (Files.exists(verify)) {
                return;
            }
            Thread.sleep(1000);
        } while (System.nanoTime() < deadline);
        throw new IllegalStateException("Staged recovery was never released for verification");
    }

    private boolean canBeginRecovery(RouteClosureStore closures, TickJournal journal, String trigger)
            throws java.sql.SQLException {
        if (closures == null) {
            return Files.exists(directory.resolve(trigger));
        }
        return journal.pending().isPresent() && closures.isClosed(stream, 1);
    }

    private static void requireEmptyJournal(TickJournal journal) {
        if (journal.pending().isPresent() || !journal.replayAfter(0).isEmpty()) {
            throw new IllegalStateException("The interrupted request left gameplay data in the journal");
        }
    }

    private void confirmBaseline(TickJournal journal, CommitStore commits) throws java.io.IOException {
        if (!journal.replayAfter(0).isEmpty()) {
            return;
        }
        var baseline = journal.pending().orElseThrow();
        try {
            if (baseline.tick() != 1 || commits.decide(baseline) != CommitStore.Outcome.COMMITTED) {
                throw new IllegalStateException("Transfer arrived before the baseline committed");
            }
            journal.recordDecision(baseline.epoch(), baseline.operation(), TickJournal.State.COMMITTED);
        } catch (java.sql.SQLException failure) {
            throw new java.io.IOException("Could not reconcile the committed baseline", failure);
        }
    }

    private static final class ReceiptInterrupted extends java.io.IOException {
    }

    private void awaitMarker(String marker) throws java.io.IOException {
        awaitMarker(marker, Duration.ofSeconds(12));
    }

    private void awaitMarker(String marker, Duration timeout) throws java.io.IOException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!Files.exists(directory.resolve(marker))) {
            if (System.nanoTime() >= deadline) {
                throw new java.io.IOException("Fixture marker timed out: " + marker);
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException("Fixture stopped", stopped);
            }
        }
    }

    private DataSource loseCommitReply(DataSource database, long sequence) {
        var committedConnections = new AtomicInteger();
        return interceptCommit(database, connection -> {
            connection.commit();
            switch (committedConnections.incrementAndGet()) {
                case 1 -> {
                    plugin.getLogger().info("M6_SQL_REPLY_LOST sequence=" + sequence);
                    throw new SQLRecoverableException("Fixture lost the SQL COMMIT reply", "08007");
                }
                case 2 -> plugin.getLogger().info("M6_SQL_DECISION_READBACK sequence=" + sequence);
                default -> throw new IllegalStateException("Decision readback retried unexpectedly");
            }
        });
    }

    @FunctionalInterface
    private interface CommitControl {
        void commit(Connection connection) throws Exception;
    }

    private DataSource interceptCommit(DataSource database, CommitControl control) {
        return (DataSource) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {DataSource.class}, (proxy, method, arguments) -> {
                    Object result = invoke(database, method, arguments);
                    if (!(result instanceof Connection connection)) {
                        return result;
                    }
                    return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                            new Class<?>[] {Connection.class}, (wrapper, call, parameters) -> {
                                if (!"commit".equals(call.getName())) {
                                    return invoke(connection, call, parameters);
                                }
                                control.commit(connection);
                                return null;
                            });
                });
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
        try {
            return method.invoke(target, arguments);
        } catch (java.lang.reflect.InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    private void stageChest() throws Exception {
        onServerThread(() -> {
            var world = (org.bukkit.craftbukkit.CraftWorld) plugin.getServer().getWorlds().getFirst();
            var level = world.getHandle();
            var position = BlockPos.of(recovered.getLong("chestPosition").orElseThrow());
            level.setBlock(position, Blocks.CHEST.defaultBlockState(), Block.UPDATE_CLIENTS);
            chest = (ChestBlockEntity) level.getBlockEntity(position);
            DistributedTransferState.restoreChest(level, chest, recovered.getCompound("state").orElseThrow());
        });
    }

    private void verifyStagedChest() throws Exception {
        onServerThread(() -> {
            var world = (org.bukkit.craftbukkit.CraftWorld) plugin.getServer().getWorlds().getFirst();
            var level = world.getHandle();
            var position = BlockPos.of(recovered.getLong("chestPosition").orElseThrow());
            if (!level.getBlockState(position).equals(Blocks.CHEST.defaultBlockState())
                    || !(level.getBlockEntity(position) instanceof ChestBlockEntity staged)) {
                throw new IllegalStateException("The staged chest changed before proxy restart");
            }
            DistributedTransferState.verifyChest(level, staged, recovered.getCompound("state").orElseThrow());
            chest = staged;
        });
    }

    private void onServerThread(Runnable action) throws Exception {
        var applied = new java.util.concurrent.CompletableFuture<Void>();
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            try {
                action.run();
                applied.complete(null);
            } catch (Exception failure) {
                applied.completeExceptionally(failure);
            }
        });
        applied.get(10, TimeUnit.SECONDS);
    }

    private MariaDbDataSource database() throws java.sql.SQLException {
        String url = Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_URL"));
        if (processStallFixture && !standby) {
            // Keep the lock across a five-second standby query and let MariaDB expire it while the JVM is suspended.
            url += (url.contains("?") ? "&" : "?") + "sessionVariables=idle_transaction_timeout=9,"
                    + "idle_readonly_transaction_timeout=9,idle_write_transaction_timeout=9";
        }
        var source = new MariaDbDataSource(url);
        source.setUser(Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_USER")));
        source.setPassword(Objects.requireNonNull(System.getenv("FAILGUARD_TEST_MARIADB_PASSWORD")));
        return source;
    }

    private KeyStore keys(String name) throws Exception {
        var keyStore = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(directory.resolve(name + ".p12"))) {
            keyStore.load(input, password());
        }
        return keyStore;
    }

    private SSLContext identity(String local) throws Exception {
        String peer = local.equals("primary") ? "standby" : "primary";
        var managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        managers.init(keys(local), password());
        var trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(keys(peer + "-cert"));
        var result = SSLContext.getInstance("TLSv1.3");
        result.init(managers.getKeyManagers(), trust.getTrustManagers(), null);
        return result;
    }

    private static char[] password() {
        return "fixture-only".toCharArray();
    }

    private void fail(Exception failure) {
        ready = false;
        plugin.getLogger().log(Level.SEVERE, "M6_FIXTURE_FAILED", failure);
    }
}
