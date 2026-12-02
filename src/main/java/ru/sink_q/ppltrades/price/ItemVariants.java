package ru.sink_q.ppltrades.price;

import net.minecraft.core.Holder;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import ru.sink_q.ppltrades.TradeCategories;

import java.util.ArrayList;
import java.util.List;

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

    private ItemVariants() {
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

    /** Шалкер любого цвета. */
    public static boolean isShulkerBox(ItemStack stack) {
        return !stack.isEmpty()
                && (stack.is(Items.SHULKER_BOX) || Items.DYED_SHULKER_BOX.asList().contains(stack.getItem()));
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

    private static String name(Holder<?> holder) {
        return holder.unwrapKey()
                .map(ResourceKey::identifier)
                .map(id -> "minecraft".equals(id.getNamespace()) ? id.getPath() : id.toString())
                .orElse("unknown");
    }
}
