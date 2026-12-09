package com.maticcm.failguard.testing.nativeprobe;

import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.block.Chest;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/** Disposable loopback fixture for a real inbound quick-move and outbound packet trace. */
final class ConnectedTransferTrace implements Listener {
    private static final String CLIENT = "FailGuardProbe";
    private static final Component DIAMOND_NAME = Component.text("Transferred component");
    private final JavaPlugin plugin;
    private final boolean deposit;
    private Inventory chest;
    private boolean opened;
    private boolean checked;

    ConnectedTransferTrace(JavaPlugin plugin, boolean deposit) {
        this.plugin = plugin;
        this.deposit = deposit;
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (!CLIENT.equals(player.getName()) || opened) {
            return;
        }
        opened = true;
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> open(player), 20);
    }

    private void open(Player player) {
        var block = player.getLocation().add(1, 0, 0).getBlock();
        block.setType(Material.CHEST, false);
        chest = ((Chest) block.getState()).getBlockInventory();
        player.getInventory().clear();
        var diamonds = ItemStack.of(Material.DIAMOND, 7);
        diamonds.editMeta(meta -> meta.customName(DIAMOND_NAME));
        if (deposit) {
            player.getInventory().setItem(9, diamonds);
        } else {
            chest.setItem(0, diamonds);
        }
        if (player.openInventory(chest) == null) {
            throw new IllegalStateException("Connected fixture failed to open chest");
        }
    }

    @EventHandler(ignoreCancelled = true, priority = org.bukkit.event.EventPriority.MONITOR)
    public void onClick(InventoryClickEvent event) {
        if (chest == null || checked || event.getClick() != ClickType.SHIFT_LEFT
                || !CLIENT.equals(event.getWhoClicked().getName())
                || event.getRawSlot() != (deposit ? 27 : 0)) {
            return;
        }
        checked = true;
        Player player = (Player) event.getWhoClicked();
        var nativePlayer = ((org.bukkit.craftbukkit.entity.CraftPlayer) player).getHandle();
        var before = NativeProgression.capture(nativePlayer);
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            int inChest = count(chest);
            int inPlayer = count(player.getInventory());
            if (inChest != (deposit ? 7 : 0) || inPlayer != (deposit ? 0 : 7)) {
                plugin.getLogger().severe("FAILGUARD_CONNECTED_FAIL chest=" + inChest + " player=" + inPlayer);
                return;
            }
            var after = NativeProgression.capture(nativePlayer);
            boolean advancementsChanged = !before.get("advancements").equals(after.get("advancements"));
            boolean recipesChanged = !before.get("recipeBook").equals(after.get("recipeBook"));
            if (!deposit && (!advancementsChanged || !recipesChanged)) {
                plugin.getLogger().severe("FAILGUARD_CONNECTED_FAIL withdrawal progression did not change");
                return;
            }
            plugin.getLogger().info("FAILGUARD_CONNECTED_PASS chest=" + inChest + " player=" + inPlayer
                    + " advancementsChanged=" + advancementsChanged + " recipesChanged=" + recipesChanged);
        });
    }

    private static int count(Inventory inventory) {
        int result = 0;
        for (ItemStack item : inventory.getContents()) {
            if (item != null && item.getType() == Material.DIAMOND) {
                if (!DIAMOND_NAME.equals(item.getItemMeta().customName())) {
                    throw new IllegalStateException("Connected fixture lost the item component");
                }
                result += item.getAmount();
            }
        }
        return result;
    }
}
