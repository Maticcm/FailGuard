package com.maticcm.failguard.storage;

import com.maticcm.failguard.storage.content.RecoveryMembers.Descriptor;
import com.maticcm.failguard.storage.content.RecoveryMembers.Selection;
import com.maticcm.failguard.storage.fs.LocalCustody;
import com.maticcm.failguard.storage.space.RecoveryHeadroom;
import com.maticcm.failguard.storage.sync.ReplicaReadiness;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;

/** Publishes a private, inactive seed in the existing journal format. */
public final class DetachedJournalSeed implements AutoCloseable {
    private final Path path;
    private final long bytes;
    private final long limit;
    private final LocalCustody custody;
    private final ReplicaReadiness.Held held;
    private final ReplicaReadiness.Attempt attempt;

    private DetachedJournalSeed(Path path, long bytes, long limit, LocalCustody custody,
                                ReplicaReadiness.Held held, ReplicaReadiness.Attempt attempt) {
        this.path = path;
        this.bytes = bytes;
        this.limit = limit;
        this.custody = custody;
        this.held = held;
        this.attempt = attempt;
    }

    /** The caller supplies a private seed root and its shared filesystem admission budget. */
    public static DetachedJournalSeed prepare(Path privateRoot, long journalLimit, RecoveryHeadroom budget,
                                              ReplicaReadiness.Held held, ReplicaReadiness.Authority authority)
            throws IOException {
        var attempt = held.evidence(authority).attempt();
        var selection = attempt.selection();
        long bytes = requiredBytes(selection, journalLimit);
        Path root = privateRoot.toAbsolutePath().normalize();
        var custody = LocalCustody.acquire(root.resolve("replica-journal-seed.lock"));
        try {
            Path target = root.resolve(selection.id() + ".fgj");
            if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                try (var reservation = budget.reserve(RecoveryHeadroom.Work.REQUIRED, bytes)
                        .orElseThrow(() -> new IOException("Insufficient required journal seed capacity"))) {
                    publish(root, target, bytes, journalLimit, selection, held, authority);
                }
            }
            verify(target, bytes, journalLimit, selection);
            held.evidence(authority);
            return new DetachedJournalSeed(target, bytes, journalLimit, custody, held, attempt);
        } catch (IOException | RuntimeException | Error failure) {
            try {
                custody.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    /** The caller must take exclusive journal custody and recheck SQL before adopting the live epoch. */
    public synchronized Path verifyForHandoff(ReplicaReadiness.Authority authority) throws IOException {
        if (!custody.isValid()) {
            throw new IOException("Detached journal seed custody is closed");
        }
        held.evidence(authority);
        verify(path, bytes, limit, attempt.selection());
        held.evidence(authority);
        return path;
    }

    @Override
    public synchronized void close() throws IOException {
        custody.close();
    }

    private static long requiredBytes(Selection selection, long limit) throws IOException {
        if (limit <= 0 || limit > TickJournal.DEFAULT_LIMIT) {
            throw new IllegalArgumentException("Invalid journal seed size cap");
        }
        long epoch = 0;
        long bytes = 0;
        for (Descriptor member : selection.expected()) {
            long nextEpoch = member.key().originEpoch();
            if (nextEpoch < epoch) {
                throw new IOException("Journal seed epochs regress within the selected lineage");
            }
            long record = TickJournal.seedMemberBytes(member.blob().bytes(), nextEpoch != epoch);
            if (record > limit - bytes) {
                throw new IOException("Detached journal seed exceeds its size cap");
            }
            bytes += record;
            epoch = nextEpoch;
        }
        return bytes;
    }

    private static void publish(Path root, Path target, long bytes, long limit, Selection selection,
                                ReplicaReadiness.Held held, ReplicaReadiness.Authority authority) throws IOException {
        Path pending = root.resolve(".replica-journal-seed.part");
        Files.deleteIfExists(pending);
        Files.createFile(pending);
        try {
            try (var journal = TickJournal.open(pending, selection.generation().head().stream(), limit)) {
                for (Descriptor member : selection.expected()) {
                    try (var input = held.openJournalMember(authority, member.key())) {
                        byte[] canonical = input.readNBytes((int) member.blob().bytes() + 1);
                        var mutation = MutationCodec.decode(canonical);
                        verifyMember(member, mutation);
                        journal.adoptEpoch(mutation.epoch());
                        if (journal.prepare(mutation) != TickJournal.State.PREPARED) {
                            throw new IOException("Detached journal seed did not prepare a new member");
                        }
                        journal.recordDecision(mutation.epoch(), mutation.operation(), TickJournal.State.COMMITTED);
                    }
                }
            } catch (IllegalArgumentException | IllegalStateException inconsistent) {
                throw new IOException("Cannot materialize the selected journal lineage", inconsistent);
            }
            verify(pending, bytes, limit, selection);
            held.evidence(authority);
            checkInterrupted();
            Files.move(pending, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(pending);
        }
    }

    private static void verify(Path candidate, long bytes, long limit, Selection selection) throws IOException {
        if (!Files.isRegularFile(candidate, LinkOption.NOFOLLOW_LINKS)
                || !candidate.equals(candidate.toRealPath()) || Files.size(candidate) != bytes) {
            throw new IOException("Detached journal seed has an unexpected path or size");
        }
        var head = selection.generation().head();
        try (var journal = TickJournal.openSeed(candidate, head.stream(), limit)) {
            var replay = journal.replayAfter(0);
            if (journal.pending().isPresent() || replay.size() != selection.expected().size()) {
                throw new IOException("Detached journal seed does not contain only the required committed lineage");
            }
            for (int i = 0; i < replay.size(); i++) {
                checkInterrupted();
                verifyMember(selection.expected().get(i), replay.get(i));
            }
            if (!head.matches(replay.getLast()) || Files.size(candidate) != bytes) {
                throw new IOException("Detached journal seed does not match the selected head");
            }
        }
    }

    private static void verifyMember(Descriptor member, TickMutation mutation) throws IOException {
        var key = member.key();
        byte[] bytes = MutationCodec.encode(mutation);
        if (mutation.epoch() != key.originEpoch() || mutation.tick() != key.sequence()
                || !mutation.operation().equals(key.operation()) || bytes.length != member.blob().bytes()
                || !HexFormat.of().formatHex(MutationCodec.blake3(bytes)).equals(member.blob().digest())) {
            throw new IOException("Detached journal seed member differs from the authority selection");
        }
    }

    private static void checkInterrupted() throws InterruptedIOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Detached journal seed interrupted");
        }
    }
}
