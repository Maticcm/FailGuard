package com.maticcm.failguard.testing.nativeprobe;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import io.papermc.paper.ServerBuildInfo;
import java.io.ByteArrayOutputStream;
import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

public final class NativeTransferProbe extends JavaPlugin implements Listener {
    private static final long EPOCH = 11;
    private static final long MAX_NBT = 1024 * 1024;
    private static final BlockPos CHEST_POSITION = new BlockPos(0, 100, 0);

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final MenuPacketGate gate = new MenuPacketGate();
    private NativeTransferState state;
    private CompletableFuture<Receipt> write;
    private CompletableFuture<CompoundTag> read;
    private boolean done;
    private boolean deposit;
    private boolean source;
    private boolean sideEffects;
    private boolean progression;
    private Path snapshot;
    private int packetCount;

    private record Receipt(long epoch, int bytes, long encodeNanos, long forceNanos) {
    }

    @Override
    public void onEnable() {
        var build = ServerBuildInfo.buildInfo();
        if (!build.minecraftVersionId().equals("26.3") || build.buildNumber().orElse(-1) != 273) {
            throw new IllegalStateException("Fixture requires stock Paper 26.3 build 273");
        }
        String mode = System.getProperty("failguard.fixture.mode", "");
        if (mode.equals("connected")) {
            if (!getServer().getIp().equals("127.0.0.1") || getServer().getOnlineMode()) {
                throw new IllegalStateException("Connected trace requires the disposable loopback fixture");
            }
            getServer().getPluginManager().registerEvents(
                    new ConnectedTransferTrace(this, Boolean.getBoolean("failguard.fixture.deposit")), this);
            return;
        }
        if (!mode.equals("source") && !mode.equals("destination")) {
            throw new IllegalArgumentException("Expected source or destination fixture mode");
        }
        source = mode.equals("source");
        sideEffects = Boolean.getBoolean("failguard.fixture.sideEffects");
        progression = Boolean.getBoolean("failguard.fixture.progression");
        deposit = Boolean.getBoolean("failguard.fixture.deposit");
        snapshot = Path.of(System.getProperty("failguard.fixture.snapshot"));
        if (!source) {
            read = CompletableFuture.supplyAsync(() -> {
                try {
                    return NbtIo.readCompressed(snapshot, NbtAccounter.create(MAX_NBT));
                } catch (Exception error) {
                    throw new IllegalStateException("Could not read fixture snapshot", error);
                }
            }, io);
        }
        getServer().getPluginManager().registerEvents(this, this);
    }

    @EventHandler
    public void onTickEnd(ServerTickEndEvent event) {
        if (done) {
            return;
        }
        try {
            if (source) {
                sourceTick(event.getTickNumber());
            } else if (read.isDone()) {
                destinationTick();
            }
        } catch (Exception error) {
            done = true;
            getLogger().log(java.util.logging.Level.SEVERE, "FAILGUARD_NATIVE_PROBE_FAIL", error);
            if (state != null) {
                var failedState = state;
                state = null;
                try {
                    failedState.close();
                } catch (RuntimeException closeError) {
                    getLogger().log(java.util.logging.Level.WARNING, "Could not drain rejected fixture channel", closeError);
                }
            }
        }
    }

    private void sourceTick(long tick) {
        if (write == null) {
            state = fixture();
            state.seed(deposit, sideEffects || progression);
            if (progression) {
                var before = state.progression();
                state.transfer(deposit);
                var after = state.progression();
                if (!deposit && (before.get("advancements").equals(after.get("advancements"))
                        || before.get("recipeBook").equals(after.get("recipeBook")))) {
                    throw new IllegalStateException("Withdrawal did not change both native progression groups");
                }
                var captured = state.capture(tick, EPOCH, deposit);
                captured.put("progression", after);
                write = CompletableFuture.supplyAsync(() -> forceSnapshot(captured), io);
                return;
            }
            gate.arm();
            if (sideEffects) {
                checkSideEffects();
                return;
            }
            state.transfer(deposit);
            var held = gate.trace();
            if (held.size() != 2 || state.channel().readOutbound() != null
                    || held.get(0).getSlot() == held.get(1).getSlot()) {
                throw new IllegalStateException("Expected two distinct blocked slot updates and no outbound packet");
            }
            packetCount = held.size();
            getLogger().info("FAILGUARD_NATIVE_HELD " + held.stream()
                    .map(packet -> "slot=" + packet.getSlot() + "/state=" + packet.getStateId()).toList());
            long allocated = allocatedBytes();
            long start = System.nanoTime();
            CompoundTag captured = state.capture(tick, EPOCH, deposit);
            long elapsed = System.nanoTime() - start;
            getLogger().info("FAILGUARD_NATIVE_CAPTURE tick=" + tick + " nanos=" + elapsed
                    + " allocatedBytes=" + (allocatedBytes() - allocated));
            write = CompletableFuture.supplyAsync(() -> forceSnapshot(captured), io);
            return;
        }
        if (write.isDone()) {
            Receipt receipt = write.join();
            if (progression) {
                done = true;
                getLogger().info("FAILGUARD_NATIVE_SOURCE_PASS progressionBytes=" + receipt.bytes());
                return;
            }
            if (state.channel().readOutbound() != null) {
                throw new IllegalStateException("Outbound packet escaped before receipt consumption");
            }
            var expected = gate.trace();
            gate.release(state.channel().pipeline().context(gate), receipt.epoch(), EPOCH);
            for (ClientboundContainerSetSlotPacket packet : expected) {
                if (state.channel().readOutbound() != packet) {
                    throw new IllegalStateException("Queued packet lost or reordered");
                }
            }
            if (state.channel().readOutbound() != null) {
                throw new IllegalStateException("Unexpected packet after ordered release");
            }
            done = true;
            getLogger().info("FAILGUARD_NATIVE_SOURCE_PASS packets=" + packetCount + " bytes=" + receipt.bytes()
                    + " nbtEncodeNanos=" + receipt.encodeNanos() + " fileForceNanos=" + receipt.forceNanos());
        }
    }

