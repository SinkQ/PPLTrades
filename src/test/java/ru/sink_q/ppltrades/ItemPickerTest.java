package ru.sink_q.ppltrades;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.component.DataComponentInitializers;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.alchemy.Potions;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import ru.sink_q.ppltrades.ItemPickerCatalog.Category;
import ru.sink_q.ppltrades.ItemPickerCatalog.Entry;
import ru.sink_q.ppltrades.ItemPickerLayout.Rect;
import ru.sink_q.ppltrades.price.ItemVariants;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.stream.Stream;

public final class ItemPickerTest {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        TradeCategories.load();
        HolderLookup.Provider vanilla = VanillaRegistries.createWorldLookup();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(vanilla)
                .forEach(DataComponentInitializers.PendingComponents::apply);
        // The data-generator lookup has no bound tags. The fixture needs a keyed, tagged enchantment holder.
        var enchantments = new MappedRegistry<Enchantment>(Registries.ENCHANTMENT, Lifecycle.stable());
        enchantments.register(Enchantments.SHARPNESS,
                vanilla.lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SHARPNESS).value(),
                RegistrationInfo.BUILT_IN);
        enchantments.bindAllTagsToEmpty();
        enchantments.freeze();
        HolderLookup.Provider registries = HolderLookup.Provider.create(Stream.concat(
                vanilla.listRegistries().filter(registry -> !registry.key().equals(Registries.ENCHANTMENT)),
                Stream.of(enchantments)));
        ItemStack book1 = book(registries, 1);
        ItemStack book2 = book(registries, 2);
        catalog(book1, book2);
        history(registries, book1, book2);
        layout();
        System.out.println("ItemPickerTest: OK");
    }

    private static void catalog(ItemStack book1, ItemStack book2) {
        check(Arrays.stream(Category.values()).map(c -> c.id == null ? "all" : c.id).toList().equals(List.of(
                "all", "blocks", "armor-and-tools", "food-and-potions", "books", "dyes-and-plants",
                "mob-drops", "miscellaneous", "valuables")), "Wrong 3 by 3 category order");
        ItemStack chest = new ItemStack(Items.CHEST);
        chest.set(DataComponents.CUSTOM_NAME, Component.literal("Дубовый сундук"));
        ItemStack apple = new ItemStack(Items.APPLE);
        apple.set(DataComponents.CUSTOM_NAME, Component.literal("Яблоко"));
        ItemStack uncategorized = new ItemStack(Items.COMMAND_BLOCK);
        ItemStack mapBundle = new ItemStack(Items.BUNDLE);
        mapBundle.set(DataComponents.BUNDLE_CONTENTS, new BundleContents(List.of(new ItemStackTemplate(Items.FILLED_MAP))));
        List<Entry> catalog = ItemPickerCatalog.entries(List.of(chest, apple, book1, book2, uncategorized,
                new ItemStack(Items.SHULKER_BOX), new ItemStack(Items.DIAMOND), new ItemStack(Items.FILLED_MAP), mapBundle));
        check(catalog.size() == 5, "Excluded items reached the available catalog count");
        check(!ItemPickerCatalog.allowed(mapBundle) && "bundle@map_art".equals(ItemVariants.priceKey(mapBundle)),
                "Map bundles should stay out of the catalogue and keep their direct market key");
        check(TradeCategories.get(new ItemStack(Items.FILLED_MAP)).categoryId().equals("gallery"),
                "Gallery data disappeared from the trade category lookup");
        check(filter(catalog, Category.ALL, "", false, Set.of()).contains(catalog.get(4))
                && Category.ALL.includes(catalog.get(4)) && catalog.get(4).categoryId() == null,
                "All must include uncategorized stacks");
        for (String id : List.of("minecraft:shulker_box", "minecraft:diamond", "minecraft:filled_map")) {
            check(filter(catalog, Category.ALL, id, false, Set.of()).isEmpty(), "Exact lookup revealed " + id);
        }

        check(ItemPickerCatalog.swapLayout("ceyler").equals("сундук"), "Wrong EN to RU mapping");
        check(ItemPickerCatalog.swapLayout("z,kjrj").equals("яблоко"), "Comma key was lost");
        check(ItemPickerCatalog.swapLayout("[].\u0060/").equals("хъюё."), "Missing punctuation or ё keys");
        check(ItemPickerCatalog.swapLayout("хъюё.").equals("[].\u0060/"), "Missing RU to EN punctuation");
        check(ItemPickerCatalog.swapLayout("~{}<>?").equals("ЁХЪБЮ,"), "Shifted keys do not map");
        check(filter(catalog, Category.MISC, "ceyler ср\tdub", false, Set.of()).isEmpty(),
                "An unmatched word was ignored");
        check(filter(catalog, Category.MISC, "ceyler ДУБ", false, Set.of()).equals(List.of(catalog.getFirst())),
                "Literal and swapped words did not match in the same query");
        check(filter(catalog, Category.MISC, "ceyler сруые", true, Set.of("chest"))
                .equals(List.of(catalog.getFirst())), "Both layouts must match with the price filter enabled");
        check(filter(catalog, Category.MISC, "ceyler", true, Set.of("apple")).isEmpty(),
                "No-price chest passed the price filter");
        check(filter(catalog, Category.FOOD, "ceyler", true, Set.of("chest")).isEmpty(),
                "Layout fallback bypassed the category");
        check(filter(catalog, Category.FOOD, "z,kjrj", true, Set.of("apple")).equals(List.of(catalog.get(1))),
                "Apple did not match with comma key and both filters");
        check(filter(catalog, Category.FOOD, "z,kjrj", true, Set.of()).isEmpty(),
                "The same query ignored the updated price snapshot");
        check(filter(catalog, Category.FOOD, "", true, Set.of("apple")).equals(List.of(catalog.get(1))),
                "Clearing the query reset category or price filtering");
        check(filter(catalog, Category.BOOKS, "", false, Set.of()).size() == 2,
                "Book variants did not inherit the base category or became one cell");
        String enchantment = Enchantment.getFullname(
                book2.get(DataComponents.STORED_ENCHANTMENTS).keySet().iterator().next(), 2).getString();
        check(filter(catalog, Category.BOOKS, enchantment, false, Set.of()).equals(List.of(catalog.get(3))),
                "Localized enchantment name and level did not distinguish variants");

        List<Entry> full = ItemPickerCatalog.entries(BuiltInRegistries.ITEM.stream().map(ItemStack::new).toList());
        ItemPickerCatalog.CategoryIcons icons = new ItemPickerCatalog.CategoryIcons();
        var examples = icons.get(full, new Random(42));
        for (Category category : Category.values()) {
            List<Entry> candidates = filter(full, category, "", false, Set.of());
            List<ItemStack> sample = examples.get(category);
            check(sample.size() == Math.min(3, candidates.size()), "Wrong icon count for " + category);
            var ids = new HashSet<>();
            for (ItemStack stack : sample) {
                check(ItemPickerCatalog.allowed(stack) && candidates.stream().anyMatch(e -> e.stack() == stack),
                        "Wrong icon membership for " + category);
                check(ids.add(BuiltInRegistries.ITEM.getKey(stack.getItem())), "Repeated base ID for " + category);
            }
        }
        check(icons.get(List.of(), new Random(68)) == examples, "First icon selection did not stay cached");
        var nextSession = new ItemPickerCatalog.CategoryIcons().get(full, new Random(68));
        check(!nextSession.get(Category.ALL).equals(examples.get(Category.ALL)), "New session reused the old sample");
        var small = new ItemPickerCatalog.CategoryIcons().get(catalog, new Random(42));
        check(small.get(Category.BOOKS).size() == 1 && small.get(Category.BLOCKS).isEmpty(),
                "Sparse categories must only show available unique base IDs");
    }

    private static List<Entry> filter(List<Entry> entries, Category category, String query,
                                      boolean pricedOnly, Set<String> prices) {
        return ItemPickerCatalog.filter(entries, category, query, pricedOnly, prices);
    }

    private static void history(HolderLookup.Provider registries, ItemStack book1, ItemStack book2) throws Exception {
        Path directory = Files.createTempDirectory("ppltrades-picker-test-");
        Path path = directory.resolve("recent.json");
        try {
            ItemPickerHistory history = new ItemPickerHistory(path);
            check(history.items(null).isEmpty() && history.items(registries).isEmpty(), "Missing file is not empty");
            ItemStack potion = new ItemStack(Items.POTION);
            potion.set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.SWIFTNESS));
            ItemStack longPotion = new ItemStack(Items.POTION);
            longPotion.set(DataComponents.POTION_CONTENTS, new PotionContents(Potions.LONG_SWIFTNESS));
            var first = List.of(new ItemStack(Items.OAK_LOG), new ItemStack(Items.APPLE), book1, book2,
                    potion, longPotion, new ItemStack(Items.CHEST), new ItemStack(Items.STONE),
                    new ItemStack(Items.REDSTONE_BLOCK), new ItemStack(Items.BOOK), new ItemStack(Items.CARROT));
            for (ItemStack stack : first) {
                history.record(stack, registries);
            }
            checkHistory(first.subList(1, 11).reversed(), history.items(registries), "Eleventh item did not evict last");
            history.record(new ItemStack(Items.APPLE, 32), registries);
            List<ItemStack> expected = new ArrayList<>(first.subList(2, 11).reversed());
            expected.addFirst(first.get(1));
            checkHistory(expected, new ItemPickerHistory(path).items(registries),
                    "Restart lost order, components, promotion or count normalization");
            history.record(new ItemStack(Items.DIAMOND), registries);
            checkHistory(expected, history.items(registries), "Excluded item reached live history");

            var ops = RegistryOps.create(JsonOps.INSTANCE, registries);
            JsonArray json = new JsonArray();
            json.add(new JsonPrimitive("not a stack"));
            json.add(ItemStack.CODEC.encodeStart(ops, book1).getOrThrow());
            json.add(JsonParser.parseString("{\"id\":\"missing_mod:missing_item\"}"));
            json.add(ItemStack.CODEC.encodeStart(ops, new ItemStack(Items.SHULKER_BOX)).getOrThrow());
            json.add(ItemStack.CODEC.encodeStart(ops, new ItemStack(Items.FILLED_MAP)).getOrThrow());
            json.add(ItemStack.CODEC.encodeStart(ops, book1.copyWithCount(3)).getOrThrow());
            json.add(ItemStack.CODEC.encodeStart(ops, book2).getOrThrow());
            json.add(ItemStack.CODEC.encodeStart(ops, longPotion).getOrThrow());
            Files.writeString(path, json.toString());
            ItemPickerHistory delayed = new ItemPickerHistory(path);
            check(delayed.items(null).isEmpty(), "History decoded before registries were available");
            checkHistory(List.of(book1, book2, longPotion), delayed.items(registries),
                    "Bad entries, duplicates, or uncategorized potion were handled incorrectly");
            Files.writeString(path, "[{");
            check(new ItemPickerHistory(path).items(registries).isEmpty(), "Broken JSON did not open empty");
            ItemPickerHistory unwritable = new ItemPickerHistory(directory);
            check(unwritable.items(registries).isEmpty(), "Unreadable history did not open empty");
            unwritable.record(book1, registries);
            checkHistory(List.of(book1), unwritable.items(registries), "Save failure broke the in-memory history");
        } finally {
            Files.deleteIfExists(path);
            Files.deleteIfExists(directory);
        }
    }

    private static ItemStack book(HolderLookup.Provider registries, int level) {
        ItemStack book = new ItemStack(Items.ENCHANTED_BOOK);
        var enchantment = registries.lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SHARPNESS);
        var enchantments = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        enchantments.set(enchantment, level);
        book.set(DataComponents.STORED_ENCHANTMENTS, enchantments.toImmutable());
        return book;
    }

    private static void checkHistory(List<ItemStack> expected, List<ItemStack> actual, String message) {
        check(expected.size() == actual.size(), message + " (size " + actual.size() + ")");
        for (int i = 0; i < expected.size(); i++) {
            check(ItemStack.isSameItemSameComponents(expected.get(i), actual.get(i)) && actual.get(i).getCount() == 1,
                    message + " (index " + i + ")");
        }
    }

    private static void layout() {
        ItemPickerLayout wide = ItemPickerLayout.forScreen(760, 430, 9);
        ItemPickerLayout narrow = ItemPickerLayout.forScreen(198, 280, 9);
        ItemPickerLayout shortScreen = ItemPickerLayout.forScreen(320, 130, 9);
        check(wide.panel().width() == 560 && wide.panel().height() == 286, "Incorrect desktop panel maximum");
        check(wide.bodyTop() - wide.panel().y() == TradeScreenTheme.HEADER_HEIGHT
                && wide.close().height() == TradeScreenTheme.CONTROL_HEIGHT, "Settings header dimensions drifted");
        check(!wide.stacked() && narrow.stacked() && !narrow.compact(), "Wrong position of fixed controls");
        check(shortScreen.compact() && shortScreen.results().height() >= ItemPickerLayout.CELL,
                "Short screen must offer the category overlay and keep space for results");
        for (ItemPickerLayout layout : List.of(wide, narrow, shortScreen)) {
            check(layout.categories().size() == 9, "Category grid does not have nine buttons");
            Rect first = layout.categories().getFirst();
            for (int i = 0; i < 9; i++) {
                Rect cell = layout.categories().get(i);
                check(cell.width() == first.width() && cell.height() == first.height(), "Category buttons differ in size");
                check(layout.panel().contains(cell.x(), cell.y())
                        && layout.panel().contains(cell.right() - 1, cell.bottom() - 1), "Category button is clipped");
                check(cell.x() == layout.categories().get(i % 3).x()
                        && cell.y() == layout.categories().get(i - i % 3).y(), "Category order is not a 3 by 3 grid");
                if (!layout.compact()) {
                    check(!layout.results().contains(cell.x(), cell.y()), "Fixed control is in the scroll viewport");
                }
            }
            Rect barrels = layout.myBarrels(80, layout.close().right() + 8 + 50);
            check(barrels.y() + barrels.height() <= layout.bodyTop() && barrels.x() >= layout.close().right()
                    && barrels.right() <= layout.panel().right(), "My barrels button left the header or covers Close");
            check(layout.myBarrels(80, layout.panel().right()).width() == TradeScreenTheme.CONTROL_HEIGHT,
                    "My barrels button should shrink to an icon when the label does not fit");
            check(!layout.results().contains(layout.search().x(), layout.search().y()), "Search scrolls with results");
            check(!layout.results().contains(layout.price().x(), layout.price().y()), "Price filter scrolls with results");
        }

        var start = wide.positionResults(10, 300, 9, 17, 0);
        var resized = narrow.positionResults(10, 300, 9, 17, 0);
        check(start.history().columns() == 10 && resized.history().columns() == 5,
                "Ten recents should fit as one row or two rows of five");
        check(start.items().columns() > resized.items().columns(), "Item column count ignored window width");
        var twoRows = wide.positionResults(10, 300, 9, 17, 40);
        check(twoRows.historyTitleY() == start.historyTitleY() - 40
                && twoRows.history().y() == start.history().y() - 40
                && twoRows.categoryTitleY() == start.categoryTitleY() - 40
                && twoRows.items().y() == start.items().y() - 40, "Right column sections do not scroll together");
        check(start.clip().equals(twoRows.clip()), "Viewport moved with scroll");
        var partial = wide.positionResults(10, 300, 9, 17, start.history().y() - start.clip().y() + 5);
        Rect recent = partial.history().cell(0);
        int clipTop = partial.clip().y();
        check(partial.history().hit(partial.clip(), recent.x(), clipTop - 1) == -1
                && partial.history().hit(partial.clip(), recent.x(), clipTop) == 0,
                "Partly clipped history grabbed input above the viewport or lost its visible portion");
        check(partial.history().hit(partial.clip(), recent.right(), clipTop) == -1, "Cell gap should not be clickable");
        Rect result = start.items().cell(0);
        check(start.items().hit(start.clip(), result.x(), result.y()) == 0
                && start.items().hit(start.clip(), result.x(), start.clip().bottom()) == -1
                && start.items().hit(start.clip(), start.track().x(), result.y()) == -1,
                "Result hit testing includes clipped space or the scrollbar");
        var end = narrow.positionResults(0, 1, 9, 17, Integer.MAX_VALUE);
        check(end.scroll() == end.maxScroll() && end.items().cell(0).bottom() <= end.clip().bottom(),
                "Resized viewport did not clamp scroll");

        for (int width : List.of(198, 320, 455, 760)) {
            verifyFullResultRow(width);
        }
    }

    private static void verifyFullResultRow(int width) {
        ItemPickerLayout layout = ItemPickerLayout.forScreen(width, 400, 9);
        var position = layout.positionResults(0, 300, 9, 17, 0);
        var grid = position.items();
        Rect first = grid.cell(0);
        Rect last = grid.cell(grid.columns() - 1);
        check(first.x() == position.textX() && last.right() == position.textX() + layout.contentWidth(),
                "Full row must line up with both heading edges at width " + width);
        for (int column = 0; column < grid.columns(); column++) {
            Rect cell = grid.cell(column);
            check(cell.width() >= ItemPickerLayout.CELL && Math.abs(cell.width() - first.width()) <= 1,
                    "Extra row width must be evenly distributed at width " + width);
            check(grid.hit(position.clip(), cell.x(), cell.y()) == column
                    && grid.hit(position.clip(), cell.right() - 0.5, cell.y()) == column
                    && grid.hit(position.clip(), cell.right(), cell.y()) == -1,
                    "Wider slots must be clickable over their full width, excluding gaps");
        }
        var partial = layout.positionResults(0, grid.columns() + 1, 9, 17, 0);
        Rect secondRow = partial.items().cell(grid.columns());
        check(secondRow.x() == first.x() && secondRow.width() == first.width()
                && partial.items().hit(partial.clip(), grid.cell(1).x(), secondRow.y()) == -1,
                "The incomplete last row must keep the same columns without adding clickable slots");
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
