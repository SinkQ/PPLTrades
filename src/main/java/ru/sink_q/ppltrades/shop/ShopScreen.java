package ru.sink_q.ppltrades.shop;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import ru.sink_q.ppltrades.BarrelHighlight;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.price.PriceApi;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * «Мои бочки»: статистика продаж, бочки с превью содержимого и конкурентами, история событий.
 * Данные приходят с сервиса цен ({@code /v1/shop}); бочка появляется после того, как владелец откроет её
 * с модом, а покупки замечаются, когда бочку открывает кто-то с PPLTrades.
 */
public final class ShopScreen extends Screen {
    private static final int C_TEXT = 0xFFE6E6E6;
    private static final int C_MUTED = 0xFF8A8A8A;
    private static final int C_ACCENT = 0xFF2DD4BF;
    private static final int C_ACCENT_DIM = 0xA02DD4BF;
    private static final int C_GOOD = 0xFF4ADE80;
    private static final int C_BAD = 0xFFF87171;
    private static final int C_WARN = 0xFFFBBF24;
    private static final int C_PANEL = 0xC0101012;
    private static final int C_BORDER = 0xFF2A2A2E;
    private static final int C_CARD = 0x18FFFFFF;
    private static final int C_HOVER = 0x302DD4BF;
    private static final int C_SELECTED = 0x502DD4BF;
    private static final int CELL = 18;
    private static final int ROW = 22;
    /** Создаётся с экраном: класс грузится при запуске мода, когда предметы ещё не готовы. */
    private final ItemStack icon = new ItemStack(Items.BARREL);
    private static final DateTimeFormatter DAY_FORMAT = DateTimeFormatter.ofPattern("dd.MM");

    private enum Tab { OVERVIEW, BARRELS, HISTORY }

    private enum Status { LOADING, READY, ERROR, UNAUTHORIZED }

    private static KeyMapping key;
    private static boolean openRequested;
    // Вкладка и выбранная бочка сохраняются между открытиями.
    private static Tab tab = Tab.OVERVIEW;
    private static int selected;

    private final Screen parent;
    private Status status = Status.LOADING;
    private ShopData.Overview data;
    private ShopStats.Summary summary;
    private List<ShopData.Event> history;
    private boolean historyLoading;
    private boolean loadStarted;
    private int left, panelWidth, contentTop, contentBottom;
    private int listScroll, detailScroll, historyScroll;
    private int detailHeight;
    private Component notice;

    public ShopScreen(Screen parent) {
        super(Component.translatable("ppltrades.shop.title"));
        this.parent = parent;
    }

    // --- регистрация ------------------------------------------------------------------------------

    public static void register() {
        key = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.my_barrels",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_B, Ppltrades.KEY_CATEGORY));
    }

    /** Из игрового тика: клавиша или команда {@code /ppltrades barrels}. */
    public static void tick(Minecraft mc) {
        boolean open = openRequested;
        openRequested = false;
        while (key != null && key.consumeClick()) {
            open |= mc.gui.screen() == null;
        }
        if (open && mc.player != null && mc.gui.screen() == null) {
            mc.gui.setScreen(new ShopScreen(null));
        }
    }

    /** Команда выполняется, пока открыт чат: экран откроем в следующем тике, когда чат закроется. */
    public static void requestOpen() {
        openRequested = true;
    }

    public static Component keyName() {
        return key == null ? Component.literal("B") : key.getTranslatedKeyMessage();
    }

    // --- данные -----------------------------------------------------------------------------------

    private void load() {
        status = data == null ? Status.LOADING : status;
        PriceApi.shopRequest("/v1/shop", null, (code, json) -> {
            if (minecraft == null || minecraft.gui.screen() != this) {
                return;
            }
            if (code == 200 && json != null) {
                data = ShopData.overview(json);
                summary = ShopStats.summarize(data, data.generatedAt(), ZoneId.systemDefault());
                selected = data.barrels().isEmpty() ? 0 : Math.clamp(selected, 0, data.barrels().size() - 1);
                status = Status.READY;
            } else {
                status = code == 401 ? Status.UNAUTHORIZED : Status.ERROR;
            }
            rebuildWidgets();
        });
        if (tab == Tab.HISTORY) {
            loadHistory();
        }
    }

