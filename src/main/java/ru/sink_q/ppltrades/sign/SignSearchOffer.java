package ru.sink_q.ppltrades.sign;

import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.PpltradesConfig.PriceUnit;
import ru.sink_q.ppltrades.PriceDisplay;

import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

record SignSearchOffer(SignProduct product, int packSize, double payment) {
    private static final Pattern PLAYER_NAME = Pattern.compile("[A-Za-z0-9_]{3,16}");

    record Listing(SignSearchOffer offer, boolean observedEmpty, String seller, String productKey) {}

    static Listing inspect(List<String> side, BarrelContents contents, Function<String, SignProduct> findProduct) {
        List<SignOfferParser.Offer> offers = SignOfferParser.searchOffers(side);
        var first = offers.isEmpty() ? SignOfferParser.parse(side) : offers.getFirst();
        SignLint.Parts parts = SignLint.parts(side, first, null);
        SignProduct product = findProduct.apply(parts.name());
        return listing(side, parts, contents, product, offers);
    }

    static Listing listing(List<String> side, SignLint.Parts parts, BarrelContents contents,
                           SignProduct product, List<SignOfferParser.Offer> offers) {
        String seller = parts.nickLine() < 0 ? null : primarySeller(side.get(parts.nickLine()));
        String key = product == null ? null : product.key();
        return new Listing(price(offers, product), contents.seenWithout(key), seller, key);
    }

    private static String primarySeller(String line) {
        String name = SignLint.stripDecor(line.split("[/,&]", 2)[0].strip());
        return PLAYER_NAME.matcher(name).matches() ? name : null;
    }

    private static SignSearchOffer price(List<SignOfferParser.Offer> offers, SignProduct product) {
        if (offers.isEmpty() || product == null || product.icon().isEmpty()) {
            return null;
        }
        var first = offers.getFirst();
        int pack = packSize(first, product);
        if (pack <= 0) {
            return null;
        }
        double payment = first.priceDiamonds();
        for (var offer : offers) {
            if (packSize(offer, product) != pack || Math.abs(offer.priceDiamonds() - payment) >= 1e-6) {
                return null;
            }
        }
        return new SignSearchOffer(product, pack, payment);
    }

    double diamondsPerPiece() {
        return payment / packSize;
    }

    private static int packSize(SignOfferParser.Offer offer, SignProduct product) {
        if (offer.form() == SignOfferParser.Form.NO_CURRENCY || !offer.wholePrice()
                || offer.unit() == SignOfferParser.Unit.SLOT && product.slotSize() == null && product.maxStack() > 1) {
            return -1;
        }
        return offer.packSize(product.maxStack(), product.slotSize());
    }

    record Label(ItemStack item, String diamonds, int quantity, Component accessibleText) {
        boolean priced() {
            return quantity > 0;
        }

        String quantityText() {
            return " — " + quantity;
        }
    }

    static Label label(SignSearchOffer offer, PriceUnit unit, char decimalSeparator) {
        if (offer == null) {
            return new Label(ItemStack.EMPTY, "", 0, Component.translatable("ppltrades.sign_search.unknown_price"));
        }
        int quantity = PriceDisplay.quantity(unit, offer.product.maxStack(), offer.payment / offer.packSize);
        String diamonds = PriceDisplay.format(offer.payment * quantity / offer.packSize, PriceCurrency.DIAMONDS)
                .getString().replace('.', decimalSeparator);
        return new Label(offer.product.icon(), diamonds, quantity, Component.translatable(
                "ppltrades.sign_search.price_text", diamonds, quantity, SignNames.displayName(offer.product.key())));
    }
}
