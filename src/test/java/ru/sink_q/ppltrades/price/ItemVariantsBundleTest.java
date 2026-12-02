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
import net.minecraft.world.item.component.ItemContainerContents;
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
        checkShulkerContents();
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
