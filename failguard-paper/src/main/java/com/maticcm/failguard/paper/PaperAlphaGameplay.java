package com.maticcm.failguard.paper;

import static com.maticcm.failguard.paper.PaperCheckpointCapture.field;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.method;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.resolve;

import com.destroystokyo.paper.event.server.ServerTickEndEvent;
import com.maticcm.failguard.database.AlphaSettings;
import com.maticcm.failguard.database.OwnershipStore.Fence;
import com.maticcm.failguard.storage.TickMutation;
import io.netty.channel.Channel;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.OptionalInt;
import java.util.UUID;
import org.bukkit.GameMode;
import org.bukkit.block.Chest;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.inventory.InventoryView;
import org.bukkit.inventory.ItemStack;

/** Simulation-side single-chest profile. Only an exact quick move can enter the commit pipeline. */
final class PaperAlphaGameplay {
    private static final int CHEST_SLOTS = 27;
    private static final int PROFILE_SLOTS = CHEST_SLOTS + 36;

    private record Stack(int slot, ItemStack item) {
        boolean inChest() { return slot < CHEST_SLOTS; }
    }

    private record Session(UUID player, Object nativePlayer, Object chest, InventoryView view, Channel channel,
                           EncodedOutputHold output, Stack offered) {}

    private final FailGuardPaper plugin;
    private final AlphaSettings.Chest target;
    private final PaperCheckpointCapture capture;
    private final Field listener;
    private final Field connection;
    private final Field channel;
    private final Field containerMenu;
    private final Field menuId;
    private final Method menuState;
    private final Method playerHandle;
    private final Method inventoryHandle;
    private final Method openMenu;
    private final Class<?> chestType;
    private final Fence owner;
    private final long sequence;
    private final ProtectedCommitService commits;
    private final PaperReleaseService releases;
    private volatile Session session;
    private boolean clicked;
    private boolean captured;
    private volatile boolean closed;

    PaperAlphaGameplay(FailGuardPaper plugin, AlphaSettings.Chest target, Fence owner, long head,
                       ProtectedCommitService commits, PaperReleaseService releases) throws ReflectiveOperationException {
        this.plugin = plugin;
        this.target = target;
        this.owner = owner;
        sequence = Math.addExact(head, 1);
        this.commits = commits;
        this.releases = releases;
        capture = commits == null ? null : plugin.checkpointCapture();
        var loader = plugin.getServer().getClass().getClassLoader();
        var nativePlayer = resolve(loader, "net.minecraft.server.level.ServerPlayer");
        var packetListener = resolve(loader, "net.minecraft.server.network.ServerGamePacketListenerImpl");
        var nativeConnection = resolve(loader, "net.minecraft.network.Connection");
        var menu = resolve(loader, "net.minecraft.world.inventory.AbstractContainerMenu");
        chestType = resolve(loader, "net.minecraft.world.level.block.entity.ChestBlockEntity");
        playerHandle = method(resolve(loader, "org.bukkit.craftbukkit.entity.CraftPlayer"), "getHandle", nativePlayer);
        inventoryHandle = method(resolve(loader, "org.bukkit.craftbukkit.inventory.CraftInventory"), "getInventory",
                resolve(loader, "net.minecraft.world.Container"));
        listener = field(nativePlayer, "connection", packetListener);
        connection = field(packetListener, "connection", nativeConnection);
        channel = field(nativeConnection, "channel", Channel.class);
        containerMenu = field(nativePlayer, "containerMenu", menu);
        menuId = field(menu, "containerId", int.class);
        menuState = method(menu, "getStateId", int.class);
        openMenu = method(nativePlayer, "openMenu", OptionalInt.class,
                resolve(loader, "net.minecraft.world.MenuProvider"));
    }

