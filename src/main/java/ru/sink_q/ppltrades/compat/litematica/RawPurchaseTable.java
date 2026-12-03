package ru.sink_q.ppltrades.compat.litematica;

import ru.sink_q.ppltrades.TextFit;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.util.input.ScanCodes;
import io.github.naari3.rawmats.gui.GuiCraftTree;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import ru.sink_q.ppltrades.BarrelHighlight;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.PriceDisplay;

import java.util.ArrayList;
import java.util.List;

/** The purchase-plan view in the existing RawMaterials list viewport. */
public final class RawPurchaseTable {
    private static final String KEY = "ppltrades.litematica.result.";
    private static final int LEFT = 12;
    private static final int TOP = 71;
    private static final int ROWS_Y = TOP + 55;
    private static final int ROW_HEIGHT = 21;
    private static final int WHITE = 0xFFEFEFEF;
    private static final int MUTED = 0xFFB9B9B9;
    private static final int GOLD = 0xFFFFD27F;
    private static final int AQUA = 0xFF8DE0D8;
    private static final int RED = 0xFFFFA18D;
    private static final int BORDER = 0x80666666;

    public record Line(ItemStack icon, Component name, long quantity, Long price, List<Component> details) {
        public Line {
            details = List.copyOf(details);
        }
    }

    public record Data(long cost, List<Line> purchases, List<Line> crafts, List<Line> missing,
                       List<BarrelHighlight.ShopTarget> targets, int marketUnknown, boolean limited) {
        public Data {
            purchases = List.copyOf(purchases);
            crafts = List.copyOf(crafts);
            missing = List.copyOf(missing);
            targets = List.copyOf(targets);
        }
    }

    private enum Tab {
        BUY("purchases", GOLD), CRAFT("crafts", AQUA), MISSING("missing", RED);
        private final String key;
        private final int color;

        Tab(String key, int color) {
            this.key = key;
            this.color = color;
        }

        List<Line> rows(Data data) {
            return switch (this) {
                case BUY -> data.purchases();
                case CRAFT -> data.crafts();
                case MISSING -> data.missing();
            };
        }
    }

    private Data data;
    private boolean visible;
    private Tab tab = Tab.BUY;
    private int firstRow;
    private int viewportRows = 1;
    private int ticks;
    private RawPurchaseModel.SourceState source;
    private ButtonGeneric viewButton;
    private ButtonGeneric markButton;
    private Boolean lastMarkState;

    public Data data() { return data; }
    public boolean visible() { return visible; }

    void show(Data plan, RawPurchaseModel.SourceState input) {
        data = plan;
        source = input;
        visible = true;
        tab = !plan.purchases().isEmpty() ? Tab.BUY : !plan.crafts().isEmpty() ? Tab.CRAFT
                : !plan.missing().isEmpty() ? Tab.MISSING : Tab.BUY;
        firstRow = 0;
        refreshButtons();
    }

    public void toggle() {
        if (data != null) {
            visible = !visible;
            refreshButtons();
        }
    }

    void clear() {
        data = null;
        source = null;
        visible = false;
        firstRow = 0;
        refreshButtons();
    }

    void bindButtons(ButtonGeneric view, ButtonGeneric mark) {
        viewButton = view;
        markButton = mark;
        refreshButtons();
    }

    void tick(GuiCraftTree gui, Minecraft mc) {
        if (data != null && ++ticks % 10 == 0) {
            if (source == null || !source.matches(RawPurchaseModel.state(mc, gui.getTree()))) {
                boolean notify = visible;
                clear();
                if (notify) {
                    gui.addMessage(MessageType.INFO, "ppltrades.rawplan.stale");
                }
            } else if (!Boolean.valueOf(BarrelHighlight.hasShops()).equals(lastMarkState)) {
                refreshButtons();
            }
        }
    }

    void refreshButtons() {
        if (viewButton == null || markButton == null) {
            return;
        }
        RawMaterialsPurchases.setTableLabel(viewButton, visible ? "show_materials" : "show_plan");
        viewButton.setEnabled(data != null);
        lastMarkState = BarrelHighlight.hasShops();
        RawMaterialsPurchases.setTableLabel(markButton, lastMarkState ? "unmark" : "mark");
        markButton.setEnabled(visible && (lastMarkState || !data.targets().isEmpty()));
    }

