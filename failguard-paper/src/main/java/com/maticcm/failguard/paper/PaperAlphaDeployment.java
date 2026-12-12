package com.maticcm.failguard.paper;

import static com.maticcm.failguard.paper.PaperCheckpointCapture.field;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.method;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.resolve;

import com.maticcm.failguard.database.AlphaSettings;
import com.maticcm.failguard.storage.MutationCodec;
import com.maticcm.failguard.storage.sync.ArtifactPath;
import com.maticcm.failguard.storage.sync.DeploymentManifest;
import com.maticcm.failguard.storage.sync.InventoryPolicy;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.bukkit.World;

/** Resolves the locally selected alpha deployment and the exact native recovery root. */
final class PaperAlphaDeployment {
    record RecoveryWorld(Path root, World world) {}
    private static final int MAX_ARTIFACT_BYTES = 32 * 1024 * 1024;

    private PaperAlphaDeployment() {}

    static DeploymentManifest verify(FailGuardPaper plugin, AlphaSettings settings) throws Exception {
        var artifact = Path.of(plugin.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        byte[] bytes;
        try (var input = Files.newInputStream(artifact)) {
            bytes = input.readNBytes(MAX_ARTIFACT_BYTES + 1);
        }
        var hex = HexFormat.of();
        String expected = settings.required("deployment.sha256");
        if (!expected.matches("[0-9a-f]{64}") || bytes.length > MAX_ARTIFACT_BYTES
                || !expected.equals(hex.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)))) {
            throw new IOException("Installed Paper does not match the pinned alpha deployment");
        }
        var member = new DeploymentManifest.Artifact(InventoryPolicy.Category.PLUGIN_JAR,
                hex.formatHex(MutationCodec.blake3(bytes)), bytes.length);
        return DeploymentManifest.create(settings.stream(), settings.stream(), 0,
                Map.of(new ArtifactPath("plugins/FailGuard-Paper.jar"), member), null);
    }

    static RecoveryWorld recoveryWorld(FailGuardPaper plugin, String name) throws Exception {
        return plugin.getServer().getScheduler().callSyncMethod(plugin, () -> {
            var world = plugin.getServer().getWorld(name);
            if (world == null) {
                throw new IOException("Configured alpha world is unavailable");
            }
            var loader = plugin.getServer().getClass().getClassLoader();
            var server = resolve(loader, "net.minecraft.server.MinecraftServer");
            var resource = resolve(loader, "net.minecraft.world.level.storage.LevelResource");
            var nativeServer = method(server, "getServer", server).invoke(null);
            var playerData = (Path) method(server, "getWorldPath", Path.class, resource).invoke(nativeServer,
                    field(resource, "PLAYER_DATA_DIR", resource).get(null));
            return new RecoveryWorld(playerData.getParent().getParent(), world);
        }).get(5, TimeUnit.SECONDS);
    }
}
