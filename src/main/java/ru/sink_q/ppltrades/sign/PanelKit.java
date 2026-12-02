package ru.sink_q.ppltrades.sign;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import ru.sink_q.ppltrades.TradeScreenTheme;

/**
 * Общие куски кратких панелей у табличек (оценка сделки, подсказка при редактировании) в стиле окон мода:
 * скруглённая подложка, шапка «иконка + название + серая строка», разделитель, плашка-замечание и строка-кнопка.
 */
final class PanelKit {
    /** Отступ от края панели, как в окнах настроек. */
    static final int PAD = 8;
    static final int HEADER_H = 20;
    static final int DIVIDER_H = 9;
    static final int PILL_H = 14;
    static final int GAP = 4;
    static final int ROW_H = 16;

    /** Плашка-замечание: приглушённо-красная, как опасные кнопки темы. */
    static final int PILL_FILL = 0xFF2A2227;
    static final int PILL_BORDER = TradeScreenTheme.WARNING_BORDER;
    static final int PILL_TEXT = TradeScreenTheme.ERROR;
    /** Предупреждение (не ошибка): те же плашки, но янтарные. */
    static final int WARN_FILL = 0xFF2A261F;
    static final int WARN_BORDER = 0xFF6E5B3A;
    static final int WARN_TEXT = 0xFFF5CF8A;

    private PanelKit() {
    }

    /** Подложка панели; при перетаскивании рамка подсвечивается. */
    static void background(GuiGraphicsExtractor g, int x, int y, int w, int h, boolean active) {
        TradeScreenTheme.surface(g, x, y, w, h, TradeScreenTheme.PANEL, active ? TradeScreenTheme.FOCUS : TradeScreenTheme.BORDER);
    }

    /** Горизонтальная линия 1px посередине полосы высотой {@link #DIVIDER_H}. */
    static void divider(GuiGraphicsExtractor g, int x, int y, int w) {
        g.fill(x, y + DIVIDER_H / 2, x + w, y + DIVIDER_H / 2 + 1, TradeScreenTheme.ROW_BORDER);
    }

    /**
     * Шапка высотой {@link #HEADER_H}: иконка 16px, справа название и под ним серая строка. Без иконки текст
     * начинается от края; без второй строки название стоит по центру шапки.
     */
    static void header(GuiGraphicsExtractor g, Font font, ItemStack icon, Component title, int titleColor,
                       Component sub, int x, int y, int w) {
        int tx = x;
        if (icon != null && !icon.isEmpty()) {
            g.item(icon, x, y + 2);
            tx = x + 20;
        }
        int tw = x + w - tx;
        if (sub == null || sub.getString().isEmpty()) {
            g.text(font, clip(font, title, tw), tx, y + 6, titleColor, false);
            return;
        }
        g.text(font, clip(font, title, tw), tx, y + 1, titleColor, false);
        g.text(font, clip(font, sub, tw), tx, y + 11, TradeScreenTheme.MUTED, false);
    }

    /** Ширина шапки по содержимому. */
    static int headerWidth(Font font, boolean icon, Component title, Component sub) {
        int text = Math.max(font.width(title), sub == null ? 0 : font.width(sub));
        return (icon ? 20 : 0) + text;
    }

    /** Плашка высотой {@link #PILL_H} по ширине текста (не шире {@code maxW}); возвращает её ширину. */
    static int pill(GuiGraphicsExtractor g, Font font, int x, int y, int maxW, Component text,
                    int fill, int border, int textColor) {
        Component shown = clip(font, text, maxW - 10);
        int w = Math.min(maxW, font.width(shown) + 10);
        TradeScreenTheme.surface(g, x, y, w, PILL_H, fill, border);
        g.text(font, shown, x + 5, y + 3, textColor, false);
        return w;
    }

    static int pillWidth(Font font, Component text) {
        return font.width(text) + 10;
    }

    /** Подложка строки-кнопки высотой {@link #ROW_H}: тёмная, при наведении светлее и с яркой рамкой. */
    static void actionRow(GuiGraphicsExtractor g, int x, int y, int w, boolean hover) {
        TradeScreenTheme.surface(g, x, y, w, ROW_H, TradeScreenTheme.highlightFill(false, hover),
                hover ? TradeScreenTheme.BORDER_HOVER : TradeScreenTheme.ROW_BORDER);
    }

    /** Обрезает строку по ширине с «…»; цвета частей при этом теряются, но строка остаётся читаемой. */
    static Component clip(Font font, Component c, int width) {
        if (font.width(c) <= width) {
            return c;
        }
        String cut = font.plainSubstrByWidth(c.getString(), Math.max(0, width - font.width("…")));
        return Component.literal(cut + "…").withStyle(c.getStyle());
    }
}