    public boolean click(double mouseX, double mouseY, int button, int width, int height) {
        if (!visible || mouseY < TOP || mouseY >= bottom(height) || mouseX < LEFT || mouseX >= right(width)) {
            return false;
        }
        if (button == ScanCodes.OFFSET_MOUSE_LEFT && mouseY < TOP + 18) {
            Tab[] tabs = Tab.values();
            int span = right(width) - LEFT;
            for (int i = 0; i < tabs.length; i++) {
                if (mouseX < LEFT + span * (i + 1) / tabs.length) {
                    tab = tabs[i];
                    firstRow = 0;
                    break;
                }
            }
        } else if (button == ScanCodes.OFFSET_MOUSE_LEFT && mouseX >= right(width) - 6 && mouseY >= ROWS_Y) {
            int offset = (int) (mouseY - ROWS_Y);
            int range = Math.max(1, bottom(height) - ROWS_Y - 1);
            firstRow = (int) ((long) maxFirst() * offset / range);
        }
        return true;
    }

    public boolean scroll(double mouseX, double mouseY, double delta, int width, int height) {
        if (!visible || mouseY < TOP || mouseY >= bottom(height) || mouseX < LEFT || mouseX >= right(width)) {
            return false;
        }
        if (delta != 0) {
            move(delta > 0 ? -3 : 3);
        }
        return true;
    }

    public void move(int rows) {
        firstRow = (int) Math.clamp((long) firstRow + rows, 0, maxFirst());
    }

    public void page(int direction) {
        move(direction * viewportRows);
    }

    private int maxFirst() {
        return data == null ? 0 : Math.max(0, tab.rows(data).size() - viewportRows);
    }

    public void draw(GuiGraphicsExtractor g, Font font, int mouseX, int mouseY, int width, int height) {
        if (!visible) {
            return;
        }
        int right = right(width);
        int bottom = bottom(height);
        int span = right - LEFT;
        if (span < 70 || bottom <= TOP + 36) {
            return;
        }
        drawTabs(g, font, mouseX, mouseY, span);
        int bannerY = TOP + 20;
        g.fill(LEFT, bannerY, right, bannerY + 15, 0xAA171717);
        var total = text(data.missing().isEmpty() ? "total" : "partial_total", money(data.cost()));
        var warnings = new ArrayList<Component>(2);
        if (data.marketUnknown() > 0) {
            warnings.add(text("market_unknown", data.marketUnknown()));
        }
        if (data.limited()) {
            warnings.add(text("limited"));
        }
        int warningSpace = warnings.isEmpty() ? 0 : 16;
        label(g, font, total, LEFT + 5, bannerY + 4, span - 10 - warningSpace, GOLD, false);
        if (!warnings.isEmpty()) {
            int x = right - 15;
            g.fill(x, bannerY + 2, right - 3, bannerY + 13, 0x995D4323);
            g.text(font, "!", x + 4, bannerY + 4, GOLD, false);
            if (mouseX >= x && mouseX < right && mouseY >= bannerY && mouseY < bannerY + 15) {
                tooltip(g, font, warnings, mouseX, mouseY, width);
            }
        }
        drawRows(g, font, mouseX, mouseY, width, right, bottom);
    }

    private void drawTabs(GuiGraphicsExtractor g, Font font, int mouseX, int mouseY, int span) {
        Tab[] tabs = Tab.values();
        for (int i = 0; i < tabs.length; i++) {
            Tab candidate = tabs[i];
            int x = LEFT + span * i / tabs.length;
            int w = LEFT + span * (i + 1) / tabs.length - x - 2;
            boolean hovered = mouseX >= x && mouseX < x + w && mouseY >= TOP && mouseY < TOP + 18;
            boolean selected = candidate == tab;
            g.fill(x, TOP, x + w, TOP + 18, selected ? 0xCC333637 : hovered ? 0xCC262626 : 0xAA151515);
            g.outline(x, TOP, w, 18, selected ? candidate.color : BORDER);
            var name = text(candidate.key, candidate.rows(data).size());
            label(g, font, name, x + 4, TOP + 5, w - 8, selected ? candidate.color : WHITE, true);
        }
    }

