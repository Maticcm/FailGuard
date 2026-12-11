package com.maticcm.failguard.paper;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.UUID;
import org.bukkit.Bukkit;

/** Captures the native player and chest after-image bound to one source tick. */
public final class PaperCheckpointCapture {
    private final Class<?> playerType;
    private final Class<?> chestType;
    private final Constructor<?> newCompound;
    private final Method putTag;
    private final Method putInt;
    private final Method putLong;
    private final Method putString;
    private final Method store;
    private final Method registryAccess;
    private final Method registryOps;
    private final Method playerId;
    private final Method inventory;
    private final Field menu;
    private final Method carried;
    private final Method containerSize;
    private final Method itemAt;
    private final Method chestPosition;
    private final Method positionAsLong;
    private final Method newPlayerOutput;
    private final Method addDataVersion;
    private final Method savePlayer;
    private final Method buildPlayerOutput;
    private final Method writeCompressed;
    private final Object itemCodec;
    private final Object nbtOps;
    private final Object problemReporter;
    private final PaperProgressionCapture progression;

    PaperCheckpointCapture(ClassLoader server) throws ReflectiveOperationException {
        playerType = resolve(server, "net.minecraft.server.level.ServerPlayer");
        chestType = resolve(server, "net.minecraft.world.level.block.entity.ChestBlockEntity");
        var compound = resolve(server, "net.minecraft.nbt.CompoundTag");
        var tag = resolve(server, "net.minecraft.nbt.Tag");
        var codec = resolve(server, "com.mojang.serialization.Codec");
        var dynamicOps = resolve(server, "com.mojang.serialization.DynamicOps");
        var container = resolve(server, "net.minecraft.world.Container");
        var menuType = resolve(server, "net.minecraft.world.inventory.AbstractContainerMenu");
        var item = resolve(server, "net.minecraft.world.item.ItemStack");
        var lookupProvider = resolve(server, "net.minecraft.core.HolderLookup$Provider");
        var registries = resolve(server, "net.minecraft.core.RegistryAccess");
        var registryOpsType = resolve(server, "net.minecraft.resources.RegistryOps");
        var position = resolve(server, "net.minecraft.core.BlockPos");
        var reporter = resolve(server, "net.minecraft.util.ProblemReporter");
        var valueOutput = resolve(server, "net.minecraft.world.level.storage.ValueOutput");
        var tagOutput = resolve(server, "net.minecraft.world.level.storage.TagValueOutput");
        var nbtOpsType = resolve(server, "net.minecraft.nbt.NbtOps");
        nbtOps = field(nbtOpsType, "INSTANCE", nbtOpsType).get(null);
        itemCodec = field(item, "OPTIONAL_CODEC", codec).get(null);
        problemReporter = field(reporter, "DISCARDING", reporter).get(null);

        newCompound = compound.getConstructor();
        putTag = method(compound, "put", tag, String.class, tag);
        putInt = method(compound, "putInt", void.class, String.class, int.class);
        putLong = method(compound, "putLong", void.class, String.class, long.class);
        putString = method(compound, "putString", void.class, String.class, String.class);
        store = method(compound, "store", void.class, String.class, codec, dynamicOps, Object.class);
        registryAccess = method(playerType, "registryAccess", registries);
        registryOps = method(registryOpsType, "create", registryOpsType, dynamicOps, lookupProvider);
        playerId = method(playerType, "getUUID", UUID.class);
        inventory = method(playerType, "getInventory", resolve(server, "net.minecraft.world.entity.player.Inventory"));
        menu = field(playerType, "containerMenu", menuType);
        carried = method(menuType, "getCarried", item);
        containerSize = method(container, "getContainerSize", int.class);
        itemAt = method(container, "getItem", item, int.class);
        chestPosition = method(chestType, "getBlockPos", position);
        positionAsLong = method(position, "asLong", long.class);
        newPlayerOutput = method(tagOutput, "createWithContext", tagOutput, reporter, lookupProvider);
        addDataVersion = method(resolve(server, "net.minecraft.nbt.NbtUtils"), "addCurrentDataVersion",
                void.class, valueOutput);
        savePlayer = method(playerType, "saveWithoutId", void.class, valueOutput);
        buildPlayerOutput = method(tagOutput, "buildResult", compound);
        writeCompressed = method(resolve(server, "net.minecraft.nbt.NbtIo"), "writeCompressed", void.class,
                compound, OutputStream.class);
        progression = new PaperProgressionCapture(server, playerType, nbtOps, newCompound, store);
    }

