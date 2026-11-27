package ru.sink_q.ppltrades;

import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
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
 * Список всех предметов с поиском — для тех, у кого нет JEI/REI. Оформлен как окно предмета (I):
 * та же панель, заголовок и ряд кнопок внизу. Клик открывает окно предмета, правый клик ищет по табличкам.
 * Варианты (книги с чарами, зелья) берутся из вкладки поиска творческого режима, у каждой свои цены.
 */
public final class ItemPickerScreen extends Screen {
    // размеры и цвета — как в ItemInfoScreen
    private static final int WIDTH = 380;
    private static final int CELL = 18;
    private static final int C_TEXT = 0xFFE6E6E6;
    private static final int C_MUTED = 0xFF8A8A8A;
    private static final int C_ACCENT = 0xFF2DD4BF;
    private static final int C_PANEL = 0xC0101012;
    private static final int C_BORDER = 0xFF2A2A2E;
    private static final int C_CELL = 0x18FFFFFF;
    private static final int C_HOVER = 0x402DD4BF;
    private static final ItemStack ICON = new ItemStack(Items.SPYGLASS);

    // Запрос и фильтр сохраняются между открытиями, как поиск в творческом инвентаре.
    private static String lastQuery = "";
    private static boolean lastPricedOnly;

    private record Entry(ItemStack stack, String haystack, String priceKey) {
    }

    private final Screen parent;
    private List<Entry> all;
    private List<Entry> shown = List.of();
    private EditBox search;
    private int scroll;
    private int left, gridLeft, gridTop, columns, rows;
    private ItemStack hovered = ItemStack.EMPTY;

    public ItemPickerScreen(Screen parent) {
        super(Component.translatable("ppltrades.picker.title"));
        this.parent = parent;
    }

    /** Нижняя граница панели (под ней ряд кнопок), как в окне предмета. */
    private int panelBottom() {
        return height - 32;
    }

    @Override
    protected void init() {
        left = (width - WIDTH) / 2;
        int top = 12;
        search = new EditBox(font, left, top + 26, WIDTH, 16, Component.translatable("ppltrades.picker.search"));
        search.setHint(Component.translatable("ppltrades.picker.search").withStyle(ChatFormatting.DARK_GRAY));
        search.setMaxLength(64);
        search.setValue(lastQuery);
        search.setResponder(q -> {
            lastQuery = q;
            scroll = 0;
            refilter();
        });
        addRenderableWidget(search);
        setInitialFocus(search);

        columns = WIDTH / CELL;
        gridLeft = left + (WIDTH - columns * CELL) / 2;
        gridTop = top + 50;
        rows = Math.max(1, (panelBottom() - 16 - gridTop) / CELL);

        int by = height - 26;
        int gap = 6;
        int bw = (WIDTH - 2 * gap) / 3;
        addRenderableWidget(Button.builder(pricedLabel(), b -> {
            lastPricedOnly = !lastPricedOnly;
            b.setMessage(pricedLabel());
            scroll = 0;
            refilter();
        }).bounds(left, by, bw, 20)
                .tooltip(Tooltip.create(Component.translatable("ppltrades.picker.filter.tooltip"))).build());
        addRenderableWidget(Button.builder(Component.translatable("ppltrades.picker.clear"), b -> {
            search.setValue("");
            setFocused(search);
        }).bounds(left + bw + gap, by, bw, 20).build());
        addRenderableWidget(Button.builder(Component.translatable("gui.back"), b -> onClose())
                .bounds(left + 2 * (bw + gap), by, WIDTH - 2 * (bw + gap), 20).build());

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

    /** Панель рисуется вместе с фоном — до кнопок, иначе полупрозрачная заливка их затемняет. */
    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(g, mouseX, mouseY, partialTick);
        g.fill(left - 6, 6, left + WIDTH + 6, panelBottom(), C_PANEL);
        g.outline(left - 6, 6, WIDTH + 12, panelBottom() - 6, C_BORDER);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        int top = 12;
        g.item(ICON, left, top);
        g.text(font, title, left + 22, top, C_TEXT, true);
        g.text(font, Component.translatable("ppltrades.picker.subtitle", shown.size(), all.size()),
                left + 22, top + 10, C_MUTED, false);

        hovered = ItemStack.EMPTY;
        if (shown.isEmpty()) {
            g.centeredText(font, Component.translatable("ppltrades.picker.empty"), left + WIDTH / 2, gridTop + 24, C_MUTED);
        }
        int first = scroll * columns;
        int last = Math.min(shown.size(), first + rows * columns);
        for (int i = first; i < last; i++) {
            Entry e = shown.get(i);
            int x = gridLeft + ((i - first) % columns) * CELL;
            int y = gridTop + ((i - first) / columns) * CELL;
            boolean over = mouseX >= x && mouseX < x + CELL && mouseY >= y && mouseY < y + CELL;
            g.fill(x + 1, y + 1, x + CELL - 1, y + CELL - 1, over ? C_HOVER : C_CELL);
            if (over) {
                hovered = e.stack();
            }
            g.item(e.stack(), x + 1, y + 1);
            if (hasPrices(e)) {
                g.fill(x + CELL - 4, y + 2, x + CELL - 2, y + 4, C_ACCENT); // есть цены
            }
        }

        // полоса прокрутки справа от сетки
        int max = maxScroll();
        if (max > 0) {
            int trackTop = gridTop, trackBottom = gridTop + rows * CELL;
            int thumb = Math.max(12, (trackBottom - trackTop) * rows / (rows + max));
            int ty = trackTop + (trackBottom - trackTop - thumb) * scroll / max;
            int sx = left + WIDTH + 2;
            g.fill(sx, trackTop, sx + 2, trackBottom, 0x30FFFFFF);
            g.fill(sx, ty, sx + 2, ty + thumb, 0xA0FFFFFF);
        }

        g.text(font, Component.translatable("ppltrades.picker.hint"), left, panelBottom() - 12, C_MUTED, false);
        if (!hovered.isEmpty()) {
            g.setTooltipForNextFrame(font, hovered, mouseX, mouseY);
        }
    }

    // --- ввод -------------------------------------------------------------------------------------

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY != 0 && maxScroll() > 0) {
            int step = Minecraft.getInstance().hasShiftDown() ? rows : 1;
            scroll = Math.clamp(scroll - (int) Math.signum(scrollY) * step, 0, maxScroll());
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
        // В 26.3 кнопки нумеруются с 1 (левая = 1, правая = 3), а не как в GLFW: только константы.
        if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) { // поиск по табличкам, назад в игру к подсветке
            onClose();
            SignSearch.search(stack);
        } else if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            minecraft.gui.setScreen(new ItemInfoScreen(this, stack.copy()));
        }
        return true;
    }

    private ItemStack stackAt(double mx, double my) {
        int col = (int) Math.floor((mx - gridLeft) / CELL);
        int row = (int) Math.floor((my - gridTop) / CELL);
        if (col < 0 || col >= columns || row < 0 || row >= rows) {
            return ItemStack.EMPTY;
        }
        int i = (scroll + row) * columns + col;
        return i < shown.size() ? shown.get(i).stack() : ItemStack.EMPTY;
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
