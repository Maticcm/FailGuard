package com.maticcm.failguard.paper;

import static com.maticcm.failguard.paper.PaperCheckpointCapture.field;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.method;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.resolve;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.Bukkit;
import org.bukkit.World;

/** Restores the checkpoint's single native chest while protected admission is closed. */
final class PaperChestRecovery {
    private static final int SLOT_COUNT = 27;
    private final Class<?> chestType;
    private final Constructor<?> newCompound;
    private final Method getLong;
    private final Method compoundSize;
    private final Method positionOf;
    private final Method positionX;
    private final Method positionY;
    private final Method positionZ;
    private final Method worldHandle;
    private final Method registryAccess;
    private final Method registryOps;
    private final Method blockStateAt;
    private final Method blockEntityAt;
    private final Method isAir;
    private final Method setBlock;
    private final Method readItem;
    private final Method storeItem;
    private final Method slotCount;
    private final Method readSlot;
    private final Method writeSlot;
    private final Method markChanged;
    private final Object nbtOps;
    private final Object itemCodec;
    private final Object chestState;
    private final int updateClients;

    PaperChestRecovery(ClassLoader server) throws ReflectiveOperationException {
        chestType = resolve(server, "net.minecraft.world.level.block.entity.ChestBlockEntity");
        var compound = resolve(server, "net.minecraft.nbt.CompoundTag");
        var position = resolve(server, "net.minecraft.core.BlockPos");
        var level = resolve(server, "net.minecraft.server.level.ServerLevel");
        var block = resolve(server, "net.minecraft.world.level.block.Block");
        var blockState = resolve(server, "net.minecraft.world.level.block.state.BlockState");
        var blockEntity = resolve(server, "net.minecraft.world.level.block.entity.BlockEntity");
        var container = resolve(server, "net.minecraft.world.Container");
        var item = resolve(server, "net.minecraft.world.item.ItemStack");
        var registry = resolve(server, "net.minecraft.core.RegistryAccess");
        var provider = resolve(server, "net.minecraft.core.HolderLookup$Provider");
        var ops = resolve(server, "net.minecraft.resources.RegistryOps");
        var nbt = resolve(server, "net.minecraft.nbt.NbtOps");
        var codec = resolve(server, "com.mojang.serialization.Codec");
        var dynamicOps = resolve(server, "com.mojang.serialization.DynamicOps");
        var craftWorld = resolve(server, "org.bukkit.craftbukkit.CraftWorld");
        newCompound = compound.getConstructor();
        getLong = method(compound, "getLong", Optional.class, String.class);
        compoundSize = method(compound, "size", int.class);
        positionOf = method(position, "of", position, long.class);
        positionX = method(position, "getX", int.class);
        positionY = method(position, "getY", int.class);
        positionZ = method(position, "getZ", int.class);
        worldHandle = method(craftWorld, "getHandle", level);
        registryAccess = method(level, "registryAccess", registry);
        registryOps = method(ops, "create", ops, dynamicOps, provider);
        blockStateAt = method(level, "getBlockState", blockState, position);
        blockEntityAt = method(level, "getBlockEntity", blockEntity, position);
        isAir = method(blockState, "isAir", boolean.class);
        setBlock = method(level, "setBlock", boolean.class, position, blockState, int.class);
        readItem = method(compound, "read", Optional.class, String.class, codec, dynamicOps);
        storeItem = method(compound, "store", void.class, String.class, codec, dynamicOps, Object.class);
        slotCount = method(container, "getContainerSize", int.class);
        readSlot = method(container, "getItem", item, int.class);
        writeSlot = method(container, "setItem", void.class, int.class, item);
        markChanged = method(container, "setChanged", void.class);
        nbtOps = field(nbt, "INSTANCE", nbt).get(null);
        itemCodec = field(item, "OPTIONAL_CODEC", codec).get(null);
        var blocks = resolve(server, "net.minecraft.world.level.block.Blocks");
        chestState = method(block, "defaultBlockState", blockState).invoke(field(blocks, "CHEST", block).get(null));
        updateClients = field(block, "UPDATE_CLIENTS", int.class).getInt(null);
    }