    /** The caller supplies live native handles selected on the owning Paper thread. */
    public Checkpoint capture(Object player, Object chest, int sourceTick) {
        if (!Bukkit.isPrimaryThread()) {
            throw new IllegalStateException("Native checkpoint capture requires the Paper simulation thread");
        }
        playerType.cast(player);
        chestType.cast(chest);
        try {
            var registries = registryAccess.invoke(player);
            var ops = registryOps.invoke(null, nbtOps, registries);
            var progress = progression.capture(player);
            var state = newCompound.newInstance();
            putString.invoke(state, "player", playerId.invoke(player).toString());
            putTag.invoke(state, "inventory", captureContainer(inventory.invoke(player), ops));
            putTag.invoke(state, "container", captureContainer(chest, ops));
            store.invoke(state, "cursor", itemCodec, ops, carried.invoke(menu.get(player)));
            putTag.invoke(state, "progression", progress.nbt());

            var output = newPlayerOutput.invoke(null, problemReporter, registries);
            addDataVersion.invoke(null, output);
            savePlayer.invoke(player, output);
            var checkpoint = newCompound.newInstance();
            putInt.invoke(checkpoint, "sourceTick", sourceTick);
            putTag.invoke(checkpoint, "state", state);
            putLong.invoke(checkpoint, "chestPosition", positionAsLong.invoke(chestPosition.invoke(chest)));
            putTag.invoke(checkpoint, "playerData", buildPlayerOutput.invoke(output));
            putString.invoke(checkpoint, "advancementFile", progress.nativeSave());
            return new Checkpoint(checkpoint, writeCompressed);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Pinned Paper checkpoint capture failed", failure);
        }
    }

    private Object captureContainer(Object container, Object ops) throws ReflectiveOperationException {
        var captured = newCompound.newInstance();
        int size = (int) containerSize.invoke(container);
        for (int slot = 0; slot < size; slot++) {
            store.invoke(captured, Integer.toString(slot), itemCodec, ops, itemAt.invoke(container, slot));
        }
        return captured;
    }

    static Class<?> resolve(ClassLoader server, String name) throws ClassNotFoundException {
        return Class.forName(name, false, server);
    }

    static Method method(Class<?> owner, String name, Class<?> returns, Class<?>... parameters)
            throws ReflectiveOperationException {
        var method = owner.getMethod(name, parameters);
        if (method.getReturnType() != returns) {
            throw new NoSuchMethodException("Unexpected return descriptor for " + owner.getName() + "." + name);
        }
        return method;
    }

    static Field field(Class<?> owner, String name, Class<?> type) throws ReflectiveOperationException {
        var field = owner.getField(name);
        if (field.getType() != type) {
            throw new NoSuchFieldException("Unexpected descriptor for " + owner.getName() + "." + name);
        }
        return field;
    }

    /** Privately owned native tag with no retained live player, registry or container handles. */
    public static final class Checkpoint {
        private final Object tag;
        private final Method writeCompressed;

        private Checkpoint(Object tag, Method writeCompressed) {
            this.tag = tag;
            this.writeCompressed = writeCompressed;
        }

        public void writeCompressed(OutputStream output) throws IOException {
            if (Bukkit.isPrimaryThread()) {
                throw new IllegalStateException("Checkpoint encoding requires an I/O worker");
            }
            try {
                writeCompressed.invoke(null, tag, output);
            } catch (InvocationTargetException failure) {
                if (failure.getCause() instanceof IOException io) {
                    throw io;
                }
                throw new IOException("Pinned Paper checkpoint encoding failed", failure.getCause());
            } catch (IllegalAccessException failure) {
                throw new IOException("Pinned Paper checkpoint encoder is unavailable", failure);
            }
        }
    }
}
