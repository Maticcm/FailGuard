package com.maticcm.failguard.testing.nativeprobe;

import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Collection;
import java.util.Comparator;
import java.util.Map;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ServerAdvancementManager;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerRecipeBook;

/** Exact-build persistent progression adapter for a detached fixture player on its owning thread. */
final class NativeProgression {
    private static final Method CAPTURE = method("asData");
    private static final Method APPLY = method("applyFrom", ServerAdvancementManager.class, CAPTURE.getReturnType());
    private static final Method REGISTER = method("registerListeners", ServerAdvancementManager.class);
    private static final Codec<Object> ADVANCEMENT_CODEC = advancementCodec();
    private static final Field PROGRESS = field(PlayerAdvancements.class, "progress");
    private static final Field VISIBLE = field(PlayerAdvancements.class, "visible");
    private static final Field CHANGED = field(PlayerAdvancements.class, "progressChanged");
    private static final Field ROOTS = field(PlayerAdvancements.class, "rootsToUpdate");
    private static final Field FIRST_PACKET = field(PlayerAdvancements.class, "isFirstPacket");
    private static final Field SELECTED_TAB = field(PlayerAdvancements.class, "lastSelectedTab");

    private static final Field PLAYER_CODEC = field(PlayerAdvancements.class, "codec");

    private NativeProgression() {
    }

    @SuppressWarnings("unchecked")
    static String nativeSave(ServerPlayer player) {
        try {
            var advancements = player.getAdvancements();
            var codec = (Codec<Object>) PLAYER_CODEC.get(advancements);
            return codec.encodeStart(JsonOps.INSTANCE, CAPTURE.invoke(advancements)).getOrThrow().toString();
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Pinned progression save failed", error);
        }
    }

    static CompoundTag capture(ServerPlayer player) {
        try {
            CompoundTag tag = new CompoundTag();
            tag.store("advancements", ADVANCEMENT_CODEC, NbtOps.INSTANCE, CAPTURE.invoke(player.getAdvancements()));
            var book = player.getRecipeBook().pack();
            var normalized = new ServerRecipeBook.Packed(book.settings(),
                    book.known().stream().sorted(Comparator.comparing(key -> key.identifier())).toList(),
                    book.highlight().stream().sorted(Comparator.comparing(key -> key.identifier())).toList());
            tag.store("recipeBook", ServerRecipeBook.Packed.CODEC, NbtOps.INSTANCE, normalized);
            return tag;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Pinned progression capture failed", error);
        }
    }

    static void restore(ServerPlayer player, CompoundTag snapshot) {
        Object savedAdvancements = snapshot.read("advancements", ADVANCEMENT_CODEC, NbtOps.INSTANCE).orElseThrow();
        var savedRecipes = snapshot.read("recipeBook", ServerRecipeBook.Packed.CODEC, NbtOps.INSTANCE).orElseThrow();
        var recipes = player.level().getServer().getRecipeManager();
        var book = player.getRecipeBook();
        if (savedRecipes.known().stream().anyMatch(key -> recipes.byKey(key).isEmpty())
                || savedRecipes.highlight().stream().anyMatch(key -> recipes.byKey(key).isEmpty())) {
            throw new IllegalArgumentException("Snapshot refers to an unavailable recipe");
        }
        try {
            var advancements = player.getAdvancements();
            var registry = player.level().getServer().getAdvancements();
            advancements.clearTriggers();
            ((Map<?, ?>) PROGRESS.get(advancements)).clear();
            for (Field cache : new Field[] {VISIBLE, CHANGED, ROOTS}) {
                ((Collection<?>) cache.get(advancements)).clear();
            }
            FIRST_PACKET.setBoolean(advancements, true);
            SELECTED_TAB.set(advancements, null);
            // Load progress directly. Awarding criteria again can rerun rewards and generate items.
            APPLY.invoke(advancements, registry, savedAdvancements);
            REGISTER.invoke(advancements, registry);
            for (var key : book.pack().known()) {
                book.remove(key);
            }
            book.loadUntrusted(savedRecipes, key -> recipes.byKey(key).isPresent());
            if (!snapshot.equals(capture(player))) {
                throw new IllegalStateException("Destination could not reproduce persistent progression exactly");
            }
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Pinned progression restore failed", error);
        }
    }

    private static Method method(String name, Class<?>... parameters) {
        try {
            Method method = PlayerAdvancements.class.getDeclaredMethod(name, parameters);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Unsupported native advancement method " + name, error);
        }
    }

    private static Field field(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Unsupported native progression field " + name, error);
        }
    }

    @SuppressWarnings("unchecked")
    private static Codec<Object> advancementCodec() {
        try {
            return (Codec<Object>) field(CAPTURE.getReturnType(), "CODEC").get(null);
        } catch (IllegalAccessException error) {
            throw new IllegalStateException("Unsupported native advancement codec", error);
        }
    }
}
