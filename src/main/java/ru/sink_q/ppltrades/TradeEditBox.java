package ru.sink_q.ppltrades;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.network.chat.Component;

import static ru.sink_q.ppltrades.TradeScreenTheme.*;

/** Native editing and focus behavior with the trade screens' field artwork. */
public final class TradeEditBox extends EditBox {
    public TradeEditBox(Font font, int x, int y, int width, int height, Component label) {
        super(font, x, y, width, height, label);
        setTextColor(TEXT);
        setTextColorUneditable(DISABLED_TEXT);
        setTextShadow(false);
    }

    @Override
    public boolean isBordered() {
        // Select our frame artwork while retaining EditBox's native bordered text geometry.
        return false;
    }

    @Override
    public int getInnerWidth() {
        return Math.max(1, getWidth() - 8);
    }

    @Override
    public void extractWidgetRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
        field(g, getX(), getY(), getWidth(), getHeight(), isFocused(), isHovered());
        if (getWidth() > 8 && getHeight() > 4) {
            g.enableScissor(getX() + 4, getY() + 2, getRight() - 4, getBottom() - 2);
            super.extractWidgetRenderState(g, mouseX, mouseY, tick);
            g.disableScissor();
        }
    }
}
