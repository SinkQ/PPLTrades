package ru.sink_q.ppltrades.sign;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.client.resources.language.I18n;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.locale.Language;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.alchemy.PotionContents;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.SignSearch;
import ru.sink_q.ppltrades.TradeCategories;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.price.PriceStats;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Словарь названий товаров для распознавания таблички: русские и английские названия из игры
 * (русские грузятся, даже если игра на другом языке), торговые сокращения мода и пользователя,
 * а для книг и зелий — названия чар и эффектов из ключей статистики.
 */
final class SignNames {
    private static final String[] ROMAN = {"", "i", "ii", "iii", "iv", "v", "vi", "vii", "viii", "ix", "x"};

    private static ItemNameIndex index;
    private static Set<String> builtForKeys = Set.of();
    private static Map<String, List<String>> builtForAliases = Map.of();
    private static Language builtForLanguage;
    private static Language ru;
    private static Language en;
    private static ItemNameIndex searchIndex;
    private static HolderLookup.Provider searchRegistries;
    private static Language searchLanguage;
    private static Map<String, List<String>> searchAliases = Map.of();
    private static final List<String> POTION_ITEMS = List.of("potion", "splash_potion", "lingering_potion", "tipped_arrow");

    private SignNames() {
    }

    /** Индекс названий зависит от вариантов в статистике, игровых переводов и пользовательских псевдонимов. */
    static ItemNameIndex index() {
        Set<String> keys = PriceApi.priceKeys();
        var aliases = PpltradesConfig.get().signSearchAliases;
        Language language = Language.getInstance();
        if (language != builtForLanguage) {
            invalidate();
        }
        if (index == null || !keys.equals(builtForKeys) || !aliases.equals(builtForAliases)) {
            long start = System.nanoTime();
            index = build(keys, aliases);
            builtForKeys = keys;
            builtForAliases = aliases;
            builtForLanguage = language;
            Ppltrades.LOGGER.debug("Индекс названий для табличек: {} названий за {} мс", index.size(),
                    (System.nanoTime() - start) / 1_000_000);
        }
        return index;
    }

    /** Сбросить после смены языка или ресурс-паков. */
    static void invalidate() {
        index = null;
        searchIndex = null;
        searchRegistries = null;
        ru = null;
        en = null;
    }

    /** World search uses the client registries and local names even when price statistics are unavailable. */
    static ItemNameIndex searchIndex(HolderLookup.Provider registries, Map<String, List<String>> aliases) {
        Language language = Language.getInstance();
        if (searchIndex == null || searchRegistries != registries || searchLanguage != language
                || !searchAliases.equals(aliases)) {
            Set<String> variants = new LinkedHashSet<>();
            registries.lookupOrThrow(Registries.POTION).listElementIds().forEach(key -> {
                for (String item : POTION_ITEMS) {
                    variants.add(item + "@" + variantId(key.identifier()));
                }
            });
            registries.lookup(Registries.ENCHANTMENT).ifPresent(registry -> registry.listElements().forEach(holder -> {
                for (int level = 1; level <= holder.value().getMaxLevel(); level++) {
                    variants.add("enchanted_book@" + variantId(holder.key().identifier()) + "=" + level);
                }
            }));
            searchIndex = build(variants, aliases);
            searchRegistries = registries;
            searchLanguage = language;
            searchAliases = aliases;
        }
        return searchIndex;
    }

    static void addVariant(ItemNameIndex index, String key) {
        int at = key.indexOf('@');
        if (at > 0) {
            variantNames(key.substring(0, at), key.substring(at + 1)).forEach(name -> index.add(key, name));
        }
    }

    private static String variantId(Identifier id) {
        return id.getNamespace().equals("minecraft") ? id.getPath() : id.toString();
    }

