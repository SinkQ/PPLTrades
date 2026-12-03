package ru.sink_q.ppltrades;

import net.minecraft.client.gui.GuiGraphicsExtractor;

public final class TradeScreenTheme {
    public static final int PANEL = 0xEB0B0B0C;
    public static final int SURFACE = 0xFF161618;
    public static final int SIDEBAR = 0x281C1C1F;
    public static final int BORDER = 0xFF303035;
    public static final int BORDER_HOVER = 0xFF57575F;
    public static final int ROW_BORDER = 0xFF252529;
    public static final int TEXT = 0xFFEDEDEF;
    public static final int MUTED = 0xFFA8A8B1;
    public static final int DISABLED_TEXT = 0xFF85858F;
    public static final int ACCENT = 0xFF2DD4BF;
    public static final int ACCENT_TEXT = 0xFF5EEAD4;
    public static final int ACCENT_INK = 0xFF04201C;
    public static final int FOCUS = 0xFF70E8D8;
    public static final int ERROR = 0xFFFF9E9E;
    public static final int WARNING_BORDER = 0xFF76515A;
    /** Смысловые цвета: выгодно / плохо / внимание / справка. Одни на все окна и панели мода. */
    public static final int GOOD = 0xFF4ADE80;
    public static final int BAD = 0xFFF87171;
    public static final int WARN = 0xFFFBBF24;
    public static final int INFO = 0xFF80C8FF;
    public static final int SCROLL_THUMB = 0xFF777780;
    public static final int CONTROL_HEIGHT = 20;
    public static final int HEADER_HEIGHT = 36;

    private static final int FIELD = 0xFF101012;
    private static final int HEADER_SHADE = 0x50101012;
    private static final int CONTROL = 0xFF1C1C1F;
    private static final int HOVER = 0xFF26262A;

    /** {@code TAB} is a segment inside {@link #tabTrack}: centred label, transparent until hovered or selected. */
    public enum ButtonStyle { STANDARD, PRIMARY, NAV, TAB, RESET, CLOSE, DANGER, OPTION }

    /** Inset of a tab segment inside its track, so the track border stays visible around the selected pill. */
    public static final int TAB_INSET = 2;

    public record ButtonColors(int fill, int border, int text) {
    }

    @FunctionalInterface
    public interface RectangleFill {
        void fill(int left, int top, int right, int bottom, int color);
    }

    private TradeScreenTheme() {
    }

    /** Тот же цвет с другой прозрачностью (0–255). */
    public static int withAlpha(int color, int alpha) {
        return (alpha & 0xFF) << 24 | color & 0xFFFFFF;
    }

    /** Цвет для {@code Component.withColor}: без прозрачности. */
    public static int rgb(int color) {
        return color & 0xFFFFFF;
    }

    /** «[PPLTrades] » в начале сообщений мода в чате. */
    public static net.minecraft.network.chat.MutableComponent chatPrefix() {
        return net.minecraft.network.chat.Component.literal("[PPLTrades] ").withColor(rgb(ACCENT));
    }

    public static int highlightFill(boolean selected, boolean hovered) {
        if (selected) {
            return hovered ? 0xFF1C3A34 : 0xFF142B27;
        }
        return hovered ? HOVER : CONTROL;
    }

