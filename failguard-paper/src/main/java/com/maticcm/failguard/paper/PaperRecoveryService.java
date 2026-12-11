package com.maticcm.failguard.paper;

import static com.maticcm.failguard.paper.PaperCheckpointCapture.method;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.resolve;

import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.database.RouteReadinessStore;
import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.DurabilityReceipt;
import com.maticcm.failguard.storage.TickMutation;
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
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.bukkit.Bukkit;

/** Stages a fenced, exact native checkpoint while player admission is closed. */
public final class PaperRecoveryService {
    private static final long NBT_LIMIT = 1024 * 1024L;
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

    PaperRecoveryService(ClassLoader server, DataSource database, PublicKey standbyKey, PublicKey proxyKey,
                         PrivateKey signingKey) throws ReflectiveOperationException {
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
    }

    /** The caller supplies its private, stopped-to-admission world root and the journal-selected mutation. */
    public Staged stage(Fence owner, TickMutation mutation, Path worldRoot) throws Exception {
        requireWorker();
        var head = new CommittedHead(mutation.stream(), mutation.operation(), mutation.epoch(), mutation.tick(),
                DurabilityReceipt.digestOf(mutation));
        if (!commits.isCurrentHead(owner, head)) {
            throw new IllegalStateException("Cannot stage a checkpoint without its live replacement owner");
        }
        Path root = worldRoot.toAbsolutePath().normalize();
        requireDirectory(root);
        byte[] payload = mutation.payload();
        Object snapshot = read(new ByteArrayInputStream(payload));
        UUID player = UUID.fromString((String) required(getString, required(getCompound, snapshot, "state"), "player"));
        var nativePlayer = required(getCompound, snapshot, "playerData");
        byte[] progress = ((String) required(getString, snapshot, "advancementFile")).getBytes(StandardCharsets.UTF_8);
        Path players = child(root, "players");
        Path dataFile = child(players, "data").resolve(player + ".dat");
        Path advancements = child(players, "advancements").resolve(player + ".json");
        replace(dataFile, out -> writeCompressed.invoke(null, nativePlayer, out));
        replace(advancements, out -> out.write(progress));
        var staged = new Staged(owner, mutation, head, player, dataFile, advancements, nativePlayer, progress);
        staged.verifyFiles();
        return staged;
    }

    @FunctionalInterface
    public interface WorldVerification {
        void verify() throws Exception;
    }

    public static final class VerificationFailure extends IOException {
        private VerificationFailure(Exception cause) {
            super("Committed recovery staging could not be verified", cause);
        }
    }

    public final class Staged {
        private final Fence owner;
        private final TickMutation mutation;
        private final CommittedHead head;
        private final UUID player;
        private final Path dataFile;
        private final Path advancements;
        private final Object nativePlayer;
        private final byte[] progress;

        private Staged(Fence owner, TickMutation mutation, CommittedHead head, UUID player, Path dataFile,
                       Path advancements, Object nativePlayer, byte[] progress) {
            this.owner = owner;
            this.mutation = mutation;
            this.head = head;
            this.player = player;
            this.dataFile = dataFile;
            this.advancements = advancements;
            this.nativePlayer = nativePlayer;
            this.progress = progress;
        }

        public Admission verifyAndPublish(UUID proxySession, WorldVerification world) throws Exception {
            requireWorker();
            try {
                world.verify();
                verifyFiles();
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

        public boolean allows(UUID player) throws SQLException {
            requireWorker();
            return staged.player.equals(player) && (readiness == null
                    ? commits.isCurrentHead(staged.owner, staged.head) : readiness.isCurrent(proof));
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