    private static ItemNameIndex build(Set<String> priceKeys, Map<String, List<String>> aliases) {
        loadLanguages();
        ItemNameIndex out = new ItemNameIndex(Map.of());
        for (Map.Entry<net.minecraft.resources.ResourceKey<Item>, Item> e : BuiltInRegistries.ITEM.entrySet()) {
            Identifier id = e.getKey().identifier();
            if (!"minecraft".equals(id.getNamespace()) || e.getValue() == Items.AIR) {
                continue;
            }
            String path = id.getPath();
            for (String name : itemNames(e.getValue())) {
                out.add(path, name);
            }
        }
        priceKeys.forEach(key -> addVariant(out, key));
        SignSearch.tradeNames().forEach((id, names) -> names.forEach(n -> out.add(id, n)));
        hintAliases().forEach((id, names) -> names.forEach(n -> out.add(id, n)));
        aliases.forEach((id, names) -> {
            String path = id.startsWith("minecraft:") ? id.substring("minecraft:".length()) : id;
            if (names != null) {
                names.forEach(n -> out.add(path, n));
            }
        });
        return out;
    }

    private static void loadLanguages() {
        if (ru != null && en != null) {
            return;
        }
        var client = Minecraft.getInstance();
        if (client == null) {
            ru = en = Language.getInstance();
            return;
        }
        var rm = client.getResourceManager();
        try {
            ru = ClientLanguage.loadFrom(rm, List.of("ru_ru"), false);
            en = ClientLanguage.loadFrom(rm, List.of("en_us"), false);
        } catch (RuntimeException ex) {
            Ppltrades.LOGGER.warn("Не удалось загрузить названия предметов: {}", ex.toString());
            ru = Language.getInstance();
            en = Language.getInstance();
        }
    }

    private static Set<String> itemNames(Item item) {
        Set<String> names = new LinkedHashSet<>();
        String id = item.getDescriptionId();
        String disc = discSongId(id);
        for (Language lang : new Language[]{ru, en, Language.getInstance()}) {
            if (lang != null && lang.has(id)) {
                String name = lang.getOrDefault(id);
                String song = discSong(disc, lang);
                if (song != null) {
                    names.add(name + " " + song);
                    names.add(song + " " + name);
                }
                names.add(name);
            }
        }
        return names;
    }

    private static final String DISC_PREFIX = "item.minecraft.music_disc_";

    /** «item.minecraft.music_disc_pigstep» → «pigstep»; null, если это не пластинка. */
    static String discSongId(String descriptionId) {
        return descriptionId.startsWith(DISC_PREFIX) ? descriptionId.substring(DISC_PREFIX.length()) : null;
    }

    /**
     * Название композиции пластинки без автора: «Lena Raine - Pigstep» → «Pigstep». Все пластинки в игре
     * называются одинаково («Пластинка»), поэтому без композиции табличка не говорит, что продаётся.
     */
    static String discSong(String songId, Language lang) {
        if (songId == null || lang == null) {
            return null;
        }
        String key = "jukebox_song.minecraft." + songId;
        return lang.has(key) ? songTitle(lang.getOrDefault(key)) : null;
    }

    static String songTitle(String description) {
        String title = description.replaceFirst("^.*\\s[-–—]\\s", "").strip();
        return title.isEmpty() ? null : title;
    }

    private static String withSong(Item item, String name, Language lang) {
        String song = discSong(discSongId(item.getDescriptionId()), lang);
        return song == null ? name : name + " " + song;
    }

    static Set<String> enchantmentNames(String enchantment) {
        loadLanguages();
        Set<String> names = new LinkedHashSet<>();
        String key = enchantmentDescriptionKey(enchantment);
        for (Language language : new Language[]{ru, en, Language.getInstance()}) {
            if (language.has(key)) {
                names.add(language.getOrDefault(key));
            }
        }
        return names;
    }

    static Set<String> bookOfferNames(String enchantment, int level, boolean implicitLevel) {
        Set<String> names = new LinkedHashSet<>();
        String roman = level < ROMAN.length ? ROMAN[level] : Integer.toString(level);
        for (String name : enchantmentNames(enchantment)) {
            names.add(name + " " + level);
            names.add(name + " " + roman);
            if (implicitLevel) {
                names.add(name);
            }
        }
        for (String alias : hintAliases().getOrDefault("enchanted_book@" + enchantment + "=" + level, List.of())) {
            String normalized = ItemNameIndex.normalize(alias);
            if (implicitLevel || normalized.endsWith(" " + level) || normalized.endsWith(" " + roman)) {
                names.add(alias);
            }
        }
        return names;
    }

