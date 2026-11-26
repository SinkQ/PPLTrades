package ru.sink_q.ppltrades;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;

import java.util.Arrays;
import java.util.Objects;

public final class PriceDisplayTest {
    public static void main(String[] args) {
        equal("20", PriceDisplay.format(20, PriceCurrency.DIAMONDS).getString());
        equal("2", PriceDisplay.format(18, PriceCurrency.BLOCKS).getString());
        equal("0.11", PriceDisplay.format(1, PriceCurrency.BLOCKS).getString());
        equal("2.22", PriceDisplay.format(20, PriceCurrency.BLOCKS).getString());
        equal("64", PriceDisplay.format(9 * 64, PriceCurrency.BLOCKS).getString());
        translation(PriceDisplay.format(20, PriceCurrency.MIXED), "ppltrades.price.mixed", "2", "2");
        translation(PriceDisplay.format(9.25, PriceCurrency.MIXED), "ppltrades.price.mixed", "1", "0.25");
        translation(PriceDisplay.format(17.999, PriceCurrency.MIXED), "ppltrades.price.mixed.blocks", "2");
        translation(PriceDisplay.format(4, PriceCurrency.MIXED), "ppltrades.price.mixed.diamonds", "4");
        translation(PriceDisplay.format(0, PriceCurrency.MIXED), "ppltrades.price.mixed.diamonds", "0");
        translation(PriceDisplay.wholeDiamonds(1, PriceCurrency.BLOCKS), "ppltrades.price.mixed.diamonds", "1");
        translation(PriceDisplay.wholeDiamonds(19, PriceCurrency.BLOCKS), "ppltrades.price.mixed", "2", "1");
        translation(PriceDisplay.wholeDiamonds(18, PriceCurrency.BLOCKS), "ppltrades.price.mixed.blocks", "2");
        for (PriceCurrency currency : PriceCurrency.values()) {
            equal("?", PriceDisplay.format(Double.POSITIVE_INFINITY, currency).getString());
            equal("?", PriceDisplay.format(Double.NaN, currency).getString());
            equal("?", PriceDisplay.format(-1, currency).getString());
        }
        translation(PriceDisplay.header(1, PriceCurrency.BLOCKS), "ppltrades.tooltip.price.header.piece",
                Component.translatable("ppltrades.price.currency.blocks"));
        translation(PriceDisplay.header(64, PriceCurrency.MIXED), "ppltrades.tooltip.price.header.stack",
                64, Component.translatable("ppltrades.price.currency.mixed"));
    }

    private static void translation(Component component, String key, Object... args) {
        if (!(component.getContents() instanceof TranslatableContents text)
                || !key.equals(text.getKey()) || !Arrays.equals(args, text.getArgs())) {
            throw new AssertionError("Expected " + key + " " + Arrays.toString(args) + ", got " + component);
        }
    }

    private static void equal(String expected, String actual) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError("Expected " + expected + ", got " + actual);
        }
    }
}
