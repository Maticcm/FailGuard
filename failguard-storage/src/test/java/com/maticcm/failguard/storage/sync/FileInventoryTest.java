package com.maticcm.failguard.storage.sync;

import static com.maticcm.failguard.storage.sync.InventoryPolicy.Category.*;
import static com.maticcm.failguard.storage.sync.InventoryPolicy.Disposition.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileInventoryTest {
    @TempDir Path temp;

    @Test
    void rejectsNonportablePathsIndependentlyOfHostProvider() {
        for (String invalid : List.of("", ".", "..", "../world", "world/../x", "/etc/passwd",
                "C:/world", "C:world", "world/thing:stream", "world\\..\\key", "world//x",
                "world/x/", "x/CON.yml", "x/CoM4.jar", "x/con .txt", "foo.", "foo ", " a",
                "longfi~1.jar", "x/COM¹.txt", "x/e\u0301", "x/\u0000", "a".repeat(256),
                "a".repeat(255) + "/" + "b".repeat(255) + "/c")) {
            assertThrows(IllegalArgumentException.class, () -> new ArtifactPath(invalid), invalid);
        }
        assertEquals("Custom World/DIM-1/region/r.-1.2.mca",
                new ArtifactPath("Custom World/DIM-1/region/r.-1.2.mca").value());
    }

    @Test
    void classifiesEntireTreeAndKeepsApprovalBelowSafetyRules() throws IOException {
        var examples = List.of(
                example("Custom World/level.dat", WORLD, AUTHORITATIVE_SNAPSHOT_REQUIRED),
                example("Custom World/DIM-1/region/r.-1.2.mca", REGION, AUTHORITATIVE_SNAPSHOT_REQUIRED),
                example("Custom World/DIM-1/entities/r.-1.2.mca", ENTITY, AUTHORITATIVE_SNAPSHOT_REQUIRED),
                example("Custom World/poi/r.-1.2.mca", POI, AUTHORITATIVE_SNAPSHOT_REQUIRED),
                example("Custom World/playerdata/test.dat", PLAYER, AUTHORITATIVE_SNAPSHOT_REQUIRED),
                example("Custom World/players/data/00000000-0000-0000-0000-000000000001.dat",
                        PLAYER, AUTHORITATIVE_SNAPSHOT_REQUIRED),
                example("Custom World/players/advancements/00000000-0000-0000-0000-000000000001.json",
                        PLAYER, AUTHORITATIVE_SNAPSHOT_REQUIRED),
                example("Custom World/players/stats/00000000-0000-0000-0000-000000000001.json",
                        PLAYER, AUTHORITATIVE_SNAPSHOT_REQUIRED),
                example("Custom World/datapacks/p.zip", DATAPACK, AUTHORITATIVE_SNAPSHOT_REQUIRED),
                example("datapacks/deployment.zip", DATAPACK, REVIEW_REQUIRED),
                example("plugins/Test.jar", PLUGIN_JAR, OFFLINE_STAGING),
                example("plugins/Test/settings.yml", PLUGIN_CONFIGURATION, REVIEW_REQUIRED),
                example("plugins/Test/store.db", PLUGIN_DATA, REVIEW_REQUIRED),
                example("plugins/stray.yml", UNKNOWN, EXCLUDED),
                example("paper.jar", SERVER_SOFTWARE, REVIEW_REQUIRED),
                example("config/world-tuning.yml", SERVER_CONFIGURATION, REVIEW_REQUIRED),
                example("resourcepacks/test.zip", RESOURCE_PACK, REVIEW_REQUIRED),
                example("start.sh", STARTUP_SCRIPT, REVIEW_REQUIRED),
                example("libraries/dependency.jar", GENERATED, EXCLUDED),
                example("server.properties", HOST_SPECIFIC, EXCLUDED),
                example("plugins/FailGuard/config.yml", HOST_SPECIFIC, EXCLUDED),
                example("plugins/Test/forwarding.secret", CREDENTIAL, EXCLUDED),
                example("plugins/Test/tls.p12", CREDENTIAL, EXCLUDED),
                example("plugins/Test/.env.local", CREDENTIAL, EXCLUDED),
                example("logs/latest.log", LOG, EXCLUDED),
                example("scratch/transfer.part", TEMPORARY, EXCLUDED),
                example("cache/cached.jar", CACHE, EXCLUDED),
                example("Custom World/session.lock", LOCK, EXCLUDED),
                example("mystery.bin", UNKNOWN, EXCLUDED),
                example("plugins/Blocked/approved.yml", PLUGIN_CONFIGURATION, EXCLUDED));
        var approvals = paths("plugins/Test.jar", "server.properties", "plugins/Test/forwarding.secret",
                "plugins/Test/tls.p12", "Custom World/datapacks/p.zip", "mystery.bin",
                "plugins/Blocked/approved.yml");
        var policy = new InventoryPolicy(paths("Custom World"), approvals, paths("PLUGINS/blocked"));
        for (Example example : examples) {
            Path file = temp.resolve(example.path().value());
            Files.createDirectories(file.getParent());
            Files.writeString(file, "fixture");
        }

        var scan = new FileInventory(policy, 200, 8).scan(temp);
        assertEquals(examples.stream().map(Example::path).sorted().toList(),
                scan.stream().map(FileInventory.Entry::path).toList());
        for (Example example : examples) {
            var entry = scan.stream().filter(item -> item.path().equals(example.path())).findFirst().orElseThrow();
            assertEquals(example.decision(), entry.decision(), example.path().value());
            assertEquals(7, entry.size());
        }
        assertThrows(UnsupportedOperationException.class, scan::clear);
    }

    @Test
    void boundsScansAndNeverReturnsPartialInventory() throws IOException {
        Files.createDirectories(temp.resolve("a/b"));
        Files.writeString(temp.resolve("a/b/file"), "");
        assertThrows(IOException.class, () -> scanner(2, 3).scan(temp));
        assertThrows(IOException.class, () -> scanner(3, 2).scan(temp));
        assertEquals(1, scanner(3, 3).scan(temp).size());
        assertEquals(0, scanner(3, 3).scan(temp).getFirst().size());
    }

    @Test
    void observesCancellationEvenForAnEmptySnapshot() throws IOException {
        Path root = temp.toRealPath();
        FileInventory scanner = scanner(3, 3);
        Thread.currentThread().interrupt();
        try {
            assertThrows(InterruptedIOException.class, () -> scanner.scan(root));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
        assertTrue(scanner.scan(root).isEmpty());
    }

    @Test
    void detectsCaseCollisionsAcrossFilesAndDirectories() throws IOException {
        Files.createDirectory(temp.resolve("Plugin"));
        Assumptions.assumeFalse(Files.exists(temp.resolve("plugin")), "Case-insensitive filesystem");
        Files.createDirectory(temp.resolve("plugin"));
        Files.writeString(temp.resolve("Plugin/A.yml"), "");
        Files.writeString(temp.resolve("plugin/B.yml"), "");
        var error = assertThrows(IOException.class, () -> scanner(10, 4).scan(temp));
        assertTrue(error.getMessage().contains("case-colliding"));
    }

    @Test
    void excludesLinksAndRejectsLinkedRoots() throws IOException {
        Path root = Files.createDirectory(temp.resolve("server"));
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Files.writeString(outside.resolve("paper.jar"), "outside");
        try {
            Files.createSymbolicLink(root.resolve("plugins"), outside);
            Files.createSymbolicLink(root.resolve("paper.jar"), outside.resolve("paper.jar"));
            Files.createSymbolicLink(temp.resolve("alias"), root);
        } catch (IOException | UnsupportedOperationException unsupported) {
            Assumptions.abort("Symbolic links unavailable");
        }
        FileInventory scanner = scanner(10, 4);
        var scan = scanner.scan(root);
        assertEquals(paths("paper.jar", "plugins"), Set.copyOf(scan.stream().map(FileInventory.Entry::path).toList()));
        assertTrue(scan.stream().allMatch(entry -> entry.decision().category() == UNSUPPORTED_OBJECT));
        assertThrows(IOException.class, () -> scanner.scan(temp.resolve("alias")));
        assertThrows(IOException.class, () -> scanner.scan(root.resolve("plugins")));
    }

    private static FileInventory scanner(int maxEntries, int maxDepth) {
        return new FileInventory(new InventoryPolicy(Set.of(), Set.of(), Set.of()), maxEntries, maxDepth);
    }

    private static Set<ArtifactPath> paths(String... names) {
        return java.util.Arrays.stream(names).map(ArtifactPath::new)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    private static Example example(String path, InventoryPolicy.Category category, InventoryPolicy.Disposition policy) {
        return new Example(new ArtifactPath(path), new InventoryPolicy.Decision(category, policy));
    }

    private record Example(ArtifactPath path, InventoryPolicy.Decision decision) {
    }
}
