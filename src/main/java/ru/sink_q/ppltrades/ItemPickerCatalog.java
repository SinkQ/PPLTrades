package ru.sink_q.ppltrades;

import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import ru.sink_q.ppltrades.price.ItemVariants;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.Set;

final class ItemPickerCatalog {
    enum Category {
        ALL(null, "all"),
        BLOCKS("blocks", null),
        ARMOR("armor-and-tools", "armor"),
        FOOD("food-and-potions", "food"),
        BOOKS("books", null),
        DYES("dyes-and-plants", "dyes"),
        LOOT("mob-drops", "loot"),
        MISC("miscellaneous", "misc"),
        VALUABLES("valuables", null),
        /** Арты на картах: вместо слотов предметов показываются превью карт из лотов. */
        GALLERY("gallery", null);

        final String id;
        private final String shortKey;

        Category(String id, String shortKey) {
            this.id = id;
            this.shortKey = shortKey;
        }

        Component label() {
            return Component.translatable(id == null ? "ppltrades.picker.all" : "ppltrades.category." + id);
        }

        Component shortLabel() {
            return shortKey == null ? label() : Component.translatable("ppltrades.picker.short." + shortKey);
        }

        boolean includes(Entry entry) {
            return id == null || id.equals(entry.categoryId());
        }
    }

    /** Карты и связки карт не попадают в сетку предметов: их показывает отдельная «Галерея». */
    private static final Set<String> EXCLUDED = Set.of("prohibited-sales", "server-currency", "gallery");
    private static final String EN_KEYS = "\u00601234567890-=qwertyuiop[]\\asdfghjkl;'zxcvbnm,./"
            + "~!@#$%^&*()_+QWERTYUIOP{}|ASDFGHJKL:\"ZXCVBNM<>?";
    private static final String RU_KEYS = "ё1234567890-=йцукенгшщзхъ\\фывапролджэячсмитьбю."
            + "Ё!\"№;%:?*()_+ЙЦУКЕНГШЩЗХЪ/ФЫВАПРОЛДЖЭЯЧСМИТЬБЮ,";

    record Entry(ItemStack stack, Identifier id, String categoryId, String haystack, String priceKey) {
        boolean hasPrice(Set<String> priceKeys) {
            return priceKey != null && priceKeys.contains(priceKey);
        }
    }

    private record Word(String literal, String alternate) {
        boolean matches(String haystack) {
            return haystack.contains(literal) || haystack.contains(alternate);
        }
    }

    private ItemPickerCatalog() {
    }

    static boolean allowed(ItemStack stack) {
        return !stack.isEmpty() && allowed(categoryId(stack));
    }

    static boolean includeSupplementalSearchItem(Item item) {
        return !"minecraft".equals(BuiltInRegistries.ITEM.getKey(item).getNamespace()) || item == Items.LIGHT;
    }

    private static boolean allowed(String categoryId) {
        return categoryId == null || !EXCLUDED.contains(categoryId);
    }

    private static String categoryId(ItemStack stack) {
        TradeCategories.Entry category = TradeCategories.get(stack);
        return category == null ? null : category.categoryId();
    }

    static List<Entry> entries(Iterable<ItemStack> stacks) {
        List<Entry> result = new ArrayList<>();
        for (ItemStack stack : stacks) {
            if (stack.isEmpty()) {
                continue;
            }
            String category = categoryId(stack);
            if (!allowed(category)) {
                continue;
            }
            Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
            StringBuilder text = new StringBuilder(stack.getHoverName().getString()).append('\n').append(id);
            for (var type : List.of(DataComponents.STORED_ENCHANTMENTS, DataComponents.ENCHANTMENTS)) {
                var enchantments = stack.get(type);
                if (enchantments != null) {
                    enchantments.entrySet().forEach(e -> text.append('\n')
                            .append(Enchantment.getFullname(e.getKey(), e.getIntValue()).getString()));
                }
            }
            result.add(new Entry(stack, id, category, text.toString().toLowerCase(Locale.ROOT),
                    ItemVariants.priceKey(stack)));
        }
        return List.copyOf(result);
    }

    static List<Entry> filter(List<Entry> catalog, Category category, String query,
                              boolean pricedOnly, Set<String> priceKeys) {
        List<Word> words = query.isBlank() ? List.of() : Arrays.stream(query.strip().split("\\s+"))
                .map(word -> new Word(word.toLowerCase(Locale.ROOT), swapLayout(word).toLowerCase(Locale.ROOT)))
                .toList();
        return catalog.stream().filter(category::includes)
                .filter(entry -> !pricedOnly || entry.hasPrice(priceKeys))
                .filter(entry -> words.stream().allMatch(word -> word.matches(entry.haystack())))
                .toList();
    }

    static String swapLayout(String word) {
        boolean russian = word.codePoints().anyMatch(c -> c == '№'
                || Character.UnicodeScript.of(c) == Character.UnicodeScript.CYRILLIC);
        String from = russian ? RU_KEYS : EN_KEYS;
        String to = russian ? EN_KEYS : RU_KEYS;
        StringBuilder result = new StringBuilder(word.length());
        for (int i = 0; i < word.length(); i++) {
            char key = word.charAt(i);
            int index = from.indexOf(key);
            result.append(index < 0 ? key : to.charAt(index));
        }
        return result.toString();
    }

    static final class CategoryIcons {
        private Map<Category, List<ItemStack>> icons;

        Map<Category, List<ItemStack>> get(List<Entry> catalog, Random random) {
            if (icons != null) {
                return icons;
            }
            Map<Category, List<ItemStack>> selection = new EnumMap<>(Category.class);
            for (Category category : Category.values()) {
                Map<Identifier, ItemStack> byId = new LinkedHashMap<>();
                for (Entry entry : catalog) {
                    if (category.includes(entry)) {
                        byId.putIfAbsent(entry.id(), entry.stack());
                    }
                }
                List<ItemStack> choices = new ArrayList<>(byId.values());
                Collections.shuffle(choices, random);
                selection.put(category, List.copyOf(choices.subList(0, Math.min(3, choices.size()))));
            }
            Map<Category, List<ItemStack>> sampled = Map.copyOf(selection);
            if (!catalog.isEmpty()) {
                icons = sampled;
            }
            return sampled;
        }
    }
}