    void join(Player player) {
        if (closed || session != null) {
            player.kick();
            return;
        }
        try {
            var nativePlayer = playerHandle.invoke(player);
            var connectionChannel = (Channel) channel.get(connection.get(listener.get(nativePlayer)));
            EncodedOutputHold output = null;
            if (commits != null) {
                output = plugin.protectedOutputHold(connectionChannel,
                        connectionChannel.pipeline().get(EncodedOutputHold.ENCODER));
                connectionChannel.pipeline().addBefore(EncodedOutputHold.ENCODER, "failguard-output-hold", output);
            }
            var input = plugin.installProtectedTransferInput(connectionChannel, output);
            var installed = output;
            plugin.getServer().getScheduler().runTaskLater(plugin,
                    () -> startMenu(player, nativePlayer, connectionChannel, input, installed), 20);
        } catch (Exception failure) {
            refused(failure);
            player.kick();
        }
    }

    private void startMenu(Player player, Object nativePlayer, Channel connectionChannel, ProtectedTransferInput input,
                           EncodedOutputHold output) {
        if (output == null) {
            open(player, nativePlayer, connectionChannel, input, null);
            return;
        }
        // The client may answer immediately after receiving the initial menu state.
        connectionChannel.eventLoop().execute(() -> {
            if (closed || !connectionChannel.isActive() || !connectionChannel.config().isAutoRead()) {
                connectionChannel.close();
                return;
            }
            connectionChannel.config().setAutoRead(false);
            try {
                plugin.getServer().getScheduler().runTask(plugin,
                        () -> open(player, nativePlayer, connectionChannel, input, output));
            } catch (RuntimeException failure) {
                refused(failure);
                connectionChannel.close();
            }
        });
    }

    private void open(Player player, Object nativePlayer, Channel connectionChannel, ProtectedTransferInput input,
                      EncodedOutputHold output) {
        if (closed || session != null || !player.isOnline() || !connectionChannel.isActive()) {
            connectionChannel.close();
            return;
        }
        try {
            var world = player.getWorld();
            if (!world.getName().equals(target.world()) || player.getGameMode() != GameMode.SURVIVAL
                    || !world.isChunkLoaded(target.x() >> 4, target.z() >> 4)
                    || !(world.getBlockAt(target.x(), target.y(), target.z()).getState() instanceof Chest chest)
                    || chest.getInventory().getSize() != CHEST_SLOTS || chest.getLootTable() != null
                    || chest.isLocked()) {
                throw new IllegalStateException("Configured single chest is unavailable");
            }
            var block = chest.getBlockInventory();
            var handle = chestType.cast(inventoryHandle.invoke(block));
            if (((OptionalInt) openMenu.invoke(nativePlayer, handle)).isEmpty()) {
                throw new IllegalStateException("Configured single chest could not open");
            }
            var view = player.getOpenInventory();
            if (inventoryHandle.invoke(view.getTopInventory()) != handle) {
                throw new IllegalStateException("Opened menu does not match the configured chest");
            }
            var offered = stack(view);
            var current = new Session(player.getUniqueId(), nativePlayer, handle, view, connectionChannel, output, offered);
            session = current;
            if (output != null) {
                var menu = containerMenu.get(nativePlayer);
                int id = menuId.getInt(menu);
                int state = (int) menuState.invoke(menu);
                connectionChannel.eventLoop().execute(() -> {
                    try {
                        if (closed) {
                            connectionChannel.close();
                        } else {
                            input.offerClick(id, state, offered.slot());
                            connectionChannel.config().setAutoRead(true);
                        }
                    } catch (RuntimeException failure) {
                        refused(failure);
                        connectionChannel.close();
                    }
                });
            }
        } catch (Exception failure) {
            refused(failure);
            connectionChannel.close();
        }
    }

    void quit(Player player) {
        if (session != null && session.player().equals(player.getUniqueId()) && commits == null) {
            session = null;
        }
    }