    private void loadHistory() {
        historyLoading = true;
        PriceApi.shopRequest("/v1/shop/events?limit=200", null, (code, json) -> {
            historyLoading = false;
            if (code == 200 && json != null) {
                history = ShopData.events(json);
            }
        });
    }

    private ShopData.Barrel current() {
        return data == null || data.barrels().isEmpty() ? null : data.barrels().get(selected);
    }

    private long now() {
        return Instant.now().getEpochSecond();
    }

    // --- разметка ---------------------------------------------------------------------------------

    @Override
    protected void init() {
        panelWidth = Math.min(width - 16, 500);
        left = (width - panelWidth) / 2;
        contentTop = 54;
        contentBottom = height - 34;

        int tabWidth = (panelWidth - 8) / 3;
        Tab[] tabs = Tab.values();
        for (int i = 0; i < tabs.length; i++) {
            Tab t = tabs[i];
            Button b = Button.builder(Component.translatable("ppltrades.shop.tab." + t.name().toLowerCase(Locale.ROOT)),
                    btn -> switchTab(t)).bounds(left + i * (tabWidth + 4), 32, tabWidth, 16).build();
            b.active = tab != t;
            addRenderableWidget(b);
        }

        int by = height - 26;
        List<Button> bottom = new ArrayList<>();
        bottom.add(Button.builder(Component.translatable("ppltrades.shop.refresh"), b -> {
            notice = null;
            load();
        }).build());
        ShopData.Barrel barrel = current();
        if (tab == Tab.BARRELS && barrel != null) {
            bottom.add(Button.builder(Component.translatable("ppltrades.shop.highlight"), b -> highlight(barrel))
                    .tooltip(Tooltip.create(Component.translatable("ppltrades.shop.highlight.tooltip"))).build());
            bottom.add(Button.builder(Component.translatable("ppltrades.shop.untrack"), b -> untrack(barrel))
                    .tooltip(Tooltip.create(Component.translatable("ppltrades.shop.untrack.tooltip"))).build());
        }
        bottom.add(Button.builder(Component.translatable("gui.back"), b -> onClose()).build());
        int gap = 6;
        int bw = (panelWidth - gap * (bottom.size() - 1)) / bottom.size();
        for (int i = 0; i < bottom.size(); i++) {
            Button b = bottom.get(i);
            b.setRectangle(bw, 20, left + i * (bw + gap), by);
            addRenderableWidget(b);
        }

        if (!loadStarted) {
            loadStarted = true;
            load();
        }
    }

    private void switchTab(Tab t) {
        tab = t;
        historyScroll = 0;
        if (t == Tab.HISTORY && history == null && !historyLoading) {
            loadHistory();
        }
        rebuildWidgets();
    }

    private void highlight(ShopData.Barrel b) {
        List<String> sign = b.signs().isEmpty() ? List.of() : b.signs().getFirst();
        int shown = BarrelHighlight.showShops(List.of(new BarrelHighlight.ShopTarget(
                b.world(), b.dimension(), new BlockPos(b.x(), b.y(), b.z()), sign)));
        if (shown > 0) {
            minecraft.gui.setScreen(null);
            if (minecraft.player != null) {
                minecraft.player.sendSystemMessage(Component.translatable("ppltrades.shop.highlighted",
                        ShopText.coords(b.x(), b.y(), b.z())).withStyle(ChatFormatting.GRAY));
            }
        } else {
            notice = Component.translatable("ppltrades.shop.highlight.failed");
        }
    }

    private void untrack(ShopData.Barrel b) {
        JsonObject body = new JsonObject();
        body.addProperty("world", b.world());
        body.addProperty("dimension", b.dimension());
        body.addProperty("x", b.x());
        body.addProperty("y", b.y());
        body.addProperty("z", b.z());
        PriceApi.shopRequest("/v1/shop/barrels/remove", body, (code, json) -> {
            if (minecraft == null || minecraft.gui.screen() != this) {
                return;
            }
            notice = Component.translatable(code == 200 ? "ppltrades.shop.untracked" : "ppltrades.shop.error");
            load();
        });
    }

