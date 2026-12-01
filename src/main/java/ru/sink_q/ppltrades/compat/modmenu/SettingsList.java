package ru.sink_q.ppltrades.compat.modmenu;

import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractContainerWidget;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.TradeEditBox;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import static ru.sink_q.ppltrades.TradeScreenTheme.BORDER_HOVER;
import static ru.sink_q.ppltrades.TradeScreenTheme.FOCUS;
import static ru.sink_q.ppltrades.TradeScreenTheme.ROW_BORDER;
import static ru.sink_q.ppltrades.TradeScreenTheme.scrollbar;

/** A clipped column of native widgets with variable-height descriptions and field errors. */
final class SettingsList extends AbstractContainerWidget {
    // Keep an eight-pixel grab area around the two-pixel thumb.
    private static final ScrollbarSettings SCROLLBAR = new ScrollbarSettings(null, null, null, 8, 18, 24, true);
    // Minecraft's NO_SCROLL preset still reserves six pixels for a scrollbar.
    private static final ScrollbarSettings NO_SCROLLBAR = new ScrollbarSettings(null, null, null, 0, 0, 0, false);
    @FunctionalInterface
    interface Painter {
        void draw(GuiGraphicsExtractor graphics, int x, int y, int width);
    }

    private static final class Part {
        final IntSupplier height;
        final Painter painter;
        final List<AbstractWidget> widgets;
        int top;
        int bottom;

        Part(IntSupplier height, Painter painter, List<AbstractWidget> widgets) {
            this.height = height;
            this.painter = painter;
            this.widgets = widgets;
        }
    }

    private final Font font;
    private final int inset;
    private final int topPadding;
    private final int bottomPadding;
    private final List<Part> parts = new ArrayList<>();
    private final List<AbstractWidget> controls = new ArrayList<>();
    private int contentHeight;

    SettingsList(Font font, int x, int y, int width, int height, Component title) {
        this(font, x, y, width, height, title, 12, 12, 8, true);
    }

    SettingsList(Font font, int x, int y, int width, int height, Component title,
                 int inset, int topPadding, int bottomPadding, boolean scrolling) {
        super(x, y, width, height, title, scrolling ? SCROLLBAR : NO_SCROLLBAR);
        this.font = font;
        this.inset = inset;
        this.topPadding = topPadding;
        this.bottomPadding = bottomPadding;
    }

    int left() {
        return getX() + inset;
    }

    int innerWidth() {
        return getWidth() - inset * 2 - scrollbarWidth();
    }

    void reset() {
        setFocused((GuiEventListener) null);
        parts.clear();
        controls.clear();
        contentHeight = 0;
        setScrollAmount(0);
    }

    void space(int height) {
        paint(() -> height, (g, x, y, w) -> {});
    }

    void rule() {
        paint(() -> 13, (g, x, y, w) -> g.fill(x, y + 6, x + w, y + 7, ROW_BORDER));
    }

    void label(Component label, int color) {
        label(() -> label, color);
    }

    void label(Supplier<Component> supplier, int color) {
        label(supplier, color, 0);
    }

    void label(Supplier<Component> supplier, int color, int inset) {
        paint(() -> {
            Component value = supplier.get();
            return value == null ? 0 : font.split(value, Math.max(1, innerWidth() - inset)).size() * 11 + 2;
        }, (g, x, y, w) -> {
            Component value = supplier.get();
            if (value != null) {
                int lineY = y + 1;
                for (var line : font.split(value, Math.max(1, w - inset))) {
                    g.text(font, line, x + inset, lineY, color, false);
                    lineY += 11;
                }
            }
        });
    }

    void paint(IntSupplier height, Painter painter) {
        parts.add(new Part(height, painter, List.of()));
    }

    void controls(int height, AbstractWidget... widgets) {
        controls(height, null, widgets);
    }

    void controls(int height, Painter painter, AbstractWidget... widgets) {
        parts.add(new Part(() -> height, painter, List.of(widgets)));
        controls.addAll(List.of(widgets));
    }

    void relayout() {
        int top = topPadding;
        for (Part part : parts) {
            part.top = top;
            top += part.height.getAsInt();
            part.bottom = top;
        }
        contentHeight = top + bottomPadding;
        refreshScrollAmount();
    }

    @Override
    public void setScrollAmount(double amount) {
        super.setScrollAmount(amount);
        int offset = getY() - (int) scrollAmount();
        for (Part part : parts) {
            for (AbstractWidget widget : part.widgets) {
                widget.setY(offset + part.top + 1);
            }
        }
    }

    @Override
    public void setFocused(GuiEventListener child) {
        super.setFocused(child);
        if (child instanceof AbstractWidget widget) {
            reveal(widget, 0);
        }
    }

    void reveal(AbstractWidget widget, int spaceAfter) {
        int top = widget.getY() - getY() + (int) scrollAmount();
        int bottom = top + widget.getHeight() + spaceAfter;
        if (widget.getY() < getY() + 2) {
            setScrollAmount(top - 4);
        }
        if (bottom - scrollAmount() > getHeight() - 2) {
            setScrollAmount(Math.min(top - 2, bottom + 4 - getHeight()));
        }
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        return isMouseOver(event.x(), event.y()) && super.mouseClicked(event, doubleClick);
    }

    @Override
    public boolean mouseScrolled(double x, double y, double dx, double dy) {
        return isMouseOver(x, y) && scrollable() && super.mouseScrolled(x, y, dx, dy);
    }

    @Override
    protected int contentHeight() {
        return contentHeight;
    }

    @Override
    public List<? extends GuiEventListener> children() {
        return controls;
    }

    @Override
    protected void extractWidgetRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
        int offset = getY() - (int) scrollAmount();
        g.enableScissor(getX(), getY(), getRight() - scrollbarWidth(), getBottom());
        for (Part part : parts) {
            if (offset + part.bottom <= getY() || offset + part.top >= getBottom()) {
                continue;
            }
            if (part.painter != null) {
                part.painter.draw(g, left(), offset + part.top, innerWidth());
            }
            for (AbstractWidget widget : part.widgets) {
                widget.extractRenderState(g, mouseX, mouseY, tick);
                if (!(widget instanceof PpltradesConfigScreen.MenuButton)
                        && !(widget instanceof TradeEditBox)
                        && (widget.isFocused() || widget.isHovered())) {
                    g.outline(widget.getX() - 1, widget.getY() - 1,
                            widget.getWidth() + 2, widget.getHeight() + 2,
                            widget.isFocused() ? FOCUS : BORDER_HOVER);
                }
            }
        }
        g.disableScissor();
        extractScrollbar(g, mouseX, mouseY);
    }

    @Override
    protected void extractScrollbar(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        if (scrollable()) {
            int x = scrollBarX() + 3;
            int y = scrollBarY();
            scrollbar(g, x, getY(), getBottom(), y, scrollerHeight(), isOverScrollbar(mouseX, mouseY));
        }
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        var selected = Screen.findNarratableWidget(controls, null);
        if (selected != null) {
            selected.entry().updateNarration(output.nest());
        }
    }
}
