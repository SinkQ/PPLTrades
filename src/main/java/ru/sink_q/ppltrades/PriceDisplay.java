package ru.sink_q.ppltrades;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.PpltradesConfig.PriceUnit;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.List;
import java.util.Locale;
import java.util.function.ToIntFunction;

/** Presentation only: received prices and calculations remain in diamonds. */
public final class PriceDisplay {
    private static final int DIAMONDS_PER_BLOCK = 9;
    private static final BigDecimal BLOCK = BigDecimal.valueOf(DIAMONDS_PER_BLOCK);

    private PriceDisplay() {}

    public static int quantity(PriceUnit unit, int maxStack, double diamondsPerPiece) {
        return unit == PriceUnit.AUTO && maxStack > 1 && diamondsPerPiece < 1 ? maxStack : unit.size(maxStack);
    }

    static MutableComponent currencyLabel(PriceCurrency currency) {
        return Component.translatable("ppltrades.price.currency." + currency.name().toLowerCase(Locale.ROOT));
    }

    static MutableComponent header(int quantity, PriceCurrency currency) {
        return header(quantity, quantity, currency);
    }

    /** "Цена за 1 шт.", "за стак (64)" или "за шалкер (1728)": шалкер — 27 стаков по maxStack. */
    static MutableComponent header(int quantity, int maxStack, PriceCurrency currency) {
        if (quantity == 1) {
            return Component.translatable("ppltrades.tooltip.price.header.piece", currencyLabel(currency));
        }
        return maxStack > 1 && quantity == PpltradesConfig.PriceUnit.SHULKER_STACKS * maxStack
                ? Component.translatable("ppltrades.tooltip.price.header.shulker", quantity, currencyLabel(currency))
                : Component.translatable("ppltrades.tooltip.price.header.stack", quantity, currencyLabel(currency));
    }

    public static MutableComponent format(double diamonds, PriceCurrency currency) {
        if (!Double.isFinite(diamonds) || diamonds < 0) {
            return Component.literal("?");
        }
        return switch (currency) {
            case DIAMONDS -> Component.literal(decimal(diamonds));
            case BLOCKS -> Component.literal(decimal(diamonds / DIAMONDS_PER_BLOCK));
            case MIXED -> mixed(diamonds);
            case EXACT -> exact(rounded(diamonds));
        };
    }

    /** Give narrow tables a break between the two denominations rather than inside a number. */
    static List<Component> tableLines(double diamonds, PriceCurrency currency, int width,
                                      ToIntFunction<Component> measure) {
        Component full = format(diamonds, currency);
        if (currency != PriceCurrency.MIXED || !Double.isFinite(diamonds) || diamonds < 0
                || measure.applyAsInt(full) <= width) {
            return List.of(full);
        }
        var amount = split(diamonds);
        if (amount.blocks().signum() == 0 || amount.remainder().signum() == 0) {
            return List.of(full);
        }
        return List.of(Component.translatable("ppltrades.price.mixed.blocks", amount.blocks().toPlainString()),
                Component.literal("+ ").append(Component.translatable("ppltrades.price.mixed.diamonds",
                        amount.remainder().toPlainString())));
    }

    public static MutableComponent withUnit(double diamonds, PriceCurrency currency) {
        var amount = format(diamonds, currency);
        return currency == PriceCurrency.MIXED || currency == PriceCurrency.EXACT ? amount : amount.append(" ").append(currencyLabel(currency));
    }

    /** Whole-payment prices never show a fraction of a diamond block. */
    public static MutableComponent wholeDiamonds(long diamonds, PriceCurrency currency) {
        if (currency == PriceCurrency.DIAMONDS) {
            return Component.literal(Long.toString(diamonds)).append(" ").append(currencyLabel(currency));
        }
        if (currency == PriceCurrency.EXACT) {
            return exact(BigDecimal.valueOf(diamonds));
        }
        String blocks = Long.toString(diamonds / DIAMONDS_PER_BLOCK);
        String remainder = Long.toString(diamonds % DIAMONDS_PER_BLOCK);
        return currency == PriceCurrency.BLOCKS && remainder.equals("0")
                ? Component.translatable("ppltrades.price.mixed.blocks", blocks)
                : mixed(blocks, remainder);
    }

    /** Валюта из настроек («Валюта цены»): ею пишутся все суммы в моде. */
    public static PriceCurrency currency() {
        PriceCurrency c = PpltradesConfig.get().priceCurrency;
        return c == null ? PriceCurrency.DIAMONDS : c;
    }

    /** Сумма с единицей в валюте из настроек: «180 алм», «20 АБ», «2 АБ + 3 алм». */
    public static String amount(double diamonds) {
        return amount(diamonds, currency());
    }