    static int romanBookLevel(String numeral) {
        for (int level = 1; level < ROMAN.length; level++) {
            if (ROMAN[level].equals(numeral)) {
                return level;
            }
        }
        return 0;
    }

    private static String enchantmentDescriptionKey(String enchantment) {
        return "enchantment." + (enchantment.contains(":") ? enchantment.replace(':', '.') : "minecraft." + enchantment);
    }

    /** Названия варианта: «Починка», «Эффективность 5», «Эффективность V», «Зелье скорости». */
    private static List<String> variantNames(String item, String variant) {
        List<String> out = new ArrayList<>();
        if (item.equals("enchanted_book")) {
            List<String> ruParts = new ArrayList<>();
            List<String> enParts = new ArrayList<>();
            List<String> romanParts = new ArrayList<>();
            for (String part : variant.split(",")) {
                int eq = part.indexOf('=');
                if (eq < 0) {
                    return out;
                }
                String ench = part.substring(0, eq);
                String level = part.substring(eq + 1);
                String langKey = enchantmentDescriptionKey(ench);
                String ruName = ru != null && ru.has(langKey) ? ru.getOrDefault(langKey) : null;
                String enName = en != null && en.has(langKey) ? en.getOrDefault(langKey) : null;
                if (ruName == null && enName == null) {
                    return out;
                }
                boolean leveled = !level.equals("1");
                String roman = level.matches("\\d") ? ROMAN[Integer.parseInt(level)] : level;
                if (ruName != null) {
                    ruParts.add(leveled ? ruName + " " + level : ruName);
                    romanParts.add(leveled ? ruName + " " + roman : ruName);
                }
                if (enName != null) {
                    enParts.add(leveled ? enName + " " + level : enName);
                }
            }
            for (List<String> parts : List.of(ruParts, enParts, romanParts)) {
                if (!parts.isEmpty()) {
                    out.add(String.join(" ", parts));
                }
            }
            if (!ruParts.isEmpty()) {
                out.add("книга " + String.join(" ", ruParts));
            }
            return out;
        }
        if (item.equals("potion") || item.equals("splash_potion") || item.equals("lingering_potion")
                || item.equals("tipped_arrow")) {
            String effect = variant.replaceFirst("^(strong|long)_", "");
            String langKey = "item.minecraft." + item + ".effect." + effect;
            for (Language lang : new Language[]{ru, en}) {
                if (lang != null && lang.has(langKey)) {
                    String name = lang.getOrDefault(langKey);
                    out.add(variant.startsWith("strong_") ? name + " 2" : variant.startsWith("long_") ? name + " долгое" : name);
                }
            }
        }
        return out;
    }

    private static Map<String, List<String>> hintAliasesCache;

    private static Map<String, List<String>> hintAliases() {
        if (hintAliasesCache == null) {
            hintAliasesCache = loadHintAliases();
        }
        return hintAliasesCache;
    }

    private static Map<String, List<String>> loadHintAliases() {
        try (var in = SignNames.class.getResourceAsStream("/assets/ppltrades/sign_hint_aliases.json")) {
            if (in == null) {
                return Map.of();
            }
            return new Gson().fromJson(new InputStreamReader(in, StandardCharsets.UTF_8),
                    new TypeToken<Map<String, List<String>>>() {});
        } catch (Exception e) {
            Ppltrades.LOGGER.warn("Не удалось загрузить sign_hint_aliases.json: {}", e.toString());
            return Map.of();
        }
    }

    /** Предмет ключа или null. */
    static Item item(String key) {
        String path = key.contains("@") ? key.substring(0, key.indexOf('@')) : key;
        Identifier id = Identifier.tryParse("minecraft:" + path);
        return id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
    }

