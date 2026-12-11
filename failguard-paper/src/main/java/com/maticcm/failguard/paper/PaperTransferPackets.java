package com.maticcm.failguard.paper;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Exact decoded packet bindings for the build required by FailGuardPaper. */
final class PaperTransferPackets {
    private static final String COMMON = "net.minecraft.network.protocol.common.";
    private static final String GAME = "net.minecraft.network.protocol.game.";

    final Class<?> decoder;
    final Class<?> connection;
    private final Class<?> click;
    private final Set<Class<?>> acknowledgements;
    private final MethodHandle menu;
    private final MethodHandle state;
    private final MethodHandle slot;
    private final MethodHandle button;
    private final MethodHandle action;
    private final MethodHandle changed;
    private final MethodHandle cursor;
    private final Object quickMove;
    private final Object emptyCursor;

    PaperTransferPackets(ClassLoader server) throws ReflectiveOperationException {
        decoder = resolve(server, "net.minecraft.network.PacketDecoder");
        connection = resolve(server, "net.minecraft.network.Connection");
        click = resolve(server, GAME + "ServerboundContainerClickPacket");
        acknowledgements = Set.of(resolve(server, COMMON + "ServerboundKeepAlivePacket"),
                resolve(server, COMMON + "ServerboundPongPacket"),
                resolve(server, GAME + "ServerboundAcceptTeleportationPacket"),
                resolve(server, GAME + "ServerboundChunkBatchReceivedPacket"),
                resolve(server, GAME + "ServerboundPlayerLoadedPacket"));
        var input = resolve(server, "net.minecraft.world.inventory.ContainerInput");
        var stack = resolve(server, "net.minecraft.network.HashedStack");
        var changes = resolve(server, "it.unimi.dsi.fastutil.ints.Int2ObjectMap");
        var lookup = MethodHandles.publicLookup();
        menu = getter(lookup, "containerId", int.class, int.class);
        state = getter(lookup, "stateId", int.class, int.class);
        slot = getter(lookup, "slotNum", short.class, short.class);
        button = getter(lookup, "buttonNum", byte.class, byte.class);
        action = getter(lookup, "containerInput", input, Object.class);
        changed = getter(lookup, "changedSlots", changes, Map.class);
        cursor = getter(lookup, "carriedItem", stack, Object.class);
        quickMove = Objects.requireNonNull(lookup.findStaticVarHandle(input, "QUICK_MOVE", input).get());
        emptyCursor = Objects.requireNonNull(lookup.findStaticVarHandle(stack, "EMPTY", stack).get());
    }

    boolean isClick(Object packet) {
        return packet.getClass() == click;
    }

    boolean isAcknowledgement(Object packet) {
        return acknowledgements.contains(packet.getClass());
    }

    boolean matches(Object packet, int menuId, int stateId, int slotId) throws Throwable {
        return (int) menu.invokeExact(packet) == menuId && (int) state.invokeExact(packet) == stateId
                && (short) slot.invokeExact(packet) == slotId && (byte) button.invokeExact(packet) == 0
                && action.invokeExact(packet) == quickMove && ((Map<?, ?>) changed.invokeExact(packet)).isEmpty()
                && emptyCursor.equals(cursor.invokeExact(packet));
    }

    private MethodHandle getter(MethodHandles.Lookup lookup, String name, Class<?> actual, Class<?> exposed)
            throws ReflectiveOperationException {
        return lookup.findVirtual(click, name, MethodType.methodType(actual))
                .asType(MethodType.methodType(exposed, Object.class));
    }

    private static Class<?> resolve(ClassLoader server, String name) throws ClassNotFoundException {
        return Class.forName(name, false, server);
    }
}
