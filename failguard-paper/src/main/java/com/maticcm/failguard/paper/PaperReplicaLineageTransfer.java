package com.maticcm.failguard.paper;

import com.maticcm.failguard.database.CommitStore;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.TickJournal;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog.Blob;
import com.maticcm.failguard.storage.content.ContentCatalog.RecoveryGeneration;
import com.maticcm.failguard.storage.content.RecoveryMembers;
import com.maticcm.failguard.storage.content.RecoveryMembers.Descriptor;
import com.maticcm.failguard.storage.content.RecoveryMembers.JournalKey;
import com.maticcm.failguard.storage.content.RecoveryMembers.Selection;
import com.maticcm.failguard.storage.sync.ReplicaReadiness.Attempt;
import com.maticcm.failguard.storage.sync.ReplicaReadiness.Instance;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.Certificate;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;

/** Separate one-shot exchange for reconstructing the configured single-chest alpha replica. */
public final class PaperReplicaLineageTransfer {
    private static final int REQUEST_V1 = 0x46474c31; // FGL1
    private static final int OFFER_V1 = 0x46474f31;   // FGO1
    private static final int COMPLETE_V1 = 0x46474331;
    private static final int MAX_MEMBERS = 4096;
    private static final int MAX_TEXT = 128;
    private static final int DIGEST_BYTES = 32;
    private static final int READ_TIMEOUT_MILLIS = 5000;
    private static final long EXCHANGE_TIMEOUT_NANOS = Duration.ofSeconds(30).toNanos();
    private static final HexFormat HEX = HexFormat.of();

    /** Selected independently from the authenticated offer using the current fence and local approval. */
    public record Target(Fence active, CommittedHead head, String deployment, UUID world,
                         String dimension, String adapter, Instance replica) {
        public Target {
            Objects.requireNonNull(active);
            Objects.requireNonNull(head);
            Objects.requireNonNull(world);
            Objects.requireNonNull(dimension);
            Objects.requireNonNull(adapter);
            Objects.requireNonNull(replica);
            new RecoveryGeneration(head, deployment);
            if (!active.stream().equals(head.stream()) || active.epoch() <= head.epoch()) {
                throw new IllegalArgumentException("Replica transfer requires the selected replacement fence");
            }
        }

        private boolean matches(Attempt attempt) {
            var selection = attempt.selection();
            return active.session().equals(attempt.activeOwner()) && active.epoch() == attempt.activeEpoch()
                    && head.equals(selection.generation().head())
                    && deployment.equals(selection.generation().deploymentManifestId())
                    && world.equals(selection.world()) && dimension.equals(selection.dimension())
                    && adapter.equals(selection.adapter()) && replica.equals(attempt.replica());
        }
    }

    public interface Authority {
        /** Authenticate the configured peer against its claimed instance and select an authorized immutable export. */
        Export select(SSLSession peer, Instance instance) throws IOException, GeneralSecurityException, SQLException;

        /** Check the same authenticated peer, process custody, attempt, active SQL fence and exact head. */
        void verifyCurrent(SSLSession peer, Attempt attempt) throws IOException, GeneralSecurityException, SQLException;
    }

    /** Only the active runtime may create this snapshot, from a journal whose exact lineage is verified in SQL. */
    public static final class Export {
        private final Attempt attempt;
        private final List<TickMutation> lineage;

        private Export(Attempt attempt, List<TickMutation> lineage) {
            this.attempt = attempt;
            this.lineage = List.copyOf(lineage);
        }

        public Attempt attempt() {
            return attempt;
        }
    }

    /** Complete verified bounded input. Nothing from a partial response is exposed to the rebuild. */
    public static final class Download implements RecoveryMembers.Source {
        private final Attempt attempt;
        private final Map<Descriptor, byte[]> members;

        private Download(Attempt attempt, Map<Descriptor, byte[]> members) {
            this.attempt = attempt;
            this.members = Map.copyOf(members);
        }

        public Attempt attempt() {
            return attempt;
        }

