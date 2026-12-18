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
import java.util.LinkedHashMap;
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
        favoritesConfig();
        history(registries, book1, book2);
        layout();
        gallery();
        galleryLayout();
        System.out.println("ItemPickerTest: OK");
    }

    private static String png(int width, int height, int rgb) throws Exception {
        var image = new java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB);
        for (int i = 0; i < width * height; i++) {
            image.setRGB(i % width, i / width, rgb);
        }
        var out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", out);
        return java.util.Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static com.google.gson.JsonObject lot(String image, double price, int x, String... sign) {
        var lot = new com.google.gson.JsonObject();
        lot.addProperty("mapPreview", image);
        lot.addProperty("price", price);
        lot.addProperty("count", 1);
        lot.addProperty("x", x);
        lot.addProperty("y", 64);
        lot.addProperty("z", -5);
        lot.addProperty("world", "pepeland");
        lot.addProperty("dimension", "minecraft:overworld");
        JsonArray lines = new JsonArray();
        for (String line : sign) {
            lines.add(line);
        }
        JsonArray signs = new JsonArray();
        signs.add(lines);
        lot.add("signs", signs);
        return lot;
    }

    private static com.google.gson.JsonObject mapSetLot(String image, double price, int x,
                                                         String kind, int count, String... sign) {
        var lot = lot(image, price, x, sign);
        var mapSet = new com.google.gson.JsonObject();
        mapSet.addProperty("kind", kind);
        mapSet.addProperty("count", count);
        lot.add("mapSet", mapSet);
        return lot;
    }

    private static void gallery() throws Exception {
        String red = png(128, 128, 0xFF0000);
        String blue = png(128, 128, 0x0000FF);
        String green = png(64, 64, 0x00FF00);
        check(ItemPickerGallery.validPreview(red) && red.startsWith("iVBORw0KGgo"), "Generated PNG is not accepted");
        check(!ItemPickerGallery.validPreview(null) && !ItemPickerGallery.validPreview("R0lGODlh")
                && !ItemPickerGallery.validPreview("iVBORw0KGgo<script>")
                && !ItemPickerGallery.validPreview("iVBORw0KGgo" + "A".repeat(ItemPickerGallery.MAX_PREVIEW_CHARS)),
                "Invalid, foreign or oversized previews must be rejected");
        check(ItemPickerGallery.png(red) != null && ItemPickerGallery.png(green) != null,
                "Map-sized PNGs must decode");
        byte[] huge = java.util.Base64.getDecoder().decode(red);
        huge[16] = 0; huge[17] = 0; huge[18] = 0x10; huge[19] = 0; // 4096 px wide header
        check(!ItemPickerGallery.pngHeaderOk(huge)
                && ItemPickerGallery.png(java.util.Base64.getEncoder().encodeToString(huge)) == null,
                "A PNG header promising a huge image must be rejected before decoding");
        check(ItemPickerGallery.png(png(129, 1, 0)) == null, "Wider than a map must be rejected");
        check(!ItemPickerGallery.pngHeaderOk(new byte[10]), "Short data is not a PNG");

        check("Steve_01".equals(ru.sink_q.ppltrades.sign.SignNicks.seller("  [Steve_01] ")), "Nick in brackets not found");
        check(ru.sink_q.ppltrades.sign.SignNicks.seller("2 алм") == null && ru.sink_q.ppltrades.sign.SignNicks.seller("100 алм") == null && ru.sink_q.ppltrades.sign.SignNicks.seller("ab") == null
                && ru.sink_q.ppltrades.sign.SignNicks.seller("Арт за 5") == null && ru.sink_q.ppltrades.sign.SignNicks.seller("a".repeat(17)) == null,
                "Price or short lines are not nicks");
        check("snrGID & GIDCORP".equals(ru.sink_q.ppltrades.sign.SignNicks.seller("snrGID & GIDCORP"))
                && "A_1 & B_2".equals(ru.sink_q.ppltrades.sign.SignNicks.seller("A_1/B_2")) && ru.sink_q.ppltrades.sign.SignNicks.seller("5 / 10") == null,
                "Co-owned sign must give both nicks");

        var json = new com.google.gson.JsonObject();
        JsonArray listings = new JsonArray();
        listings.add(lot(red, 12, 1, "  Закат  ", "12 алм", "", "Painter_1"));
        listings.add(lot(red, 8, 2, "Закат над морем", "8 алм", "Seller2", "-"));
        listings.add(lot(blue, 5, 3, "", "5 алм"));
        listings.add(lot(green, 30, 4, "Лес"));
        listings.add(mapSetLot(red, 18, 7, "bundle", 12, "Закат", "18 алм", "BundleSeller"));
        listings.add(mapSetLot(red, 11, 8, "bundle", 12, "Закат", "11 алм", "CheapestBundle"));
        listings.add(mapSetLot(red, 17, 9, "shulker", 27, "Закат", "17 алм", "ShulkerSeller"));
        listings.add(lot("not-a-png", 1, 5, "Битый"));
        var noCoords = lot(blue, 1, 6, "Без координат");
        noCoords.remove("x");
        listings.add(noCoords);
        listings.add(lot(blue, -3, 7, "Отрицательная цена"));
        var invalidSet = mapSetLot(red, 4, 10, "crate", 12, "Битый набор");
        listings.add(invalidSet);
        listings.add(new JsonPrimitive("junk"));
        json.add("listings", listings);
        json.addProperty("nextCursor", "abc");
        var page = ItemPickerGallery.parse(json);
        check(page != null && page.lots().size() == 7 && "abc".equals(page.nextCursor()),
                "Invalid lots must be skipped and the cursor kept");
        check("Закат".equals(page.lots().getFirst().title()) && "Painter_1".equals(page.lots().getFirst().seller())
                && "Seller2".equals(page.lots().get(1).seller()) && page.lots().get(2).title() == null,
                "Title must be the trimmed first line, seller the last nick-like line");
        check(ItemPickerGallery.parse(null) == null && ItemPickerGallery.parse(new com.google.gson.JsonObject()) == null,
                "A response without listings is an error");
        var last = new com.google.gson.JsonObject();
        last.add("listings", new JsonArray());
        last.addProperty("nextCursor", "");
        check(ItemPickerGallery.parse(last).nextCursor() == null, "Empty cursor means the end");

        var lots = new LinkedHashMap<String, ItemPickerGallery.Lot>();
        check(ItemPickerGallery.append(lots, page.lots()) == 7 && ItemPickerGallery.append(lots, page.lots()) == 0,
                "The same barrels from another page must not be added twice");
        var arts = ItemPickerGallery.group(lots.values());
        check(arts.size() == 5, "Cards must distinguish single maps and map sets sharing an image");
        check(arts.get(0).image().equals(blue) && arts.get(1).image().equals(red)
                        && arts.get(2).image().equals(red) && arts.get(3).image().equals(red)
                        && arts.get(4).image().equals(green),
                "Cards must be sorted cheapest first");
        var sunset = arts.get(1);
        check(sunset.lots() == 2 && sunset.price() == 8 && sunset.cheapest().x() == 2
                && "Закат над морем".equals(sunset.title()), "A card must show the cheapest lot and count all lots");
        check(arts.get(0).title() == null, "Missing title stays empty for the fallback label");
        var bundle = arts.get(2);
        var shulker = arts.get(3);
        check(bundle.lots() == 2 && bundle.price() == 11 && bundle.cheapest().x() == 8
                        && "CheapestBundle".equals(bundle.cheapest().seller())
                        && "8 64 -5".equals(bundle.cheapest().coords())
                        && "bundle".equals(bundle.mapSet().kind()) && bundle.mapSet().count() == 12,
                "Bundle lots should group separately and keep the whole-set price and cheapest barrel");
        check(shulker.lots() == 1 && "shulker".equals(shulker.mapSet().kind())
                        && shulker.mapSet().count() == 27,
                "Different map-set types or quantities must not share a card");

        check(ItemPickerGallery.filter(arts, "", "Арт на карте") == arts, "Blank query must keep every card");
        check(ItemPickerGallery.filter(arts, "", "Арт на карте", ItemPickerGallery.TypeFilter.SINGLES).size() == 3
                        && ItemPickerGallery.filter(arts, "", "Арт на карте", ItemPickerGallery.TypeFilter.SETS).size() == 2,
                "Gallery type filters must separate single maps and sets");
        check(ItemPickerGallery.filter(arts, "закат", "Арт на карте", ItemPickerGallery.TypeFilter.SINGLES)
                .equals(List.of(sunset)), "Title search failed");
        check(ItemPickerGallery.filter(arts, "pfrfn", "Арт на карте", ItemPickerGallery.TypeFilter.SINGLES)
                .equals(List.of(sunset)),
                "Wrong keyboard layout must still find the title");
        check(ItemPickerGallery.filter(arts, "арт", "Арт на карте").equals(List.of(arts.get(0))),
                "Untitled cards must be searchable by the fallback label");
        check(ItemPickerGallery.filter(arts, "закат лес", "Арт на карте").isEmpty(), "Every word must match");

        var many = new ArrayList<ItemPickerGallery.Lot>();
        for (int i = 0; i < ItemPickerGallery.MAX_LOTS + 50; i++) {
            many.add(new ItemPickerGallery.Lot("iVBORw0KGgo" + i, null, 1, 1, null, "w", "d", i, 0, 0));
        }
        var capped = new LinkedHashMap<String, ItemPickerGallery.Lot>();
        ItemPickerGallery.append(capped, many);
        check(capped.size() == ItemPickerGallery.MAX_LOTS, "Stored lots must be capped");
        check(ItemPickerGallery.group(capped.values()).size() == ItemPickerGallery.MAX_ARTS, "Cards must be capped");
        check(ItemPickerGallery.request(null).equals("/v1/listings?key=filled_map&limit=30&includeMapPreviews=true&includeMapSets=true")
                && ItemPickerGallery.request("a b&c").endsWith("&cursor=a+b%26c"), "Wrong gallery request");
    }

    private static void galleryLayout() {
        for (int width : List.of(198, 320, 455, 760)) {
            ItemPickerLayout layout = ItemPickerLayout.forScreen(width, 400, 9);
            var gallery = layout.positionGallery(25, 9, 17, 29, 0);
            var tiles = gallery.tiles();
            check(tiles.columns() >= 1 && tiles.image() >= 16, "Tiles must fit at width " + width);
            Rect first = tiles.cell(0);
            Rect lastInRow = tiles.cell(tiles.columns() - 1);
            check(first.x() == gallery.textX() && lastInRow.right() == gallery.textX() + layout.contentWidth(),
                    "Tile row must span the content width at width " + width);
            check(tiles.image() <= first.width() - 8 || tiles.image() == 16, "Map image overflows its tile");
            for (int i = 0; i < Math.min(25, tiles.columns() * 2); i++) {
                Rect cell = tiles.cell(i);
                if (cell.bottom() <= gallery.clip().bottom()) {
                    check(tiles.hit(gallery.clip(), cell.x(), cell.y()) == i
                            && tiles.hit(gallery.clip(), cell.right() - 0.5, cell.bottom() - 0.5) == i
                            && tiles.hit(gallery.clip(), cell.right(), cell.y()) == -1,
                            "Tile hit testing is off at width " + width);
                }
            }
            check(gallery.footer().y() > tiles.cell(24).bottom(), "Footer overlaps tiles");
            var end = layout.positionGallery(25, 9, 17, 29, Integer.MAX_VALUE);
            check(end.scroll() == end.maxScroll() && end.footer().bottom() <= end.clip().bottom(),
                    "Scrolling to the end must reveal the footer");
            var empty = layout.positionGallery(0, 9, 17, 9, 0);
            check(empty.maxScroll() == 0 && empty.tiles().endVisible(empty.clip()) == 0,
                    "An empty gallery must not scroll");
        }
    }

    private static void catalog(ItemStack book1, ItemStack book2) {
        check(Arrays.stream(Category.values()).map(c -> c.id == null ? "all" : c.id).toList().equals(List.of(
                "all", "blocks", "armor-and-tools", "food-and-potions", "books", "dyes-and-plants",
                "mob-drops", "miscellaneous", "valuables", "gallery")), "Wrong category order");
        check(Category.values().length == ItemPickerLayout.CATEGORY_COUNT, "Layout and categories disagree");
        check(ItemPickerCatalog.includeSupplementalSearchItem(Items.LIGHT)
                        && !ItemPickerCatalog.includeSupplementalSearchItem(Items.BARRIER),
                "The non-creative vanilla light item must be searchable without exposing other vanilla-only items");
        ItemStack lightBlock = new ItemStack(Items.LIGHT);
        lightBlock.set(DataComponents.CUSTOM_NAME, Component.literal("Свет"));
        List<Entry> light = ItemPickerCatalog.entries(List.of(lightBlock));
        check(filter(light, Category.ALL, "свет", true, Set.of("light")).size() == 1,
                "The Russian light name must match even with the priced-only filter");
        check(filter(light, Category.ALL, "minecraft:light", false, Set.of()).size() == 1,
                "The light item must be searchable by its namespaced ID");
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

    private static void favoritesConfig() throws Exception {
        Path directory = Files.createTempDirectory("ppltrades-picker-favorites-");
        Path path = directory.resolve("config.json");
        try {
            Files.writeString(path, "{\"showPrices\":false}");
            var legacy = PpltradesConfig.readForLoad(path);
            check(legacy.saveOnLoad() && !legacy.config().showPrices && legacy.config().favoriteItems.isEmpty(),
                    "A legacy config without favorites must still load with an empty list");

            Files.writeString(path, """
                    {"favoriteItems":["minecraft:apple","apple","other_mod:item","bad id",7,null,"minecraft:apple"]}
                    """);
            var loaded = PpltradesConfig.readForLoad(path);
            check(loaded.saveOnLoad() && loaded.config().favoriteItems.equals(
                            List.of("minecraft:apple", "other_mod:item")),
                    "Favorites must normalize bare IDs, reject invalid values, and deduplicate");
            PpltradesConfig.writeConfig(path, loaded.config());
            check(PpltradesConfig.readForLoad(path).config().favoriteItems.equals(loaded.config().favoriteItems),
                    "Favorite IDs did not survive a config write and reload");

            Files.writeString(path, "{\"showPrices\":false,\"favoriteItems\":{\"unexpected\":true}}");
            var malformed = PpltradesConfig.readForLoad(path);
            check(malformed.saveOnLoad() && !malformed.config().showPrices
                            && malformed.config().favoriteItems.isEmpty(),
                    "A malformed optional favorites field must not reject an otherwise valid config");

            List<String> tooMany = new ArrayList<>();
            for (int i = 0; i < PpltradesConfig.MAX_FAVORITE_ITEMS + 5; i++) {
                tooMany.add("test:item_" + i);
            }
            check(PpltradesConfig.limitedFavoriteItems(tooMany).size() == PpltradesConfig.MAX_FAVORITE_ITEMS,
                    "The favorites list must have a fixed storage cap");
        } finally {
            Files.deleteIfExists(path);
            Files.deleteIfExists(directory);
        }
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
        ItemPickerLayout narrow = ItemPickerLayout.forScreen(198, 310, 9);
        ItemPickerLayout shortScreen = ItemPickerLayout.forScreen(320, 130, 9);
        check(wide.panel().width() == 560 && wide.panel().height() == 286, "Incorrect desktop panel maximum");
        check(wide.bodyTop() - wide.panel().y() == TradeScreenTheme.HEADER_HEIGHT
                && wide.close().height() == TradeScreenTheme.CONTROL_HEIGHT, "Settings header dimensions drifted");
        check(!wide.stacked() && narrow.stacked() && narrow.compact(),
                "Narrow windows need the category overlay to leave space below both shortcut rows");
        check(shortScreen.compact() && shortScreen.results().height() >= ItemPickerLayout.CELL,
                "Short screen must offer the category overlay and keep space for results");
        for (ItemPickerLayout layout : List.of(wide, narrow, shortScreen)) {
            check(layout.categories().size() == ItemPickerLayout.CATEGORY_COUNT,
                    "Category grid and catalog have a different number of buttons");
            Rect first = layout.categories().getFirst();
            for (int i = 0; i < ItemPickerLayout.CATEGORY_COUNT; i++) {
                Rect cell = layout.categories().get(i);
                check(cell.height() == first.height(), "Category buttons differ in height");
                if (i < ItemPickerLayout.CATEGORY_COUNT - 1) {
                    check(cell.width() == first.width(), "Category buttons differ in size");
                    check(cell.x() == layout.categories().get(i % 3).x()
                            && cell.y() == layout.categories().get(i - i % 3).y(), "Category order is not a 3 by 3 grid");
                } else {
                    check(cell.x() == first.x() && cell.right() == layout.categories().get(2).right()
                                    && cell.y() > layout.categories().get(i - 1).bottom(),
                            "Gallery must be a full-width row under the 3 by 3 category grid");
                }
                check(layout.panel().contains(cell.x(), cell.y())
                        && layout.panel().contains(cell.right() - 1, cell.bottom() - 1), "Category button is clipped");
                if (!layout.compact()) {
                    check(!layout.results().contains(cell.x(), cell.y()), "Fixed control is in the scroll viewport");
                }
            }
            if (layout.stacked() && !layout.compact()) {
                check(layout.categories().getLast().bottom() < layout.results().y(),
                        "Stacked category buttons must leave a results viewport below them");
            }
            var actions = layout.headerActions(38, 62, 80, layout.close().right() + 8 + 50);
            Rect barrels = actions.barrels();
            check(barrels.y() + barrels.height() <= layout.bodyTop() && barrels.x() >= layout.close().right()
                    && barrels.right() <= layout.panel().right(), "My barrels button left the header or covers Close");
            var icons = layout.headerActions(38, 62, 80, layout.panel().right());
            check(icons.barrels().width() == TradeScreenTheme.CONTROL_HEIGHT
                            && icons.wallet().width() == TradeScreenTheme.CONTROL_HEIGHT
                            && icons.exchange().width() == TradeScreenTheme.CONTROL_HEIGHT,
                    "Header buttons should shrink to icons when the labels do not fit");
            Rect settings = actions.settings(), exchange = actions.exchange();
            check(settings.right() < actions.wallet().x() && actions.wallet().right() < exchange.x() && exchange.right() < barrels.x()
                    && settings.x() >= layout.close().right() && settings.y() == barrels.y()
                    && exchange.y() == barrels.y(), "Header actions must not overlap");
            check(!layout.results().contains(layout.search().x(), layout.search().y()), "Search scrolls with results");
            check(!layout.results().contains(layout.price().x(), layout.price().y()), "Price filter scrolls with results");
        }

        check(wide.headerActions(0, 62, 80, wide.close().right() + 58).wallet().width() == TradeScreenTheme.CONTROL_HEIGHT,
                "Empty balance only needs a diamond icon");
        check(wide.headerActions(38, 62, 80, wide.close().right() + 58).wallet().width() >= TradeScreenTheme.CONTROL_HEIGHT + 38,
                "The wallet must fit the available balance");
        check(wide.headerActions(38, 62, 80, wide.close().right() + 58).exchange().width() == 62,
                "The exchange label should be shown when it fits");
        var full = wide.headerActions(38, 62, 80, wide.close().right() + 58);
        var noExchange = wide.headerActions(38, 62, 80, wide.close().right() + 58, true, false);
        check(noExchange.exchange().width() == 0 && noExchange.barrels().x() - noExchange.wallet().right() == 4,
                "A disabled exchange should leave no gap between the wallet and My barrels");
        var neither = wide.headerActions(38, 62, 80, wide.close().right() + 58, false, false);
        check(neither.wallet().width() == 0 && neither.exchange().width() == 0
                        && neither.settings().right() < neither.barrels().x()
                        && neither.settings().x() > full.settings().x(),
                "Hidden wallet and exchange should move Settings next to My barrels");
        var start = wide.positionResults(10, 0, 300, 9, 17, 0);
        var resized = narrow.positionResults(10, 0, 300, 9, 17, 0);
        check(start.history().columns() == 10 && resized.history().columns() == 5,
                "Ten recents should fit as one row or two rows of five");
        check(start.items().columns() > resized.items().columns(), "Item column count ignored window width");
        var twoRows = wide.positionResults(10, 0, 300, 9, 17, 40);
        check(twoRows.historyTitleY() == start.historyTitleY() - 40
                && twoRows.history().y() == start.history().y() - 40
                && twoRows.favoritesTitleY() == start.favoritesTitleY() - 40
                && twoRows.favorites().y() == start.favorites().y() - 40
                && twoRows.categoryTitleY() == start.categoryTitleY() - 40
                && twoRows.items().y() == start.items().y() - 40, "Right column sections do not scroll together");
        check(start.clip().equals(twoRows.clip()), "Viewport moved with scroll");
        var partial = wide.positionResults(10, 0, 300, 9, 17, start.history().y() - start.clip().y() + 5);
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
        var end = narrow.positionResults(0, 0, 1, 9, 17, Integer.MAX_VALUE);
        check(end.scroll() == end.maxScroll() && end.items().cell(0).bottom() <= end.clip().bottom(),
                "Resized viewport did not clamp scroll");

        var manyFavorites = wide.positionResults(10, 31, 300, 9, 17, 0);
        check(manyFavorites.favorites().size() == 31
                        && manyFavorites.favorites().columns() == manyFavorites.items().columns()
                        && manyFavorites.favorites().cell(30).y() > manyFavorites.favorites().cell(0).y()
                        && manyFavorites.favoritesTitleY() > manyFavorites.history().cell(9).bottom(),
                "Favorites must form an independent row below Recent and wrap to the available content width");
        var manyNarrowFavorites = narrow.positionResults(10, 31, 300, 9, 17, 0);
        Rect lastFavorite = manyNarrowFavorites.favorites().cell(30);
        int revealLastFavorite = lastFavorite.y() - manyNarrowFavorites.clip().y();
        var narrowFavoritesEnd = narrow.positionResults(10, 31, 300, 9, 17, revealLastFavorite);
        lastFavorite = narrowFavoritesEnd.favorites().cell(30);
        check(manyNarrowFavorites.favorites().columns() == manyNarrowFavorites.items().columns()
                        && lastFavorite.y() >= narrowFavoritesEnd.clip().y()
                        && narrowFavoritesEnd.scroll() >= revealLastFavorite
                        && narrowFavoritesEnd.favorites().hit(narrowFavoritesEnd.clip(),
                        lastFavorite.x(), lastFavorite.y()) == 30,
                "Favorites beyond the first row must remain reachable by scrolling on a narrow screen");

        for (int width : List.of(198, 320, 455, 760)) {
            verifyFullResultRow(width);
        }
    }

    private static void verifyFullResultRow(int width) {
        ItemPickerLayout layout = ItemPickerLayout.forScreen(width, 400, 9);
        var position = layout.positionResults(0, 0, 300, 9, 17, 0);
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
        var partial = layout.positionResults(0, 0, grid.columns() + 1, 9, 17, 0);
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
