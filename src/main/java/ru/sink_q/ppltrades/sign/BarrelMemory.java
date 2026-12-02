package ru.sink_q.ppltrades.sign;

import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import ru.sink_q.ppltrades.price.BarrelCollector;
import ru.sink_q.ppltrades.price.ItemVariants;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Что лежало в бочке, когда игрок её закрыл. Табличку обычно вешают после того, как заполнили бочку,
 * поэтому подсказка заранее знает товар, его количество и размер «слота».
 */
final class BarrelMemory {
    private static final int MAX_ENTRIES = 256;

    /** @param key ключ цены преобладающего товара, @param slotSize одинаковое число предметов в ячейках или null */
    record Seen(String key, int count, Integer slotSize) {
    }

    private static final Map<BlockPos, Seen> SEEN = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<BlockPos, Seen> eldest) {
            return size() > MAX_ENTRIES;
        }
    };
    private static Level level;

    private BarrelMemory() {
    }

    static void onScreenOpened(Minecraft mc, Screen screen) {
        if (!(screen instanceof ContainerScreen container) || mc.level == null) {
            return;
        }
        BlockPos barrel = BarrelCollector.findTargetBarrel(mc);
        if (barrel == null) {
            return;
        }
        Level opened = mc.level;
        ScreenEvents.remove(screen).register(closed -> {
            if (mc.level != opened) {
                return;
            }
            if (level != opened) {
                SEEN.clear();
                level = opened;
            }
            Seen seen = read(container.getMenu().getContainer());
            if (seen == null) {
                SEEN.remove(barrel);
            } else {
                SEEN.put(barrel.immutable(), seen);
            }
        });
    }

    static Seen get(Level current, BlockPos barrel) {
        return current == level && barrel != null ? SEEN.get(barrel) : null;
    }

    private static Seen read(Container container) {
        Map<String, Integer> counts = new HashMap<>();
        Map<String, List<Integer>> slots = new HashMap<>();
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack slotStack = container.getItem(i);
            if (slotStack.isEmpty()) {
                continue;
            }
            // Как в BarrelCollector: товар в шалкерах — это их содержимое
            for (ItemStack stack : ItemVariants.sellableStacks(slotStack)) {
                if (stack.is(Items.DIAMOND) || stack.is(Items.DIAMOND_BLOCK)) {
                    continue;
                }
                String key = ItemVariants.priceKey(stack);
                if (key == null) {
                    continue;
                }
                counts.merge(key, stack.getCount(), Integer::sum);
                slots.computeIfAbsent(key, k -> new ArrayList<>()).add(stack.getCount());
            }
        }
        return counts.entrySet().stream().max(Map.Entry.comparingByValue())
                .map(e -> new Seen(e.getKey(), e.getValue(), uniformSlot(slots.get(e.getKey()))))
                .orElse(null);
    }

    /** Как в BarrelCollector: самое частое количество в ячейке, если им заполнено 2/3 ячеек и оно наибольшее. */
    static Integer uniformSlot(List<Integer> counts) {
        if (counts == null || counts.size() < 2) {
            return null;
        }
        Map<Integer, Integer> freq = new HashMap<>();
        counts.forEach(c -> freq.merge(c, 1, Integer::sum));
        var mode = freq.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
        int max = counts.stream().max(Integer::compare).orElseThrow();
        return mode.getKey() == max && mode.getValue() * 3 >= counts.size() * 2 ? mode.getKey() : null;
    }
}
