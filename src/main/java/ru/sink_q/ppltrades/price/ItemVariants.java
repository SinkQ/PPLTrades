package ru.sink_q.ppltrades.price;

import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.component.BundleContents;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import ru.sink_q.ppltrades.TradeCategories;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Вариант предмета для раздельной статистики цен: у предметов одного id цена может сильно отличаться.
 * <ul>
 *     <li>чародейская книга — набор чар с уровнями: {@code sharpness=1} или {@code mending=1,unbreaking=3};</li>
 *     <li>зелья и стрелы с эффектом — тип зелья: {@code strong_swiftness}.</li>
 *     <li>непустой мешок только с картами — {@code map_art}.</li>
 * </ul>
 * Ключ цены: {@code enchanted_book@sharpness=1} или {@code bundle@map_art}; без варианта — просто id.
 */
public final class ItemVariants {
    /** Ячеек в шалкере: больше содержимого не читаем. */
    public static final int SHULKER_SLOTS = 27;

    record MapSet(String kind, int count, List<ItemStack> maps) {
    }

    enum MapState { NOT_LOADED, UNLOCKED, LOCKED }

    record MapChoice(int index, boolean waiting) {
    }

    private ItemVariants() {
    }

    public static boolean isMapArtKey(String key) {
        return "filled_map".equals(key) || "minecraft:filled_map".equals(key)
                || key != null && key.endsWith("@map_art");
    }

    public static boolean isMapArt(ItemStack stack) {
        if (stack.is(Items.FILLED_MAP) || TradeCategories.isMapBundle(stack)) return true;
        if (!isShulkerBox(stack)) return false;
        boolean maps = false;
        for (ItemStack item : sellableStacks(stack)) {
            if (item.is(Items.FILLED_MAP) || TradeCategories.isMapBundle(item)) maps = true;
            else if (!item.is(Items.DIAMOND) && !item.is(Items.DIAMOND_BLOCK)) return false;
        }
        return maps;
    }

    /** Вариант предмета или null, если для этого предмета варианты не различаются. */
    public static String variant(ItemStack stack) {
        if (TradeCategories.isMapBundle(stack)) {
            return "map_art";
        }
        ItemEnchantments stored = stack.get(DataComponents.STORED_ENCHANTMENTS);
        if (stored != null && !stored.isEmpty()) {
            List<String> parts = new ArrayList<>();
            stored.entrySet().forEach(e -> parts.add(name(e.getKey()) + "=" + e.getIntValue()));
            parts.sort(null);
            return String.join(",", parts);
        }
        PotionContents potion = stack.get(DataComponents.POTION_CONTENTS);
        if (potion != null && potion.potion().isPresent()) {
            return name(potion.potion().get());
        }
        return null;
    }

    /** Ключ цены для ванильного предмета ({@code enchanted_book@sharpness=1}) или null для предметов модов. */
    public static String priceKey(ItemStack stack) {
        String path = TradeCategories.marketItemPath(stack);
        if (path == null) {
            return null;
        }
        String variant = variant(stack);
        return variant == null ? path : path + "@" + variant;
    }

    /** Вариант переименованного на наковальне предмета: это отдельный товар продавца, а не ванильный предмет. */
    public static final String NAMED = "named";

    /**
     * Вариант для отчёта о бочке: как {@link #variant}, но переименованный предмет («Настольная игра "Кости"»
     * из костей) получает {@link #NAMED}, чтобы его цена не попала в цену обычного предмета.
     * Карты и мешки с картами переименовывают всегда — для них имя не в счёт.
     */
    public static String reportVariant(ItemStack stack) {
        String variant = variant(stack);
        if (variant != null || !stack.has(DataComponents.CUSTOM_NAME) || stack.is(Items.FILLED_MAP)) {
            return variant;
        }
        return NAMED;
    }

    /** Ключ для отчёта о бочке (с учётом {@link #reportVariant}) или null для предметов модов. */
    public static String reportKey(ItemStack stack) {
        String path = TradeCategories.marketItemPath(stack);
        if (path == null) {
            return null;
        }
        String variant = reportVariant(stack);
        return variant == null ? path : path + "@" + variant;
    }

    /** Шалкер любого цвета. */
    public static boolean isShulkerBox(ItemStack stack) {
        return !stack.isEmpty()
                && (stack.is(Items.SHULKER_BOX) || Items.DYED_SHULKER_BOX.asList().contains(stack.getItem()));
    }

    /** Bundle of any color. */
    public static boolean isBundle(ItemStack stack) {
        return !stack.isEmpty()
                && (stack.is(Items.BUNDLE) || Items.DYED_BUNDLE.asList().contains(stack.getItem()));
    }

    static boolean isMapContainer(ItemStack stack) {
        return isBundle(stack) || isShulkerBox(stack);
    }

    static MapSet mapSet(ItemStack stack) {
        if (stack.isEmpty()) {
            return null;
        }
        String kind;
        List<ItemStack> contents;
        if (isBundle(stack)) {
            BundleContents bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
            if (bundle == null) {
                return null;
            }
            kind = "bundle";
            contents = bundle.itemCopies().toList();
        } else if (isShulkerBox(stack)) {
            ItemContainerContents shulker = stack.get(DataComponents.CONTAINER);
            if (shulker == null) {
                return null;
            }
            kind = "shulker";
            contents = shulker.nonEmptyItemCopyStream().limit(SHULKER_SLOTS).toList();
        } else {
            return null;
        }

        List<ItemStack> maps = contents.stream().filter(item -> item.is(Items.FILLED_MAP)).toList();
        long count = maps.stream().mapToLong(ItemStack::getCount).sum();
        return count == 0 ? null : new MapSet(kind, (int) Math.min(Integer.MAX_VALUE, count), maps);
    }