        @Override
        public InputStream open(Descriptor descriptor) throws IOException {
            var bytes = members.get(descriptor);
            if (bytes == null) {
                throw new IOException("Member is outside the verified replica download");
            }
            return new ByteArrayInputStream(bytes);
        }
    }

    private PaperReplicaLineageTransfer() {
    }

    /** Capture from the held current owner's private journal on its I/O worker. */
    public static Export select(CommitStore commits, TickJournal journal, Target target, UUID attemptId)
            throws IOException, SQLException {
        var records = journal.replayAfter(0);
        if (records.isEmpty() || records.size() > MAX_MEMBERS) {
            throw new IOException("Invalid committed replica export count");
        }
        var head = commits.verifyRecoveryLineage(target.active(), records);
        if (!head.equals(target.head())) {
            throw new IOException("The replica export head is no longer current");
        }
        return exactExport(target, attemptId, records);
    }

    static Export exactExport(Target target, UUID attemptId, List<TickMutation> records) throws IOException {
        if (records.isEmpty() || records.size() > MAX_MEMBERS) {
            throw new IOException("Invalid committed replica export count");
        }
        var members = new ArrayList<Descriptor>(records.size());
        long total = 0;
        long parent = 0;
        long previousEpoch = 0;
        for (TickMutation mutation : records) {
            if (!target.active().stream().equals(mutation.stream()) || mutation.parent() != parent
                    || mutation.epoch() < previousEpoch || mutation.epoch() >= target.active().epoch()) {
                throw new IOException("Replica export does not extend the selected committed history");
            }
            var bytes = MutationCodec.encode(mutation);
            total = addBytes(total, bytes.length);
            members.add(new Descriptor(key(mutation), new Blob(HEX.formatHex(MutationCodec.blake3(bytes)), bytes.length)));
            parent = mutation.tick();
            previousEpoch = mutation.epoch();
        }
        if (!target.head().matches(records.getLast())) {
            throw new IOException("Replica export does not reach the selected committed head");
        }
        var selection = new Selection(new RecoveryGeneration(target.head(), target.deployment()),
                RecoveryMembers.PAPER_SINGLE_CHEST_V1, target.world(), target.dimension(), target.adapter(), members);
        return new Export(new Attempt(attemptId, target.active().session(), target.active().epoch(), selection,
                target.replica()), records);
    }

    /** Serve one bounded exchange on an accepted socket with a configured client-auth trust context. */
    public static void serve(SSLSocket socket, Authority authority) throws IOException, GeneralSecurityException, SQLException {
        if (socket.getUseClientMode() || !socket.getNeedClientAuth()) {
            throw new IllegalArgumentException("Replica export requires configured mutual TLS");
        }
        long deadline = System.nanoTime() + EXCHANGE_TIMEOUT_NANOS;
        SSLSession peer = handshake(socket);
        var input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        var output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        if (input.readInt() != REQUEST_V1) {
            throw new IOException("Unknown replica lineage protocol");
        }
        Instance instance = readInstance(input);
        Export export = authority.select(peer, instance);
        if (export == null || !instance.equals(export.attempt.replica())) {
            throw new IOException("Replica export was not selected for this identity");
        }
        authority.verifyCurrent(peer, export.attempt);
        output.writeInt(OFFER_V1);
        writeOffer(output, export.attempt);
        output.flush();
        for (TickMutation record : export.lineage) {
            checkDeadline(deadline);
            if (!export.attempt.id().equals(readId(input)) || !key(record).equals(readKey(input))) {
                throw new IOException("Replica requested a stale or unexpected journal member");
            }
            authority.verifyCurrent(peer, export.attempt);
            output.write(MutationCodec.encode(record));
            output.flush();
        }
        if (input.read() != -1) {
            throw new IOException("Unexpected trailing replica request bytes");
        }
        authority.verifyCurrent(peer, export.attempt);
        checkDeadline(deadline);
        output.writeInt(COMPLETE_V1);
        output.flush();
        socket.shutdownOutput();
    }

