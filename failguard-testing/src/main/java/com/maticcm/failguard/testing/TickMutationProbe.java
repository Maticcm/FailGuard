package com.maticcm.failguard.testing;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.plugin.java.JavaPlugin;

/** Install only in a disposable smoke-test world. */
public final class TickMutationProbe extends JavaPlugin implements Listener {
    private Block target;
    private Material original;
    private Material expected;
    private int beforeEvents;
    private int placeEvents;
    private boolean passed;

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlace(BlockPlaceEvent event) {
        placeEvents++;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onTickEnd(ServerTickEndEvent event) {
        if (passed) {
            return;
        }
        if (target == null) {
            World world = getServer().getWorlds().getFirst();
            var spawn = world.getSpawnLocation();
            target = world.getBlockAt(spawn.getBlockX(), world.getMaxHeight() - 1, spawn.getBlockZ());
            original = target.getType();
            if (!original.isAir()) {
                throw new IllegalStateException("Expected an air block in the disposable fixture world");
            }
            expected = Material.GOLD_BLOCK;
            beforeEvents = placeEvents;
            target.setType(expected, false);
            return;
        }

        try {
            if (target.getType() != expected || placeEvents != beforeEvents) {
                throw new IllegalStateException("Unexpected state or BlockPlaceEvent count");
            }
            passed = true;
        } finally {
            target.setType(original, false);
        }
        getLogger().info("FAILGUARD_TICK_PROBE_PASS: tick " + event.getTickNumber()
                + " observed a block mutation without BlockPlaceEvent");
    }
}
