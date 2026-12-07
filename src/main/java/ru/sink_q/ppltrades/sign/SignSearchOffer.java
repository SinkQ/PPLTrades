package ru.sink_q.ppltrades.sign;

import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.PpltradesConfig.PriceUnit;
import ru.sink_q.ppltrades.PriceDisplay;

import java.util.List;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

record SignSearchOffer(SignProduct product, int packSize, double payment) {
    private static final Pattern PLAYER_NAME = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Pattern DECIMAL_POINT = Pattern.compile("(?<=\\d)\\.(?=\\d)");

    record Listing(SignSearchOffer offer, boolean observedEmpty, boolean observedInsufficient, String seller,
                   String productKey) {
        boolean hadEnoughStock() {
            return !observedEmpty && !observedInsufficient;
        }
    }

    static Listing inspect(List<String> side, BarrelContents contents,
                           BiFunction<String, SignOfferParser.Offer, SignProduct> findProduct) {
        var parsed = SignOfferParser.inspect(side);
        var first = parsed.offers().isEmpty() ? parsed.first() : parsed.offers().getFirst();
        SignLint.Parts parts = SignLint.parts(side, first, null);
        SignProduct product = findProduct.apply(parts.name(), first);
        return listing(side, parts, contents, product, parsed.offers());
    }

    static Listing listing(List<String> side, SignLint.Parts parts, BarrelContents contents,
                           SignProduct product, List<SignOfferParser.Offer> offers) {
        String seller = parts.nickLine() < 0 ? null : primarySeller(side.get(parts.nickLine()));
        String key = product == null ? null : product.key();
        var price = price(offers, product);
        Integer count = contents.observedCount(key);
        boolean empty = count != null && count == 0;
        boolean insufficient = count != null && count > 0 && price != null && count < price.packSize();
        return new Listing(price, empty, insufficient, seller, key);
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
        int pack = first.tradePackSize(product.maxStack(), product.slotSize());
        if (pack <= 0) {
            return null;
        }
        double payment = first.priceDiamonds();
        for (var offer : offers) {
            if (offer.tradePackSize(product.maxStack(), product.slotSize()) != pack
                    || Math.abs(offer.priceDiamonds() - payment) >= 1e-6) {
                return null;
            }
        }
        return new SignSearchOffer(product, pack, payment);
    }

    double diamondsPerPiece() {
        return payment / packSize;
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
            case MIXED, EXACT -> ItemStack.EMPTY;
        };
        String withUnit = DECIMAL_POINT.matcher(PriceDisplay.withUnit(diamonds, currency).getString())
                .replaceAll(Character.toString(decimalSeparator));
        String price = currencyIcon.isEmpty() ? withUnit
                : PriceDisplay.format(diamonds, currency).getString().replace('.', decimalSeparator);
        return new Label(offer.product.icon(), currencyIcon, price, quantity, Component.translatable(
                "ppltrades.sign_search.price_text", withUnit, quantity, SignNames.displayName(offer.product.key())));
    }
}