    /** The caller connects using the configured peer TLS context before invoking this worker operation. */
    public static Download fetch(SSLSocket socket, Certificate activeCertificate, Target target)
            throws IOException, GeneralSecurityException {
        if (!socket.getUseClientMode()
                || !"HTTPS".equals(socket.getSSLParameters().getEndpointIdentificationAlgorithm())) {
            throw new IllegalArgumentException("Replica pull requires TLS endpoint identification");
        }
        long deadline = System.nanoTime() + EXCHANGE_TIMEOUT_NANOS;
        var peer = handshake(socket);
        if (!MessageDigest.isEqual(peer.getPeerCertificates()[0].getEncoded(), activeCertificate.getEncoded())) {
            throw new GeneralSecurityException("Replica pull reached a different configured active peer");
        }
        var input = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
        var output = new DataOutputStream(new BufferedOutputStream(socket.getOutputStream()));
        output.writeInt(REQUEST_V1);
        writeInstance(output, target.replica());
        output.flush();
        if (input.readInt() != OFFER_V1) {
            throw new IOException("Unknown replica lineage offer");
        }
        Attempt attempt = readOffer(input);
        if (!target.matches(attempt)) {
            throw new IOException("Replica offer does not match the selected authority and deployment");
        }

        var members = new HashMap<Descriptor, byte[]>();
        long parent = 0;
        for (Descriptor member : attempt.selection().expected()) {
            checkDeadline(deadline);
            writeId(output, attempt.id());
            writeKey(output, member.key());
            output.flush();
            byte[] canonical = exact(input, (int) member.blob().bytes());
            verifyMember(member, canonical, target.active().stream(), parent);
            members.put(member, canonical);
            parent = member.key().sequence();
        }
        socket.shutdownOutput();
        if (input.readInt() != COMPLETE_V1 || input.read() != -1) {
            throw new IOException("Replica lineage did not finish under the same attempt");
        }
        checkDeadline(deadline);
        return new Download(attempt, members);
    }

    private static SSLSession handshake(SSLSocket socket) throws IOException {
        socket.setEnabledProtocols(new String[]{"TLSv1.3"});
        socket.setSoTimeout(READ_TIMEOUT_MILLIS);
        socket.startHandshake();
        var peer = socket.getSession();
        peer.getPeerCertificates();
        return peer;
    }

    private static void writeOffer(DataOutputStream out, Attempt attempt) throws IOException {
        var selection = attempt.selection();
        var head = selection.generation().head();
        writeId(out, attempt.id());
        writeId(out, attempt.activeOwner());
        out.writeLong(attempt.activeEpoch());
        writeInstance(out, attempt.replica());
        writeId(out, head.stream());
        writeKey(out, new JournalKey(head.epoch(), head.tick(), head.operation()));
        out.write(head.digest());
        out.write(HEX.parseHex(selection.generation().deploymentManifestId()));
        writeText(out, selection.recipe());
        writeId(out, selection.world());
        writeText(out, selection.dimension());
        writeText(out, selection.adapter());
        out.writeInt(selection.expected().size());
        for (Descriptor member : selection.expected()) {
            writeKey(out, member.key());
            out.writeInt((int) member.blob().bytes());
            out.write(HEX.parseHex(member.blob().digest()));
        }
    }

