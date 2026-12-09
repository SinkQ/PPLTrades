package ru.sink_q.ppltrades.sign;

import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import ru.sink_q.ppltrades.price.ItemVariants;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Snapshot of a synchronized menu, grouped by the exact item variant. */
record BarrelContents(Map<String, BarrelContents.Product> products, boolean observed, boolean hasUnclassifiedItems) {
    static final BarrelContents UNOBSERVED = new BarrelContents(Map.of(), false, false);

    record Product(ItemStack icon, int count, List<Integer> slots) {
        int maxStack() {
            return icon.getMaxStackSize();
        }

        Integer slotSize() {
            return uniformSlot(slots);
        }
    }

    static BarrelContents read(Container container) {
        Map<String, ItemStack> samples = new LinkedHashMap<>();
        Map<String, List<Integer>> slots = new HashMap<>();
        boolean hasUnclassifiedItems = false;
        for (int i = 0; i < container.getContainerSize(); i++) {
            for (ItemStack stack : ItemVariants.sellableStacks(container.getItem(i))) {
                if (stack.isEmpty() || stack.is(Items.DIAMOND) || stack.is(Items.DIAMOND_BLOCK)) {
                    continue;
                }
                String key = ItemVariants.priceKey(stack);
                if (key != null) {
                    samples.putIfAbsent(key, stack);
                    slots.computeIfAbsent(key, ignored -> new ArrayList<>()).add(stack.getCount());
                } else {
                    hasUnclassifiedItems = true;
                }
            }
        }
        Map<String, Product> products = new LinkedHashMap<>();
        samples.forEach((key, sample) -> {
            List<Integer> sizes = List.copyOf(slots.get(key));
            int count = sizes.stream().mapToInt(Integer::intValue).sum();
            products.put(key, new Product(sample.copyWithCount(1), count, sizes));
        });
        return new BarrelContents(Collections.unmodifiableMap(products), true, hasUnclassifiedItems);
    }

    Integer observedCount(String productKey) {
        if (!observed || hasUnclassifiedItems) {
            return null;
        }
        if (productKey == null) {
            return products.isEmpty() ? 0 : null;
        }
        if (productKey.indexOf('@') >= 0) {
            var product = products.get(productKey);
            return product == null ? 0 : product.count();
        }
        String variantPrefix = productKey + "@";
        return products.entrySet().stream()
                .filter(entry -> entry.getKey().equals(productKey) || entry.getKey().startsWith(variantPrefix))
                .mapToInt(entry -> entry.getValue().count()).sum();
    }

    Map.Entry<String, Product> dominant() {
        return products.entrySet().stream().max(Comparator.comparingInt(entry -> entry.getValue().count()))
                .orElse(null);
    }

    /** The largest slot is representative when it occurs in at least two thirds of the slots. */
    static Integer uniformSlot(List<Integer> counts) {
        if (counts.size() < 2) {
            return null;
        }
        int max = Collections.max(counts);
        return Collections.frequency(counts, max) * 3 >= counts.size() * 2 ? max : null;
    }
}
