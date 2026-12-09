package com.maticcm.failguard.testing.nativeprobe;

import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.TagValueInput;

final class NativeTransferState implements AutoCloseable {
    private static final GameProfile PROFILE = new GameProfile(new UUID(0, 144), "FailGuardProbe");
    private static final int MENU_ID = 4;
    private static final int PLAYER_MENU_SLOT = 27;

    private final ServerLevel level;
    private final BlockPos position;
    private final ServerPlayer player;
    private final EmbeddedChannel channel;
    private final RegistryOps<Tag> ops;
    private final Tag emptyStack;
    private final ChestBlockEntity chest;
    private final ChestMenu menu;

    NativeTransferState(ServerLevel level, BlockPos position, MenuPacketGate gate) {
        this.level = level;
        this.position = position;
        ops = RegistryOps.create(NbtOps.INSTANCE, level.registryAccess());
        emptyStack = ItemStack.OPTIONAL_CODEC.encodeStart(ops, ItemStack.EMPTY).getOrThrow();
        // Single isolated chest. Avoid neighbor effects and menu open/close player-list side effects.
        level.setBlock(position, Blocks.CHEST.defaultBlockState(), Block.UPDATE_CLIENTS);
        chest = (ChestBlockEntity) level.getBlockEntity(position);
        player = new ServerPlayer(level.getServer(), level, PROFILE, ClientInformation.createDefault());
        channel = new EmbeddedChannel(gate);
        try {
            var connection = new Connection(PacketFlow.SERVERBOUND);
            connection.channel = channel;
            player.connection = new ServerGamePacketListenerImpl(level.getServer(), connection, player,
                    CommonListenerCookie.createInitial(PROFILE, false));
            menu = ChestMenu.threeRows(MENU_ID, player.getInventory(), chest);
            player.containerMenu = menu;
        } catch (RuntimeException failure) {
            channel.finishAndReleaseAll();
            throw failure;
        }
    }

    void seed(boolean deposit, boolean includeSideEffects) {
        chest.name = Component.literal("Fixture chest");
        ItemStack diamonds = new ItemStack(Items.DIAMOND, 7);
        diamonds.set(DataComponents.CUSTOM_NAME, Component.literal("Transferred component"));
        if (deposit) {
            menu.getSlot(PLAYER_MENU_SLOT).set(diamonds);
        } else {
            chest.setItem(0, diamonds);
        }
        menu.setCarried(new ItemStack(Items.EMERALD, 2));
        player.getInventory().setSelectedSlot(2);
        player.setPos(position.getX() + 0.12345678901234, position.getY() + 1.125, position.getZ() + 0.81234567890123);
        player.setYRot(41.12345f);
        player.setXRot(-7.8756f);
        player.setDeltaMovement(0.003456789012345, -0.02, 0.000098765432123);
        if (includeSideEffects) {
            player.initMenu(menu);
        }
        initializeSynchronization();
    }

    void transfer(boolean deposit) {
        int input = deposit ? PLAYER_MENU_SLOT : 0;
        menu.clicked(input, 0, ContainerInput.QUICK_MOVE, player);
        menu.broadcastChanges();
        verifyTransfer(deposit);
    }

    void verifyTransfer(boolean deposit) {
        Container source = deposit ? player.getInventory() : chest;
        Container target = deposit ? chest : player.getInventory();
        int sourceDiamonds = countDiamonds(source);
        int targetDiamonds = countDiamonds(target);
        if (sourceDiamonds != 0 || targetDiamonds != 7 || menu.getCarried().getCount() != 2
                || !menu.getCarried().is(Items.EMERALD)) {
            throw new IllegalStateException("Transfer did not conserve the fixture's item group");
        }
    }

