package com.maticcm.failguard.paper;

import static com.maticcm.failguard.paper.PaperCheckpointCapture.method;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.resolve;

import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.AlphaSettings;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.RouteReadinessStore;
import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.bukkit.Bukkit;
import org.bukkit.World;

/** Stages a fenced, exact native checkpoint while player admission is closed. */
public final class PaperRecoveryService {
    private static final long NBT_LIMIT = 1024 * 1024L;
    private static final int MAX_LINEAGE = 4096;
    private final DataSource database;
    private final PublicKey standbyKey;
    private final PublicKey proxyKey;
    private final PrivateKey signingKey;
    private final CommitStore commits;
    private final Method boundedAccounter;
    private final Method readCompressed;
    private final Method writeCompressed;
    private final Method getCompound;
    private final Method getString;
    private final PaperChestRecovery chestRecovery;

    PaperRecoveryService(FailGuardPaper plugin, DataSource database, PublicKey standbyKey, PublicKey proxyKey,
                         PrivateKey signingKey) throws ReflectiveOperationException {
        var server = plugin.getServer().getClass().getClassLoader();
        this.database = database;
        this.standbyKey = standbyKey;
        this.proxyKey = proxyKey;
        this.signingKey = signingKey;
        commits = new CommitStore(database, standbyKey);
        var compound = resolve(server, "net.minecraft.nbt.CompoundTag");
        var io = resolve(server, "net.minecraft.nbt.NbtIo");
        var limit = resolve(server, "net.minecraft.nbt.NbtAccounter");
        boundedAccounter = method(limit, "create", limit, long.class);
        readCompressed = method(io, "readCompressed", compound, InputStream.class, limit);
        writeCompressed = method(io, "writeCompressed", void.class, compound, OutputStream.class);
        getCompound = method(compound, "getCompound", Optional.class, String.class);
        getString = method(compound, "getString", Optional.class, String.class);
        chestRecovery = new PaperChestRecovery(server);
    }

    /** Caller holds admission closed and supplies the selected deployment and private standby world. */
    public Staged stage(Fence owner, List<TickMutation> lineage, String deployment, ContentCatalog catalog,
                        Path worldRoot, World world) throws Exception {
        return stage(owner, lineage, deployment, catalog, worldRoot, world, null, null);
    }

