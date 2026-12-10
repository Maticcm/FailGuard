package com.maticcm.failguard.paper;

import com.maticcm.failguard.common.diagnostics.FetchDisplay;
import com.maticcm.failguard.common.diagnostics.FetchDisplay.Surface;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;

final class PaperFetchCommand implements TabExecutor {
    private final FailGuardPaper plugin;
    private final AtomicBoolean pending = new AtomicBoolean();

    PaperFetchCommand(FailGuardPaper plugin) {
        this.plugin = plugin;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String alias, String[] arguments) {
        if (!sender.hasPermission(FetchDisplay.PERMISSION)) {
            return true;
        }
        Surface surface = sender instanceof Player ? Surface.CHAT : Surface.CONSOLE;
        if (!FetchDisplay.matches(arguments)) {
            sender.sendMessage(FetchDisplay.usage(surface == Surface.CHAT));
        } else if (pending.compareAndSet(false, true)) {
            requestReport(sender, surface);
        } else {
            sender.sendMessage(FetchDisplay.busy());
        }
        return true;
    }

    private void requestReport(CommandSender sender, Surface surface) {
        var snapshot = plugin.localStatus();
        var scheduler = plugin.getServer().getScheduler();
        scheduler.runTaskAsynchronously(plugin, () -> {
            boolean deliveryScheduled = false;
            try {
                var report = FetchDisplay.report(snapshot, surface);
                scheduler.runTask(plugin, () -> {
                    try {
                        if (sender.hasPermission(FetchDisplay.PERMISSION)
                                && (!(sender instanceof Player player) || player.isOnline())) {
                            report.forEach(sender::sendMessage);
                        }
                    } finally {
                        pending.set(false);
                    }
                });
                deliveryScheduled = true;
            } catch (IllegalPluginAccessException shuttingDown) {
                if (plugin.isEnabled()) {
                    throw shuttingDown;
                }
            } finally {
                if (!deliveryScheduled) {
                    pending.set(false);
                }
            }
        });
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] arguments) {
        return sender.hasPermission(FetchDisplay.PERMISSION) ? FetchDisplay.complete(arguments) : List.of();
    }
}
