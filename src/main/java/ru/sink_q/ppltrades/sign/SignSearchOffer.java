package ru.sink_q.ppltrades.sign;

import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.PpltradesConfig.PriceUnit;
import ru.sink_q.ppltrades.PriceDisplay;

import java.util.List;
import java.util.function.Function;
import java.util.regex.Pattern;

record SignSearchOffer(SignProduct product, int packSize, double payment) {
    private static final Pattern PLAYER_NAME = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Pattern DECIMAL_POINT = Pattern.compile("(?<=\\d)\\.(?=\\d)");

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
        String name = SignNicks.stripDecor(line.split("[/,&]", 2)[0].strip());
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

    record Label(ItemStack item, ItemStack currencyIcon, String price, int quantity, Component accessibleText) {
        boolean priced() {
            return quantity > 0;
        }

        String quantityText() {
            return " — " + quantity;
        }
    }

    static Label label(SignSearchOffer offer, PriceUnit unit, PriceCurrency currency, char decimalSeparator) {
        if (offer == null) {
            return new Label(ItemStack.EMPTY, ItemStack.EMPTY, "", 0,
                    Component.translatable("ppltrades.sign_search.unknown_price"));
        }
        int quantity = PriceDisplay.quantity(unit, offer.product.maxStack(), offer.payment / offer.packSize);
        double diamonds = offer.payment * quantity / offer.packSize;
        ItemStack currencyIcon = switch (currency) {
            case DIAMONDS -> new ItemStack(Items.DIAMOND);
            case BLOCKS -> new ItemStack(Items.DIAMOND_BLOCK);
            case MIXED -> ItemStack.EMPTY;
        };
        String withUnit = DECIMAL_POINT.matcher(PriceDisplay.withUnit(diamonds, currency).getString())
                .replaceAll(Character.toString(decimalSeparator));
        String price = currencyIcon.isEmpty() ? withUnit
                : PriceDisplay.format(diamonds, currency).getString().replace('.', decimalSeparator);
        return new Label(offer.product.icon(), currencyIcon, price, quantity, Component.translatable(
                "ppltrades.sign_search.price_text", withUnit, quantity, SignNames.displayName(offer.product.key())));
    }
}