    private static Attempt readOffer(DataInputStream in) throws IOException {
        try {
            UUID attempt = readId(in);
            UUID owner = readId(in);
            long epoch = in.readLong();
            var instance = readInstance(in);
            UUID stream = readId(in);
            var key = readKey(in);
            var head = new CommittedHead(stream, key.operation(), key.originEpoch(), key.sequence(),
                    exact(in, DIGEST_BYTES));
            String deployment = HEX.formatHex(exact(in, DIGEST_BYTES));
            String recipe = readText(in);
            UUID world = readId(in);
            String dimension = readText(in);
            String adapter = readText(in);
            int count = in.readInt();
            if (count < 1 || count > MAX_MEMBERS) {
                throw new IOException("Replica offer exceeds member count bounds");
            }
            var members = new ArrayList<Descriptor>(count);
            long total = 0;
            long previous = 0;
            long previousEpoch = 0;
            for (int i = 0; i < count; i++) {
                var member = readKey(in);
                int size = in.readInt();
                if (member.sequence() <= previous || member.originEpoch() < previousEpoch || member.originEpoch() >= epoch) {
                    throw new IOException("Replica offer is not an ordered historical lineage");
                }
                total = addBytes(total, size);
                members.add(new Descriptor(member, new Blob(HEX.formatHex(exact(in, DIGEST_BYTES)), size)));
                previous = member.sequence();
                previousEpoch = member.originEpoch();
            }
            return new Attempt(attempt, owner, epoch, new Selection(new RecoveryGeneration(head, deployment),
                    recipe, world, dimension, adapter, members), instance);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid replica lineage offer", invalid);
        }
    }

    private static void verifyMember(Descriptor member, byte[] bytes, UUID stream, long parent) throws IOException {
        if (!member.blob().digest().equals(HEX.formatHex(MutationCodec.blake3(bytes)))) {
            throw new IOException("Replica journal member differs from the offered digest");
        }
        try {
            var mutation = MutationCodec.decode(bytes);
            if (!stream.equals(mutation.stream()) || !member.key().equals(key(mutation)) || mutation.parent() != parent) {
                throw new IOException("Replica member does not extend the offered journal lineage");
            }
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid canonical replica mutation", invalid);
        }
    }

    private static long addBytes(long previous, int size) throws IOException {
        if (size <= 0 || size > TickJournal.DEFAULT_LIMIT - previous) {
            throw new IOException("Replica lineage exceeds its bounded payload allowance");
        }
        return previous + size;
    }

    private static void checkDeadline(long deadline) throws IOException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedIOException("Replica lineage exchange interrupted");
        }
        if (System.nanoTime() - deadline >= 0) {
            throw new SocketTimeoutException("Replica lineage exchange deadline exceeded");
        }
    }

    private static JournalKey key(TickMutation mutation) {
        return new JournalKey(mutation.epoch(), mutation.tick(), mutation.operation());
    }

    private static void writeInstance(DataOutputStream out, Instance instance) throws IOException {
        writeId(out, instance.replica());
        writeId(out, instance.custody());
    }

    private static Instance readInstance(DataInputStream in) throws IOException {
        return new Instance(readId(in), readId(in));
    }

    private static void writeKey(DataOutputStream out, JournalKey key) throws IOException {
        out.writeLong(key.originEpoch());
        out.writeLong(key.sequence());
        writeId(out, key.operation());
    }

    private static JournalKey readKey(DataInputStream in) throws IOException {
        try {
            return new JournalKey(in.readLong(), in.readLong(), readId(in));
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Invalid requested journal member key", invalid);
        }
    }

    private static void writeId(DataOutputStream out, UUID id) throws IOException {
        out.writeLong(id.getMostSignificantBits());
        out.writeLong(id.getLeastSignificantBits());
    }

    private static UUID readId(DataInputStream in) throws IOException {
        return new UUID(in.readLong(), in.readLong());
    }

    private static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.US_ASCII);
        if (bytes.length == 0 || bytes.length > MAX_TEXT) {
            throw new IOException("Invalid replica scope text bound");
        }
        out.writeByte(bytes.length);
        out.write(bytes);
    }

    private static String readText(DataInputStream in) throws IOException {
        int size = in.readUnsignedByte();
        if (size < 1 || size > MAX_TEXT) {
            throw new IOException("Invalid replica scope text bound");
        }
        return new String(exact(in, size), StandardCharsets.US_ASCII);
    }

    private static byte[] exact(DataInputStream input, int bytes) throws IOException {
        byte[] value = input.readNBytes(bytes);
        if (value.length != bytes) {
            throw new EOFException("Incomplete replica lineage message");
        }
        return value;
    }
}