    /** Цена за штуку или за стак с единицей: «44 алм/шт», «1 АБ + 2 алм/ст». */
    public static String perUnit(double diamonds, boolean stack) {
        return Component.translatable(stack ? "ppltrades.price.per_stack" : "ppltrades.price.per_item",
                amount(diamonds)).getString();
    }

    /**
     * Короткая запись для подписей: целые от 100, десятые от 1, две значащие цифры дешевле.
     * Остаток в «блоки + остаток» меньше девяти, поэтому всегда до десятых.
     */
    public static String amount(double diamonds, PriceCurrency currency) {
        if (!Double.isFinite(diamonds) || diamonds < 0) {
            return "?";
        }
        return switch (currency) {
            case DIAMONDS -> Component.translatable("ppltrades.price.mixed.diamonds", compact(diamonds)).getString();
            case EXACT -> {
                double tenths = Math.round(diamonds * 10) / 10.0;
                long blocks = Math.round(tenths / DIAMONDS_PER_BLOCK);
                yield blocks > 0 && Math.abs(tenths - blocks * DIAMONDS_PER_BLOCK) < 0.05
                        ? Component.translatable("ppltrades.price.mixed.blocks", Long.toString(blocks)).getString()
                        : Component.translatable("ppltrades.price.mixed.diamonds", compact(diamonds)).getString();
            }
            case BLOCKS -> Component.translatable("ppltrades.price.mixed.blocks",
                    compact(diamonds / DIAMONDS_PER_BLOCK)).getString();
            case MIXED -> {
                double tenths = Math.round(diamonds * 10) / 10.0;
                long blocks = (long) Math.floor((tenths + 1e-9) / DIAMONDS_PER_BLOCK);
                if (blocks == 0) {
                    yield Component.translatable("ppltrades.price.mixed.diamonds", compact(diamonds)).getString();
                }
                double rest = Math.round((tenths - blocks * DIAMONDS_PER_BLOCK) * 10) / 10.0;
                yield rest < 0.05
                        ? Component.translatable("ppltrades.price.mixed.blocks", Long.toString(blocks)).getString()
                        : Component.translatable("ppltrades.price.mixed", Long.toString(blocks), compact(rest)).getString();
            }
        };
    }

    static String compact(double value) {
        if (value >= 100) {
            return Long.toString(Math.round(value));
        }
        if (value >= 1) {
            String s = String.format(Locale.ROOT, "%.1f", value);
            return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
        }
        if (value == 0) {
            return "0";
        }
        return new BigDecimal(value).round(new MathContext(2, RoundingMode.HALF_UP)).stripTrailingZeros().toPlainString();
    }

    private static MutableComponent mixed(double diamonds) {
        var amount = split(diamonds);
        return mixed(amount.blocks().toPlainString(), amount.remainder().toPlainString());
    }

    private static MutableComponent mixed(String blocks, String remainder) {
        if (blocks.equals("0")) {
            return Component.translatable("ppltrades.price.mixed.diamonds", remainder);
        }
        if (remainder.equals("0")) {
            return Component.translatable("ppltrades.price.mixed.blocks", blocks);
        }
        return Component.translatable("ppltrades.price.mixed", blocks, remainder);
    }

    /** Блоки только без остатка: 18 → «2 АБ», 19 → «19 алм», 0 → «0 алм». */
    private static MutableComponent exact(BigDecimal diamonds) {
        BigDecimal[] split = diamonds.divideAndRemainder(BLOCK);
        if (diamonds.signum() > 0 && split[1].signum() == 0) {
            return Component.translatable("ppltrades.price.mixed.blocks", split[0].setScale(0).toPlainString());
        }
        return Component.translatable("ppltrades.price.mixed.diamonds", diamonds.stripTrailingZeros().toPlainString());
    }

    private record MixedAmount(BigDecimal blocks, BigDecimal remainder) {}

    private static MixedAmount split(double diamonds) {
        // Round first so, e.g., 17.999 is shown as 2 blocks rather than 1 block + 9 diamonds.
        BigDecimal[] split = rounded(diamonds).divideAndRemainder(BLOCK);
        return new MixedAmount(split[0].setScale(0), split[1].stripTrailingZeros());
    }

    private static String decimal(double value) {
        return rounded(value).toPlainString();
    }

    private static BigDecimal rounded(double value) {
        BigDecimal d = BigDecimal.valueOf(value);
        return (value >= 1 ? d.setScale(2, RoundingMode.HALF_UP) : d.round(new MathContext(2, RoundingMode.HALF_UP)))
                .stripTrailingZeros();
    }
}
