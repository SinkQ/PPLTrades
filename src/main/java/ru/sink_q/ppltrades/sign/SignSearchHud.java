package ru.sink_q.ppltrades.sign;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.TradeScreenTheme;

import java.util.ArrayList;
import java.util.List;

final class SignSearchHud {
    private static final int MARGIN = 8;
    private static final int PADDING = 6;
    private static final int ICON_SIZE = 16;
    private static final int ICON_GAP = 4;
    private static final float HINT_SCALE = 0.75f;
    private static final String ELLIPSIS = "…";
    private static final int MAX_NAV_WIDTH = 300;

    private SignSearchHud() {}

    static void draw(GuiGraphicsExtractor graphics, Font font, SignSearchSession.ItemSummary summary, KeyMapping mode,
                     KeyMapping throughBlocks, KeyMapping highlights, KeyMapping clear, KeyMapping targetClear,
                     KeyMapping nextTarget, SignSearchSession.Navigation navigation, boolean searchActive,
                     int number, int total, PpltradesConfig config) {
        boolean showNavigation = config.signSearchNavigationHud && navigation != null;
        if (showNavigation) {
            drawNavigation(graphics, font, navigation, number, total);
        }
        if (!config.signSearchResultsHud) return;
        int y = summary == null ? MARGIN : drawSummary(graphics, font, summary, showNavigation) + 3;
        int spacing = Math.round(font.lineHeight * HINT_SCALE) + 2;
        if (searchActive && (total > 1 || total == 1 && number == 0) && !nextTarget.isUnbound()) {
            drawHint(graphics, font, nextTarget, "\\", y, TradeScreenTheme.ACCENT_TEXT);
            y += spacing;
        }
        if (navigation != null && !targetClear.isUnbound()) {
            drawHint(graphics, font, targetClear, "Backspace", y, TradeScreenTheme.MUTED);
            y += spacing;
        }
        if (searchActive && (summary != null || config.signSearchKeyHints) && !clear.isUnbound()) {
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
        drawHint(graphics, font, binding, Component.translatable(key.getName()), y, color);
    }

    private static void drawHint(GuiGraphicsExtractor graphics, Font font, Component binding, Component action,
                                 int y, int color) {
        String text = Component.translatable("ppltrades.sign_search.hud.control", binding, action).getString();
        text = shorten(font, text, (int) ((graphics.guiWidth() - 2 * MARGIN) / HINT_SCALE));
        float x = graphics.guiWidth() - MARGIN - font.width(text) * HINT_SCALE;
        graphics.pose().pushMatrix().translate(Math.round(x), y).scale(HINT_SCALE);
        graphics.text(font, text, 0, 0, color, true);
        graphics.pose().popMatrix();
    }

    static Component targetLabel(int number, int total) {
        return Component.translatable("ppltrades.sign_search.hud.index", number, total);
    }

    private static void drawNavigation(GuiGraphicsExtractor graphics, Font font,
                                       SignSearchSession.Navigation navigation, int number, int total) {
        List<String> lines = new ArrayList<>();
        if (number > 0) lines.add(targetLabel(number, total).getString());
        if (!navigation.sameWorld()) {
            lines.add(Component.translatable("ppltrades.sign_search.hud.wrong_world").getString());
        } else {
            long distance = Math.round(navigation.distance());
            lines.add(navigation.arrived()
                    ? Component.translatable("ppltrades.sign_search.hud.arrived", distance).getString()
                    : Component.translatable("ppltrades.sign_search.hud.direction",
                            navigation.direction(), distance).getString());
            if (!navigation.arrived() && Math.abs(navigation.deltaY()) > 1) {
                int dy = navigation.deltaY();
                lines.add(Component.translatable(dy > 0 ? "ppltrades.sign_search.hud.above"
                        : "ppltrades.sign_search.hud.below", Math.abs(dy)).getString());
            }
        }
        lines.add(Component.translatable("ppltrades.sign_search.hud.target",
                navigation.barrel().getX(), navigation.barrel().getY(), navigation.barrel().getZ()).getString());

        int available = Math.max(1, graphics.guiWidth() - 2 * MARGIN);
        int content = lines.stream().mapToInt(font::width).max().orElse(0) + 2 * PADDING;
        int width = Math.min(Math.min(MAX_NAV_WIDTH, content), available / 2 - MARGIN);
        width = Math.max(1, width);
        for (int i = 0; i < lines.size(); i++) {
            lines.set(i, shorten(font, lines.get(i), width - 2 * PADDING));
        }
        int height = 2 * PADDING + lines.size() * font.lineHeight + (lines.size() - 1) * 2;
        TradeScreenTheme.surface(graphics, MARGIN, MARGIN, width, height,
                TradeScreenTheme.PANEL, number > 0 ? SignSearchRenderer.BEST_EDGE : TradeScreenTheme.BORDER);
        int y = MARGIN + PADDING;
        for (int i = 0; i < lines.size(); i++) {
            graphics.text(font, lines.get(i), MARGIN + PADDING, y,
                    i == 0 && number > 0 ? SignSearchRenderer.BEST_EDGE
                            : i == (number > 0 ? 1 : 0) ? TradeScreenTheme.TEXT : TradeScreenTheme.MUTED, false);
            y += font.lineHeight + 2;
        }
    }

    private static int drawSummary(GuiGraphicsExtractor graphics, Font font, SignSearchSession.ItemSummary summary,
                                   boolean navigating) {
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
        int available = graphics.guiWidth() - 2 * MARGIN;
        int width = Math.min(navigating ? available / 2 : available,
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
        graphics.text(font, shorten(font, found.getString(), width - 2 * PADDING), textX, foundY, TradeScreenTheme.TEXT, false);
        graphics.text(font, shorten(font, empty.getString(), width - 2 * PADDING), textX, emptyY, TradeScreenTheme.MUTED, false);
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
