package ru.sink_q.ppltrades;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import ru.sink_q.ppltrades.price.ItemVariants;
import ru.sink_q.ppltrades.price.PriceApi;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/**
 * Список всех предметов с поиском — для тех, у кого нет JEI/REI. Клик открывает окно предмета (цены),
 * правый клик ищет предмет по табличкам. Варианты (книги с чарами, зелья) берутся из вкладки поиска
 * творческого режима, поэтому у каждой книги свои цены.
 */
public final class ItemPickerScreen extends Screen {
    private static final int CELL = 18;
    private static final int PAD = 8;
    private static final int C_PANEL = 0xE0101012;
    private static final int C_BORDER = 0xFF2A2A2E;
    private static final int C_TEXT = 0xFFEDEDEF;
    private static final int C_MUTED = 0xFF9A9AA3;
    private static final int C_ACCENT = 0xFF2DD4BF;
    private static final int C_HOVER = 0x40FFFFFF;

    // Запрос и фильтр сохраняются между открытиями, как поиск в творческом инвентаре.
    private static String lastQuery = "";
    private static boolean lastPricedOnly;

    private record Entry(ItemStack stack, String haystack, String priceKey) {
    }

    private final Screen parent;
    private List<Entry> all;
    private List<Entry> shown = List.of();
    private EditBox search;
    private Button pricedButton;
    private int scroll;
    private int left, top, right, bottom, gridTop, columns, rows;
    private ItemStack hovered = ItemStack.EMPTY;

    public ItemPickerScreen(Screen parent) {
        super(Component.translatable("ppltrades.picker.title"));
        this.parent = parent;
    }

    @Override
    protected void init() {
        int panelW = Math.min(width - 20, 22 * CELL + 2 * PAD);
        columns = (panelW - 2 * PAD) / CELL;
        panelW = columns * CELL + 2 * PAD;
        left = (width - panelW) / 2;
        right = left + panelW;
        top = 10;
        bottom = height - 10;
        gridTop = top + 40;
        rows = Math.max(1, (bottom - 28 - gridTop) / CELL);

        int buttonW = 96;
        search = new EditBox(font, left + PAD, top + 18, panelW - 2 * PAD - buttonW - 4, 18,
                Component.translatable("ppltrades.picker.search"));
        search.setHint(Component.translatable("ppltrades.picker.search"));
        search.setMaxLength(64);
        search.setValue(lastQuery);
        search.setResponder(q -> {
            lastQuery = q;
            refilter();
        });
        addRenderableWidget(search);
        pricedButton = addRenderableWidget(Button.builder(pricedLabel(), b -> {
            lastPricedOnly = !lastPricedOnly;
            b.setMessage(pricedLabel());
            refilter();
        }).bounds(right - PAD - buttonW, top + 17, buttonW, 20).build());
        setInitialFocus(search);

        if (all == null) {
            all = buildEntries();
        }
        refilter();
    }

    private static Component pricedLabel() {
        return Component.translatable(lastPricedOnly ? "ppltrades.picker.priced" : "ppltrades.picker.all");
    }

    /** Все предметы с вариантами из вкладки поиска творческого режима; без мира — по одному на предмет. */
    private static List<Entry> buildEntries() {
        Minecraft mc = Minecraft.getInstance();
        Collection<ItemStack> stacks = null;
        if (mc.level != null) {
            try {
                CreativeModeTabs.tryRebuildTabContents(mc.level.enabledFeatures(), false, mc.level.registryAccess());
                stacks = CreativeModeTabs.searchTab().getDisplayItems();
            } catch (RuntimeException e) {
                Ppltrades.LOGGER.warn("Не удалось получить предметы творческого режима", e);
            }
        }
        if (stacks == null || stacks.isEmpty()) {
            stacks = BuiltInRegistries.ITEM.stream().filter(i -> i != Items.AIR).map(ItemStack::new).toList();
        }
        List<Entry> out = new ArrayList<>(stacks.size());
        for (ItemStack stack : stacks) {
            StringBuilder text = new StringBuilder(stack.getHoverName().getString()).append('\n')
                    .append(BuiltInRegistries.ITEM.getKey(stack.getItem()));
            ItemEnchantments enchants = stack.get(DataComponents.STORED_ENCHANTMENTS);
            if (enchants != null) {
                for (var e : enchants.entrySet()) {
                    text.append('\n').append(Enchantment.getFullname(e.getKey(), e.getIntValue()).getString());
                }
            }
            out.add(new Entry(stack, text.toString().toLowerCase(Locale.ROOT), ItemVariants.priceKey(stack)));
        }
        return out;
    }

