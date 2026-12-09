package com.maticcm.failguard.testing;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;

class PluginPackagingTest {
    @Test
    void paperJarContainsEntrypointAndConfig() throws IOException {
        try (JarFile jar = new JarFile(System.getProperty("failguard.paperJar"))) {
            assertEntrypoint(jar, "plugin.yml", "com.maticcm.failguard.paper.FailGuardPaper");
            assertNotNull(jar.getEntry("config.yml"));
            assertNull(jar.getEntry("org/bukkit/plugin/java/JavaPlugin.class"));
        }
    }

    @Test
    void velocityJarContainsGeneratedMetadataAndEntrypoint() throws IOException {
        try (JarFile jar = new JarFile(System.getProperty("failguard.velocityJar"))) {
            assertEntrypoint(jar, "velocity-plugin.json", "com.maticcm.failguard.velocity.FailGuardVelocity");
            assertNull(jar.getEntry("com/velocitypowered/api/plugin/Plugin.class"));
        }
    }

    private static void assertEntrypoint(JarFile jar, String descriptor, String className) throws IOException {
        var entry = jar.getJarEntry(descriptor);
        assertNotNull(entry);
        try (var stream = jar.getInputStream(entry)) {
            var metadata = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(metadata.contains(className));
        }
        assertNotNull(jar.getJarEntry(className.replace('.', '/') + ".class"));
    }
}
