package ru.sink_q.ppltrades.exchange;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.TextFit;

import static ru.sink_q.ppltrades.TradeScreenTheme.*;

/**
 * Native narrated button in the shared theme. {@link #tone} gives the long/short buttons their soft
 * green/red; on a {@link ButtonStyle#PRIMARY} button it turns the solid accent fill into that colour
 * (the red «Открыть шорт»).
 */
final class ExchangeButton extends Button {
    private final Font font;
    ButtonStyle style;
    boolean selected;
    int tone;

    ExchangeButton(Font font, Component label, ButtonStyle style, Runnable action) {
        super(0, 0, 0, 0, label, ignored -> action.run(), DEFAULT_NARRATION);
        this.font = font;
        this.style = style;
    }

    void place(int x, int y, int width, int height, boolean show) {
        setX(x);
        setY(y);
        setWidth(width);
        setHeight(height);
        visible = show && width > 0 && height > 0;
    }

    @Override
    protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
        boolean hovered = isHovered();
        var colors = buttonColors(style, selected, hovered, active, false);
        if (tone != 0 && active) {
            if (style == ButtonStyle.PRIMARY) {
                int fill = hovered ? lighten(tone) : tone;
                colors = new ButtonColors(fill, fill, 0xFF2A0D0D);
            } else {
                colors = new ButtonColors(selected ? withAlpha(tone, hovered ? 64 : 46) : hovered ? 0xFF26262A : 0xFF1C1C1F,
                        selected ? tone : hovered ? BORDER_HOVER : BORDER, selected ? tone : TEXT);
            }
        }
        paintButton(g, getX(), getY(), getWidth(), getHeight(), style, colors,
                active && isFocused() && Minecraft.getInstance().getLastInputType().isKeyboard());
        if (style == ButtonStyle.CLOSE) {
            closeIcon(g, getX(), getY(), getWidth(), getHeight(), colors.text());
        } else {
            int padding = getWidth() < 24 ? 4 : 10;
            String label = TextFit.plain(font, getMessage(), getWidth() - padding);
            g.text(font, label, getX() + (getWidth() - font.width(label)) / 2,
                    getY() + (getHeight() - font.lineHeight + 1) / 2, colors.text(), false);
        }
    }

    /** A quarter of the way to white, for the hovered solid button. */
    private static int lighten(int color) {
        int r = color >> 16 & 0xFF, g = color >> 8 & 0xFF, b = color & 0xFF;
        r += (255 - r) / 4;
        g += (255 - g) / 4;
        b += (255 - b) / 4;
        return 0xFF000000 | r << 16 | g << 8 | b;
    }
}
