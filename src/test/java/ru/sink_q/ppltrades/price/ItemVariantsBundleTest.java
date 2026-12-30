package ru.sink_q.ppltrades.price;

import com.google.gson.JsonObject;
import net.minecraft.core.component.DataComponents;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.saveddata.maps.MapId;
import ru.sink_q.ppltrades.TradeCategories;

import java.util.List;

/** Checks market identity and category handling for map-only bundles. */
public final class ItemVariantsBundleTest {
    private ItemVariantsBundleTest() {
    }

    public static void main(String[] args) {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        for (Item item : Items.DYED_BUNDLE.asList()) {
            item.builtInRegistryHolder().bindComponents(DataComponentMap.EMPTY);
        }
        Items.BUNDLE.builtInRegistryHolder().bindComponents(DataComponentMap.EMPTY);
        Items.FILLED_MAP.builtInRegistryHolder().bindComponents(DataComponentMap.EMPTY);
        Items.PAPER.builtInRegistryHolder().bindComponents(DataComponentMap.EMPTY);
        for (Item item : Items.DYED_SHULKER_BOX.asList()) {
            item.builtInRegistryHolder().bindComponents(DataComponentMap.EMPTY);
        }
        Items.SHULKER_BOX.builtInRegistryHolder().bindComponents(DataComponentMap.EMPTY);
        TradeCategories.load();
        checkMapBundle(Items.BUNDLE);
        for (Item coloredBundle : Items.DYED_BUNDLE.asList()) {
            checkMapBundle(coloredBundle);
        }
        checkUnchanged(Items.BUNDLE, List.of());
        checkUnchanged(Items.BUNDLE, List.of(new ItemStackTemplate(Items.FILLED_MAP),
                new ItemStackTemplate(Items.PAPER)));
        checkUnchanged(Items.DYED_BUNDLE.red(), List.of(new ItemStackTemplate(Items.FILLED_MAP),
                new ItemStackTemplate(Items.PAPER)));
        checkMapContainers();
        checkShulkerContents();
    }