    Target target(World world, Object snapshot, Object expected, String dimension) throws ReflectiveOperationException {
        if (!world.getKey().asString().equals(dimension) || (int) compoundSize.invoke(expected) != SLOT_COUNT) {
            throw new IllegalStateException("Committed chest does not match the configured recovery scope");
        }
        long encoded = (long) ((Optional<?>) getLong.invoke(snapshot, "chestPosition")).orElseThrow();
        Object position = positionOf.invoke(null, encoded);
        int y = (int) positionY.invoke(position);
        if (y < world.getMinHeight() || y >= world.getMaxHeight()) {
            throw new IllegalStateException("Committed chest is outside the recovery world's build height");
        }
        return new Target(world, position, expected, (int) positionX.invoke(position) >> 4,
                (int) positionZ.invoke(position) >> 4);
    }

    boolean matches(Target target, int x, int y, int z) throws ReflectiveOperationException {
        return (int) positionX.invoke(target.position()) == x && (int) positionY.invoke(target.position()) == y
                && (int) positionZ.invoke(target.position()) == z;
    }

    void restore(Target target) throws Exception {
        visit(target, true);
    }

    void verify(Target target) throws Exception {
        visit(target, false);
    }

    private void visit(Target target, boolean restoring) throws Exception {
        var work = new CompletableFuture<Void>();
        target.world().getChunkAtAsync(target.chunkX(), target.chunkZ(), restoring, chunk -> {
            if (work.isDone()) {
                return;
            }
            try {
                if (!Bukkit.isPrimaryThread() || chunk == null) {
                    throw new IllegalStateException("The committed chest chunk is unavailable on the Paper thread");
                }
                var level = worldHandle.invoke(target.world());
                var ops = registryOps.invoke(null, nbtOps, registryAccess.invoke(level));
                if (restoring) {
                    apply(target, level, ops);
                }
                verifyContents(target, level, ops);
                work.complete(null);
            } catch (Exception failure) {
                work.completeExceptionally(failure);
            }
        });
        try {
            work.get(10, TimeUnit.SECONDS);
        } finally {
            work.cancel(false);
        }
    }

    private void apply(Target target, Object level, Object ops) throws ReflectiveOperationException {
        var items = new ArrayList<>(SLOT_COUNT);
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            items.add(((Optional<?>) readItem.invoke(target.expected(), Integer.toString(slot), itemCodec, ops))
                    .orElseThrow());
        }
        var state = blockStateAt.invoke(level, target.position());
        if (!chestState.equals(state) && (!(boolean) isAir.invoke(state)
                || !(boolean) setBlock.invoke(level, target.position(), chestState, updateClients))) {
            throw new IllegalStateException("Recovery cannot replace the existing chest location");
        }
        var chest = chest(target, level);
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            writeSlot.invoke(chest, slot, items.get(slot));
        }
        markChanged.invoke(chest);
    }

    private void verifyContents(Target target, Object level, Object ops) throws ReflectiveOperationException {
        var chest = chest(target, level);
        var observed = newCompound.newInstance();
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            storeItem.invoke(observed, Integer.toString(slot), itemCodec, ops, readSlot.invoke(chest, slot));
        }
        if (!target.expected().equals(observed)) {
            throw new IllegalStateException("Staged chest differs from the committed checkpoint");
        }
    }

    private Object chest(Target target, Object level) throws ReflectiveOperationException {
        var entity = blockEntityAt.invoke(level, target.position());
        if (!chestState.equals(blockStateAt.invoke(level, target.position())) || !chestType.isInstance(entity)
                || (int) slotCount.invoke(entity) != SLOT_COUNT) {
            throw new IllegalStateException("Staged chest does not match the committed block profile");
        }
        return entity;
    }

    record Target(World world, Object position, Object expected, int chunkX, int chunkZ) {
    }
}