    public static ButtonColors buttonColors(ButtonStyle style, boolean selected, boolean hovered,
                                            boolean active, boolean dimmed) {
        int fill = switch (style) {
            case PRIMARY -> hovered ? ACCENT_TEXT : ACCENT;
            case NAV, TAB -> selected ? (hovered ? ACCENT_TEXT : ACCENT) : hovered ? HOVER : 0x001C1C1F;
            case RESET -> hovered ? HOVER : 0x401C1C1F;
            case CLOSE -> hovered ? 0xFF38242B : CONTROL;
            case DANGER -> hovered ? 0xFF3A2930 : 0xFF2A2227;
            case OPTION -> hovered ? HOVER : SURFACE;
            case STANDARD -> highlightFill(selected, hovered);
        };
        if (!active) {
            fill = dimmed ? 0xFF151519 : 0xFF19191E;
        }
        int text = !active ? (dimmed ? DISABLED_TEXT : 0xFF92929A) : switch (style) {
            case PRIMARY -> ACCENT_INK;
            case NAV, TAB -> selected ? ACCENT_INK : hovered ? TEXT : MUTED;
            case RESET -> hovered ? TEXT : MUTED;
            case CLOSE -> hovered ? 0xFFFFB4BF : TEXT;
            case DANGER -> 0xFFF1CACF;
            default -> selected ? ACCENT_TEXT : TEXT;
        };
        int border = switch (style) {
            case NAV, TAB -> selected ? ACCENT : fill;
            case DANGER -> WARNING_BORDER;
            case PRIMARY -> active ? ACCENT : BORDER;
            case RESET -> hovered ? BORDER_HOVER : ROW_BORDER;
            case CLOSE -> hovered ? WARNING_BORDER : BORDER;
            default -> hovered ? BORDER_HOVER : BORDER;
        };
        return new ButtonColors(fill, dimmed ? 0xFF29292E : border, text);
    }

    public static void panel(GuiGraphicsExtractor g, int x, int y, int w, int h, int bodyTop) {
        surface(g, x, y, w, h, PANEL, BORDER);
        g.fill(x + 1, y + 2, x + w - 1, bodyTop - 1, HEADER_SHADE);
        g.fill(x + 1, bodyTop - 1, x + w - 1, bodyTop, BORDER);
    }

    public static void paintButton(GuiGraphicsExtractor g, int x, int y, int w, int h,
                                   ButtonStyle style, ButtonColors colors, boolean keyboardFocus) {
        if (style == ButtonStyle.OPTION) {
            g.fill(x, y, x + w, y + h, colors.fill());
            if (keyboardFocus) {
                g.outline(x, y, w, h, FOCUS);
            }
        } else {
            surface(g, x, y, w, h, colors.fill(), keyboardFocus ? FOCUS : colors.border());
            if (keyboardFocus) {
                roundedOutline(g::fill, x - 2, y - 2, w + 4, h + 4, FOCUS);
            }
        }
    }

    /**
     * Shared track behind a row of {@link ButtonStyle#TAB} segments, styled like the outlined standard buttons.
     * Thin dividers separate neighbouring segments unless one of them is selected or hovered (those draw a pill).
     *
     * @param segments outer segment bounds, left to right and touching
     * @param emphasised whether each segment is selected or hovered
     */
    static void tabTrack(GuiGraphicsExtractor g, java.util.List<ItemInfoLayout.Rect> segments, boolean[] emphasised) {
        if (segments.isEmpty()) {
            return;
        }
        var first = segments.getFirst();
        var last = segments.getLast();
        surface(g, first.x(), first.y(), last.right() - first.x(), first.height(), CONTROL, BORDER);
        for (int i = 1; i < segments.size(); i++) {
            if (!emphasised[i - 1] && !emphasised[i]) {
                int dx = segments.get(i).x();
                g.fill(dx, first.y() + 5, dx + 1, first.bottom() - 5, BORDER);
            }
        }
    }

    /** Left section sidebar (settings, «Мои бочки»): padding around the NAV buttons. */
    public static final int SIDEBAR_INSET = 8;
    /** Gap between the header and the first sidebar button. */
    public static final int SIDEBAR_TOP = 12;
    /** Vertical step between sidebar buttons. */
    public static final int SIDEBAR_STEP = CONTROL_HEIGHT + 8;

    /** Width of the sidebar NAV buttons: the longest label plus padding, at most a quarter of the panel. */
    public static int sidebarButtonWidth(int labelWidth, int panelWidth) {
        return Math.min(labelWidth + 20, panelWidth / 4);
    }

    /** X of the 1px divider right of a sidebar whose buttons are {@code buttonWidth} wide; content starts one pixel later. */
    public static int sidebarDivider(int panelLeft, int buttonWidth) {
        return panelLeft + 1 + SIDEBAR_INSET + buttonWidth + SIDEBAR_INSET;
    }