    private static int countDiamonds(Container container) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            ItemStack item = container.getItem(slot);
            if (item.is(Items.DIAMOND)) {
                if (!Component.literal("Transferred component").equals(item.get(DataComponents.CUSTOM_NAME))) {
                    throw new IllegalStateException("Transferred item component changed");
                }
                count += item.getCount();
            }
        }
        return count;
    }

    CompoundTag progression() {
        return NativeProgression.capture(player);
    }

    void restoreProgression(CompoundTag snapshot) {
        NativeProgression.restore(player, snapshot);
    }

    CompoundTag capture(long sourceTick, long epoch, boolean deposit) {
        requireIdleMenu();
        var tag = new CompoundTag();
        tag.putString("player", PROFILE.id().toString());
        tag.putString("dimension", level.dimension().identifier().toString());
        tag.putLong("sourceTick", sourceTick);
        tag.putLong("epoch", epoch);
        tag.putBoolean("deposit", deposit);
        tag.putLong("position", position.asLong());
        tag.putInt("blockState", Block.getId(level.getBlockState(position)));
        tag.put("blockEntity", chest.saveWithFullMetadata(level.registryAccess()));
        tag.put("inventory", captureInventory(player.getInventory()));
        tag.put("chest", captureInventory(chest));
        tag.store("cursor", ItemStack.OPTIONAL_CODEC, ops, menu.getCarried());
        var mirrors = new CompoundTag();
        for (int slot = 0; slot < menu.slots.size(); slot++) {
            if (!menu.remoteSlots.get(slot).matches(menu.getSlot(slot).getItem())) {
                throw new IllegalStateException("Unreconciled remote slot " + slot);
            }
            storeStack(mirrors, slot, menu.lastSlots.get(slot));
        }
        tag.put("menuSlotMirrors", mirrors);
        tag.putInt("menu", menu.containerId);
        tag.putInt("state", menu.getStateId());
        tag.putInt("dragType", menu.quickcraftType);
        tag.putInt("dragStatus", menu.quickcraftStatus);
        tag.putInt("selected", player.getInventory().getSelectedSlot());
        var velocity = player.getDeltaMovement();
        tag.putLongArray("positionVelocity", new long[] {
                Double.doubleToRawLongBits(player.getX()), Double.doubleToRawLongBits(player.getY()),
                Double.doubleToRawLongBits(player.getZ()), Double.doubleToRawLongBits(velocity.x()),
                Double.doubleToRawLongBits(velocity.y()), Double.doubleToRawLongBits(velocity.z())
        });
        tag.putIntArray("rotation", new int[] {
                Float.floatToRawIntBits(player.getYRot()), Float.floatToRawIntBits(player.getXRot())
        });
        return tag;
    }

    void restore(CompoundTag tag) {
        if (!tag.getString("player").orElseThrow().equals(PROFILE.id().toString())
                || !tag.getString("dimension").orElseThrow().equals(level.dimension().identifier().toString())
                || tag.getLong("position").orElseThrow() != position.asLong()
                || tag.getInt("menu").orElseThrow() != MENU_ID
                || tag.getInt("blockState").orElseThrow() != Block.getId(level.getBlockState(position))
                || tag.getInt("dragStatus").orElseThrow() != 0) {
            throw new IllegalArgumentException("Invalid transfer fixture identity or unsupported active drag");
        }
        var registry = level.registryAccess();
        chest.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, registry,
                tag.getCompound("blockEntity").orElseThrow()));
        restoreInventory(player.getInventory(), tag.getCompound("inventory").orElseThrow());
        player.getInventory().setSelectedSlot(tag.getInt("selected").orElseThrow());
        menu.setCarried(tag.read("cursor", ItemStack.OPTIONAL_CODEC, ops).orElseThrow());
        menu.quickcraftType = tag.getInt("dragType").orElseThrow();
        long[] motion = tag.getLongArray("positionVelocity").orElseThrow();
        int[] rotation = tag.getIntArray("rotation").orElseThrow();
        player.setPos(Double.longBitsToDouble(motion[0]), Double.longBitsToDouble(motion[1]),
                Double.longBitsToDouble(motion[2]));
        player.setDeltaMovement(Double.longBitsToDouble(motion[3]), Double.longBitsToDouble(motion[4]),
                Double.longBitsToDouble(motion[5]));
        player.setYRot(Float.intBitsToFloat(rotation[0]));
        player.setXRot(Float.intBitsToFloat(rotation[1]));
        initializeSynchronization();
        try {
            var stateId = AbstractContainerMenu.class.getDeclaredField("stateId");
            stateId.setAccessible(true);
            stateId.setInt(menu, tag.getInt("state").orElseThrow());
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Pinned menu layout changed", error);
        }
    }

    private CompoundTag captureInventory(Container container) {
        var tag = new CompoundTag();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            storeStack(tag, slot, container.getItem(slot));
        }
        return tag;
    }

    private void storeStack(CompoundTag target, int slot, ItemStack item) {
        String key = Integer.toString(slot);
        if (item.isEmpty()) {
            target.put(key, emptyStack.copy());
        } else {
            target.store(key, ItemStack.OPTIONAL_CODEC, ops, item);
        }
    }

    private void restoreInventory(Container container, CompoundTag tag) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            container.setItem(slot, tag.read(Integer.toString(slot), ItemStack.OPTIONAL_CODEC, ops).orElseThrow());
        }
    }

    private void requireIdleMenu() {
        if (menu.quickcraftStatus != 0 || !menu.quickcraftSlots.isEmpty()) {
            throw new IllegalStateException("Active drag is outside this fixture");
        }
    }

    private void initializeSynchronization() {
        menu.setSynchronizer(player.containerSynchronizer);
        menu.broadcastChanges();
        while (channel.readOutbound() != null) {
            // The initial state is outside the operation batch.
        }
    }

    EmbeddedChannel channel() {
        return channel;
    }

    @Override
    public void close() {
        channel.finishAndReleaseAll();
    }
}
