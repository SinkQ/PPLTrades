package ru.sink_q.ppltrades.compat.litematica;

import fi.dy.masa.litematica.materials.MaterialListBase;
import fi.dy.masa.litematica.materials.MaterialListUtils;
import io.github.naari3.rawmats.materials.CraftTree;
import net.minecraft.client.Minecraft;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.display.RecipeDisplayEntry;
import net.minecraft.world.item.crafting.display.ShapedCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.ShapelessCraftingRecipeDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplay;
import net.minecraft.world.item.crafting.display.SlotDisplayContext;
import net.minecraft.world.item.crafting.display.StonecutterRecipeDisplay;
import ru.sink_q.ppltrades.mixin.litematica.RawCraftTreeAccessor;
import ru.sink_q.ppltrades.price.ItemVariants;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Capture the recipe book, material counts and inventory on the game thread. */
final class RawPurchaseModel {
    // Limit alternative trees and background listing traffic for large schematics.
    private static final int MAX_RECIPE_NODES = 128;
    private static final int MAX_DEPTH = 7;
    private static final int MAX_RECIPES_PER_ITEM = 24;
    private static final int MAX_TAG_MEMBERS = 24;
    private static final List<Family> FAMILIES = List.of(
            new Family("redstone", "redstone_block"), new Family("iron_ingot", "iron_block"),
            new Family("gold_ingot", "gold_block"), new Family("copper_ingot", "copper_block"),
            new Family("coal", "coal_block"), new Family("slime_ball", "slime_block"),
            new Family("diamond", "diamond_block"), new Family("emerald", "emerald_block"),
            new Family("lapis_lazuli", "lapis_block"),
            new Family("dried_kelp", "dried_kelp_block"), new Family("netherite_ingot", "netherite_block"),
            new Family("wheat", "hay_block"));

    private record Family(String item, String block) {}
    record Unit(String item, int factor) {}
    private record DisplayRecipe(int yield, List<List<String>> slots) {}
    private record Visit(String key, int depth) {}

    record Input(Map<String, Long> demand, Map<String, Long> inventory, List<CraftPurchasePlanner.Recipe> recipes,
                 Map<String, Unit> units, Map<String, String> names, List<String> marketKeys, boolean limited) {
        Unit unit(String key) {
            return units.getOrDefault(key, new Unit(key, 1));
        }
    }

    record SourceState(Object entries, int multiplier, Set<String> ignored, Map<String, Long> inventory) {
        boolean matches(SourceState now) {
            return now != null && entries == now.entries && multiplier == now.multiplier
                    && ignored.equals(now.ignored) && inventory.equals(now.inventory);
        }
    }

    private RawPurchaseModel() {}

    private static MaterialListBase source(CraftTree tree) {
        return tree instanceof RawCraftTreeAccessor accessor ? accessor.ppltrades$source() : null;
    }

    static SourceState state(Minecraft mc, CraftTree tree) {
        var source = source(tree);
        if (source == null || mc.player == null) {
            return null;
        }
        return new SourceState(source.getMaterialsAll(), tree.getMultiplier(),
                tree.getIgnored().stream().map(mat -> mat.id()).collect(java.util.stream.Collectors.toUnmodifiableSet()),
                carried(mc));
    }

