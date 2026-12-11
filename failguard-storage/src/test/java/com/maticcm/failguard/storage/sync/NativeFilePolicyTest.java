package com.maticcm.failguard.storage.sync;

import static com.maticcm.failguard.storage.sync.InventoryPolicy.Category.*;
import static com.maticcm.failguard.storage.sync.InventoryPolicy.Disposition.*;
import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

class NativeFilePolicyTest {
    private static final ArtifactPath PLUGIN = new ArtifactPath("plugins/Example.jar");
    private static final String ABC = "6437b3ac38465133ffb63b75273a8db548c558465d79db03fd359c6cd5bd9d85";
    @TempDir Path temp;

    @Test
    void exactBytesAndScopedRootsUseTheNativeFilesystem() throws IOException {
        Path server = Files.createDirectory(temp.toRealPath().resolve("Paper Server"));
        Path sibling = Files.createDirectory(temp.toRealPath().resolve("Paper Server Backup"));
        write(server, PLUGIN.value(), "abc");
        write(server, "config/paper-global.yml", "bind: loopback");
        write(server, "dimensions/custom/players/data/01.dat", "player");
        write(server, "dimensions/custom/region/r.-1.0.mca", "region");
        write(sibling, PLUGIN.value(), "abc");
        var policy = new InventoryPolicy(Set.of(new ArtifactPath("dimensions/custom")), Set.of(PLUGIN,
                new ArtifactPath("config/paper-global.yml")), Set.of());
        var inventory = entries(server, policy);
        assertEquals(OFFLINE_STAGING, inventory.get(PLUGIN).decision().disposition());
        assertEquals(HOST_SPECIFIC, inventory.get(new ArtifactPath("config/paper-global.yml")).decision().category());
        assertEquals(PLAYER, inventory.get(new ArtifactPath("dimensions/custom/players/data/01.dat")).decision().category());
        assertEquals(REGION, inventory.get(new ArtifactPath("dimensions/custom/region/r.-1.0.mca")).decision().category());
        assertEquals(4, inventory.size());

        var storedTime = Files.getLastModifiedTime(server.resolve(PLUGIN.value()));
        assertEquals(ABC, DeploymentManifest.Artifact.verify(policy, server, PLUGIN, ABC, 3).digest());
        write(server, PLUGIN.value(), "xyz");
        Files.setLastModifiedTime(server.resolve(PLUGIN.value()), storedTime);
        assertThrows(IOException.class, () -> DeploymentManifest.Artifact.verify(policy, server, PLUGIN, ABC, 3));
        assertEquals(ABC, DeploymentManifest.Artifact.verify(policy, sibling, PLUGIN, ABC, 3).digest());
    }

    @Test
    @EnabledOnOs(OS.LINUX)
    void refusesNativeSymbolicLinksAtTheRootAndInsideIt() throws IOException {
        Path outside = Files.createDirectory(temp.toRealPath().resolve("outside"));
        Path server = Files.createDirectory(temp.toRealPath().resolve("server"));
        write(outside, "Example.jar", "abc");
        Files.createSymbolicLink(server.resolve("plugins"), outside);
        checkRedirect(server);
    }

    @Test
    @EnabledOnOs(OS.WINDOWS)
    void refusesNativeNtfsJunctionsAtTheRootAndInsideIt() throws Exception {
        Path outside = Files.createDirectory(temp.toRealPath().resolve("outside"));
        Path server = Files.createDirectory(temp.toRealPath().resolve("server"));
        write(outside, "Example.jar", "abc");
        // The hosted Windows temp root can itself be redirected. Prove the physical server root
        // is accepted before introducing the junction under test.
        assertTrue(entries(server, new InventoryPolicy(Set.of(), Set.of(), Set.of())).isEmpty());
        Path junction = server.resolve("plugins");
        var shell = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J", junction.toString(), outside.toString())
                .redirectErrorStream(true).start();
        try {
            assertTrue(shell.waitFor(10, TimeUnit.SECONDS));
            assertEquals(0, shell.exitValue(), new String(shell.getInputStream().readAllBytes()));
            assertTrue(Files.isSameFile(junction.resolve("Example.jar"), outside.resolve("Example.jar")));
            checkRedirect(server);
        } finally {
            shell.destroyForcibly();
            Files.deleteIfExists(junction);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "FAILGUARD_TEST_PAPER_ROOT", matches = ".+")
    void classifiesTheDirectoryProducedByPinnedStockPaper() throws IOException {
        Path root = Path.of(System.getenv("FAILGUARD_TEST_PAPER_ROOT"));
        var policy = new InventoryPolicy(Set.of(new ArtifactPath("world"), new ArtifactPath("world_nether"),
                new ArtifactPath("world_the_end")), Set.of(), Set.of());
        var inventory = entries(root, policy);
        assertEquals(HOST_SPECIFIC, inventory.get(new ArtifactPath("server.properties")).decision().category());
        assertEquals(HOST_SPECIFIC, inventory.get(new ArtifactPath("config/paper-global.yml")).decision().category());
        assertEquals(LOG, inventory.get(new ArtifactPath("logs/latest.log")).decision().category());
        assertTrue(inventory.values().stream().anyMatch(entry -> entry.decision().category() == PLUGIN_JAR));
        assertTrue(inventory.values().stream().anyMatch(entry -> entry.path().value().startsWith("world/")
                && entry.decision().disposition() == AUTHORITATIVE_SNAPSHOT_REQUIRED));
    }

    private static void checkRedirect(Path server) throws IOException {
        var policy = new InventoryPolicy(Set.of(), Set.of(PLUGIN), Set.of());
        var inventory = new FileInventory(policy, 200, 16);
        assertThrows(IOException.class, () -> inventory.scan(server.resolve("plugins")));
        assertThrows(IOException.class, () -> DeploymentManifest.Artifact.verify(policy, server, PLUGIN, ABC, 3));
        try {
            assertFalse(entries(server, policy).containsKey(PLUGIN));
        } catch (IOException rejected) {
            assertEquals("Inventory encountered a redirected directory", rejected.getMessage());
        }
    }

    private static Map<ArtifactPath, FileInventory.Entry> entries(Path root, InventoryPolicy policy) throws IOException {
        return new FileInventory(policy, 5000, 32).scan(root).stream().collect(
                Collectors.toMap(FileInventory.Entry::path, entry -> entry));
    }

    private static void write(Path root, String relative, String text) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }
}
