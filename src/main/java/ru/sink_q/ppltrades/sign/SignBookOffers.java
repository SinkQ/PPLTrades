package ru.sink_q.ppltrades.sign;

import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Matches complete enchantment names and levels in the title of each offer on a sign. */
final class SignBookOffers {
    private static final String BOOK = "enchanted_book@";
    private static final Pattern BOOK_PREFIX =
            Pattern.compile("^(?:(?:чародейская|зачарованная) книга|книга|enchanted book|book) ");
    private static final Pattern LEVEL_SUFFIX = Pattern.compile("(?U)\\b([0-9]+|[ivx]+) (?:лвл|уровень|ур|lvl)\\b");
    private static final Comparator<SignOfferParser.Offer> PRICE_ORDER =
            Comparator.comparingInt(SignOfferParser.Offer::line).thenComparingInt(SignOfferParser.Offer::start);

    private record NamedPrice(Set<String> enchantments, SignOfferParser.Offer price) {}

    private final HolderLookup.Provider registries;
    private final Set<String> target;
    private final Map<String, String> names = new HashMap<>();

    SignBookOffers(HolderLookup.Provider registries, String variant) {
        this.registries = registries;
        target = Set.of(variant.split(","));
        registries.lookup(Registries.ENCHANTMENT).ifPresent(registry -> registry.listElements().forEach(holder -> {
            var id = holder.key().identifier();
            String enchantment = id.getNamespace().equals("minecraft") ? id.getPath() : id.toString();
            int maxLevel = holder.value().getMaxLevel();
            if (maxLevel > 1) {
                SignNames.enchantmentNames(enchantment).forEach(name -> addName(name, enchantment + "="));
            }
            for (int level = 1; level <= maxLevel; level++) {
                addNames(enchantment, level, maxLevel == 1);
            }
            for (String part : target) {
                if (part.startsWith(enchantment + "=")) {
                    int level = Integer.parseInt(part.substring(enchantment.length() + 1));
                    if (level > maxLevel) {
                        addNames(enchantment, level, false);
                    }
                }
            }
        }));
    }

    private void addNames(String enchantment, int level, boolean implicitLevel) {
        String variant = enchantment + "=" + level;
        SignNames.bookOfferNames(enchantment, level, implicitLevel).forEach(name -> addName(name, variant));
    }

    private void addName(String name, String variant) {
        names.merge(normalize(name), variant, (first, second) -> first.equals(second) ? first : "");
    }

    SignSearchOffer.Listing inspect(List<String> side, BarrelContents contents) {
        var offers = SignOfferParser.searchOffers(side);
        if (offers.isEmpty()) {
            var fallback = SignOfferParser.parse(side);
            var parts = SignLint.parts(side, fallback, null);
            if (fallback != null) {
                var heading = title(side, 0, 0, fallback.line(), fallback.start());
                return listing(side, parts, contents, confirmLevels(enchantments(heading), contents), List.of());
            }
            // A correctly titled book may be advertised without a readable price.
            for (int line = side.size() - 1; line >= 0; line--) {
                var heading = title(side, 0, 0, line, side.get(line).length());
                var result = listing(side, parts, contents, confirmLevels(enchantments(heading), contents), List.of());
                if (result != null) {
                    return result;
                }
            }
            return null;
        }

        List<NamedPrice> namedPrices = new ArrayList<>();
        int line = 0;
        int offset = 0;
        for (var price : offers.stream().sorted(PRICE_ORDER).toList()) {
            var heading = title(side, line, offset, price.line(), price.start());
            var enchantments = enchantments(heading);
            String priceLine = side.get(price.line());
            if ((enchantments.isEmpty() || missingLevel(enchantments))
                    && !priceLine.substring(line == price.line() ? offset : 0, price.start()).isBlank()) {
                var adjusted = SignOfferParser.priceAfterBareQuantity(priceLine, price);
                if (adjusted != null) {
                    var leveled = enchantments(heading + " " + priceLine.substring(price.start(), adjusted.start()));
                    if (!leveled.isEmpty()) {
                        enchantments = leveled;
                        price = adjusted;
                    }
                }
            }
            namedPrices.add(new NamedPrice(confirmLevels(enchantments, contents), price));
            line = price.line();
            offset = price.end();
        }

        var matches = namedPrices.stream().filter(entry -> entry.enchantments().containsAll(target)).toList();
        if (matches.isEmpty()) {
            return null;
        }
        var exact = matches.stream().filter(entry -> entry.enchantments().equals(target)).toList();
        if (!exact.isEmpty()) {
            matches = exact;
        }
        var selected = matches.getFirst().enchantments();
        boolean ambiguous = namedPrices.stream().anyMatch(entry -> entry.enchantments().isEmpty())
                || matches.stream().anyMatch(entry -> !entry.enchantments().equals(selected));
        var prices = ambiguous ? List.<SignOfferParser.Offer>of() : matches.stream().map(NamedPrice::price).toList();
        var parts = SignLint.parts(side, namedPrices.getFirst().price(), null);
        return listing(side, parts, contents, selected, prices);
    }

