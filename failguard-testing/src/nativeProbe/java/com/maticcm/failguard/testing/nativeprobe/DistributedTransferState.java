package com.maticcm.failguard.testing.nativeprobe;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;

final class DistributedTransferState {
    private DistributedTransferState() {
    }

    static void verifyCounts(ServerPlayer player, Container chest, boolean deposit) {
        if (countDiamonds(chest) != (deposit ? 7 : 0)
                || countDiamonds(player.getInventory()) != (deposit ? 0 : 7)) {
            throw new IllegalStateException("Live transfer did not conserve the fixture items");
        }
    }

    private static int countDiamonds(Container container) {
        int count = 0;
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            ItemStack item = container.getItem(slot);
            if (item.is(net.minecraft.world.item.Items.DIAMOND)) {
                count += item.getCount();
            }
        }
        return count;
    }

    static CompoundTag capture(ServerPlayer player, Container chest) {
        var ops = ops(player);
        var tag = new CompoundTag();
        tag.putString("player", player.getUUID().toString());
        tag.put("inventory", capture(player.getInventory(), ops));
        tag.put("container", capture(chest, ops));
        tag.store("cursor", ItemStack.OPTIONAL_CODEC, ops, player.containerMenu.getCarried());
        tag.put("progression", NativeProgression.capture(player));
        return tag;
    }

    static void restoreChest(net.minecraft.server.level.ServerLevel level, Container chest, CompoundTag tag) {
        var expected = tag.getCompound("container").orElseThrow();
        var ops = RegistryOps.create(NbtOps.INSTANCE, level.registryAccess());
        restore(chest, expected, ops);
        verifyChestContents(chest, expected, ops);
    }

    static void verifyChest(net.minecraft.server.level.ServerLevel level, Container chest, CompoundTag tag) {
        verifyChestContents(chest, tag.getCompound("container").orElseThrow(),
                RegistryOps.create(NbtOps.INSTANCE, level.registryAccess()));
    }

    private static void verifyChestContents(Container chest, CompoundTag expected, RegistryOps<Tag> ops) {
        if (!expected.equals(capture(chest, ops))) {
            throw new IllegalStateException("Staged chest differs from the committed checkpoint");
        }
    }

    static void restoreCursor(ServerPlayer player, CompoundTag tag) {
        AbstractContainerMenu menu = player.containerMenu;
        menu.setCarried(tag.read("cursor", ItemStack.OPTIONAL_CODEC, ops(player)).orElseThrow());
        menu.broadcastFullState();
    }

    private static RegistryOps<Tag> ops(ServerPlayer player) {
        return RegistryOps.create(NbtOps.INSTANCE, player.level().registryAccess());
    }

    private static CompoundTag capture(Container container, RegistryOps<Tag> ops) {
        var captured = new CompoundTag();
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            captured.store(Integer.toString(slot), ItemStack.OPTIONAL_CODEC, ops, container.getItem(slot));
        }
        return captured;
    }

    private static void restore(Container container, CompoundTag captured, RegistryOps<Tag> ops) {
        for (int slot = 0; slot < container.getContainerSize(); slot++) {
            container.setItem(slot, captured.read(Integer.toString(slot), ItemStack.OPTIONAL_CODEC, ops).orElseThrow());
        }
    }
}