    static boolean containsOnlyMapsOr(ItemStack stack, Predicate<ItemStack> additionallyAllowed) {
        List<ItemStack> contents;
        if (isBundle(stack)) {
            BundleContents bundle = stack.get(DataComponents.BUNDLE_CONTENTS);
            if (bundle == null) {
                return false;
            }
            contents = bundle.itemCopies().toList();
        } else if (isShulkerBox(stack)) {
            ItemContainerContents shulker = stack.get(DataComponents.CONTAINER);
            if (shulker == null) {
                return false;
            }
            contents = shulker.nonEmptyItemCopyStream().limit(SHULKER_SLOTS).toList();
        } else {
            return false;
        }
        return contents.stream().allMatch(item -> item.is(Items.FILLED_MAP) || additionallyAllowed.test(item));
    }

    /** Compare container contents, not only their map counts. Missing map IDs cannot prove identity. */
    static boolean sameMapSet(MapSet left, MapSet right) {
        if (left == null || right == null || !left.kind().equals(right.kind())
                || left.maps().size() != right.maps().size()) {
            return false;
        }
        for (int i = 0; i < left.maps().size(); i++) {
            ItemStack a = left.maps().get(i);
            ItemStack b = right.maps().get(i);
            var aId = a.get(DataComponents.MAP_ID);
            var bId = b.get(DataComponents.MAP_ID);
            if (aId == null || !aId.equals(bId) || a.getCount() != b.getCount()) {
                return false;
            }
        }
        return true;
    }

    /** Select the first locked map in contents order, waiting rather than skipping unknown map data. */
    static MapChoice firstLockedMap(List<ItemStack> maps, Function<ItemStack, MapState> stateOf) {
        for (int i = 0; i < maps.size(); i++) {
            switch (stateOf.apply(maps.get(i))) {
                case NOT_LOADED -> {
                    return new MapChoice(-1, true);
                }
                case LOCKED -> {
                    return new MapChoice(i, false);
                }
                case UNLOCKED -> {
                    // Unlocked maps are intentionally not candidates for public artwork previews.
                }
            }
        }
        return new MapChoice(-1, false);
    }

    /**
     * Товар, который на самом деле продаётся в этой ячейке: содержимое непустого шалкера (товар часто
     * продают шалкерами — «1 шб»), иначе сам предмет. Пустой шалкер остаётся шалкером. Не больше 27 стаков.
     */
    public static List<ItemStack> sellableStacks(ItemStack stack) {
        if (!isShulkerBox(stack)) {
            return List.of(stack);
        }
        ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
        if (contents == null) {
            return List.of(stack);
        }
        List<ItemStack> inside = contents.nonEmptyItemCopyStream().limit(SHULKER_SLOTS).toList();
        return inside.isEmpty() ? List.of(stack) : inside;
    }

    /** Сколько разных товаров шалкера передавать в раскладке бочки: превью ограничено, отчёт — 64 КБ на пачку. */
    public static final int MAX_SHULKER_SUMMARY = 4;

    /** Товар внутри шалкера: id без "minecraft:", вариант как в отчёте ({@link #reportVariant}) или null, количество. */
    public record ShulkerItem(String item, String variant, int count) {
    }

    /**
     * Содержимое шалкера для превью бочки у продавца.
     * @param items ванильные товары по ключу отчёта, сначала самые многочисленные, не больше {@link #MAX_SHULKER_SUMMARY}
     * @param more сколько предметов не попало в {@code items} (лишние виды и предметы модов)
     */
    public record ShulkerSummary(List<ShulkerItem> items, int more) {
        public boolean isEmpty() {
            return items.isEmpty() && more == 0;
        }
    }

    /**
     * Сводка содержимого шалкера с тем же ключом товара, что и кандидаты отчёта о цене, или null, если это
     * не шалкер или его содержимое клиенту неизвестно (нет компонента — не путать с пустым шалкером).
     */
    public static ShulkerSummary shulkerSummary(ItemStack stack) {
        if (!isShulkerBox(stack)) {
            return null;
        }
        ItemContainerContents contents = stack.get(DataComponents.CONTAINER);
        if (contents == null) {
            return null;
        }
        java.util.Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        java.util.Map<String, ItemStack> samples = new java.util.HashMap<>();
        int unknown = 0;
        for (ItemStack inside : contents.nonEmptyItemCopyStream().limit(SHULKER_SLOTS).toList()) {
            String key = reportKey(inside);
            if (key == null) {
                unknown += inside.getCount();
                continue;
            }
            counts.merge(key, inside.getCount(), Integer::sum);
            samples.putIfAbsent(key, inside);
        }
        List<java.util.Map.Entry<String, Integer>> sorted = new ArrayList<>(counts.entrySet());
        sorted.sort(java.util.Map.Entry.<String, Integer>comparingByValue().reversed());
        List<ShulkerItem> items = new ArrayList<>();
        int more = unknown;
        for (var e : sorted) {
            if (items.size() < MAX_SHULKER_SUMMARY) {
                ItemStack sample = samples.get(e.getKey());
                items.add(new ShulkerItem(TradeCategories.marketItemPath(sample), reportVariant(sample), e.getValue()));
            } else {
                more += e.getValue();
            }
        }
        return new ShulkerSummary(List.copyOf(items), more);
    }

    private static String name(Holder<?> holder) {
        return holder.unwrapKey()
                .map(ResourceKey::identifier)
                .map(id -> "minecraft".equals(id.getNamespace()) ? id.getPath() : id.toString())
                .orElse("unknown");
    }
}