    /** Sidebar backdrop from the panel's left border to the divider, plus the divider itself. */
    public static void sidebar(GuiGraphicsExtractor g, int panelLeft, int top, int dividerX, int bottom) {
        g.fill(panelLeft + 1, top, dividerX, bottom, SIDEBAR);
        g.fill(dividerX, top, dividerX + 1, bottom, ROW_BORDER);
    }

    public static void closeIcon(GuiGraphicsExtractor g, int x, int y, int w, int h, int color) {
        int size = 8;
        int left = x + (w - size) / 2;
        int top = y + (h - size) / 2;
        for (int i = 0; i < size - 1; i++) {
            int opposite = size - 2 - i;
            g.fill(left + i, top + i, left + i + 2, top + i + 2, color);
            g.fill(left + opposite, top + i, left + opposite + 2, top + i + 2, color);
        }
    }

    public static void toggle(GuiGraphicsExtractor g, int x, int y, boolean selected, boolean active) {
        roundedFill(g::fill, x, y, 16, 8, active && selected ? ACCENT : 0xFF62626C);
        roundedFill(g::fill, x + (selected ? 10 : 2), y + 2, 4, 4, active && selected ? ACCENT_INK : TEXT);
    }

    public static void field(GuiGraphicsExtractor g, int x, int y, int w, int h, boolean focused, boolean hovered) {
        surface(g, x, y, w, h, FIELD, focused ? FOCUS : hovered ? BORDER_HOVER : BORDER);
    }

    public static void scrollbar(GuiGraphicsExtractor g, int x, int top, int bottom, int thumbTop, int thumbHeight,
                                 boolean hovered) {
        g.fill(x, top, x + 2, bottom, ROW_BORDER);
        g.fill(x, thumbTop, x + 2, thumbTop + thumbHeight, hovered ? FOCUS : SCROLL_THUMB);
    }

    public static void surface(GuiGraphicsExtractor g, int x, int y, int w, int h, int fill, int border) {
        if (w < 5 || h < 5) {
            roundedFill(g::fill, x, y, w, h, fill);
            if ((border >>> 24) != 0) {
                g.outline(x, y, w, h, border);
            }
            return;
        }
        surface(g::fill, x, y, w, h, fill, border);
    }

    public static void surface(RectangleFill g, int x, int y, int w, int h, int fill, int border) {
        roundedFill(g, x, y, w, h, fill);
        if ((border >>> 24) != 0) {
            roundedOutline(g, x, y, w, h, border);
        }
    }

    private static void roundedFill(RectangleFill g, int x, int y, int w, int h, int color) {
        if ((color >>> 24) == 0) {
            return;
        }
        if (w < 5 || h < 5) {
            g.fill(x, y, x + w, y + h, color);
            return;
        }
        // Disjoint strips keep the opacity uniform across translucent panels.
        g.fill(x + 2, y, x + w - 2, y + 1, color);
        g.fill(x + 1, y + 1, x + w - 1, y + 2, color);
        g.fill(x, y + 2, x + w, y + h - 2, color);
        g.fill(x + 1, y + h - 2, x + w - 1, y + h - 1, color);
        g.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
    }

    private static void roundedOutline(RectangleFill g, int x, int y, int w, int h, int color) {
        g.fill(x + 2, y, x + w - 2, y + 1, color);
        g.fill(x + 2, y + h - 1, x + w - 2, y + h, color);
        g.fill(x, y + 2, x + 1, y + h - 2, color);
        g.fill(x + w - 1, y + 2, x + w, y + h - 2, color);
        g.fill(x + 1, y + 1, x + 2, y + 2, color);
        g.fill(x + w - 2, y + 1, x + w - 1, y + 2, color);
        g.fill(x + 1, y + h - 2, x + 2, y + h - 1, color);
        g.fill(x + w - 2, y + h - 2, x + w - 1, y + h - 1, color);
    }
}
