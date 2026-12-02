package ru.sink_q.ppltrades.sign;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;

/**
 * Ползунок «быстрее продать ↔ дороже продать» с тремя рекомендованными точками.
 * Общий для подсказки на табличке и окна предмета (I).
 */
public final class PriceSlider {
    public static final int HEIGHT = 22;
    private static final int C_ACCENT = 0xFF55DD77;
    private static final int C_MUTED = 0xFFA0A8B0;

    private PriceSlider() {
    }

    /**
     * Рисует ползунок и возвращает прямоугольник для мыши {x, y, w, h}.
     *
     * @param ownUnit текущая цена игрока (белая отметка) или null
     */
    public static int[] draw(GuiGraphicsExtractor g, Font font, int x, int y, int width, double value,
                             PriceAdvisor.Anchors anchors, Double ownUnit, boolean highlight) {
        int x0 = x + 3;
        int w = width - 6;
        int trackY = y + 14;
        String[] keys = {"ppltrades.sign.fast", "ppltrades.sign.optimal", "ppltrades.sign.max"};
        double[] at = {PriceAdvisor.FAST_AT, PriceAdvisor.OPTIMAL_AT, PriceAdvisor.MAX_AT};
        for (int i = 0; i < 3; i++) {
            int tx = x0 + (int) Math.round(at[i] * w);
            int left = i == 0 ? x : x0 + (int) Math.round((at[i - 1] + at[i]) / 2 * w) + 1;
            int right = i == at.length - 1 ? x + width
                    : x0 + (int) Math.round((at[i] + at[i + 1]) / 2 * w) - 1;
            String label = Component.translatable(keys[i]).getString();
            if (font.width(label) > right - left) {
                label = font.plainSubstrByWidth(label, Math.max(0, right - left - font.width("…"))) + "…";
            }
            int lw = font.width(label);
            int lx = Math.max(left, Math.min(right - lw, tx - lw / 2));
            boolean near = Math.abs(value - at[i]) < 0.04;
            g.text(font, label, lx, y, near ? C_ACCENT : C_MUTED, false);
            g.fill(tx, trackY - 3, tx + 1, trackY + 4, near ? C_ACCENT : 0xFF8A949E);
        }
        for (int i = 0; i < w; i++) {
            g.fill(x0 + i, trackY, x0 + i + 1, trackY + 2, blend(0xFF3FAF5F, 0xFFD0A040, (double) i / w));
        }
        if (ownUnit != null && anchors != null) {
            int ox = x0 + (int) Math.round(PriceAdvisor.sliderOf(anchors, ownUnit) * w);
            g.fill(ox - 1, trackY - 4, ox + 1, trackY + 6, 0xFFFFFFFF);
        }
        int kx = x0 + (int) Math.round(value * w);
        g.fill(kx - 2, trackY - 4, kx + 3, trackY + 6, 0xFF000000);
        g.fill(kx - 1, trackY - 3, kx + 2, trackY + 5, highlight ? 0xFFFFFFFF : 0xFFD8DEE4);
        return trackBounds(x, y, width);
    }

    public static int[] trackBounds(int x, int y, int width) {
        return new int[]{x, y + 9, width, 12};
    }

    public static boolean contains(int[] track, double mx, double my) {
        return track != null && mx >= track[0] && mx < track[0] + track[2] && my >= track[1] && my < track[1] + track[3];
    }

    /** Значение под курсором с прилипанием к рекомендованным точкам. */
    public static double valueAt(int[] track, double mx) {
        double s = (mx - (track[0] + 3)) / (track[2] - 6);
        for (double a : new double[]{PriceAdvisor.FAST_AT, PriceAdvisor.OPTIMAL_AT, PriceAdvisor.MAX_AT}) {
            if (Math.abs(s - a) < 0.02) {
                s = a;
            }
        }
        return Math.max(0, Math.min(1, s));
    }

    public static double scroll(double value, double scrollY) {
        return Math.max(0, Math.min(1, value + (scrollY > 0 ? 0.025 : -0.025)));
    }

    /** Цена в позиции ползунка, записанная целыми алмазами. */
    public static PriceAdvisor.Quote quote(PriceAdvisor.Anchors anchors, double value, int maxStack, Integer packHint,
                                           int maxPack) {
        if (anchors == null) {
            return null;
        }
        double unit = PriceAdvisor.priceAt(anchors, value);
        // Округление до целых алмазов не должно ставить лот за следующим конкурентом в очереди.
        Double below = PriceAdvisor.nextAbove(anchors, unit);
        PriceAdvisor.Quote q = PriceAdvisor.snap(unit, maxStack, packHint, below, maxPack, anchors.marketPacks());
        return PriceAdvisor.toBlocks(q, below, ru.sink_q.ppltrades.PpltradesConfig.get().priceCurrency);
    }

    public static int speedColor(PriceAdvisor.Speed speed) {
        return switch (speed) {
            case FASTEST, FAST -> C_ACCENT;
            case MEDIUM -> 0xFFD8E070;
            case SLOW -> 0xFFFFC850;
            case VERY_SLOW -> 0xFFFF6060;
        };
    }

    /** «44 алм/шт (или в блоках, по настройке) · впереди 120 шт у 3 продавцов»: покупатели берут самое дешёвое, это очередь. */
    public static Component position(PriceAdvisor.Anchors anchors, double unit, Double weekMedian) {
        PriceAdvisor.Position pos = PriceAdvisor.position(anchors, unit, weekMedian);
        String price = ru.sink_q.ppltrades.PriceDisplay.perUnit(unit, false);
        if (pos.total() == 0) {
            return Component.translatable("ppltrades.sign.position.none", price);
        }
        if (pos.cheaper() == 0) {
            return pos.same() == 0
                    ? Component.translatable("ppltrades.sign.position.first", price)
                    : Component.translatable("ppltrades.sign.position.tie", price, pos.same());
        }
        return Component.translatable("ppltrades.sign.position.queue", price, items(pos.aheadItems()),
                pos.aheadSellers());
    }

    /** 2300 → «2 300». */
    static String items(int n) {
        return String.format(java.util.Locale.ROOT, "%,d", n).replace(',', ' ');
    }

    /** Почему такая цена: «на рынке берут по 32 шт · не учтено 8 аномально дешёвых лотов». */
    public static Component why(PriceAdvisor.Anchors anchors, int maxStack) {
        net.minecraft.network.chat.MutableComponent out = Component.empty();
        Integer pack = anchors.typicalPack();
        if (pack != null) {
            out.append(Component.translatable("ppltrades.sign.why.pack", PriceAdvisor.quantityText(pack, maxStack)));
        }
        if (anchors.outliers() > 0) {
            if (pack != null) {
                out.append(" · ");
            }
            out.append(Component.translatable("ppltrades.sign.why.outliers", anchors.outliers()));
        }
        return out;
    }

    public static Component speed(PriceAdvisor.Speed speed) {
        return Component.translatable("ppltrades.sign.speed." + speed.name().toLowerCase(java.util.Locale.ROOT));
    }

    private static int blend(int a, int b, double t) {
        int r = (int) (((a >> 16) & 0xFF) * (1 - t) + ((b >> 16) & 0xFF) * t);
        int gg = (int) (((a >> 8) & 0xFF) * (1 - t) + ((b >> 8) & 0xFF) * t);
        int bb = (int) ((a & 0xFF) * (1 - t) + (b & 0xFF) * t);
        return 0xFF000000 | r << 16 | gg << 8 | bb;
    }
}