    static Input capture(Minecraft mc, CraftTree tree) {
        if (mc.level == null || mc.player == null) {
            return null;
        }
        var source = source(tree);
        if (source == null || source.getMaterialsAll().isEmpty()) {
            return null;
        }
        var demand = new LinkedHashMap<String, Long>();
        var inventory = carried(mc);
        var names = new HashMap<String, String>();
        var ignored = tree.getIgnored();
        for (var entry : source.getMaterialsAll()) {
            var stack = entry.getStack();
            if (stack.isEmpty() || ignored.stream().anyMatch(mat -> mat.contains(stack.getItem()))) {
                continue;
            }
            long count = MaterialQuote.needed(entry.getCountTotal(), entry.getCountMissing(), 0, tree.getMultiplier());
            if (count > 0) {
                String key = key(stack);
                demand.merge(key, count, RawPurchaseModel::add);
                names.putIfAbsent(key, stack.getHoverName().getString());
            }
        }
        if (demand.entrySet().stream().allMatch(e -> inventory.getOrDefault(e.getKey(), 0L) >= e.getValue())) {
            return new Input(Map.copyOf(demand), inventory, List.of(), Map.of(), Map.copyOf(names), List.of(), false);
        }
        var book = readBook(mc, names);
        var units = new HashMap<String, Unit>();
        var blocks = new HashMap<String, String>();
        for (Family family : FAMILIES) {
            // Only pool items when both exact conversions were published in the client's recipe book.
            if (hasConversion(book, family.item(), 9, family.block(), 1)
                    && hasConversion(book, family.block(), 1, family.item(), 9)) {
                units.put(family.block(), new Unit(family.item(), 9));
                blocks.put(family.item(), family.block());
            }
        }
        var normalizedDemand = convert(demand, units);
        var normalizedInventory = convert(inventory, units);
        var market = new LinkedHashSet<String>();
        var recipes = new LinkedHashSet<CraftPurchasePlanner.Recipe>();
        var queue = new ArrayDeque<Visit>();
        normalizedDemand.keySet().forEach(k -> queue.add(new Visit(k, 0)));
        var visited = new HashSet<String>();
        boolean limited = false;
        while (!queue.isEmpty()) {
            Visit visit = queue.removeFirst();
            String output = visit.key();
            if (!visited.add(output)) {
                continue;
            }
            if (output.indexOf(':') < 0) {
                market.add(output);
                if (blocks.containsKey(output)) {
                    market.add(blocks.get(output));
                }
            }
            if (visit.depth() >= MAX_DEPTH || visited.size() > MAX_RECIPE_NODES) {
                limited |= book.containsKey(output);
                continue;
            }
            int accepted = 0;
            var outputKeys = blocks.containsKey(output) ? List.of(output, blocks.get(output)) : List.of(output);
            for (String outputKey : outputKeys) {
                int factor = units.containsKey(outputKey) ? units.get(outputKey).factor() : 1;
                for (DisplayRecipe rule : book.getOrDefault(outputKey, List.of())) {
                    var generated = variants(rule, inventory);
                    limited |= generated.limited();
                    for (Map<String, Integer> candidate : generated.parts()) {
                        Map<String, Integer> ingredients = new LinkedHashMap<>();
                        candidate.forEach((item, amount) -> {
                            Unit unit = units.getOrDefault(item, new Unit(item, 1));
                            ingredients.merge(unit.item(), amount * unit.factor(), Integer::sum);
                        });
                        if (ingredients.containsKey(output)) {
                            continue; // reversible family recipes are represented by the pooled balance
                        }
                        if (accepted >= MAX_RECIPES_PER_ITEM) {
                            limited = true;
                            break;
                        }
                        if (recipes.add(new CraftPurchasePlanner.Recipe(output, rule.yield() * factor, ingredients))) {
                            accepted++;
                            ingredients.keySet().forEach(k -> queue.addLast(new Visit(k, visit.depth() + 1)));
                        }
                    }
                }
            }
        }
        return new Input(Collections.unmodifiableMap(normalizedDemand), Map.copyOf(normalizedInventory),
                List.copyOf(recipes), Map.copyOf(units), Map.copyOf(names), List.copyOf(market), limited);
    }

    private static Map<String, List<DisplayRecipe>> readBook(Minecraft mc, Map<String, String> names) {
        var ctx = SlotDisplayContext.fromLevel(mc.level);
        var book = new HashMap<String, List<DisplayRecipe>>();
        for (var collection : mc.player.getRecipeBook().getCollections()) {
            for (RecipeDisplayEntry recipe : collection.getRecipes()) {
                List<SlotDisplay> slots = switch (recipe.display()) {
                    case ShapedCraftingRecipeDisplay shaped -> shaped.ingredients();
                    case ShapelessCraftingRecipeDisplay shapeless -> shapeless.ingredients();
                    case StonecutterRecipeDisplay cut -> List.of(cut.input());
                    default -> List.of(); // no free fuel, dynamic/component-dependent outputs or smithing
                };
                if (slots.isEmpty() || slots.size() > 9) {
                    continue;
                }
                List<ItemStack> results = recipe.resultItems(ctx);
                if (results.size() != 1 || results.getFirst().isEmpty()) {
                    continue;
                }
                ItemStack output = results.getFirst();
                String outputKey = key(output);
                if (outputKey.indexOf('@') >= 0) {
                    continue;
                }
                var inputs = new ArrayList<List<String>>();
                boolean valid = true;
                for (SlotDisplay slot : slots) {
                    if (slot instanceof SlotDisplay.Empty) {
                        continue;
                    }
                    if (!simple(slot)) {
                        valid = false;
                        break;
                    }
                    var members = new LinkedHashSet<String>();
                    for (ItemStack item : slot.resolveForStacks(ctx)) {
                        if (!item.isEmpty() && item.getCount() == 1 && key(item).indexOf('@') < 0) {
                            String itemKey = key(item);
                            if (members.add(itemKey)) {
                                names.putIfAbsent(itemKey, item.getHoverName().getString());
                            }
                        }
                    }
                    if (members.isEmpty()) {
                        valid = false;
                        break;
                    }
                    inputs.add(List.copyOf(members));
                }
                if (valid && !inputs.isEmpty()) {
                    names.putIfAbsent(outputKey, output.getHoverName().getString());
                    var list = book.computeIfAbsent(outputKey, k -> new ArrayList<>());
                    var display = new DisplayRecipe(output.getCount(), List.copyOf(inputs));
                    if (!list.contains(display)) {
                        list.add(display);
                    }
                }
            }
        }
        return book;
    }