    private static void checkMapContainers() {
        DataComponentMap stackableMaps = DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build();
        Items.FILLED_MAP.builtInRegistryHolder().bindComponents(stackableMaps);
        Items.DIAMOND.builtInRegistryHolder().bindComponents(DataComponentMap.EMPTY);
        Items.STONE.builtInRegistryHolder().bindComponents(stackableMaps);
        ItemStack coloredBundle = bundle(Items.DYED_BUNDLE.blue(), List.of(
                new ItemStackTemplate(Items.FILLED_MAP), new ItemStackTemplate(Items.FILLED_MAP)));
        var bundleSet = ItemVariants.mapSet(coloredBundle);
        if (bundleSet == null || !"bundle".equals(bundleSet.kind()) || bundleSet.count() != 2
                || bundleSet.maps().size() != 2) {
            throw new AssertionError("Colored bundles with maps must report ordered map sets: " + bundleSet);
        }
        JsonObject report = new JsonObject();
        BarrelCollector.addMapSet(report, bundleSet);
        if (!"{\"kind\":\"bundle\",\"count\":2}".equals(report.get("mapSet").toString())) {
            throw new AssertionError("Barrel reports must carry the top-level mapSet contract: " + report);
        }

        ItemStack coloredShulker = new ItemStack(Items.DYED_SHULKER_BOX.cyan());
        coloredShulker.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(
                map(11, 3), ItemStack.EMPTY, map(12, 2))));
        var shulkerSet = ItemVariants.mapSet(coloredShulker);
        ItemStack ordinary = new ItemStack(Items.SHULKER_BOX);
        ordinary.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(
                java.util.Collections.nCopies(27, new ItemStack(Items.STONE, 64))));
        if (ItemVariants.sellableStacks(ordinary).stream().mapToInt(ItemStack::getCount).sum() != 1728
                || !ItemVariants.isMapArt(coloredShulker) || !ItemVariants.isMapArt(coloredBundle)
                || !ItemVariants.isMapArt(map(11, 1)) || ItemVariants.isMapArt(ordinary)
                || !ItemVariants.isMapArtKey("bundle@map_art") || !ItemVariants.isMapArtKey("filled_map")
                || ItemVariants.isMapArtKey("shulker_box") || ItemVariants.isMapArtKey("map")
                || ItemVariants.isMapArtKey(null)) {
            throw new AssertionError("Only map art should be excluded from price comparisons");
        }
        if (shulkerSet == null || !"shulker".equals(shulkerSet.kind()) || shulkerSet.count() != 5
                || shulkerSet.maps().size() != 2) {
            throw new AssertionError("Colored shulkers must count map stack sizes: " + shulkerSet);
        }

        var container = new net.minecraft.world.SimpleContainer(4);
        container.setItem(0, coloredShulker);
        container.setItem(1, coloredShulker.copy());
        container.setItem(2, new ItemStack(Items.DIAMOND));
        var identical = BarrelCollector.mapSet(container);
        if (!identical.hasMapContainer() || identical.mapSet() == null || identical.mapSet().count() != 5) {
            throw new AssertionError("Identical map containers should produce one map set: " + identical);
        }
        ItemStack different = new ItemStack(Items.DYED_SHULKER_BOX.cyan());
        different.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(
                map(11, 3), ItemStack.EMPTY, map(13, 2))));
        container.setItem(1, different);
        var differentSets = BarrelCollector.mapSet(container);
        if (differentSets.mapSet() != null) {
            throw new AssertionError("Different map containers must not substitute for one another: " + differentSets);
        }
        container.setItem(1, coloredShulker.copy());
        container.setItem(3, new ItemStack(Items.STONE));
        var withForeignStock = BarrelCollector.mapSet(container);
        if (withForeignStock.mapSet() != null) {
            throw new AssertionError("Other stock must suppress a container preview");
        }
        container.setItem(3, ItemStack.EMPTY);

        List<ItemStack> maps = List.of(new ItemStack(Items.FILLED_MAP), new ItemStack(Items.FILLED_MAP));
        int[] index = {0};
        var unloadedEarlier = ItemVariants.firstLockedMap(maps,
                ignored -> index[0]++ == 0 ? ItemVariants.MapState.NOT_LOADED : ItemVariants.MapState.LOCKED);
        if (!unloadedEarlier.waiting() || unloadedEarlier.index() != -1) {
            throw new AssertionError("A later locked map must not pass an earlier unloaded map");
        }
        index[0] = 0;
        var afterLoad = ItemVariants.firstLockedMap(maps,
                ignored -> index[0]++ == 0 ? ItemVariants.MapState.UNLOCKED : ItemVariants.MapState.LOCKED);
        if (afterLoad.waiting() || afterLoad.index() != 1) {
            throw new AssertionError("After loading, select the first locked map in contents order");
        }
    }

    private static ItemStack map(int id, int count) {
        ItemStack map = new ItemStack(Items.FILLED_MAP, count);
        map.set(DataComponents.MAP_ID, new MapId(id));
        return map;
    }

    /** Goods sold in shulker boxes are counted by their contents; an empty box stays a box. */
    private static void checkShulkerContents() {
        for (Item item : List.of(Items.SHULKER_BOX, Items.DYED_SHULKER_BOX.red())) {
            item.builtInRegistryHolder().bindComponents(DataComponentMap.EMPTY);
        }
        DataComponentMap stackable = DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build();
        for (Item item : List.of(Items.TERRACOTTA, Items.DYED_TERRACOTTA.red(), Items.DYED_TERRACOTTA.white())) {
            item.builtInRegistryHolder().bindComponents(stackable);
        }
        ItemStack red = new ItemStack(Items.DYED_SHULKER_BOX.red());
        red.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(
                new ItemStack(Items.DYED_TERRACOTTA.red(), 64), ItemStack.EMPTY, new ItemStack(Items.DYED_TERRACOTTA.white(), 32))));
        List<ItemStack> inside = ItemVariants.sellableStacks(red);
        if (inside.size() != 2 || !inside.get(0).is(Items.DYED_TERRACOTTA.red()) || inside.get(0).getCount() != 64
                || !inside.get(1).is(Items.DYED_TERRACOTTA.white())) {
            throw new AssertionError("Shulker contents were not read: " + inside);
        }
        ItemStack empty = new ItemStack(Items.SHULKER_BOX);
        if (!ItemVariants.isShulkerBox(empty) || ItemVariants.sellableStacks(empty).getFirst() != empty) {
            throw new AssertionError("An empty shulker box must stay a shulker box");
        }
        empty.set(DataComponents.CONTAINER, ItemContainerContents.EMPTY);
        if (ItemVariants.sellableStacks(empty).getFirst() != empty) {
            throw new AssertionError("A shulker box with an empty container must stay a shulker box");
        }
        ItemStack plain = new ItemStack(Items.TERRACOTTA);
        if (ItemVariants.isShulkerBox(plain) || ItemVariants.sellableStacks(plain).getFirst() != plain) {
            throw new AssertionError("Ordinary items are sold as themselves");
        }
        checkShulkerSlotLayout();
    }

    /** The seller's barrel preview carries what each shulker holds, keyed like the price report. */
    private static void checkShulkerSlotLayout() {
        DataComponentMap stackable = DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build();
        List<Item> goods = List.of(Items.GOLDEN_CARROT, Items.STONE, Items.DIRT, Items.SAND, Items.GRAVEL);
        for (Item item : goods) {
            item.builtInRegistryHolder().bindComponents(stackable);
        }
        Items.DYED_SHULKER_BOX.yellow().builtInRegistryHolder().bindComponents(DataComponentMap.EMPTY);

        // "ШАЛКЕР НЕ ЗАБИРАТЬ": a renamed box with 15 stacks of golden carrots
        ItemStack carrots = new ItemStack(Items.DYED_SHULKER_BOX.yellow());
        carrots.set(DataComponents.CUSTOM_NAME, net.minecraft.network.chat.Component.literal("ШАЛКЕР НЕ ЗАБИРАТЬ"));
        java.util.List<ItemStack> inside = new java.util.ArrayList<>();
        for (int i = 0; i < 15; i++) {
            inside.add(new ItemStack(Items.GOLDEN_CARROT, 64));
        }
        carrots.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(inside));
        var summary = ItemVariants.shulkerSummary(carrots);
        if (summary == null || summary.items().size() != 1 || summary.more() != 0
                || !summary.items().getFirst().equals(new ItemVariants.ShulkerItem("golden_carrot", null, 960))) {
            throw new AssertionError("Shulker goods must be summed by report key: " + summary);
        }

        // more distinct goods than the summary keeps: the rest is counted in "more", largest first
        ItemStack mixed = new ItemStack(Items.SHULKER_BOX);
        mixed.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(
                new ItemStack(Items.STONE, 5), new ItemStack(Items.DIRT, 40), new ItemStack(Items.SAND, 30),
                new ItemStack(Items.GRAVEL, 20), new ItemStack(Items.GOLDEN_CARROT, 10), new ItemStack(Items.DIRT, 2))));
        var mixedSummary = ItemVariants.shulkerSummary(mixed);
        if (mixedSummary.items().size() != ItemVariants.MAX_SHULKER_SUMMARY || mixedSummary.more() != 5
                || !mixedSummary.items().getFirst().equals(new ItemVariants.ShulkerItem("dirt", null, 42))) {
            throw new AssertionError("Shulker summary must be bounded and ordered: " + mixedSummary);
        }

        ItemStack emptyBox = new ItemStack(Items.SHULKER_BOX);
        emptyBox.set(DataComponents.CONTAINER, ItemContainerContents.EMPTY);
        if (ItemVariants.shulkerSummary(emptyBox) == null || !ItemVariants.shulkerSummary(emptyBox).isEmpty()) {
            throw new AssertionError("An empty box is known to be empty");
        }
        if (ItemVariants.shulkerSummary(new ItemStack(Items.SHULKER_BOX)) != null
                || ItemVariants.shulkerSummary(new ItemStack(Items.STONE)) != null) {
            throw new AssertionError("Unknown contents and ordinary items have no summary");
        }

        var container = new net.minecraft.world.SimpleContainer(27);
        container.setItem(0, new ItemStack(Items.GOLDEN_CARROT, 64));
        container.setItem(4, carrots);
        container.setItem(5, emptyBox);
        var slots = BarrelCollector.slots(container);
        String expected = "[{\"slot\":0,\"item\":\"golden_carrot\",\"count\":64},"
                + "{\"slot\":4,\"item\":\"yellow_shulker_box\",\"count\":1,\"contents\":[{\"item\":\"golden_carrot\",\"count\":960}]},"
                + "{\"slot\":5,\"item\":\"shulker_box\",\"count\":1,\"contents\":[]}]";
        check(expected, slots.toString(), "slot layout");
    }

    private static void checkMapBundle(Item item) {
        ItemStack stack = bundle(item, List.of(new ItemStackTemplate(Items.FILLED_MAP)));
        check("bundle", TradeCategories.marketItemPath(stack), "market item");
        check("map_art", ItemVariants.variant(stack), "variant");
        check("bundle@map_art", ItemVariants.priceKey(stack), "price key");
        TradeCategories.Entry category = TradeCategories.get(stack);
        if (category == null || !"gallery".equals(category.categoryId())) {
            throw new AssertionError("Map bundles should use the filled-map Gallery category");
        }
    }

    private static void checkUnchanged(Item item, List<ItemStackTemplate> contents) {
        ItemStack stack = bundle(item, contents);
        String originalPath = item == Items.BUNDLE ? "bundle" : item == Items.DYED_BUNDLE.red() ? "red_bundle" : null;
        if (originalPath == null) {
            throw new AssertionError("Unexpected bundle item in identity test");
        }
        check(originalPath, TradeCategories.marketItemPath(stack), "unchanged market item");
        check(originalPath, ItemVariants.priceKey(stack), "unchanged price key");
        if (ItemVariants.variant(stack) != null) {
            throw new AssertionError("Empty or mixed bundles must not get a synthetic variant");
        }
    }

    private static ItemStack bundle(Item item, List<ItemStackTemplate> contents) {
        ItemStack stack = new ItemStack(item);
        stack.set(DataComponents.BUNDLE_CONTENTS, new BundleContents(contents));
        return stack;
    }

    private static void check(String expected, String actual, String name) {
        if (!expected.equals(actual)) {
            throw new AssertionError("Expected " + name + " " + expected + ", got " + actual);
        }
    }
}
