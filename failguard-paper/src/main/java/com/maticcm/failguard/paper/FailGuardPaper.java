package com.maticcm.failguard.paper;

import org.bukkit.plugin.java.JavaPlugin;

public final class FailGuardPaper extends JavaPlugin {
    @Override
    public void onEnable() {
        saveDefaultConfig();
        getLogger().info("FailGuard Paper loaded. Cluster protection is unavailable in this build.");
    }
}
