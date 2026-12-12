package com.maticcm.failguard.storage.content;

import com.maticcm.failguard.storage.CommittedHead;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.TickMutation;
import com.maticcm.failguard.storage.content.ContentCatalog.Blob;
import com.maticcm.failguard.storage.content.ContentCatalog.ReadPin;
import com.maticcm.failguard.storage.content.ContentCatalog.RecoveryGeneration;
import com.maticcm.failguard.storage.space.RecoveryHeadroom;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Worker-side reconstruction of detached, authority-selected journal content. */
public final class RecoveryMembers {
    public static final String PAPER_SINGLE_CHEST_V1 = "paper-single-chest/v1";
    private static final int MAX_MEMBERS = 4096;
    private static final int MUTATION_HEADER_BYTES = 64;
    private static final int DIGEST_BYTES = 32;
    private static final int DESCRIPTOR_BYTES = 5 * Long.BYTES + DIGEST_BYTES;
    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern DIMENSION = Pattern.compile("[a-z0-9_.-]+:[a-z0-9_./-]+");
    private static final Pattern ADAPTER = Pattern.compile("[A-Za-z0-9_.:+/-]+");
    private static final byte[] MEMBER_DOMAIN = ascii("FailGuard recovery member set v1");
    private static final byte[] SELECTION_DOMAIN = ascii("FailGuard local recovery selection v1");
    private static final Comparator<Descriptor> MEMBER_ORDER = Comparator
            .comparingLong((Descriptor member) -> member.key().sequence())
            .thenComparingLong(member -> member.key().originEpoch())
            .thenComparing(member -> member.key().operation());

    public record JournalKey(long originEpoch, long sequence, UUID operation) {
        public JournalKey {
            Objects.requireNonNull(operation);
            if (originEpoch < 1 || sequence < 1) {
                throw new IllegalArgumentException("Invalid journal member key");
            }
        }
    }

    /** The profile requires exact length, BLAKE3-256 and forced local publication. */
    public record Descriptor(JournalKey key, Blob blob) {
        public Descriptor {
            Objects.requireNonNull(key);
            Objects.requireNonNull(blob);
            if (blob.bytes() < MUTATION_HEADER_BYTES
                    || blob.bytes() > MUTATION_HEADER_BYTES + TickMutation.MAX_PAYLOAD_BYTES) {
                throw new IllegalArgumentException("Recovery member exceeds canonical mutation size bounds");
            }
        }
    }

    /** Immutable input from the authority, which independently validates SQL lineage, scope and freshness. */
    public record Selection(RecoveryGeneration generation, String recipe, UUID world, String dimension,
                            String adapter, List<Descriptor> expected) {
        public Selection {
            Objects.requireNonNull(generation);
            Objects.requireNonNull(world);
            if (!PAPER_SINGLE_CHEST_V1.equals(recipe)) {
                throw new IllegalArgumentException("Unsupported recovery recipe");
            }
            requireToken(dimension, DIMENSION);
            requireToken(adapter, ADAPTER);
            expected = canonical(expected);
            long previous = 0;
            for (Descriptor member : expected) {
                if (member.key().sequence() <= previous) {
                    throw new IllegalArgumentException("Recovery selection repeats a committed sequence");
                }
                previous = member.key().sequence();
            }
            CommittedHead head = generation.head();
            Descriptor last = expected.getLast();
            if (!last.key().equals(new JournalKey(head.epoch(), head.tick(), head.operation()))
                    || !last.blob().digest().equals(HEX.formatHex(head.digest()))) {
                throw new IllegalArgumentException("Recovery selection does not end at its exact committed head");
            }
        }

        public String memberSetId() {
            var data = ByteBuffer.allocate(MEMBER_DOMAIN.length + Integer.BYTES
                    + expected.size() * (Integer.BYTES + DESCRIPTOR_BYTES));
            data.put(MEMBER_DOMAIN).putInt(expected.size());
            for (Descriptor member : expected) {
                data.putInt(DESCRIPTOR_BYTES).putLong(member.key().originEpoch()).putLong(member.key().sequence());
                putUuid(data, member.key().operation());
                data.putLong(member.blob().bytes()).put(HEX.parseHex(member.blob().digest()));
            }
            return HEX.formatHex(MutationCodec.blake3(data.array()));
        }

        public String id() {
            byte[] recipeBytes = ascii(recipe);
            byte[] dimensionBytes = ascii(dimension);
            byte[] adapterBytes = ascii(adapter);
            var data = ByteBuffer.allocate(SELECTION_DOMAIN.length + 8 * Long.BYTES + 3 * DIGEST_BYTES
                    + 3 * Integer.BYTES + recipeBytes.length + dimensionBytes.length + adapterBytes.length);
            CommittedHead head = generation.head();
            data.put(SELECTION_DOMAIN);
            putUuid(data, head.stream());
            putUuid(data, head.operation());
            data.putLong(head.epoch()).putLong(head.tick()).put(head.digest());
            data.put(HEX.parseHex(generation.deploymentManifestId()));
            putText(data, recipeBytes);
            putUuid(data, world);
            putText(data, dimensionBytes);
            putText(data, adapterBytes);
            data.put(HEX.parseHex(memberSetId()));
            return HEX.formatHex(MutationCodec.blake3(data.array()));
        }
    }