    void click(InventoryClickEvent event) {
        var current = session;
        if (closed || clicked || current == null || current.output() == null
                || !current.player().equals(event.getWhoClicked().getUniqueId())
                || event.getView() != current.view() || event.getClick() != ClickType.SHIFT_LEFT
                || event.getRawSlot() != current.offered().slot() || !current.output().isArmed()) {
            event.setCancelled(true);
            return;
        }
        clicked = true;
    }

    void tick(ServerTickEndEvent event) {
        var current = session;
        if (closed || !clicked || captured || current == null) {
            return;
        }
        // Capture at most once in this serving epoch. Any later input stays closed.
        captured = true;
        try {
            var result = stack(current.view());
            if (result.inChest() == current.offered().inChest() || !result.item().equals(current.offered().item())) {
                throw new IllegalStateException("Observed quick move differs from the offered exact stack");
            }
            var snapshot = capture.capture(current.nativePlayer(), current.chest(), event.getTickNumber());
            current.channel().eventLoop().execute(() -> {
                try {
                    var batch = current.output().bindBatch(sequence);
                    Thread.ofVirtual().name("failguard-alpha-commit").start(() -> commit(current.channel(), batch, snapshot));
                } catch (RuntimeException failure) {
                    refused(failure);
                    current.channel().close();
                }
            });
        } catch (Exception failure) {
            refused(failure);
            current.channel().close();
        }
    }

    private void commit(Channel channel, EncodedOutputHold.Batch batch, PaperCheckpointCapture.Checkpoint snapshot) {
        try {
            if (closed || !channel.isActive()) {
                return;
            }
            var payload = new ByteArrayOutputStream();
            snapshot.writeCompressed(new OutputStream() {
                @Override
                public void write(int value) throws IOException {
                    requireRoom(1);
                    payload.write(value);
                }

                @Override
                public void write(byte[] buffer, int offset, int length) throws IOException {
                    requireRoom(length);
                    payload.write(buffer, offset, length);
                }

                private void requireRoom(int length) throws IOException {
                    if (length > TickMutation.MAX_PAYLOAD_BYTES - payload.size()) {
                        throw new IOException("Alpha checkpoint exceeds the payload limit");
                    }
                }
            });
            var mutation = new TickMutation(owner.stream(), UUID.randomUUID(), owner.epoch(), sequence, sequence - 1,
                    payload.toByteArray());
            commits.commit(owner, mutation);
            releases.release(owner, mutation, batch, () -> 0, () -> { }).addListener(result -> {
                if (result.isSuccess()) {
                    plugin.getLogger().info("FAILGUARD_ALPHA_GAMEPLAY_RELEASED epoch=" + owner.epoch()
                            + " sequence=" + sequence);
                } else {
                    refused(result.cause());
                    channel.close();
                }
            });
        } catch (Exception failure) {
            refused(failure);
            channel.close();
        }
    }

    private static Stack stack(InventoryView view) {
        Stack found = null;
        if (view.getTopInventory().getSize() != CHEST_SLOTS || nonempty(view.getCursor())) {
            throw new IllegalStateException("The menu is outside the single-chest profile");
        }
        for (int slot = 0; slot < PROFILE_SLOTS; slot++) {
            var item = view.getItem(slot);
            if (nonempty(item)) {
                if (found != null || item.getAmount() != 7 || !item.hasItemMeta()) {
                    throw new IllegalStateException("The alpha profile requires one component-tagged stack of seven");
                }
                found = new Stack(slot, item.clone());
            }
        }
        if (found == null) {
            throw new IllegalStateException("The alpha profile stack is missing");
        }
        return found;
    }

    private static boolean nonempty(ItemStack value) {
        return value != null && !value.isEmpty();
    }

    void close() {
        closed = true;
        var current = session;
        if (current != null) {
            current.channel().close();
        }
    }

    private void refused(Throwable failure) {
        plugin.getLogger().warning("FailGuard alpha gameplay refused (" + failure.getClass().getSimpleName() + ")");
    }
}