    private void checkSideEffects() {
        try {
            state.transfer(deposit);
        } catch (RuntimeException error) {
            if (gate.rejectedPacket() == null) {
                throw error;
            }
        }
        if (!"ClientboundRecipeBookAddPacket".equals(gate.rejectedPacket())
                || state.channel().outboundMessages().size() != 0) {
            throw new IllegalStateException("Expected a blocked recipe update from the native slot listener, got "
                    + gate.rejectedPacket());
        }
        done = true;
        getLogger().info("FAILGUARD_NATIVE_SIDE_EFFECT_PASS rejected=" + gate.rejectedPacket());
    }

    private Receipt forceSnapshot(CompoundTag snapshotTag) {
        try {
            long start = System.nanoTime();
            var bytes = new ByteArrayOutputStream();
            NbtIo.writeCompressed(snapshotTag, bytes);
            long encode = System.nanoTime() - start;
            var data = ByteBuffer.wrap(bytes.toByteArray());
            try (var file = FileChannel.open(snapshot, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                while (data.hasRemaining()) {
                    file.write(data);
                }
                start = System.nanoTime();
                file.force(true);
                return new Receipt(snapshotTag.getLong("epoch").orElseThrow(), bytes.size(), encode,
                        System.nanoTime() - start);
            }
        } catch (Exception error) {
            throw new IllegalStateException("Fixture snapshot was not acknowledged", error);
        }
    }

    private void destinationTick() {
        CompoundTag expected = read.join();
        long tick = expected.getLong("sourceTick").orElseThrow();
        long epoch = expected.getLong("epoch").orElseThrow();
        if (epoch != EPOCH || tick <= 0 || expected.getBooleanOr("deposit", !deposit) != deposit) {
            throw new IllegalStateException("Fixture snapshot tick, epoch or direction mismatch");
        }
        state = fixture();
        if (progression) {
            var initial = state.progression();
            var malformed = expected.getCompound("progression").orElseThrow().copy();
            malformed.putString("recipeBook", "invalid");
            try {
                state.restoreProgression(malformed);
                throw new IllegalStateException("Malformed progression was accepted");
            } catch (java.util.NoSuchElementException rejected) {
                if (!initial.equals(state.progression())) {
                    throw new IllegalStateException("Malformed progression changed the detached player", rejected);
                }
            }
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            state.restore(expected);
            state.verifyTransfer(deposit);
            CompoundTag observed = state.capture(tick, epoch, deposit);
            if (progression) {
                state.restoreProgression(expected.getCompound("progression").orElseThrow());
                observed.put("progression", state.progression());
            }
            if (!expected.equals(observed)) {
                var differences = expected.keySet().stream()
                        .filter(key -> !java.util.Objects.equals(expected.get(key), observed.get(key))).sorted().toList();
                throw new IllegalStateException("Native round trip mismatch: " + differences);
            }
        }
        done = true;
        getLogger().info("FAILGUARD_NATIVE_DESTINATION_PASS tick=" + tick + " epoch=" + epoch + " replays=2");
    }

    private NativeTransferState fixture() {
        var world = (CraftWorld) getServer().getWorlds().getFirst();
        return new NativeTransferState(world.getHandle(), CHEST_POSITION, gate);
    }

    private static long allocatedBytes() {
        var bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        return bean.getCurrentThreadAllocatedBytes();
    }

    @Override
    public void onDisable() {
        io.shutdownNow();
        if (state != null) {
            state.close();
        }
    }
}