    public enum Durability {
        VERIFIED_ONLY,
        CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED
    }

    /** Every observed descriptor has passed exact byte verification. The receipt is local evidence. */
    public record Receipt(Selection selection, String selectionId, String memberSetId,
                          List<Descriptor> observed, Durability durability) {
        public Receipt {
            observed = List.copyOf(observed);
        }
    }

    /** Keep this handle through consumption; closing it never retires the published reference. */
    public static final class Verified implements AutoCloseable {
        private final ReadPin pin;
        private final Receipt receipt;
        private final Map<JournalKey, Blob> members;

        private Verified(ReadPin pin, Receipt receipt) {
            this.pin = pin;
            this.receipt = receipt;
            this.members = receipt.observed().stream().collect(Collectors.toUnmodifiableMap(
                    Descriptor::key, Descriptor::blob));
        }

        public Receipt receipt() {
            return receipt;
        }

        public InputStream open(JournalKey key) throws IOException {
            Blob member = members.get(key);
            if (member == null) {
                throw new IOException("Journal member is outside the verified recovery selection");
            }
            return pin.open(member.digest());
        }

        /** Reverify this held selection without creating a new pin or a new durability claim. */
        public void reverify() throws IOException {
            verifyMembers(pin, receipt.selection(), null);
        }

        @Override
        public void close() throws IOException {
            pin.close();
        }
    }

    @FunctionalInterface
    public interface Source {
        /** Opens immutable canonical mutation bytes; reads and timeouts are the provider's responsibility. */
        InputStream open(Descriptor descriptor) throws IOException;
    }

    private record PendingMember(Descriptor descriptor, long parent) {
    }

    private RecoveryMembers() {
    }

    /**
     * Reconstruct an exact detached selection under catalog custody. The caller supplies admission for
     * the same filesystem and a source with bounded blocking. No existing generation is retired.
     */
    public static Verified prepare(ContentCatalog catalog, RecoveryHeadroom headroom, Selection selection,
                                   List<Descriptor> offered, Source source) throws IOException {
        Objects.requireNonNull(source);
        if (!selection.expected().equals(canonical(offered))) {
            throw new IOException("Offered recovery descriptors differ from the authority selection");
        }
        var blobs = new LinkedHashSet<Blob>();
        var missing = new ArrayList<PendingMember>();
        try (var preparation = catalog.beginRecoveryPreparation()) {
            long bytes = ContentCatalog.referenceBytes(selection.expected().size());
            long parent = 0;
            for (Descriptor member : selection.expected()) {
                if (!blobs.add(member.blob())) {
                    throw new IOException("Distinct journal keys cannot identify the same canonical mutation");
                }
                if (!catalog.containsVerified(member.blob())) {
                    missing.add(new PendingMember(member, parent));
                    bytes += member.blob().bytes();
                } else {
                    var reused = new ByteArrayOutputStream((int) member.blob().bytes());
                    catalog.copyVerified(member.blob(), reused);
                    verifyJournalMember(selection, member, parent, reused.toByteArray());
                }
                parent = member.key().sequence();
            }
            try (var reservation = headroom.reserve(RecoveryHeadroom.Work.REQUIRED, bytes)
                    .orElseThrow(() -> new IOException("Insufficient required recovery capacity"))) {
                for (PendingMember pending : missing) {
                    Descriptor member = pending.descriptor();
                    byte[] bytesRead;
                    try (var input = source.open(member)) {
                        bytesRead = input.readNBytes((int) member.blob().bytes() + 1);
                    }
                    verifyJournalMember(selection, member, pending.parent(), bytesRead);
                    catalog.put(member.blob(), new ByteArrayInputStream(bytesRead));
                }
                catalog.retain(selection.id(), blobs);
                return verify(catalog, selection, Durability.CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED);
            }
        }
    }

