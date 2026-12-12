package com.maticcm.failguard.testing;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;

class PluginPackagingTest {
    @Test
    void bundlesTheSameOfficialLogoAndSharedDiagnosticsWithoutHostAdventure() throws IOException {
        try (JarFile paper = new JarFile(System.getProperty("failguard.paperJar"));
                JarFile velocity = new JarFile(System.getProperty("failguard.velocityJar"))) {
            assertArrayEquals(read(paper, "failguard/logo.svg"), read(velocity, "failguard/logo.svg"));
            var svg = new String(read(paper, "failguard/logo.svg"), StandardCharsets.UTF_8);
            assertTrue(svg.contains("Interlocking cubes") && svg.contains("#7025EF") && svg.contains("#BB8CF8"));
            var metadata = new String(read(paper, "plugin.yml"), StandardCharsets.UTF_8);
            assertTrue(metadata.contains("aliases: [fg]") && metadata.contains("permission: failguard.fetch"));
            for (var jar : new JarFile[] { paper, velocity }) {
                assertNotNull(jar.getEntry("com/maticcm/failguard/common/diagnostics/FetchDisplay.class"));
                assertNull(jar.getEntry("net/kyori/adventure/text/Component.class"));
            }
        }
    }

    @Test
    void paperJarContainsEntrypointAndConfig() throws IOException {
        try (JarFile jar = new JarFile(System.getProperty("failguard.paperJar"))) {
            assertEntrypoint(jar, "plugin.yml", "com.maticcm.failguard.paper.FailGuardPaper");
            assertNotNull(jar.getEntry("config.yml"));
            assertNull(jar.getEntry("org/bukkit/plugin/java/JavaPlugin.class"));
        }
    }

    @Test
    void paperJarContainsProtectedCommitAndBundledCodecLicense() throws IOException {
        try (JarFile paper = new JarFile(System.getProperty("failguard.paperJar"))) {
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/ProtectedCommitService.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperReleaseService.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperRecoveryService.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperRecoveryCustody.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperChestRecovery.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperReplacementService.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperSimulationHealth.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperRouteHeartbeat.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/EncodedOutputHold.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/ProtectedTransferInput.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperTransferPackets.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperCheckpointCapture.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/paper/PaperProgressionCapture.class"));
            assertNotNull(paper.getEntry("com/maticcm/failguard/database/CommitStore.class"));
            assertNotNull(paper.getEntry("db/V001__ownership.sql"));
            assertNotNull(paper.getEntry("db/V008__proxy_successor_closures.sql"));
            assertNotNull(paper.getEntry("org/bouncycastle/crypto/digests/Blake3Digest.class"));
            assertTrue(new String(read(paper, "META-INF/LICENSE.md"), StandardCharsets.UTF_8)
                    .contains("Bouncy Castle"));
            assertNotNull(paper.getEntry("org/mariadb/jdbc/MariaDbDataSource.class"));
            assertNull(paper.getEntry("io/netty/channel/Channel.class"));
            assertNull(paper.getEntry("net/minecraft/network/Connection.class"));
            assertNull(paper.getEntry("com/maticcm/failguard/testing/nativeprobe/FixtureOutputControls.class"));
            assertNull(paper.getEntry("com/maticcm/failguard/testing/nativeprobe/DistributedTransferFixture.class"));
        }
    }

    @Test
    void velocityJarContainsGeneratedMetadataAndEntrypoint() throws IOException {
        try (JarFile jar = new JarFile(System.getProperty("failguard.velocityJar"))) {
            assertEntrypoint(jar, "velocity-plugin.json", "com.maticcm.failguard.velocity.FailGuardVelocity");
            assertNotNull(jar.getEntry("com/maticcm/failguard/velocity/VelocityReleaseService.class"));
            assertNotNull(jar.getEntry("com/maticcm/failguard/velocity/VelocityRouteClosure.class"));
            assertNotNull(jar.getEntry("com/maticcm/failguard/velocity/VelocityBootCustody.class"));
            assertNotNull(jar.getEntry("com/maticcm/failguard/velocity/VelocityStandbyAdmission.class"));
            assertNotNull(jar.getEntry("com/maticcm/failguard/velocity/VelocityBackendHeartbeat.class"));
            assertNotNull(jar.getEntry("com/maticcm/failguard/database/RouteReleaseStore.class"));
            assertTrue(new String(read(jar, "META-INF/LICENSE.md"), StandardCharsets.UTF_8)
                    .contains("Bouncy Castle"));
            assertNotNull(jar.getEntry("org/mariadb/jdbc/MariaDbDataSource.class"));
            assertNull(jar.getEntry("io/netty/channel/Channel.class"));
            assertNull(jar.getEntry("com/maticcm/failguard/testing/proxyprobe/ProxyRouteFixture.class"));
            assertNull(jar.getEntry("com/velocitypowered/api/plugin/Plugin.class"));
        }
    }

    private static void assertEntrypoint(JarFile jar, String descriptor, String className) throws IOException {
        String metadata = new String(read(jar, descriptor), StandardCharsets.UTF_8);
        assertTrue(metadata.contains(className));
        assertNotNull(jar.getJarEntry(className.replace('.', '/') + ".class"));
    }

    private static byte[] read(JarFile jar, String descriptor) throws IOException {
        var entry = jar.getJarEntry(descriptor);
        assertNotNull(entry);
        try (var stream = jar.getInputStream(entry)) {
            return stream.readAllBytes();
        }
    }
}