    private SignSearchOffer.Listing listing(List<String> side, SignLint.Parts parts, BarrelContents contents,
                                           Set<String> enchantments, List<SignOfferParser.Offer> prices) {
        if (!enchantments.containsAll(target)) {
            return null;
        }
        var product = missingLevel(enchantments) ? null
                : SignProduct.of(BOOK + String.join(",", enchantments), contents, registries);
        return SignSearchOffer.listing(side, parts, contents, product, prices);
    }

    private static Set<String> confirmLevels(Set<String> advertised, BarrelContents contents) {
        if (!missingLevel(advertised)) {
            return advertised;
        }
        var matches = contents.products().keySet().stream().filter(key -> key.startsWith(BOOK))
                .map(key -> Set.of(key.substring(BOOK.length()).split(",")))
                .filter(variant -> variant.size() == advertised.size() && advertised.stream().allMatch(part ->
                        part.endsWith("=") ? variant.stream().anyMatch(enchantment -> enchantment.startsWith(part))
                                : variant.contains(part)))
                .limit(2).toList();
        return matches.size() == 1 ? new TreeSet<>(matches.getFirst()) : advertised;
    }

    private static boolean missingLevel(Set<String> enchantments) {
        return enchantments.stream().anyMatch(part -> part.endsWith("="));
    }

    private static String title(List<String> side, int line, int offset, int lastLine, int end) {
        StringBuilder text = new StringBuilder();
        while (line < lastLine) {
            text.append(side.get(line).substring(offset)).append(' ');
            line++;
            offset = 0;
        }
        return text.append(side.get(lastLine), offset, end).toString();
    }

    private Set<String> enchantments(String raw) {
        String heading = normalize(raw);
        Map<String, String> recognized = new HashMap<>();
        for (int start = 0; start < heading.length();) {
            int end = heading.length();
            String variant = names.get(heading.substring(start, end));
            while (variant == null) {
                end = heading.lastIndexOf(' ', end - 1);
                if (end <= start) {
                    return Set.of();
                }
                variant = names.get(heading.substring(start, end));
            }
            if (variant.isEmpty()) {
                return Set.of();
            }
            String id = variant.substring(0, variant.lastIndexOf('='));
            String previous = recognized.putIfAbsent(id, variant);
            if (previous != null && !previous.equals(variant)) {
                return Set.of();
            }
            start = end + 1;
        }
        return new TreeSet<>(recognized.values());
    }

    private static String normalize(String title) {
        String normalized = BOOK_PREFIX.matcher(ItemNameIndex.normalize(SignOfferParser.asciiDigits(title))).replaceFirst("");
        return LEVEL_SUFFIX.matcher(normalized).replaceAll("$1");
    }
}
