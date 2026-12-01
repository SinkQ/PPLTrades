package ru.sink_q.ppltrades;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import net.minecraft.core.HolderLookup;
import net.minecraft.resources.RegistryOps;
import net.minecraft.world.item.ItemStack;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

final class ItemPickerHistory {
    static final int LIMIT = 10;
    private static final Gson GSON = new Gson();

    private final Path path;
    private HolderLookup.Provider registries;
    private List<ItemStack> items = List.of();

    ItemPickerHistory(Path path) {
        this.path = path;
    }

    List<ItemStack> items(HolderLookup.Provider context) {
        if (context != registries) {
            items = context == null ? List.of() : read(RegistryOps.create(JsonOps.INSTANCE, context));
            registries = context;
        }
        return items;
    }

    void record(ItemStack stack, HolderLookup.Provider context) {
        if (!ItemPickerCatalog.allowed(stack)) {
            return;
        }
        List<ItemStack> next = new ArrayList<>(items(context));
        next.removeIf(other -> ItemStack.isSameItemSameComponents(other, stack));
        next.addFirst(stack.copyWithCount(1));
        items = List.copyOf(next.subList(0, Math.min(LIMIT, next.size())));
        if (context != null) {
            write(RegistryOps.create(JsonOps.INSTANCE, context));
        }
    }

    private List<ItemStack> read(RegistryOps<JsonElement> ops) {
        try {
            String json = PrivateJsonFiles.readIfExists(path, PrivateJsonFiles.CONFIG_MAX_BYTES);
            if (json == null) {
                return List.of();
            }
            JsonElement root = JsonParser.parseString(json);
            if (!root.isJsonArray()) {
                return List.of();
            }
            List<ItemStack> restored = new ArrayList<>();
            for (JsonElement element : root.getAsJsonArray()) {
                decode(ops, element, restored);
                if (restored.size() == LIMIT) {
                    break;
                }
            }
            return List.copyOf(restored);
        } catch (IOException | RuntimeException failure) {
            Ppltrades.LOGGER.warn("Не удалось прочитать недавние предметы PPLTrades");
            return List.of();
        }
    }

    private static void decode(RegistryOps<JsonElement> ops, JsonElement element, List<ItemStack> restored) {
        try {
            ItemStack stack = ItemStack.CODEC.parse(ops, element).result().orElse(ItemStack.EMPTY);
            if (ItemPickerCatalog.allowed(stack)
                    && restored.stream().noneMatch(other -> ItemStack.isSameItemSameComponents(other, stack))) {
                restored.add(stack.copyWithCount(1));
            }
        } catch (RuntimeException ignored) {
            // One invalid stack must not discard its neighbors.
        }
    }

    private void write(RegistryOps<JsonElement> ops) {
        try {
            JsonArray json = new JsonArray();
            for (ItemStack stack : items) {
                json.add(ItemStack.CODEC.encodeStart(ops, stack).getOrThrow());
            }
            PrivateJsonFiles.write(path, PrivateJsonFiles.CONFIG_MAX_BYTES, writer -> GSON.toJson(json, writer));
        } catch (IOException | RuntimeException failure) {
            Ppltrades.LOGGER.warn("Не удалось сохранить недавние предметы PPLTrades");
        }
    }
}