    private void drawRows(GuiGraphicsExtractor g, Font font, int mouseX, int mouseY, int screenWidth,
                          int right, int bottom) {
        int headerY = TOP + 37;
        int rowsY = ROWS_Y;
        int span = right - LEFT;
        int end = right - 10;
        int priceWidth = tab == Tab.BUY ? Math.clamp(span / 4, 44, 118) : 0;
        int qtyWidth = Math.clamp(span / 5, 32, 88);
        int priceX = end - priceWidth;
        int qtyX = priceX - qtyWidth;
        g.fill(LEFT, headerY, right, rowsY, 0xBB101010);
        g.outline(LEFT, headerY, right - LEFT, rowsY - headerY, BORDER);
        label(g, font, text("item"), LEFT + 5, headerY + 5, qtyX - LEFT - 8, WHITE, false);
        label(g, font, text("quantity"), qtyX + 4, headerY + 5, qtyWidth - 10, WHITE, true);
        if (priceWidth > 0) {
            label(g, font, text("price"), priceX + 4, headerY + 5, priceWidth - 9, WHITE, true);
        }
        var rows = tab.rows(data);
        viewportRows = Math.max(1, (bottom - rowsY) / ROW_HEIGHT);
        move(0);
        if (rows.isEmpty() && bottom >= rowsY + ROW_HEIGHT) {
            g.fill(LEFT, rowsY, right, rowsY + ROW_HEIGHT, 0xAA181818);
            label(g, font, text("empty"), LEFT + 5, rowsY + 6, span - 10, MUTED, false);
            return;
        }
        Line hover = null;
        for (int i = firstRow, y = rowsY; i < rows.size() && y + ROW_HEIGHT <= bottom; i++, y += ROW_HEIGHT) {
            Line row = rows.get(i);
            boolean hovered = mouseX >= LEFT && mouseX < right - 6 && mouseY >= y && mouseY < y + ROW_HEIGHT;
            g.fill(LEFT, y, right, y + ROW_HEIGHT, hovered ? 0xCF4D4D4D : i % 2 == 0 ? 0xAB292929 : 0xAA171717);
            if (!row.icon().isEmpty() && qtyX - LEFT >= 27) {
                g.item(row.icon(), LEFT + 4, y + 2);
            }
            int nameX = qtyX - LEFT >= 27 ? LEFT + 24 : LEFT + 4;
            label(g, font, row.name(), nameX, y + 6, qtyX - nameX - 5, WHITE, false);
            label(g, font, Component.literal(Long.toString(row.quantity())), qtyX + 4, y + 6, qtyWidth - 10, tab.color, true);
            if (row.price() != null) {
                label(g, font, money(row.price()), priceX + 4, y + 6, priceWidth - 9, GOLD, true);
            }
            if (hovered) {
                hover = row;
            }
        }
        if (maxFirst() > 0 && bottom > rowsY) {
            int track = bottom - rowsY;
            int knob = Math.min(track, Math.max(8, track * viewportRows / rows.size()));
            int y = rowsY + (track - knob) * firstRow / maxFirst();
            g.fill(right - 5, rowsY, right - 1, bottom, 0x99202020);
            g.fill(right - 5, y, right - 1, y + knob, tab.color);
        }
        if (hover != null) {
            var info = new ArrayList<Component>();
            info.add(hover.name().copy().withStyle(ChatFormatting.BOLD));
            info.addAll(hover.details());
            tooltip(g, font, info, mouseX, mouseY, screenWidth);
        }
    }

    private static void tooltip(GuiGraphicsExtractor g, Font font, List<Component> lines,
                                int x, int y, int screenWidth) {
        int max = Math.max(40, Math.min(310, screenWidth - 34));
        g.setTooltipForNextFrame(lines.stream().flatMap(line -> font.split(line, max).stream()).toList(), x, y);
    }

    private static void label(GuiGraphicsExtractor g, Font font, Component value, int x, int y, int width,
                              int color, boolean rightAlign) {
        if (width <= 0) {
            return;
        }
        String clipped = TextFit.plain(font, value.getString(), width);
        g.text(font, clipped, rightAlign ? x + width - font.width(clipped) : x, y, color, false);
    }

    private static int right(int width) { return width - 12; }
    private static int bottom(int height) { return height - 32; }
    private static Component text(String key, Object... args) { return Component.translatable(KEY + key, args); }
    private static Component money(long value) {
        return PriceDisplay.wholeDiamonds(value, PpltradesConfig.get().litematicaCurrency);
    }
}