    static ItemStack icon(String key) {
        Item item = item(key);
        return item == null ? ItemStack.EMPTY : new ItemStack(item);
    }

    static ItemStack variantIcon(String key, HolderLookup.Provider registries) {
        ItemStack stack = icon(key);
        int at = key.indexOf('@');
        if (stack.isEmpty() || at < 0) {
            return stack;
        }
        String variant = key.substring(at + 1);
        if (stack.is(Items.ENCHANTED_BOOK)) {
            var enchantments = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
            var registry = registries.lookupOrThrow(Registries.ENCHANTMENT);
            for (String enchantment : variant.split(",")) {
                int equals = enchantment.indexOf('=');
                Identifier id = Identifier.parse(enchantment.substring(0, equals));
                int level = Integer.parseInt(enchantment.substring(equals + 1));
                registry.get(ResourceKey.create(Registries.ENCHANTMENT, id))
                        .ifPresent(holder -> enchantments.set(holder, level));
            }
            stack.set(DataComponents.STORED_ENCHANTMENTS, enchantments.toImmutable());
        } else if (POTION_ITEMS.contains(key.substring(0, at))) {
            registries.lookupOrThrow(Registries.POTION).get(ResourceKey.create(Registries.POTION, Identifier.parse(variant)))
                    .ifPresent(holder -> stack.set(DataComponents.POTION_CONTENTS, new PotionContents(holder)));
        }
        return stack;
    }

    static int maxStack(String key) {
        Item item = item(key);
        return item == null ? 64 : Math.max(1, item.getDefaultMaxStackSize());
    }

    /** Название на языке игры: «Незеритовый слиток», «Зачарованная книга: Починка». */
    static String displayName(String key) {
        Item item = item(key);
        String base = item == null ? key : I18n.get(item.getDescriptionId());
        int at = key.indexOf('@');
        if (at < 0) {
            return item == null ? base : withSong(item, base, Language.getInstance());
        }
        String variant = key.substring(at + 1);
        if (key.startsWith("enchanted_book@")) {
            List<String> parts = new ArrayList<>();
            for (String part : variant.split(",")) {
                int eq = part.indexOf('=');
                if (eq < 0) {
                    continue;
                }
                String ench = part.substring(0, eq);
                String langKey = enchantmentDescriptionKey(ench);
                String level = part.substring(eq + 1);
                String name = I18n.get(langKey);
                String levelKey = "enchantment.level." + level;
                parts.add(level.equals("1") ? name : name + " " + (Language.getInstance().has(levelKey) ? I18n.get(levelKey) : level));
            }
            return String.join(", ", parts);
        }
        String effect = variant.replaceFirst("^(strong|long)_", "");
        String langKey = "item.minecraft." + key.substring(0, at) + ".effect." + effect;
        String name = Language.getInstance().has(langKey) ? I18n.get(langKey) : base + " (" + variant + ")";
        return variant.startsWith("strong_") ? name + " II" : name;
    }

    /**
     * Название для таблички по-русски (на PepeLand таблички пишут по-русски при любом языке клиента),
     * разбитое на 1–2 строки, чтобы влезло по ширине. Если полное название не влезает — короткое торговое,
     * которое однозначно распознаётся обратно. Пустой список, если подобрать не удалось.
     */
    static List<String> signName(String key, net.minecraft.client.gui.Font font, int maxWidth) {
        loadLanguages();
        List<String> candidates = new ArrayList<>();
        String full = russianName(key);
        if (full != null) {
            candidates.add(full);
        }
        // только выверенные названия: в общем словаре поиска есть и опечатки с реальных табличек
        List<String> aliases = new ArrayList<>(hintAliases().getOrDefault(key, List.of()));
        aliases.sort(java.util.Comparator.comparingInt(String::length).reversed());
        for (String alias : aliases) {
            var found = index().search(alias, false, SignNames::popularity, 1);
            if (!found.isEmpty() && found.getFirst().key().equals(key)) {
                candidates.add(alias);
            }
        }
        String shown = displayName(key);
        candidates.add(shown);
        for (int abbreviate = 0; abbreviate <= 3; abbreviate++) {
            for (String raw : candidates) {
                String c = capitalize(abbreviate(raw.strip(), abbreviate));
                if (font.width(c) <= maxWidth) {
                    return List.of(c);
                }
                List<String> two = split(c, font, maxWidth);
                if (two != null) {
                    return two;
                }
            }
        }
        return List.of();
    }

