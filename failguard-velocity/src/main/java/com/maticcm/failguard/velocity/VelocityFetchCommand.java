package com.maticcm.failguard.velocity;

import com.maticcm.failguard.common.diagnostics.FetchDisplay;
import com.maticcm.failguard.common.diagnostics.FetchDisplay.Surface;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

final class VelocityFetchCommand implements SimpleCommand {
    private final FailGuardVelocity plugin;
    private final ProxyServer proxy;
    private final AtomicBoolean pending = new AtomicBoolean();

    VelocityFetchCommand(FailGuardVelocity plugin, ProxyServer proxy) {
        this.plugin = plugin;
        this.proxy = proxy;
    }

    @Override
    public void execute(Invocation invocation) {
        if (!hasPermission(invocation)) {
            return;
        }
        var source = invocation.source();
        Surface surface = source instanceof Player ? Surface.CHAT : Surface.CONSOLE;
        if (!FetchDisplay.matches(invocation.arguments())) {
            source.sendMessage(FetchDisplay.usage(surface == Surface.CHAT));
        } else if (pending.compareAndSet(false, true)) {
            proxy.getScheduler().buildTask(plugin, () -> {
                try {
                    if (hasPermission(invocation) && (!(source instanceof Player player) || player.isActive())) {
                        FetchDisplay.report(plugin.localStatus(), surface).forEach(source::sendMessage);
                    }
                } finally {
                    pending.set(false);
                }
            }).schedule();
        } else {
            source.sendMessage(FetchDisplay.busy());
        }
    }

    @Override
    public boolean hasPermission(Invocation invocation) {
        return invocation.source() == proxy.getConsoleCommandSource()
                || invocation.source().hasPermission(FetchDisplay.PERMISSION);
    }

    @Override
    public List<String> suggest(Invocation invocation) {
        return hasPermission(invocation) ? FetchDisplay.complete(invocation.arguments()) : List.of();
    }
}
