package ru.sink_q.ppltrades;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.ItemInfoLayout.Rect;

import static ru.sink_q.ppltrades.TradeScreenTheme.*;

public final class TradeScreenButton extends Button {
    private final Font font;
    private final ButtonStyle style;
    public boolean selected;

    public TradeScreenButton(Font font, Component label, ButtonStyle style, Runnable action) {
        super(0, 0, 0, 0, label, ignored -> action.run(), DEFAULT_NARRATION);
        this.font = font;
        this.style = style;
    }

    void place(Rect bounds, boolean show) {
        place(bounds.x(), bounds.y(), bounds.width(), bounds.height(), show);
    }

    public void place(int x, int y, int width, int height, boolean show) {
        setX(x);
        setY(y);
        setWidth(width);
        setHeight(height);
        visible = show && width > 0 && height > 0;
    }

    @Override
    protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
        int x = getX(), y = getY();
        var colors = buttonColors(style, selected, isHovered(), active, false);
        paintButton(g, x, y, getWidth(), getHeight(), style, colors,
                active && isFocused() && Minecraft.getInstance().getLastInputType().isKeyboard());
        if (style == ButtonStyle.CLOSE) {
            closeIcon(g, x, y, getWidth(), getHeight(), colors.text());
            return;
        }
        boolean nav = style == ButtonStyle.NAV;
        String label = elide(font, getMessage(), getWidth() - (nav ? 14 : 10));
        int labelX = nav ? x + 8 : x + (getWidth() - font.width(label)) / 2;
        g.text(font, label, labelX,
                y + (getHeight() - font.lineHeight + 1) / 2, colors.text(), false);
    }

    public static String elide(Font font, Component label, int width) {
        if (font.width(label) <= width) {
            return label.getString();
        }
        int ellipsis = font.width("…");
        return width < ellipsis ? "" : font.plainSubstrByWidth(label.getString(), width - ellipsis) + "…";
    }
}
