package com.maticcm.failguard.paper;

import static com.maticcm.failguard.paper.PaperCheckpointCapture.field;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.method;
import static com.maticcm.failguard.paper.PaperCheckpointCapture.resolve;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

final class PaperProgressionCapture {
    record Progression(Object nbt, String nativeSave) { }
    private record Recipe(Object key, Comparable<Object> identifier) { }

    private final Object nbtOps;
    private final Constructor<?> newCompound;
    private final Method store;
    private final Method getAdvancements;
    private final Method advancementData;
    private final Field playerCodec;
    private final Object advancementCodec;
    private final Object recipeCodec;
    private final Object jsonOps;
    private final Method encode;
    private final Method getOrThrow;
    private final Method recipeBook;
    private final Method pack;
    private final Method settings;
    private final Method known;
    private final Method highlight;
    private final Method identifier;
    private final Constructor<?> newPackedRecipes;

    PaperProgressionCapture(ClassLoader server, Class<?> player, Object nbtOps, Constructor<?> newCompound,
                            Method store) throws ReflectiveOperationException {
        this.nbtOps = nbtOps;
        this.newCompound = newCompound;
        this.store = store;
        var advancements = resolve(server, "net.minecraft.server.PlayerAdvancements");
        var data = resolve(server, "net.minecraft.server.PlayerAdvancements$Data");
        var codec = resolve(server, "com.mojang.serialization.Codec");
        var dataResult = resolve(server, "com.mojang.serialization.DataResult");
        var jsonOpsType = resolve(server, "com.mojang.serialization.JsonOps");
        var recipeBookType = resolve(server, "net.minecraft.stats.ServerRecipeBook");
        var packed = resolve(server, "net.minecraft.stats.ServerRecipeBook$Packed");
        var recipeSettings = resolve(server, "net.minecraft.stats.RecipeBookSettings");
        getAdvancements = method(player, "getAdvancements", advancements);
        advancementData = advancements.getDeclaredMethod("asData");
        if (advancementData.getReturnType() != data || !advancementData.trySetAccessible()) {
            throw new NoSuchMethodException("Pinned advancement data is unavailable");
        }
        playerCodec = advancements.getDeclaredField("codec");
        var savedCodec = field(data, "CODEC", codec);
        if (playerCodec.getType() != codec || !playerCodec.trySetAccessible() || !savedCodec.trySetAccessible()) {
            throw new NoSuchFieldException("Pinned advancement codecs are unavailable");
        }
        advancementCodec = savedCodec.get(null);
        recipeCodec = field(packed, "CODEC", codec).get(null);
        jsonOps = field(jsonOpsType, "INSTANCE", jsonOpsType).get(null);
        encode = method(codec, "encodeStart", dataResult, resolve(server, "com.mojang.serialization.DynamicOps"),
                Object.class);
        getOrThrow = method(dataResult, "getOrThrow", Object.class);
        recipeBook = method(player, "getRecipeBook", recipeBookType);
        pack = method(recipeBookType, "pack", packed);
        settings = method(packed, "settings", recipeSettings);
        known = method(packed, "known", List.class);
        highlight = method(packed, "highlight", List.class);
        identifier = method(resolve(server, "net.minecraft.resources.ResourceKey"), "identifier",
                resolve(server, "net.minecraft.resources.Identifier"));
        newPackedRecipes = packed.getConstructor(recipeSettings, List.class, List.class);
    }

    Progression capture(Object player) throws ReflectiveOperationException {
        var advancementState = getAdvancements.invoke(player);
        var data = advancementData.invoke(advancementState);
        var recipeState = pack.invoke(recipeBook.invoke(player));
        var recipes = newPackedRecipes.newInstance(settings.invoke(recipeState),
                sortedRecipes((List<?>) known.invoke(recipeState)), sortedRecipes((List<?>) highlight.invoke(recipeState)));
        var tag = newCompound.newInstance();
        store.invoke(tag, "advancements", advancementCodec, nbtOps, data);
        store.invoke(tag, "recipeBook", recipeCodec, nbtOps, recipes);
        var nativeSave = getOrThrow.invoke(encode.invoke(playerCodec.get(advancementState), jsonOps, data));
        return new Progression(tag, nativeSave.toString());
    }

    @SuppressWarnings("unchecked")
    private List<?> sortedRecipes(List<?> keys) throws ReflectiveOperationException {
        var recipes = new ArrayList<Recipe>(keys.size());
        for (var key : keys) {
            recipes.add(new Recipe(key, (Comparable<Object>) identifier.invoke(key)));
        }
        recipes.sort(Comparator.comparing(Recipe::identifier));
        return recipes.stream().map(Recipe::key).toList();
    }
}