    Staged stage(Fence owner, List<TickMutation> lineage, String deployment, ContentCatalog catalog,
                 Path worldRoot, World world, UUID expectedPlayer, AlphaSettings.Chest expectedChest) throws Exception {
        requireWorker();
        if (lineage.size() > MAX_LINEAGE) {
            throw new IllegalArgumentException("Recovery lineage exceeds the supported member count");
        }
        var records = List.copyOf(lineage);
        var head = commits.verifyRecoveryLineage(owner, records);
        Path root = worldRoot.toAbsolutePath().normalize();
        requireDirectory(root);
        var custody = PaperRecoveryCustody.retain(catalog, head, deployment, records);
        try {
            return stagePinned(owner, head, root, world, custody, expectedPlayer, expectedChest);
        } catch (Exception | Error failure) {
            try {
                custody.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private Staged stagePinned(Fence owner, CommittedHead head, Path root, World world, PaperRecoveryCustody custody,
                               UUID expectedPlayer, AlphaSettings.Chest expectedChest) throws Exception {
        var mutation = custody.verifyAndReadHead();
        byte[] payload = mutation.payload();
        Object snapshot = read(new ByteArrayInputStream(payload));
        var state = required(getCompound, snapshot, "state");
        UUID player = UUID.fromString((String) required(getString, state, "player"));
        var nativePlayer = required(getCompound, snapshot, "playerData");
        var chest = chestRecovery.target(world, snapshot, required(getCompound, state, "container"),
                (String) required(getString, nativePlayer, "Dimension"));
        if (expectedPlayer != null && (!expectedPlayer.equals(player) || !chestRecovery.matches(chest,
                expectedChest.x(), expectedChest.y(), expectedChest.z()))) {
            throw new IllegalStateException("Committed state is outside the configured alpha player and chest scope");
        }
        byte[] progress = ((String) required(getString, snapshot, "advancementFile")).getBytes(StandardCharsets.UTF_8);
        Path players = child(root, "players");
        Path dataFile = child(players, "data").resolve(player + ".dat");
        Path advancements = child(players, "advancements").resolve(player + ".json");
        replace(dataFile, out -> writeCompressed.invoke(null, nativePlayer, out));
        replace(advancements, out -> out.write(progress));
        var staged = new Staged(owner, mutation, head, player, dataFile, advancements, nativePlayer, progress,
                chest, custody);
        staged.verifyFiles();
        if (!commits.isCurrentHead(owner, head)) {
            throw new IllegalStateException("Standby lost recovery ownership before applying the committed chest");
        }
        chestRecovery.restore(chest);
        return staged;
    }

    public static final class VerificationFailure extends IOException {
        private VerificationFailure(Exception cause) {
            super("Committed recovery staging could not be verified", cause);
        }
    }

    public final class Staged implements AutoCloseable {
        private final Fence owner;
        private final TickMutation mutation;
        private final CommittedHead head;
        private final UUID player;
        private final Path dataFile;
        private final Path advancements;
        private final Object nativePlayer;
        private final byte[] progress;
        private final PaperChestRecovery.Target chest;
        private final PaperRecoveryCustody custody;
        private volatile boolean closed;

        private Staged(Fence owner, TickMutation mutation, CommittedHead head, UUID player, Path dataFile,
                       Path advancements, Object nativePlayer, byte[] progress, PaperChestRecovery.Target chest,
                       PaperRecoveryCustody custody) {
            this.owner = owner;
            this.mutation = mutation;
            this.head = head;
            this.player = player;
            this.dataFile = dataFile;
            this.advancements = advancements;
            this.nativePlayer = nativePlayer;
            this.progress = progress;
            this.chest = chest;
            this.custody = custody;
        }

        public Admission verifyAndPublish(UUID proxySession) throws Exception {
            requireWorker();
            if (closed) {
                throw new IllegalStateException("Recovery pin was closed before readiness");
            }
            try {
                custody.verifyAndReadHead();
                verifyFiles();
                chestRecovery.verify(chest);
            } catch (Exception failure) {
                throw new VerificationFailure(failure);
            }
            if (proxySession == null) {
                if (!commits.isCurrentHead(owner, head)) {
                    throw new IllegalStateException("Standby lost the selected checkpoint before admission");
                }
                return new Admission(this, null, null);
            }
            var readiness = new RouteReadinessStore(database, proxySession, standbyKey, proxyKey);
            var proof = RouteReadinessStore.sign(owner, proxySession, mutation, signingKey);
            try {
                readiness.publish(proof);
            } catch (SQLException failure) {
                try {
                    if (readiness.isCurrent(proof)) {
                        return new Admission(this, readiness, proof);
                    }
                } catch (SQLException readback) {
                    failure.addSuppressed(readback);
                }
                throw failure;
            }
            if (!readiness.isCurrent(proof)) {
                throw new IllegalStateException("Published readiness is no longer current");
            }
            return new Admission(this, readiness, proof);
        }

        @Override
        public void close() throws IOException {
            requireWorker();
            closed = true;
            custody.close();
        }

        private void verifyFiles() throws Exception {
            requireFile(dataFile);
            requireFile(advancements);
            try (var saved = Files.newInputStream(dataFile, LinkOption.NOFOLLOW_LINKS);
                 var json = Files.newInputStream(advancements, LinkOption.NOFOLLOW_LINKS)) {
                if (!nativePlayer.equals(read(saved)) || !Arrays.equals(progress, json.readNBytes(progress.length + 1))) {
                    throw new IllegalStateException("Staged native player files differ from the committed checkpoint");
                }
            }
        }
    }

    public final class Admission {
        private final Staged staged;
        private final RouteReadinessStore readiness;
        private final RouteReadinessStore.Proof proof;

        private Admission(Staged staged, RouteReadinessStore readiness, RouteReadinessStore.Proof proof) {
            this.staged = staged;
            this.readiness = readiness;
            this.proof = proof;
        }

        public boolean allows(UUID player) throws SQLException, IOException {
            requireWorker();
            if (staged.closed || !staged.player.equals(player)) {
                return false;
            }
            staged.custody.verifyAndReadHead();
            boolean eligible = readiness == null
                    ? commits.isCurrentHead(staged.owner, staged.head) : readiness.isCurrent(proof);
            return eligible && !staged.closed;
        }
    }

    private Object read(InputStream input) throws ReflectiveOperationException {
        return readCompressed.invoke(null, input, boundedAccounter.invoke(null, NBT_LIMIT));
    }

    private static Object required(Method getter, Object tag, String name) throws ReflectiveOperationException {
        return ((Optional<?>) getter.invoke(tag, name)).orElseThrow();
    }

    private static Path child(Path root, String name) throws IOException {
        Path path = root.resolve(name);
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(path);
        }
        requireDirectory(path);
        return path;
    }

    private static void requireDirectory(Path path) throws IOException {
        if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())) {
            throw new IOException("Recovery directory must be canonical and local");
        }
    }

    private static void requireFile(Path path) throws IOException {
        requireDirectory(path.getParent());
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !path.equals(path.toRealPath())) {
            throw new IOException("Recovery member must be a regular file beneath its staging directory");
        }
    }

    @FunctionalInterface
    private interface FileWriter {
        void write(OutputStream output) throws Exception;
    }

    private static void replace(Path destination, FileWriter writer) throws Exception {
        if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) {
            requireFile(destination);
        }
        Path temporary = Files.createTempFile(destination.getParent(), ".failguard-", ".tmp");
        try {
            try (var output = Files.newOutputStream(temporary, LinkOption.NOFOLLOW_LINKS)) {
                writer.write(output);
            }
            try (var file = FileChannel.open(temporary, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                file.force(true);
            }
            Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static void requireWorker() {
        if (Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Checkpoint recovery requires an I/O worker");
        }
    }
}
