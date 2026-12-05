package ru.sink_q.ppltrades.sign;

import net.minecraft.core.HolderLookup;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToDoubleFunction;
import java.util.regex.Pattern;

/** Uses the offer text to identify the product before borrowing any slot data from a barrel. */
record SignProduct(String key, ItemStack icon, int maxStack, Integer slotSize) {
    static final double DEAL_MIN_CONFIDENCE = 0.55;
    private static final double SEARCH_MIN_CONFIDENCE = 0.76;
    private static final double SEARCH_MARGIN = 0.07;
    private static final Pattern REDSTONE = Pattern.compile("р[еэ]дстоу?н|redstone");

    static String dealKey(String name, SignOfferParser.Offer offer, ItemNameIndex index,
                          BarrelContents contents, ToDoubleFunction<String> popularity) {
        if (namesRedstoneBlock(name, offer)) {
            return "redstone_block";
        }
        var matches = index.search(name, false,
                key -> popularity.applyAsDouble(key) + (contents.products().containsKey(key) ? 0.25 : 0), 1);
        if (!matches.isEmpty() && matches.getFirst().score() >= DEAL_MIN_CONFIDENCE) {
            return matches.getFirst().key();
        }
        var dominant = contents.dominant();
        return dominant == null ? null : dominant.getKey();
    }

    static SignProduct search(String name, SignOfferParser.Offer offer, ItemNameIndex index,
                              BarrelContents contents, HolderLookup.Provider registries) {
        String key = namesRedstoneBlock(name, offer) ? "redstone_block" : searchKey(name, index, contents);
        return key == null ? null : of(key, contents, registries);
    }

    private static boolean namesRedstoneBlock(String name, SignOfferParser.Offer offer) {
        return offer != null && offer.unit() == SignOfferParser.Unit.BLOCK
                && REDSTONE.matcher(ItemNameIndex.normalize(name)).matches();
    }

    static String searchKey(String name, ItemNameIndex index, BarrelContents contents) {
        if (name.isBlank()) {
            return contents.products().size() == 1 ? contents.products().keySet().iterator().next() : null;
        }
        Map<String, ItemNameIndex.Match> matches = new HashMap<>();
        index.search(name, false, null, 8).forEach(match -> matches.put(match.key(), match));
        if (!contents.products().isEmpty()) {
            ItemNameIndex local = new ItemNameIndex(Map.of());
            contents.products().keySet().forEach(key -> SignNames.addVariant(local, key));
            local.search(name, false, null, 8).forEach(match -> matches.merge(match.key(), match,
                    (a, b) -> a.score() >= b.score() ? a : b));
        }
        List<ItemNameIndex.Match> ranked = new ArrayList<>(matches.values());
        ranked.sort(Comparator.comparingDouble(ItemNameIndex.Match::score).reversed()
                .thenComparing(ItemNameIndex.Match::key));
        String normalized = ItemNameIndex.normalize(name);
        var exact = ranked.stream().filter(match -> normalized.equals(match.matchedName())).toList();
        if (exact.size() == 1) {
            return exact.getFirst().key();
        }
        if (ranked.isEmpty() || ranked.getFirst().score() < SEARCH_MIN_CONFIDENCE) {
            return null;
        }
        var best = ranked.getFirst();
        var plausible = exact.isEmpty() ? ranked.stream().filter(match -> match.score() >= SEARCH_MIN_CONFIDENCE
                && best.score() - match.score() < SEARCH_MARGIN).toList() : exact;
        if (plausible.size() == 1) {
            return best.key();
        }
        // Slots may resolve an ambiguous name, but cannot override a clearly stronger name.
        var present = plausible.stream().filter(match -> contents.products().containsKey(match.key())).toList();
        return present.size() == 1 ? present.getFirst().key() : null;
    }

    static SignProduct of(String key, BarrelContents contents, HolderLookup.Provider registries) {
        var seen = contents.products().get(key);
        if (seen != null) {
            return new SignProduct(key, seen.icon(), seen.maxStack(), seen.slotSize());
        }
        ItemStack icon = registries == null ? SignNames.icon(key) : SignNames.variantIcon(key, registries);
        return new SignProduct(key, icon, icon.isEmpty() ? SignNames.maxStack(key) : icon.getMaxStackSize(), null);
    }
}
