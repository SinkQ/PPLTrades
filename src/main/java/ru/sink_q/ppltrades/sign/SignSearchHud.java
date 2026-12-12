package ru.sink_q.ppltrades.sign;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.TradeScreenTheme;

final class SignSearchHud {
    private static final int MARGIN = 8;
    private static final int PADDING = 6;
    private static final int ICON_SIZE = 16;
    private static final int ICON_GAP = 4;
    private static final float HINT_SCALE = 0.75f;
    private static final String ELLIPSIS = "…";

    private SignSearchHud() {}

    static void draw(GuiGraphicsExtractor graphics, Font font, SignSearchSession.ItemSummary summary, KeyMapping mode,
                     KeyMapping throughBlocks, KeyMapping highlights, KeyMapping clear, PpltradesConfig config) {
        int y = summary == null ? MARGIN : drawSummary(graphics, font, summary) + 3;
        int spacing = Math.round(font.lineHeight * HINT_SCALE) + 2;
        if ((summary != null || config.signSearchKeyHints) && !clear.isUnbound()) {
            drawHint(graphics, font, clear, "Enter", y, TradeScreenTheme.MUTED);
            y += spacing;
        }
        if (!config.signSearchKeyHints) return;
        drawHint(graphics, font, mode, "[", y, TradeScreenTheme.MUTED);
        drawHint(graphics, font, throughBlocks, "]", y + spacing,
                config.signSearchThroughBlocks ? TradeScreenTheme.ACCENT_TEXT : TradeScreenTheme.MUTED);
        drawHint(graphics, font, highlights, "+", y + spacing * 2,
                config.signSearchHighlights ? TradeScreenTheme.ACCENT_TEXT : TradeScreenTheme.MUTED);
    }

    private static void drawHint(GuiGraphicsExtractor graphics, Font font, KeyMapping key, String defaultName,
                                 int y, int color) {
        Component binding = key.isDefault() ? Component.literal(defaultName) : key.getTranslatedKeyMessage();
        String text = Component.translatable("ppltrades.sign_search.hud.control",
                binding, Component.translatable(key.getName())).getString();
        text = shorten(font, text, (int) ((graphics.guiWidth() - 2 * MARGIN) / HINT_SCALE));
        float x = graphics.guiWidth() - MARGIN - font.width(text) * HINT_SCALE;
        graphics.pose().pushMatrix().translate(Math.round(x), y).scale(HINT_SCALE);
        graphics.text(font, text, 0, 0, color, true);
        graphics.pose().popMatrix();
    }

    private static int drawSummary(GuiGraphicsExtractor graphics, Font font, SignSearchSession.ItemSummary summary) {
        String title = summary.item().getItemName().getString();
        Component found = Component.translatable("ppltrades.sign_search.hud.found", summary.found());
        Component empty = Component.translatable("ppltrades.sign_search.hud.empty", summary.empty());
        Component insufficient = summary.insufficient() == 0 ? null
                : Component.translatable("ppltrades.sign_search.hud.insufficient", summary.insufficient());
        int iconWidth = ICON_SIZE + ICON_GAP;
        int countWidth = Math.max(font.width(found), font.width(empty));
        if (insufficient != null) {
            countWidth = Math.max(countWidth, font.width(insufficient));
        }
        int width = Math.min(graphics.guiWidth() - 2 * MARGIN,
                2 * PADDING + Math.max(iconWidth + font.width(title), countWidth));
        int titleWidth = width - 2 * PADDING - iconWidth;
        title = shorten(font, title, titleWidth);

        int x = graphics.guiWidth() - MARGIN - width;
        int y = MARGIN;
        int textX = x + PADDING;
        int iconY = y + PADDING;
        int foundY = iconY + ICON_SIZE + 3;
        int emptyY = foundY + font.lineHeight + 2;
        int insufficientY = emptyY + font.lineHeight + 2;
        int bottom = (insufficient == null ? emptyY : insufficientY) + font.lineHeight + PADDING;
        TradeScreenTheme.surface(graphics, x, y, width, bottom - y,
                TradeScreenTheme.PANEL, TradeScreenTheme.BORDER);
        graphics.item(summary.item(), textX, iconY);
        graphics.text(font, title, textX + iconWidth, iconY + (ICON_SIZE - font.lineHeight) / 2,
                TradeScreenTheme.TEXT, false);
        graphics.text(font, found, textX, foundY, TradeScreenTheme.TEXT, false);
        graphics.text(font, empty, textX, emptyY, TradeScreenTheme.MUTED, false);
        if (insufficient != null) {
            String detail = shorten(font, insufficient.getString(), width - 2 * PADDING);
            graphics.text(font, detail, textX, insufficientY, TradeScreenTheme.MUTED, false);
        }
        return bottom;
    }

    private static String shorten(Font font, String text, int width) {
        if (width < font.width(ELLIPSIS)) {
            return "";
        }
        return font.width(text) <= width ? text : font.plainSubstrByWidth(text, width - font.width(ELLIPSIS)) + ELLIPSIS;
    }
}