    private void refilter() {
        String[] words = lastQuery.toLowerCase(Locale.ROOT).trim().split("\\s+");
        List<Entry> result = new ArrayList<>();
        outer:
        for (Entry e : all) {
            if (lastPricedOnly && !hasPrices(e)) {
                continue;
            }
            for (String w : words) {
                if (!w.isEmpty() && !e.haystack().contains(w)) {
                    continue outer;
                }
            }
            result.add(e);
        }
        shown = result;
        scroll = Math.min(scroll, maxScroll());
    }

    private static boolean hasPrices(Entry e) {
        return e.priceKey() != null && PriceApi.getPrices(e.priceKey()) != null;
    }

    private int maxScroll() {
        int totalRows = (shown.size() + columns - 1) / columns;
        return Math.max(0, totalRows - rows);
    }

    // --- отрисовка --------------------------------------------------------------------------------

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(g, mouseX, mouseY, partialTick);
        g.fill(left, top, right, bottom, C_PANEL);
        g.outline(left, top, right - left, bottom - top, C_BORDER);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        g.text(font, title, left + PAD, top + 6, C_TEXT, true);
        Component found = Component.translatable("ppltrades.picker.found", shown.size());
        g.text(font, found, right - PAD - font.width(found), top + 6, C_MUTED, false);

        hovered = ItemStack.EMPTY;
        int gx = left + PAD;
        if (shown.isEmpty()) {
            g.centeredText(font, Component.translatable("ppltrades.picker.empty"), (left + right) / 2, gridTop + 20, C_MUTED);
        }
        int first = scroll * columns;
        int last = Math.min(shown.size(), first + rows * columns);
        for (int i = first; i < last; i++) {
            Entry e = shown.get(i);
            int x = gx + ((i - first) % columns) * CELL;
            int y = gridTop + ((i - first) / columns) * CELL;
            boolean over = mouseX >= x && mouseX < x + CELL && mouseY >= y && mouseY < y + CELL;
            if (over) {
                g.fill(x, y, x + CELL, y + CELL, C_HOVER);
                hovered = e.stack();
            }
            g.item(e.stack(), x + 1, y + 1);
            if (hasPrices(e)) {
                g.fill(x + CELL - 3, y + 1, x + CELL - 1, y + 3, C_ACCENT); // есть цены
            }
        }

        // полоса прокрутки
        int max = maxScroll();
        if (max > 0) {
            int trackTop = gridTop, trackBottom = gridTop + rows * CELL;
            int thumb = Math.max(12, (trackBottom - trackTop) * rows / (rows + max));
            int ty = trackTop + (trackBottom - trackTop - thumb) * scroll / max;
            g.fill(right - 5, trackTop, right - 3, trackBottom, 0x30FFFFFF);
            g.fill(right - 5, ty, right - 3, ty + thumb, 0xA0FFFFFF);
        }

        g.centeredText(font, Component.translatable("ppltrades.picker.hint"), (left + right) / 2, bottom - 16, C_MUTED);
        if (!hovered.isEmpty()) {
            g.setTooltipForNextFrame(font, hovered, mouseX, mouseY);
        }
    }

    // --- ввод -------------------------------------------------------------------------------------

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY != 0 && maxScroll() > 0) {
            scroll = Math.clamp(scroll - (int) Math.signum(scrollY) * (hasShiftDown() ? rows : 1), 0, maxScroll());
            return true;
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }
        ItemStack stack = stackAt(event.x(), event.y());
        if (stack.isEmpty()) {
            return false;
        }
        if (event.button() == 1) { // ПКМ: поиск по табличкам, вернуться в игру к подсветке
            onClose();
            SignSearch.search(stack);
        } else if (event.button() == 0) {
            minecraft.gui.setScreen(new ItemInfoScreen(this, stack.copy()));
        }
        return true;
    }

    private ItemStack stackAt(double mx, double my) {
        int col = (int) Math.floor((mx - left - PAD) / CELL);
        int row = (int) Math.floor((my - gridTop) / CELL);
        if (col < 0 || col >= columns || row < 0 || row >= rows) {
            return ItemStack.EMPTY;
        }
        int i = (scroll + row) * columns + col;
        return i < shown.size() ? shown.get(i).stack() : ItemStack.EMPTY;
    }

    private static boolean hasShiftDown() {
        return Minecraft.getInstance().hasShiftDown();
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