    private static boolean hasConversion(Map<String, List<DisplayRecipe>> book, String output, int count,
                                         String ingredient, int slots) {
        return book.getOrDefault(output, List.of()).stream().anyMatch(r -> r.yield() == count
                && r.slots().size() == slots && r.slots().stream().allMatch(s -> s.equals(List.of(ingredient))));
    }

    private static boolean simple(SlotDisplay slot) {
        return switch (slot) {
            case SlotDisplay.ItemSlotDisplay item -> true;
            case SlotDisplay.ItemStackSlotDisplay item -> true;
            case SlotDisplay.TagSlotDisplay tag -> true;
            case SlotDisplay.Composite alternatives -> alternatives.contents().stream().allMatch(RawPurchaseModel::simple);
            default -> false;
        };
    }

    private record Variants(List<Map<String, Integer>> parts, boolean limited) {}

    private static Variants variants(DisplayRecipe recipe, Map<String, Long> inventory) {
        var groups = new LinkedHashMap<List<String>, Integer>();
        recipe.slots().forEach(slot -> groups.merge(slot, 1, Integer::sum));
        List<Map<String, Integer>> candidates = List.of(Map.of());
        boolean limited = false;
        for (var group : groups.entrySet()) {
            var options = new ArrayList<>(group.getKey());
            options.sort(Comparator.<String>comparingLong(k -> inventory.getOrDefault(k, 0L)).reversed()
                    .thenComparingDouble(k -> {
                        Double price = MaterialMarket.quote(k, 1).unitPrice();
                        return price == null ? Double.POSITIVE_INFINITY : price;
                    }).thenComparing(Comparator.naturalOrder()));
            int cap = Math.min(MAX_TAG_MEMBERS, options.size());
            var next = new ArrayList<Map<String, Integer>>();
            var choices = new ArrayList<Map<String, Integer>>();
            var combined = new LinkedHashMap<String, Integer>();
            int remaining = group.getValue();
            for (int i = 0; i < cap && remaining > 0; i++) {
                String item = options.get(i);
                int available = (int) Math.min(remaining, inventory.getOrDefault(item, 0L));
                if (available != 0) {
                    combined.put(item, available);
                    remaining -= available;
                }
            }
            if (combined.size() > 1) {
                combined.merge(options.getFirst(), remaining, Integer::sum);
                choices.add(combined);
            }
            for (int i = 0; i < cap; i++) {
                choices.add(Map.of(options.get(i), group.getValue()));
            }
            limited |= (long) candidates.size() * choices.size() > MAX_RECIPES_PER_ITEM || cap < options.size();
            for (var choice : choices) {
                for (var prior : candidates) {
                    var parts = new LinkedHashMap<>(prior);
                    choice.forEach((item, count) -> parts.merge(item, count, Integer::sum));
                    next.add(parts);
                    if (next.size() >= MAX_RECIPES_PER_ITEM) {
                        break;
                    }
                }
                if (next.size() >= MAX_RECIPES_PER_ITEM) {
                    break;
                }
            }
            candidates = next;
        }
        return new Variants(candidates, limited);
    }

    private static Map<String, Long> convert(Map<String, Long> values, Map<String, Unit> units) {
        var out = new LinkedHashMap<String, Long>();
        values.forEach((key, n) -> {
            Unit unit = units.getOrDefault(key, new Unit(key, 1));
            out.merge(unit.item(), Math.min(n, Long.MAX_VALUE / unit.factor()) * unit.factor(), RawPurchaseModel::add);
        });
        return out;
    }

    private static long add(long a, long b) {
        return a + Math.min(Long.MAX_VALUE - a, b);
    }

    private static Map<String, Long> carried(Minecraft mc) {
        var inventory = new HashMap<String, Long>();
        MaterialListUtils.getInventoryItemCounts(mc.player.getInventory()).object2IntEntrySet().forEach(e -> {
            if (e.getIntValue() > 0) {
                inventory.merge(key(e.getKey().getStack()), (long) e.getIntValue(), RawPurchaseModel::add);
            }
        });
        return Map.copyOf(inventory);
    }

    private static String key(ItemStack stack) {
        String key = ItemVariants.priceKey(stack);
        return key == null ? net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(stack.getItem()).toString() : key;
    }
}