    // --- отрисовка --------------------------------------------------------------------------------

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(g, mouseX, mouseY, partialTick);
        g.fill(left - 6, 6, left + panelWidth + 6, height - 32, C_PANEL);
        g.outline(left - 6, 6, panelWidth + 12, height - 38, C_BORDER);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        g.item(icon, left, 10);
        g.text(font, title, left + 22, 10, C_TEXT, true);
        g.text(font, subtitle(), left + 22, 20, C_MUTED, false);
        if (notice != null) {
            g.text(font, notice, left + panelWidth - font.width(notice), 10, C_WARN, false);
        }

        if (status != Status.READY || data == null) {
            String keyText = switch (status) {
                case LOADING -> "ppltrades.shop.loading";
                case UNAUTHORIZED -> "ppltrades.shop.unauthorized";
                default -> "ppltrades.shop.error";
            };
            drawWrapped(g, Component.translatable(keyText), left + 20, contentTop + 30, panelWidth - 40, C_MUTED);
            return;
        }
        if (data.barrels().isEmpty() && tab != Tab.HISTORY) {
            drawWrapped(g, Component.translatable("ppltrades.shop.empty"), left + 20, contentTop + 20,
                    panelWidth - 40, C_MUTED);
            return;
        }
        switch (tab) {
            case OVERVIEW -> renderOverview(g, mouseX, mouseY);
            case BARRELS -> renderBarrels(g, mouseX, mouseY);
            case HISTORY -> renderHistory(g, mouseX, mouseY);
        }
    }

    private Component subtitle() {
        if (data == null) {
            return Component.translatable("ppltrades.shop.subtitle.loading");
        }
        long stocked = data.barrels().stream().filter(b -> !b.soldOut()).count();
        MutableComponent text = Component.translatable("ppltrades.shop.subtitle", data.barrels().size(), stocked);
        if (data.unread() > 0) {
            text.append(" · ").append(Component.translatable("ppltrades.shop.subtitle.unread", data.unread()));
        }
        return text;
    }

    // --- вкладка «Обзор» --------------------------------------------------------------------------

    private void renderOverview(GuiGraphicsExtractor g, int mx, int my) {
        ShopStats.Summary s = summary;
        long soldOut = data.barrels().stream().filter(ShopData.Barrel::soldOut).count();
        long undercut = data.barrels().stream().filter(b -> b.competition().cheaper() > 0 && !b.soldOut()).count();

        int cols = panelWidth >= 360 ? 4 : 2;
        int gap = 4;
        int cardW = (panelWidth - gap * (cols - 1)) / cols;
        int cardH = 31;
        Double wow = s.weekOverWeek();
        Card[] cards = {
                new Card(tr("card.today"), ShopText.money(s.today().revenue(), false),
                        tr("card.today.sub", s.today().sales(), s.today().quantity()), C_MUTED),
                new Card(tr("card.week"), ShopText.money(s.week().revenue(), false),
                        wow == null ? tr("card.week.no_compare") : tr("card.week.compare", signed(wow)),
                        wow == null ? C_MUTED : wow >= 0 ? C_GOOD : C_BAD),
                new Card(tr("card.month"), ShopText.money(s.month().revenue(), false),
                        tr("card.month.sub", s.month().quantity(), s.month().sales()), C_MUTED),
                new Card(tr("card.pace"), tr("card.pace.value", fmt(s.salesPerDay())),
                        tr("card.pace.sub", fmt(s.salesPerHour()), fmt(s.itemsPerDay())), C_MUTED),
                new Card(tr("card.buyers"), Component.literal(Integer.toString(s.buyers())),
                        tr("card.buyers.sub", s.returningBuyers(), s.anonymousSales()), C_MUTED),
                new Card(tr("card.average"), ShopText.money(s.averageRevenue(), false),
                        tr("card.average.sub", fmt(s.averageQuantity())), C_MUTED),
                new Card(tr("card.barrels"), tr("card.barrels.value", data.barrels().size() - soldOut, data.barrels().size()),
                        soldOut > 0 ? tr("card.barrels.sold_out", soldOut) : tr("card.barrels.ok"),
                        soldOut > 0 ? C_BAD : C_GOOD),
                new Card(tr("card.competition"),
                        undercut > 0 ? tr("card.competition.undercut", undercut) : tr("card.competition.best"),
                        tr("card.streak", s.streakDays(), s.activeDays()), undercut > 0 ? C_BAD : C_MUTED),
        };
        int y = contentTop;
        for (int i = 0; i < cards.length; i++) {
            int cx = left + (i % cols) * (cardW + gap);
            int cy = y + (i / cols) * (cardH + gap);
            if (cy + cardH > contentBottom) {
                break;
            }
            Card c = cards[i];
            g.fill(cx, cy, cx + cardW, cy + cardH, C_CARD);
            g.text(font, clip(c.label(), cardW - 6), cx + 3, cy + 3, C_MUTED, false);
            g.text(font, clip(c.value(), cardW - 6), cx + 3, cy + 12, C_TEXT, true);
            g.text(font, clip(c.sub(), cardW - 6), cx + 3, cy + 22, c.subColor(), false);
        }
        y += ((cards.length + cols - 1) / cols) * (cardH + gap) + 2;

        int remaining = contentBottom - y;
        int insights = remaining >= 175 ? 3 : remaining >= 150 ? 1 : 0;
        int chartH, histH;
        if (remaining >= 120) {
            histH = 30;
            chartH = Math.min(70, remaining - insights * 11 - histH - 30);
        } else {
            histH = 0;
            chartH = remaining - 14;
        }
        if (chartH < 16) {
            return;
        }
        // Выручка по дням
        g.text(font, tr("chart.daily"), left, y, C_TEXT, false);
        Component peak = ShopText.money(maxRevenue(s.daily()), false);
        g.text(font, peak, left + panelWidth - font.width(peak), y, C_MUTED, false);
        y += 11;
        int dailyHover = bars(g, left, y, panelWidth, chartH, s.daily(), true, s.daily().length - 1, mx, my);
        if (dailyHover >= 0) {
            ShopStats.Bucket b = s.daily()[dailyHover];
            LocalDate date = s.days().get(dailyHover);
            tooltip(g, mx, my, Component.literal(DAY_FORMAT.format(date) + ", "
                            + date.getDayOfWeek().getDisplayName(TextStyle.FULL, locale())),
                    tr("tooltip.revenue", ShopText.money(b.revenue(), false)),
                    tr("tooltip.sales", b.sales(), b.quantity()));
        }
        y += chartH + 6;

        if (histH > 0) {
            int half = (panelWidth - 10) / 2;
            g.text(font, tr("chart.hourly", hourRange(s.bestHour())), left, y, C_TEXT, false);
            g.text(font, tr("chart.weekday", s.bestWeekday() == null ? Component.literal("—")
                    : Component.literal(s.bestWeekday().getDisplayName(TextStyle.FULL, locale()))),
                    left + half + 10, y, C_TEXT, false);
            y += 11;
            int hourNow = Instant.now().atZone(ZoneId.systemDefault()).getHour();
            int hourHover = bars(g, left, y, half, histH, s.hourly(), false, hourNow, mx, my);
            if (hourHover >= 0) {
                ShopStats.Bucket b = s.hourly()[hourHover];
                tooltip(g, mx, my, Component.literal(hourRange(hourHover)),
                        tr("tooltip.sales", b.sales(), b.quantity()),
                        tr("tooltip.revenue", ShopText.money(b.revenue(), false)));
            }
            int today = LocalDate.now().getDayOfWeek().getValue() - 1;
            int dayHover = bars(g, left + half + 10, y, half, histH, s.weekday(), false, today, mx, my);
            if (dayHover >= 0) {
                ShopStats.Bucket b = s.weekday()[dayHover];
                tooltip(g, mx, my, Component.literal(DayOfWeek.of(dayHover + 1).getDisplayName(TextStyle.FULL, locale())),
                        tr("tooltip.sales", b.sales(), b.quantity()),
                        tr("tooltip.revenue", ShopText.money(b.revenue(), false)));
            }
            y += histH + 6;
        }

        List<Component> lines = new ArrayList<>();
        if (s.bestBarrel() >= 0 && s.bestBarrel() < data.barrels().size()) {
            ShopData.Barrel best = data.barrels().get(s.bestBarrel());
            lines.add(tr("insight.best_barrel", ShopText.itemName(best.item(), best.variant()),
                    ShopText.money(best.sales().week().revenue(), false)));
        }
        if (s.lastSale() > 0) {
            lines.add(tr("insight.last_sale", ShopText.ago(s.lastSale())));
        }
        ShopData.Barrel urgent = soonestSellOut();
        if (urgent != null) {
            int index = data.barrels().indexOf(urgent);
            lines.add(tr("insight.sell_out", ShopText.itemName(urgent.item(), urgent.variant()),
                    duration(ShopStats.hoursUntilSoldOut(data, index, now()))));
        }
        for (int i = 0; i < Math.min(insights, lines.size()); i++) {
            g.text(font, clip(lines.get(i), panelWidth), left, y + i * 11, C_MUTED, false);
        }
    }

    private record Card(Component label, Component value, Component sub, int subColor) {
    }

    /** Барный график; возвращает индекс столбика под курсором или -1. */
    private int bars(GuiGraphicsExtractor g, int x, int y, int w, int h, ShopStats.Bucket[] buckets,
                     boolean revenue, int highlight, int mx, int my) {
        g.fill(x, y, x + w, y + h, C_CARD);
        double max = 0;
        for (ShopStats.Bucket b : buckets) {
            max = Math.max(max, revenue ? b.revenue() : b.quantity());
        }
        int n = buckets.length;
        int hovered = -1;
        for (int i = 0; i < n; i++) {
            int x0 = x + i * w / n;
            int x1 = x + (i + 1) * w / n - 1;
            double v = revenue ? buckets[i].revenue() : buckets[i].quantity();
            int bh = max > 0 ? (int) Math.round(v / max * (h - 2)) : 0;
            if (v > 0) {
                bh = Math.max(bh, 1);
            }
            boolean over = mx >= x0 && mx <= x1 && my >= y && my < y + h;
            if (over) {
                hovered = i;
                g.fill(x0, y, x1, y + h, C_HOVER);
            }
            g.fill(x0, y + h - bh, Math.max(x0 + 1, x1), y + h, i == highlight || over ? C_ACCENT : C_ACCENT_DIM);
        }
        return hovered;
    }

    private static double maxRevenue(ShopStats.Bucket[] buckets) {
        double max = 0;
        for (ShopStats.Bucket b : buckets) {
            max = Math.max(max, b.revenue());
        }
        return max;
    }

    private ShopData.Barrel soonestSellOut() {
        ShopData.Barrel best = null;
        double bestHours = Double.MAX_VALUE;
        for (int i = 0; i < data.barrels().size(); i++) {
            Double h = ShopStats.hoursUntilSoldOut(data, i, now());
            if (h != null && h < bestHours) {
                bestHours = h;
                best = data.barrels().get(i);
            }
        }
        return best;
    }

    // --- вкладка «Бочки» --------------------------------------------------------------------------

    private int listWidth() {
        return Math.min(190, panelWidth * 2 / 5);
    }

    private void renderBarrels(GuiGraphicsExtractor g, int mx, int my) {
        int lw = listWidth();
        int rows = (contentBottom - contentTop) / ROW;
        listScroll = Math.clamp(listScroll, 0, Math.max(0, data.barrels().size() - rows));
        g.enableScissor(left, contentTop, left + lw, contentBottom);
        for (int i = listScroll; i < data.barrels().size() && i < listScroll + rows + 1; i++) {
            ShopData.Barrel b = data.barrels().get(i);
            int y = contentTop + (i - listScroll) * ROW;
            boolean over = mx >= left && mx < left + lw && my >= y && my < y + ROW;
            g.fill(left, y, left + lw, y + ROW - 2, i == selected ? C_SELECTED : over ? C_HOVER : C_CARD);
            g.item(ShopText.stack(b.item()), left + 2, y + 2);
            int textW = lw - 24;
            Component revenue = ShopText.money(b.sales().week().revenue(), false);
            g.text(font, clip(ShopText.itemName(b.item(), b.variant()), textW), left + 21, y + 2, C_TEXT, false);
            Component stock = b.soldOut() ? tr("sold_out") : tr("in_stock", b.count());
            g.text(font, stock, left + 21, y + 11, b.soldOut() ? C_BAD : C_MUTED, false);
            int rx = left + lw - font.width(revenue) - 3;
            if (rx > left + 21 + font.width(stock) + 4) {
                g.text(font, revenue, rx, y + 11, C_ACCENT, false);
            }
            if (b.competition().cheaper() > 0 && !b.soldOut()) {
                g.fill(left + lw - 4, y + 2, left + lw - 2, y + 8, C_BAD);
            }
        }
        g.disableScissor();

        int dx = left + lw + 8;
        int dw = panelWidth - lw - 8;
        g.enableScissor(dx, contentTop, dx + dw, contentBottom);
        int start = contentTop - detailScroll;
        int end = renderDetails(g, dx, start, dw, mx, my);
        g.disableScissor();
        detailHeight = end - start;
        int view = contentBottom - contentTop;
        if (detailHeight > view) {
            int thumb = Math.max(12, view * view / detailHeight);
            int ty = contentTop + (view - thumb) * detailScroll / (detailHeight - view);
            g.fill(dx + dw + 2, contentTop, dx + dw + 4, contentBottom, 0x30FFFFFF);
            g.fill(dx + dw + 2, ty, dx + dw + 4, ty + thumb, 0xA0FFFFFF);
        }
    }

    /** Подробности бочки; возвращает нижнюю границу содержимого. */
    private int renderDetails(GuiGraphicsExtractor g, int x, int y, int w, int mx, int my) {
        ShopData.Barrel b = current();
        if (b == null) {
            return y;
        }
        long now = now();
        g.item(ShopText.stack(b.item()), x, y);
        g.text(font, clip(ShopText.itemName(b.item(), b.variant()), w - 20), x + 20, y, C_TEXT, true);
        g.text(font, Component.empty().append(ShopText.coords(b.x(), b.y(), b.z())).append(" · ")
                .append(tr("updated", ShopText.ago(b.lastSeen()))), x + 20, y + 9, C_MUTED, false);
        y += 22;

        if (b.soldOut()) {
            g.text(font, tr("detail.sold_out"), x, y, C_BAD, false);
        } else {
            int stacks = b.maxStack() > 0 ? b.count() / b.maxStack() : 0;
            g.text(font, stacks > 0 ? tr("detail.stock_stacks", b.count(), stacks) : tr("detail.stock", b.count()),
                    x, y, C_TEXT, false);
        }
        y += 11;
        MutableComponent priceLine = tr("detail.price", ShopText.price(b.price()));
        if (b.payment() != null) {
            priceLine.append(" · ").append(tr("detail.payment", ShopText.money(b.payment(), false)));
        }
        g.text(font, clip(priceLine, w), x, y, C_MUTED, false);
        y += 14;

        // Превью содержимого: 3 ряда по 9 ячеек, как в самой бочке.
        if (b.slots() != null) {
            ItemStack hovered = ItemStack.EMPTY;
            for (int i = 0; i < 27; i++) {
                int cx = x + (i % 9) * CELL;
                int cy = y + (i / 9) * CELL;
                g.fill(cx, cy, cx + CELL - 1, cy + CELL - 1, C_CARD);
            }
            for (ShopData.Slot slot : b.slots()) {
                if (slot.slot() >= 27) {
                    continue;
                }
                int cx = x + (slot.slot() % 9) * CELL;
                int cy = y + (slot.slot() / 9) * CELL;
                ItemStack stack = ShopText.stack(slot.item(), slot.count());
                g.item(stack, cx + 1, cy + 1);
                g.itemDecorations(font, stack, cx + 1, cy + 1);
                if (mx >= cx && mx < cx + CELL && my >= cy && my < cy + CELL && my >= contentTop && my < contentBottom) {
                    hovered = stack;
                }
            }
            if (!hovered.isEmpty()) {
                g.setTooltipForNextFrame(font, hovered, mx, my);
            }
            y += 3 * CELL + 6;
        } else {
            g.text(font, tr("detail.no_preview"), x, y, C_MUTED, false);
            y += 14;
        }

        // Продажи
        g.text(font, tr("detail.sales"), x, y, C_TEXT, false);
        y += 11;
        y = windowLine(g, x, y, w, "window.day", b.sales().day());
        y = windowLine(g, x, y, w, "window.week", b.sales().week());
        y = windowLine(g, x, y, w, "window.month", b.sales().month());
        int index = data.barrels().indexOf(b);
        double perDay = ShopStats.itemsPerDay(data, index, now);
        MutableComponent pace = tr("detail.pace", fmt(perDay));
        Double hours = ShopStats.hoursUntilSoldOut(data, index, now);
        if (hours != null) {
            pace.append(" · ").append(tr("detail.forecast", duration(hours)));
        }
        g.text(font, clip(pace, w), x, y, C_MUTED, false);
        y += 15;

        // Конкуренция
        ShopData.Competition c = b.competition();
        g.text(font, tr("detail.competition"), x, y, C_TEXT, false);
        y += 11;
        if (c.offers() == 0) {
            g.text(font, clip(tr("detail.no_competitors"), w), x, y, C_GOOD, false);
            y += 11;
        } else {
            MutableComponent rank = c.rank() != null ? tr("detail.rank", c.rank(), c.offers() + 1)
                    : tr("detail.offers", c.offers());
            if (c.median() != null) {
                rank.append(" · ").append(tr("detail.median", ShopText.price(c.median())));
            }
            g.text(font, clip(rank, w), x, y, C_MUTED, false);
            y += 11;
            if (c.cheaper() > 0 && c.cheapest() != null) {
                ShopData.Cheapest best = c.cheapest();
                g.text(font, clip(tr("detail.cheaper", c.cheaper(), ShopText.price(best.price()),
                        ShopText.coords(best.x(), best.y(), best.z())), w), x, y, C_BAD, false);
                y += 11;
                if (b.price() != null && best.price() > 0) {
                    double diff = (b.price() - best.price()) * 100.0 / best.price();
                    g.text(font, clip(tr("detail.price_gap", fmt(diff)), w), x, y, C_MUTED, false);
                    y += 11;
                }
                if (c.undercutSince() != null) {
                    g.text(font, clip(tr("detail.undercut_since", ShopText.ago(c.undercutSince())), w), x, y, C_WARN, false);
                    y += 11;
                    ShopStats.UndercutImpact impact = ShopStats.undercutImpact(data, index, now);
                    if (impact != null) {
                        Double change = impact.changePercent();
                        Component line = change == null
                                ? tr("detail.impact.no_before", fmt(impact.afterPerDay()))
                                : tr("detail.impact", fmt(impact.beforePerDay()), fmt(impact.afterPerDay()), signed(change));
                        g.text(font, clip(line, w), x, y,
                                change == null ? C_MUTED : change < -10 ? C_BAD : change > 10 ? C_GOOD : C_MUTED, false);
                    } else {
                        g.text(font, clip(tr("detail.impact.too_early"), w), x, y, C_MUTED, false);
                    }
                    y += 11;
                }
            } else if (c.rank() != null) {
                g.text(font, clip(tr("detail.best_price"), w), x, y, C_GOOD, false);
                y += 11;
            }
        }
        y += 4;

        // Таблички
        for (List<String> sign : b.signs()) {
            String text = String.join(" ", sign.stream().filter(l -> !l.isBlank()).toList());
            g.text(font, clip(Component.literal("✎ " + text), w), x, y, C_MUTED, false);
            y += 10;
        }
        return y + 4;
    }

    private int windowLine(GuiGraphicsExtractor g, int x, int y, int w, String label, ShopData.Totals t) {
        MutableComponent line = Component.empty().append(tr(label).withStyle(ChatFormatting.GRAY)).append(": ")
                .append(tr("window.value", t.quantity(), ShopText.money(t.revenue(), false), t.sales()));
        if (t.buyers() > 0) {
            line.append(" · ").append(tr("window.buyers", t.buyers()));
        }
        g.text(font, clip(line, w), x + 4, y, t.sales() > 0 ? C_TEXT : C_MUTED, false);
        return y + 10;
    }

    // --- вкладка «История» ------------------------------------------------------------------------

    private void renderHistory(GuiGraphicsExtractor g, int mx, int my) {
        if (history == null) {
            g.text(font, tr(historyLoading ? "loading" : "error"), left, contentTop, C_MUTED, false);
            return;
        }
        if (history.isEmpty()) {
            drawWrapped(g, tr("history.empty"), left + 20, contentTop + 20, panelWidth - 40, C_MUTED);
            return;
        }
        int rows = (contentBottom - contentTop) / CELL;
        historyScroll = Math.clamp(historyScroll, 0, Math.max(0, history.size() - rows));
        for (int i = historyScroll; i < history.size() && i < historyScroll + rows; i++) {
            ShopData.Event e = history.get(i);
            int y = contentTop + (i - historyScroll) * CELL;
            if ((i & 1) == 0) {
                g.fill(left, y, left + panelWidth, y + CELL, 0x0CFFFFFF);
            }
            g.item(ShopText.stack(e.item()), left + 1, y + 1);
            int color = e.isSoldOut() ? C_BAD : e.isUndercut() ? C_WARN : C_TEXT;
            g.text(font, clip(ShopText.event(e, true), panelWidth - 22), left + 21, y + 5, color, false);
        }
    }

    // --- ввод -------------------------------------------------------------------------------------

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        int step = (int) -Math.signum(scrollY);
        if (step != 0 && data != null) {
            if (tab == Tab.BARRELS) {
                if (mouseX < left + listWidth()) {
                    listScroll = Math.max(0, listScroll + step);
                } else {
                    int view = contentBottom - contentTop;
                    detailScroll = Math.clamp(detailScroll + step * 20, 0, Math.max(0, detailHeight - view));
                }
                return true;
            }
            if (tab == Tab.HISTORY) {
                historyScroll = Math.max(0, historyScroll + step * 3);
                return true;
            }
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (super.mouseClicked(event, doubleClick)) {
            return true;
        }
        if (tab == Tab.BARRELS && data != null && event.button() == InputConstants.MOUSE_BUTTON_LEFT
                && event.x() >= left && event.x() < left + listWidth()
                && event.y() >= contentTop && event.y() < contentBottom) {
            int i = listScroll + (int) ((event.y() - contentTop) / ROW);
            if (i >= 0 && i < data.barrels().size() && i != selected) {
                selected = i;
                detailScroll = 0;
                rebuildWidgets();
            }
            return true;
        }
        return false;
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    // --- помощники --------------------------------------------------------------------------------

    private static MutableComponent tr(String key, Object... args) {
        return Component.translatable("ppltrades.shop." + key, args);
    }

    private void tooltip(GuiGraphicsExtractor g, int mx, int my, Component... lines) {
        g.setComponentTooltipForNextFrame(font, List.of(lines), mx, my);
    }

    private Component clip(Component text, int maxWidth) {
        if (font.width(text) <= maxWidth) {
            return text;
        }
        String plain = font.plainSubstrByWidth(text.getString(), Math.max(0, maxWidth - font.width("…")));
        return Component.literal(plain + "…").withStyle(text.getStyle());
    }

    private void drawWrapped(GuiGraphicsExtractor g, Component text, int x, int y, int w, int color) {
        for (var line : font.split(text, w)) {
            g.text(font, line, x, y, color, false);
            y += 10;
        }
    }

    private static String fmt(double value) {
        if (!Double.isFinite(value)) {
            return "—";
        }
        double abs = Math.abs(value);
        String pattern = abs >= 100 ? "%.0f" : abs >= 10 ? "%.1f" : "%.2f";
        String text = String.format(Locale.ROOT, pattern, value);
        if (text.contains(".")) {
            text = text.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return text;
    }

    private static String signed(double percent) {
        return (percent >= 0 ? "▲ +" : "▼ ") + fmt(percent) + "%";
    }

    private static String hourRange(int hour) {
        return String.format(Locale.ROOT, "%02d:00–%02d:00", hour, (hour + 1) % 24);
    }

    private static Component duration(Double hours) {
        if (hours == null) {
            return Component.literal("—");
        }
        if (hours < 1) {
            return tr("duration.minutes", Math.max(1, Math.round(hours * 60)));
        }
        if (hours < 48) {
            return tr("duration.hours", Math.round(hours));
        }
        return tr("duration.days", Math.round(hours / 24));
    }

    private static Locale locale() {
        String code = Minecraft.getInstance().getLanguageManager().getSelected();
        return code.startsWith("ru") ? Locale.forLanguageTag("ru") : Locale.ENGLISH;
    }
}