    /** Reverify persisted content for this exact selection without issuing new durability evidence. */
    public static Verified reopen(ContentCatalog catalog, Selection selection) throws IOException {
        return verify(catalog, selection, Durability.VERIFIED_ONLY);
    }

    private static Verified verify(ContentCatalog catalog, Selection selection, Durability durability)
            throws IOException {
        String selectionId = selection.id();
        ReadPin pin = catalog.pin(selectionId);
        try {
            var observed = verifyMembers(pin, selection,
                    durability == Durability.CATALOG_FILES_FORCED_AND_ATOMICALLY_PUBLISHED ? catalog : null);
            return new Verified(pin, new Receipt(selection, selectionId, selection.memberSetId(), observed, durability));
        } catch (IOException | RuntimeException | Error failure) {
            try {
                pin.close();
            } catch (IOException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

    private static List<Descriptor> verifyMembers(ReadPin pin, Selection selection, ContentCatalog forceCatalog)
            throws IOException {
        pin.verifyReference();
        var observed = new ArrayList<Descriptor>();
        var expectedBlobs = new LinkedHashSet<Blob>();
        for (Descriptor descriptor : selection.expected()) {
            Blob actual = pin.members().get(descriptor.blob().digest());
            if (!descriptor.blob().equals(actual)) {
                throw new IOException("Pinned recovery member differs from the authority selection");
            }
            observed.add(new Descriptor(descriptor.key(), actual));
            expectedBlobs.add(actual);
        }
        if (pin.members().size() != expectedBlobs.size()) {
            throw new IOException("Pinned recovery reference contains unexpected members");
        }
        if (forceCatalog != null) {
            forceCatalog.forceRetainedFiles(pin);
        }
        long parent = 0;
        for (Descriptor member : observed) {
            try (var verified = pin.open(member.blob().digest())) {
                verifyJournalMember(selection, member, parent, verified.readNBytes((int) member.blob().bytes()));
            }
            parent = member.key().sequence();
        }
        return observed;
    }

    private static void verifyJournalMember(Selection selection, Descriptor member, long parent, byte[] bytes)
            throws IOException {
        TickMutation mutation;
        try {
            mutation = MutationCodec.decode(bytes);
        } catch (IllegalArgumentException invalid) {
            throw new IOException("Recovery member is not a canonical journal mutation", invalid);
        }
        JournalKey observed = new JournalKey(mutation.epoch(), mutation.tick(), mutation.operation());
        if (bytes.length != member.blob().bytes() || !selection.generation().head().stream().equals(mutation.stream())
                || !member.key().equals(observed)) {
            throw new IOException("Recovery member does not match the selected stream and journal key");
        }
        if (mutation.parent() != parent) {
            throw new IOException("Recovery lineage does not extend from the previous selected sequence");
        }
    }

    private static List<Descriptor> canonical(List<Descriptor> descriptors) {
        if (descriptors.isEmpty() || descriptors.size() > MAX_MEMBERS) {
            throw new IllegalArgumentException("Invalid recovery member count");
        }
        var sorted = new ArrayList<>(descriptors);
        sorted.sort(MEMBER_ORDER);
        JournalKey previous = null;
        for (Descriptor descriptor : sorted) {
            if (descriptor.key().equals(previous)) {
                throw new IllegalArgumentException("Duplicate recovery member key");
            }
            previous = descriptor.key();
        }
        return List.copyOf(sorted);
    }

    private static void requireToken(String value, Pattern pattern) {
        if (value == null || value.length() > 128 || !pattern.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid recovery scope token");
        }
    }

    private static byte[] ascii(String value) {
        return value.getBytes(StandardCharsets.US_ASCII);
    }

    private static void putUuid(ByteBuffer data, UUID id) {
        data.putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits());
    }

    private static void putText(ByteBuffer data, byte[] value) {
        data.putInt(value.length).put(value);
    }
}