    /** Сокращает {@code count} длинных слов, кроме последнего (существительного): «глубинный» → «глуб.». */
    static String abbreviate(String text, int count) {
        if (count == 0) {
            return text;
        }
        String[] words = text.split(" ");
        int done = 0;
        for (int i = words.length - 2; i >= 0 && done < count; i--) {
            if (words[i].length() > 6 && !words[i].endsWith(".")) {
                words[i] = words[i].substring(0, 4) + ".";
                done++;
            }
        }
        return String.join(" ", words);
    }

    /** Две строки примерно равной длины, обе по ширине, или null. */
    private static List<String> split(String text, net.minecraft.client.gui.Font font, int maxWidth) {
        List<String> best = null;
        int bestDiff = Integer.MAX_VALUE;
        for (int i = 1; i < text.length(); i++) {
            if (text.charAt(i) != ' ') {
                continue;
            }
            String a = text.substring(0, i).strip();
            String b = text.substring(i + 1).strip();
            if (a.isEmpty() || b.isEmpty() || font.width(a) > maxWidth || font.width(b) > maxWidth) {
                continue;
            }
            int diff = Math.abs(font.width(a) - font.width(b));
            if (diff < bestDiff) {
                bestDiff = diff;
                best = List.of(a, b);
            }
        }
        return best;
    }

    private static String capitalize(String s) {
        return s.isEmpty() ? s : s.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + s.substring(1);
    }

    /** Русское название ключа: «Незеритовый слиток», «Починка», «Эффективность 5», «Зелье стремительности». */
    static String russianName(String key) {
        loadLanguages();
        if (ru == null) {
            return null;
        }
        int at = key.indexOf('@');
        if (at < 0) {
            Item item = item(key);
            return item != null && ru.has(item.getDescriptionId())
                    ? withSong(item, ru.getOrDefault(item.getDescriptionId()), ru) : null;
        }
        String base = key.substring(0, at);
        String variant = key.substring(at + 1);
        if (base.equals("enchanted_book")) {
            List<String> parts = new ArrayList<>();
            for (String part : variant.split(",")) {
                int eq = part.indexOf('=');
                if (eq < 0) {
                    return null;
                }
                String ench = part.substring(0, eq);
                String langKey = enchantmentDescriptionKey(ench);
                if (!ru.has(langKey)) {
                    return null;
                }
                String level = part.substring(eq + 1);
                parts.add(level.equals("1") ? ru.getOrDefault(langKey) : ru.getOrDefault(langKey) + " " + level);
            }
            return String.join(" + ", parts);
        }
        String effect = variant.replaceFirst("^(strong|long)_", "");
        String langKey = "item.minecraft." + base + ".effect." + effect;
        if (!ru.has(langKey)) {
            return null;
        }
        String name = ru.getOrDefault(langKey);
        return variant.startsWith("strong_") ? name + " 2" : variant.startsWith("long_") ? name + " (долг.)" : name;
    }

    /** Надбавка к оценке: популярные на рынке товары и товары из категорий ТЗ при равных названиях выше. */
    static double popularity(String key) {
        Map<PriceStats.Window, PriceStats.Trend> stats = PriceApi.getPrices(key);
        double bonus = 0;
        if (stats != null) {
            PriceStats.Trend week = stats.get(PriceStats.Window.WEEK);
            int n = week == null || week.current() == null ? 1 : week.current().n();
            bonus += Math.min(0.08, 0.035 * Math.log10(1 + n));
        }
        String path = key.contains("@") ? key.substring(0, key.indexOf('@')) : key;
        if (TradeCategories.get(path) != null) {
            bonus += 0.01;
        }
        return bonus;
    }
}
