package ru.sink_q.ppltrades.price;

import net.minecraft.core.component.DataComponents;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.BundleContents;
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
