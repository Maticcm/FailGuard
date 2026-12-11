package com.maticcm.failguard.paper;

import com.maticcm.failguard.common.diagnostics.FetchDisplay;
import com.maticcm.failguard.common.diagnostics.LocalStatus;
import io.papermc.paper.ServerBuildInfo;
import java.net.InetSocketAddress;
import java.security.PublicKey;
import java.time.Duration;
import java.util.Objects;
import javax.net.ssl.SSLContext;
import javax.sql.DataSource;
import org.bukkit.plugin.java.JavaPlugin;

public final class FailGuardPaper extends JavaPlugin {
    private long startedNanos;

    @Override
    public void onEnable() {
        startedNanos = System.nanoTime();
        saveDefaultConfig();
        var fetch = new PaperFetchCommand(this);
        var command = Objects.requireNonNull(getCommand("failguard"));
        command.setExecutor(fetch);
        command.setTabCompleter(fetch);
        showBootBanner();
        getLogger().info("FailGuard Paper loaded. Cluster protection is unavailable in this build.");
    }

    /**
     * Composes the replicated SQL decision for a pinned Paper runtime. Callers must acquire the
     * fence and hold protected effects until the serving route separately authorizes release.
     */
    public ProtectedCommitService protectedCommitService(DataSource database, SSLContext peerTls,
                                                          InetSocketAddress standby, PublicKey standbyProofKey) {
        var build = ServerBuildInfo.buildInfo();
        if (!isEnabled() || !build.brandId().equals(ServerBuildInfo.BRAND_PAPER_ID)
                || !build.minecraftVersionId().equals("26.3") || build.buildNumber().orElse(-1) != 273) {
            throw new IllegalStateException("Protected commit requires stock Paper 26.3 build 273");
        }
        return new ProtectedCommitService(database, peerTls, standby, standbyProofKey);
    }

    LocalStatus localStatus() {
        return new LocalStatus(getPluginMeta().getVersion(), LocalStatus.Platform.PAPER,
                Duration.ofNanos(System.nanoTime() - startedNanos), getServer().getOnlinePlayers().size());
    }

    private void showBootBanner() {
        var console = getServer().getConsoleSender();
        var scheduler = getServer().getScheduler();
        console.sendMessage(FetchDisplay.bootPhase(false));
        scheduler.runTaskLater(this, () -> {
            var lines = FetchDisplay.boot(localStatus(), Runtime.version().feature());
            int middle = lines.size() / 2;
            lines.subList(0, middle).forEach(console::sendMessage);
            scheduler.runTaskLater(this, () -> {
                lines.subList(middle, lines.size()).forEach(console::sendMessage);
                scheduler.runTaskLater(this, () -> console.sendMessage(FetchDisplay.bootPhase(true)), 3);
            }, 3);
        }, 3);
    }
}
