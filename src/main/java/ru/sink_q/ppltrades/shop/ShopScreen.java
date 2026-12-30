package ru.sink_q.ppltrades.shop;

import ru.sink_q.ppltrades.TextFit;
import ru.sink_q.ppltrades.TimeText;
import com.google.gson.JsonObject;
import ru.sink_q.ppltrades.util.Json;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import ru.sink_q.ppltrades.BarrelHighlight;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.SignSearch;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.TradeScreenButton;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.shop.ShopLayout.Rect;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static ru.sink_q.ppltrades.TradeScreenTheme.*;

/**
 * «Мои бочки»: статистика продаж, бочки с превью содержимого и конкурентами, история событий.
 * Данные приходят с сервиса цен ({@code /v1/shop}); бочка появляется после того, как владелец откроет её
 * с модом, а покупки замечаются, когда бочку открывает кто-то с PPLTrades.
 * Оформление общее с меню поиска предметов и окном предмета ({@link ru.sink_q.ppltrades.TradeScreenTheme}).
 */
public final class ShopScreen extends Screen {
    private static final int BAR_DIM = withAlpha(ACCENT, 0xA0);
    private static final int CHART_HOVER = withAlpha(ACCENT, 0x30);
    private static final int STRIPE = 0x0CFFFFFF;
    private static final int CELL = 18;
    /** Строка списка бочек вместе с зазором. */
    private static final int ROW = 24;
    private static final int HISTORY_ROW = 18;
    /** Шаг колёсика — как в меню поиска предметов. */
    private static final int WHEEL_STEP = 20;
    /** Создаётся с экраном: класс грузится при запуске мода, когда предметы ещё не готовы. */
    private final ItemStack icon = new ItemStack(Items.BARREL);
    private static final DateTimeFormatter DAY_FORMAT = DateTimeFormatter.ofPattern("dd.MM");

    private enum Tab { OVERVIEW, BARRELS, HISTORY }

    private enum Status { LOADING, READY, ERROR, UNAUTHORIZED }

    /** Прокручиваемые области. */
    private enum Area { OVERVIEW, LIST, DETAILS, HISTORY }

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
    private Component notice;

    private ShopLayout layout;
    private final Map<Tab, TradeScreenButton> tabButtons = new EnumMap<>(Tab.class);
    private final Map<Area, Integer> scrolls = new EnumMap<>(Area.class);
    /** Высота содержимого областей по последнему кадру. */
    private final Map<Area, Integer> heights = new EnumMap<>(Area.class);
    private TradeScreenButton refresh;
    private TradeScreenButton highlight;
    private TradeScreenButton untrack;
    private Area dragging;
    private int dragGrab;
    private Runnable pending;

    public ShopScreen(Screen parent) {
        super(Component.translatable("ppltrades.shop.title"));
        this.parent = parent;
    }

    // --- регистрация ------------------------------------------------------------------------------

    public static void register() {
        key = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.my_barrels",
                InputConstants.Type.KEYBOARD, InputConstants.UNKNOWN.getValue(), Ppltrades.KEY_CATEGORY));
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
            ShopData.Overview loaded = code == 200 && json != null ? ShopData.overview(json) : null;
            if (loaded != null) {
                int own = (int) loaded.barrels().stream().filter(b -> b.owner() == null).count();
                ShopNotifier.onShopLoaded(own, loaded.unread());
            }
            if (minecraft == null || minecraft.gui.screen() != this) {
                return;
            }
            if (loaded != null) {
                data = loaded;
                summary = ShopStats.summarize(data, data.generatedAt(), ZoneId.systemDefault());
                selected = data.barrels().isEmpty() ? 0 : Math.clamp(selected, 0, data.barrels().size() - 1);
                status = Status.READY;
                if (tab == Tab.HISTORY && !historyLoading) loadHistory();
            } else {
                status = code == 401 ? Status.UNAUTHORIZED : Status.ERROR;
            }
        });
    }

    private void loadHistory() {
        historyLoading = true;
        PriceApi.shopRequest("/v1/shop/events?limit=200", null, (code, json) -> {
            historyLoading = false;
            if (code == 200 && json != null) {
                boolean includeMaps = PpltradesConfig.get().shopMapCompetition;
                history = ShopData.events(json).stream().filter(e -> e.visibleForCompetition(includeMaps, data)).toList();
            }
        });
    }

    private static boolean showCompetition(ShopData.Barrel b) {
        return PpltradesConfig.get().shopMapCompetition || !ShopData.isMapArt(b);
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
        tabButtons.clear();
        dragging = null;
        Component closeLabel = Component.translatable(parent == null ? "ppltrades.config.close" : "gui.back");
        TradeScreenButton close = addButton(closeLabel, ButtonStyle.CLOSE, this::onClose);
        close.setTooltip(Tooltip.create(closeLabel));
        refresh = addButton(Component.translatable("ppltrades.shop.refresh"), ButtonStyle.STANDARD, () -> {
            notice = null;
            load();
        });
        for (Tab t : Tab.values()) {
            tabButtons.put(t, addButton(Component.translatable("ppltrades.shop.tab." + t.name().toLowerCase(Locale.ROOT)),
                    ButtonStyle.NAV, () -> switchTab(t)));
        }
        highlight = addButton(Component.translatable("ppltrades.shop.highlight"), ButtonStyle.PRIMARY, () -> {
            ShopData.Barrel barrel = current();
            if (barrel != null) {
                highlight(barrel);
            }
        });
        highlight.setTooltip(Tooltip.create(Component.translatable("ppltrades.shop.highlight.tooltip")));
        untrack = addButton(tr("not_mine"), ButtonStyle.DANGER, () -> {
            ShopData.Barrel barrel = current();
            if (barrel != null && barrel.owner() == null) {
                confirmUntrack(barrel, false);
            }
        });
        untrack.setTooltip(Tooltip.create(Component.translatable("ppltrades.shop.untrack.tooltip")));
        relayout();
        close.place(layout.close().x(), layout.close().y(), layout.close().width(), layout.close().height(), true);
        setInitialFocus(tabButtons.get(tab));

        if (!loadStarted) {
            loadStarted = true;
            load();
        }
    }

    private TradeScreenButton addButton(Component label, ButtonStyle style, Runnable action) {
        // Действие выполняется после обработки клика, чтобы не менять экран посреди обхода кнопок.
        return addRenderableWidget(new TradeScreenButton(font, label, style, () -> pending = action));
    }

    private boolean barrelActions() {
        return tab == Tab.BARRELS && status == Status.READY && current() != null;
    }

    /** Пересчитать разметку: ряд действий снизу нужен не всегда. */
    private void relayout() {
        boolean footer = barrelActions() || notice != null;
        int tabLabelWidth = 0;
        for (TradeScreenButton button : tabButtons.values()) {
            tabLabelWidth = Math.max(tabLabelWidth, font.width(button.getMessage()));
        }
        layout = ShopLayout.fit(width, height, font.width(refresh.getMessage()) + 16, tabLabelWidth, footer);
        Rect r = layout.refresh();
        refresh.place(r.x(), r.y(), r.width(), r.height(), true);
        for (Tab t : Tab.values()) {
            Rect bounds = layout.tabs().get(t.ordinal());
            TradeScreenButton button = tabButtons.get(t);
            button.place(bounds.x(), bounds.y(), bounds.width(), bounds.height(), true);
            button.selected = t == tab;
        }
        boolean actions = barrelActions();
        List<Rect> buttons = layout.footerButtons(font.width(highlight.getMessage()) + 16,
                font.width(untrack.getMessage()) + 16);
        place(highlight, buttons.get(0), actions);
        ShopData.Barrel chosen = current();
        place(untrack, buttons.get(1), actions && chosen != null && chosen.owner() == null);
    }

    private static void place(TradeScreenButton button, Rect bounds, boolean show) {
        button.place(bounds.x(), bounds.y(), bounds.width(), bounds.height(), show);
    }

    private void switchTab(Tab t) {
        tab = t;
        scrolls.put(Area.HISTORY, 0);
        if (t == Tab.HISTORY && history == null && !historyLoading) {
            loadHistory();
        }
        relayout();
    }

    private void select(int index) {
        if (index != selected) {
            selected = index;
            scrolls.put(Area.DETAILS, 0);
        }
    }

    private void highlight(ShopData.Barrel b) {
        BlockPos pos = new BlockPos(b.x(), b.y(), b.z());
        if (!BarrelHighlight.inCurrentWorld(b.world(), b.dimension())) {
            notice = Component.translatable("ppltrades.shop.highlight.failed");
        } else if (b.owner() != null ? BarrelHighlight.show(pos) : BarrelHighlight.showOwnBarrel(pos)) {
            SignSearch.returnToWorld(this);
        } else {
            confirmUntrack(b, true);
        }
    }

    private void confirmUntrack(ShopData.Barrel b, boolean missing) {
        Minecraft mc = minecraft;
        if (b.owner() != null || mc == null || mc.gui.screen() != this) {
            return;
        }
        mc.gui.setScreen(new ConfirmScreen(yes -> {
            mc.gui.setScreen(this);
            if (yes) {
                untrack(b);
            }
        }, tr(missing ? "highlight.missing" : "not_mine"),
                tr("not_mine.confirm", ShopText.coords(b.x(), b.y(), b.z()))));
    }

    private void untrack(ShopData.Barrel b) {
        if (b.owner() != null) {
            return;
        }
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
            notice = code != 200 || json == null || !json.has("removed") ? tr("error")
                    : tr(Json.bool(json, "removed") ? "untracked" : "already_removed");
            load();
        });
    }

    // --- прокрутка --------------------------------------------------------------------------------

    private Rect areaBounds(Area area) {
        return switch (area) {
            case OVERVIEW, HISTORY -> layout.content();
            case LIST -> layout.barrels().get(0);
            case DETAILS -> layout.barrels().get(1);
        };
    }

    private List<Area> activeAreas() {
        if (status != Status.READY || data == null) {
            return List.of();
        }
        return switch (tab) {
            case OVERVIEW -> data.barrels().isEmpty() ? List.of() : List.of(Area.OVERVIEW);
            case BARRELS -> data.barrels().isEmpty() ? List.of() : List.of(Area.LIST, Area.DETAILS);
            case HISTORY -> history == null || history.isEmpty() ? List.of() : List.of(Area.HISTORY);
        };
    }

    private int scroll(Area area) {
        int max = ShopLayout.maxScroll(heights.getOrDefault(area, 0), areaBounds(area).height());
        int value = Math.clamp(scrolls.getOrDefault(area, 0), 0, max);
        scrolls.put(area, value);
        return value;
    }

    private void drawScrollbar(GuiGraphicsExtractor g, Area area, int mouseX, int mouseY) {
        Rect bounds = areaBounds(area);
        int content = heights.getOrDefault(area, 0);
        if (ShopLayout.maxScroll(content, bounds.height()) == 0) {
            return;
        }
        Rect track = ShopLayout.track(bounds);
        Rect thumb = ShopLayout.thumb(track, content, scroll(area));
        scrollbar(g, thumb.x(), track.y(), track.bottom(), thumb.y(), thumb.height(),
                dragging == area || track.contains(mouseX, mouseY));
    }

    // --- отрисовка --------------------------------------------------------------------------------

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        if (minecraft.level == null) {
            super.extractBackground(g, mouseX, mouseY, partialTick);
        }
        Rect bounds = layout.panel();
        panel(g, bounds.x(), bounds.y(), bounds.width(), bounds.height(), layout.bodyTop());
        if (layout.sidebar()) {
            sidebar(g, bounds.x(), layout.bodyTop(), layout.divider(), bounds.bottom() - 1);
        }
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        relayout();
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        drawHeader(g);
        drawFooter(g);

        Rect content = layout.content();
        if (content.height() <= 0) {
            return;
        }
        if (status != Status.READY || data == null) {
            String keyText = switch (status) {
                case LOADING -> "ppltrades.shop.loading";
                case UNAUTHORIZED -> "ppltrades.shop.unauthorized";
                default -> "ppltrades.shop.error";
            };
            drawMessage(g, Component.translatable(keyText), status == Status.LOADING ? MUTED : ERROR);
            return;
        }
        if (data.barrels().isEmpty() && tab != Tab.HISTORY) {
            drawEmpty(g, "empty.barrels");
            return;
        }
        switch (tab) {
            case OVERVIEW -> renderOverview(g, mouseX, mouseY);
            case BARRELS -> renderBarrels(g, mouseX, mouseY);
            case HISTORY -> renderHistory(g, mouseX, mouseY);
        }
    }

    private void drawHeader(GuiGraphicsExtractor g) {
        Rect title = layout.title();
        if (title.width() <= 0) {
            return;
        }
        boolean withIcon = title.width() >= 60;
        int textX = withIcon ? title.x() + 20 : title.x();
        int textWidth = title.right() - textX;
        if (withIcon) {
            g.item(icon, title.x(), title.y() + (title.height() - 16) / 2);
        }
        boolean twoLines = layout.bodyTop() - layout.panel().y() >= HEADER_HEIGHT;
        if (twoLines) {
            g.text(font, TextFit.plain(font, this.title, textWidth), textX, title.y(), TEXT, false);
            g.text(font, TextFit.plain(font, subtitle(), textWidth), textX, title.y() + font.lineHeight + 2,
                    MUTED, false);
        } else {
            g.text(font, TextFit.plain(font, this.title, textWidth), textX,
                    title.y() + (title.height() - font.lineHeight) / 2, TEXT, false);
        }
    }

    private void drawFooter(GuiGraphicsExtractor g) {
        Rect footer = layout.footer();
        if (notice == null || footer.height() == 0) {
            return;
        }
        int right = highlight.visible ? highlight.getX() - 8 : footer.right();
        g.text(font, TextFit.plain(font, notice, right - footer.x()), footer.x(),
                footer.y() + (footer.height() - font.lineHeight + 1) / 2, WARN, false);
    }

    /** Загрузка или ошибка: строки по центру области содержимого. */
    private void drawMessage(GuiGraphicsExtractor g, Component text, int color) {
        drawCentered(g, text, color, null);
    }

    /**
     * Пустой раздел: короткое «Пока ничего нет» и одна приглушённая подсказка. Если отправка цен выключена,
     * подсказка — включить её: без неё бочки и покупки сюда не попадают.
     */
    private void drawEmpty(GuiGraphicsExtractor g, String hintKey) {
        Component hint = PpltradesConfig.get().collectPrices ? tr(hintKey)
                : tr("empty.collect", Ppltrades.settingsKeyName());
        drawCentered(g, tr("empty").withStyle(ChatFormatting.BOLD), TEXT, hint);
    }

    private void drawCentered(GuiGraphicsExtractor g, Component title, int titleColor, Component hint) {
        Rect content = layout.content();
        int width = Math.max(1, content.width() - 8);
        List<FormattedCharSequence> titleLines = font.split(title, width);
        List<FormattedCharSequence> hintLines = hint == null ? List.of() : font.split(hint, width);
        int line = font.lineHeight + 1;
        int y = ShopLayout.emptyTop(content, titleLines.size(), hintLines.size(), line);
        int centerX = content.x() + content.width() / 2;
        g.enableScissor(content.x(), content.y(), content.right(), content.bottom());
        for (FormattedCharSequence text : titleLines) {
            g.text(font, text, centerX - font.width(text) / 2, y, titleColor, false);
            y += line;
        }
        y += ShopLayout.EMPTY_TITLE_GAP;
        for (FormattedCharSequence text : hintLines) {
            g.text(font, text, centerX - font.width(text) / 2, y, MUTED, false);
            y += line;
        }
        g.disableScissor();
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

    /** Мышь вне окна прокрутки не должна подсвечивать то, что скрыто за его краем. */
    private static boolean inside(Rect clip, int mx, int my) {
        return clip.contains(mx, my);
    }

    // --- вкладка «Обзор» --------------------------------------------------------------------------

    private void renderOverview(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        ShopStats.Summary s = summary;
        Rect area = layout.content();
        Rect clip = ShopLayout.clip(area);
        int width = clip.width();
        int left = clip.x();
        boolean hoverable = inside(clip, mouseX, mouseY);
        int mx = hoverable ? mouseX : Integer.MIN_VALUE;
        int my = hoverable ? mouseY : Integer.MIN_VALUE;
        long soldOut = data.barrels().stream().filter(ShopData.Barrel::soldOut).count();
        long undercut = data.barrels().stream().filter(ShopScreen::showCompetition)
                .filter(b -> b.competition().cheaper() > 0 && !b.soldOut()).count();
        boolean comparable = data.barrels().stream().anyMatch(b -> !b.soldOut() && showCompetition(b));

        int cols = width >= 360 ? 4 : 2;
        int gap = ShopLayout.GAP;
        int cardW = (width - gap * (cols - 1)) / cols;
        int cardH = 3 * font.lineHeight + 10;
        Double wow = s.weekOverWeek();
        Card[] cards = {
                new Card(tr("card.today"), ShopText.money(s.today().revenue(), false),
                        tr("card.today.sub", s.today().sales(), s.today().quantity()), MUTED),
                new Card(tr("card.week"), ShopText.money(s.week().revenue(), false),
                        wow == null ? tr("card.week.no_compare") : tr("card.week.compare", signed(wow)),
                        wow == null ? MUTED : wow >= 0 ? GOOD : BAD),
                new Card(tr("card.month"), ShopText.money(s.month().revenue(), false),
                        tr("card.month.sub", s.month().quantity(), s.month().sales()), MUTED),
                new Card(tr("card.pace"), tr("card.pace.value", fmt(s.salesPerDay())),
                        tr("card.pace.sub", fmt(s.salesPerHour()), fmt(s.itemsPerDay())), MUTED),
                new Card(tr("card.buyers"), Component.literal(Integer.toString(s.buyers())),
                        tr("card.buyers.sub", s.returningBuyers(), s.anonymousSales()), MUTED),
                new Card(tr("card.average"), ShopText.money(s.averageRevenue(), false),
                        tr("card.average.sub", fmt(s.averageQuantity())), MUTED),
                new Card(tr("card.barrels"), tr("card.barrels.value", data.barrels().size() - soldOut, data.barrels().size()),
                        soldOut > 0 ? tr("card.barrels.sold_out", soldOut) : tr("card.barrels.ok"),
                        soldOut > 0 ? BAD : GOOD),
                new Card(tr("card.competition"),
                        !comparable ? Component.literal("—") : undercut > 0
                                ? tr("card.competition.undercut", undercut) : tr("card.competition.best"),
                        tr("card.streak", s.streakDays(), s.activeDays()), undercut > 0 ? BAD : MUTED),
        };
        int cardsHeight = ((cards.length + cols - 1) / cols) * (cardH + gap) - gap;
        int line = font.lineHeight + 2;
        int histH = 30;
        int insightLines = 3;
        // Графики растягиваются на свободное место, но не меньше 40 пикселей: дальше включается прокрутка.
        int fixed = cardsHeight + ShopLayout.INSET + line + 6 + line + histH + 6 + insightLines * line;
        int chartH = Math.clamp(area.height() - fixed, 40, 90);

        int start = clip.y() - scroll(Area.OVERVIEW);
        int y = start;
        g.enableScissor(clip.x(), clip.y(), clip.right(), clip.bottom());
        for (int i = 0; i < cards.length; i++) {
            int cx = left + (i % cols) * (cardW + gap);
            int cy = y + (i / cols) * (cardH + gap);
            Card c = cards[i];
            surface(g, cx, cy, cardW, cardH, SURFACE, ROW_BORDER);
            g.text(font, clip(c.label(), cardW - 10), cx + 5, cy + 4, MUTED, false);
            g.text(font, clip(c.value(), cardW - 10), cx + 5, cy + 5 + font.lineHeight, TEXT, false);
            g.text(font, clip(c.sub(), cardW - 10), cx + 5, cy + 6 + 2 * font.lineHeight, c.subColor(), false);
        }
        y += cardsHeight + ShopLayout.INSET;

        List<Component[]> tooltip = new ArrayList<>(1);
        // Выручка по дням
        g.text(font, clip(tr("chart.daily"), width / 2), left, y, TEXT, false);
        Component peak = ShopText.money(maxRevenue(s.daily()), false);
        g.text(font, peak, left + width - font.width(peak), y, MUTED, false);
        y += line;
        int dailyHover = bars(g, left, y, width, chartH, s.daily(), true, s.daily().length - 1, mx, my);
        if (dailyHover >= 0) {
            ShopStats.Bucket b = s.daily()[dailyHover];
            LocalDate date = s.days().get(dailyHover);
            tooltip.add(new Component[]{Component.literal(DAY_FORMAT.format(date) + ", "
                    + date.getDayOfWeek().getDisplayName(TextStyle.FULL, locale())),
                    tr("tooltip.revenue", ShopText.money(b.revenue(), false)),
                    tr("tooltip.sales", b.sales(), b.quantity())});
        }
        y += chartH + 6;

        int half = (width - 10) / 2;
        g.text(font, clip(tr("chart.hourly", hourRange(s.bestHour())), half), left, y, TEXT, false);
        g.text(font, clip(tr("chart.weekday", s.bestWeekday() == null ? Component.literal("—")
                        : Component.literal(s.bestWeekday().getDisplayName(TextStyle.FULL, locale()))), half),
                left + half + 10, y, TEXT, false);
        y += line;
        int hourNow = Instant.now().atZone(ZoneId.systemDefault()).getHour();
        int hourHover = bars(g, left, y, half, histH, s.hourly(), false, hourNow, mx, my);
        if (hourHover >= 0) {
            ShopStats.Bucket b = s.hourly()[hourHover];
            tooltip.add(new Component[]{Component.literal(hourRange(hourHover)),
                    tr("tooltip.sales", b.sales(), b.quantity()),
                    tr("tooltip.revenue", ShopText.money(b.revenue(), false))});
        }
        int today = LocalDate.now().getDayOfWeek().getValue() - 1;
        int dayHover = bars(g, left + half + 10, y, half, histH, s.weekday(), false, today, mx, my);
        if (dayHover >= 0) {
            ShopStats.Bucket b = s.weekday()[dayHover];
            tooltip.add(new Component[]{Component.literal(DayOfWeek.of(dayHover + 1).getDisplayName(TextStyle.FULL, locale())),
                    tr("tooltip.sales", b.sales(), b.quantity()),
                    tr("tooltip.revenue", ShopText.money(b.revenue(), false))});
        }
        y += histH + 6;

        List<Component> lines = new ArrayList<>();
        if (s.bestBarrel() >= 0 && s.bestBarrel() < data.barrels().size()) {
            ShopData.Barrel best = data.barrels().get(s.bestBarrel());
            lines.add(tr("insight.best_barrel", ShopText.itemName(best.item(), best.variant()),
                    ShopText.money(best.sales().week().revenue(), false)));
        }
        if (s.lastSale() > 0) {
            lines.add(tr("insight.last_sale", TimeText.agoSince(s.lastSale())));
        }
        ShopData.Barrel urgent = soonestSellOut();
        if (urgent != null) {
            int index = data.barrels().indexOf(urgent);
            lines.add(tr("insight.sell_out", ShopText.itemName(urgent.item(), urgent.variant()),
                    duration(ShopStats.hoursUntilSoldOut(data, index, now()))));
        }
        for (int i = 0; i < Math.min(insightLines, lines.size()); i++) {
            g.text(font, clip(lines.get(i), width), left, y, MUTED, false);
            y += line;
        }
        g.disableScissor();
        heights.put(Area.OVERVIEW, y - start);
        drawScrollbar(g, Area.OVERVIEW, mouseX, mouseY);
        if (!tooltip.isEmpty()) {
            g.setComponentTooltipForNextFrame(font, List.of(tooltip.getFirst()), mx, my);
        }
    }

    private record Card(Component label, Component value, Component sub, int subColor) {
    }

    /** Барный график; возвращает индекс столбика под курсором или -1. */
    private int bars(GuiGraphicsExtractor g, int x, int y, int w, int h, ShopStats.Bucket[] buckets,
                     boolean revenue, int highlight, int mx, int my) {
        surface(g, x, y, w, h, SURFACE, ROW_BORDER);
        double max = 0;
        for (ShopStats.Bucket b : buckets) {
            max = Math.max(max, revenue ? b.revenue() : b.quantity());
        }
        int n = buckets.length;
        int innerX = x + 2;
        int innerW = Math.max(n, w - 4);
        int hovered = -1;
        for (int i = 0; i < n; i++) {
            int x0 = innerX + i * innerW / n;
            int x1 = innerX + (i + 1) * innerW / n - 1;
            double v = revenue ? buckets[i].revenue() : buckets[i].quantity();
            int bh = max > 0 ? (int) Math.round(v / max * (h - 4)) : 0;
            if (v > 0) {
                bh = Math.max(bh, 1);
            }
            boolean over = mx >= x0 && mx <= x1 && my >= y && my < y + h;
            if (over) {
                hovered = i;
                g.fill(x0, y + 1, Math.max(x0 + 1, x1), y + h - 1, CHART_HOVER);
            }
            g.fill(x0, y + h - 2 - bh, Math.max(x0 + 1, x1), y + h - 2, i == highlight || over ? ACCENT : BAR_DIM);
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

    private void renderBarrels(GuiGraphicsExtractor g, int mx, int my) {
        Rect list = ShopLayout.clip(areaBounds(Area.LIST));
        heights.put(Area.LIST, data.barrels().size() * ROW - (ROW - 22));
        int offset = scroll(Area.LIST);
        int lw = list.width();
        int left = list.x();
        int hoverRow = listRowAt(mx, my);
        g.enableScissor(list.x(), list.y(), list.right(), list.bottom());
        int first = Math.max(0, offset / ROW);
        for (int i = first; i < data.barrels().size(); i++) {
            int y = list.y() - offset + i * ROW;
            if (y >= list.bottom()) {
                break;
            }
            ShopData.Barrel b = data.barrels().get(i);
            boolean isSelected = i == selected;
            boolean over = i == hoverRow;
            surface(g, left, y, lw, 22, isSelected || over ? highlightFill(isSelected, over) : SURFACE,
                    isSelected ? ACCENT : over ? BORDER_HOVER : ROW_BORDER);
            g.item(ShopText.stack(b.item()), left + 3, y + 3);
            int textW = lw - 26;
            Component revenue = ShopText.money(b.sales().week().revenue(), false);
            g.text(font, clip(ShopText.itemName(b.item(), b.variant()), textW - 6), left + 22, y + 3, TEXT, false);
            Component stock = b.soldOut() ? tr("sold_out") : tr("in_stock", b.count());
            if (b.owner() != null) {
                stock = Component.empty().append(stock).append(" · ").append(b.owner());
            }
            g.text(font, clip(stock, textW), left + 22, y + 12, b.soldOut() ? BAD : MUTED, false);
            int rx = left + lw - font.width(revenue) - 5;
            if (rx > left + 22 + font.width(stock) + 4) {
                g.text(font, revenue, rx, y + 12, ACCENT_TEXT, false);
            }
            if (showCompetition(b) && b.competition().cheaper() > 0 && !b.soldOut()) {
                g.fill(left + lw - 5, y + 3, left + lw - 3, y + 9, BAD);
            }
        }
        g.disableScissor();
        drawScrollbar(g, Area.LIST, mx, my);

        Rect details = ShopLayout.clip(areaBounds(Area.DETAILS));
        g.enableScissor(details.x(), details.y(), details.right(), details.bottom());
        int start = details.y() - scroll(Area.DETAILS);
        boolean hoverable = inside(details, mx, my);
        int end = renderDetails(g, details.x(), start, details.width(),
                hoverable ? mx : Integer.MIN_VALUE, hoverable ? my : Integer.MIN_VALUE);
        g.disableScissor();
        heights.put(Area.DETAILS, end - start);
        drawScrollbar(g, Area.DETAILS, mx, my);
    }

    /** Индекс строки списка бочек под курсором (без зазоров) или -1. */
    private int listRowAt(double mx, double my) {
        Rect list = ShopLayout.clip(areaBounds(Area.LIST));
        if (data == null || !list.contains(mx, my)) {
            return -1;
        }
        int local = (int) (my - list.y()) + scroll(Area.LIST);
        int index = local / ROW;
        return index < data.barrels().size() && local % ROW < 22 ? index : -1;
    }

    /** Подробности бочки; возвращает нижнюю границу содержимого. */
    private int renderDetails(GuiGraphicsExtractor g, int x, int y, int w, int mx, int my) {
        ShopData.Barrel b = current();
        if (b == null) {
            return y;
        }
        long now = now();
        int line = font.lineHeight + 2;
        g.item(ShopText.stack(b.item()), x, y);
        g.text(font, clip(ShopText.itemName(b.item(), b.variant()), w - 20), x + 20, y, TEXT, false);
        g.text(font, clip(Component.empty().append(ShopText.coords(b.x(), b.y(), b.z())).append(" · ")
                .append(tr("updated", TimeText.agoSince(b.lastSeen()))), w - 20), x + 20, y + font.lineHeight + 1, MUTED, false);
        y += 24;
        if (b.owner() != null) {
            g.text(font, clip(tr("detail.owner", b.owner()), w), x, y, ACCENT_TEXT, false);
            y += line;
        }

        if (b.soldOut()) {
            g.text(font, clip(tr("detail.sold_out"), w), x, y, BAD, false);
        } else {
            int stacks = b.maxStack() > 0 ? b.count() / b.maxStack() : 0;
            g.text(font, clip(stacks > 0 ? tr("detail.stock_stacks", b.count(), stacks) : tr("detail.stock", b.count()), w),
                    x, y, TEXT, false);
        }
        y += line;
        MutableComponent priceLine = tr("detail.price", ShopText.price(b.price()));
        if (b.payment() != null) {
            priceLine.append(" · ").append(tr("detail.payment", ShopText.money(b.payment(), false)));
        }
        g.text(font, clip(priceLine, w), x, y, MUTED, false);
        y += line + 4;

        // Превью содержимого: 3 ряда по 9 ячеек, как в самой бочке.
        if (b.slots() != null && !b.slots().isEmpty()) {
            ItemStack hovered = ItemStack.EMPTY;
            ShopData.Slot hoveredSlot = null;
            for (int i = 0; i < 27; i++) {
                int cx = x + (i % 9) * CELL;
                int cy = y + (i / 9) * CELL;
                g.fill(cx, cy, cx + CELL - 1, cy + CELL - 1, SURFACE);
            }
            for (ShopData.Slot slot : b.slots()) {
                if (slot.slot() >= 27) {
                    continue;
                }
                int cx = x + (slot.slot() % 9) * CELL;
                int cy = y + (slot.slot() / 9) * CELL;
                ItemStack stack = ShopText.stack(slot.item(), slot.count());
                boolean shulker = ru.sink_q.ppltrades.price.ItemVariants.isShulkerBox(stack);
                if (shulker) {
                    // Раскладка не несёт компонентов предмета: без этого шалкер с товаром выглядел бы «пустым».
                    stack.remove(DataComponents.CONTAINER);
                }
                g.item(stack, cx + 1, cy + 1);
                int inside = slot.contentsTotal();
                if (inside > 0) {
                    // Как у самой бочки в игре: на шалкере — сколько в нём товара.
                    g.itemDecorations(font, stack, cx + 1, cy + 1, ShopText.compactCount(inside));
                } else {
                    g.itemDecorations(font, stack, cx + 1, cy + 1);
                }
                if (mx >= cx && mx < cx + CELL && my >= cy && my < cy + CELL) {
                    hovered = stack;
                    hoveredSlot = slot;
                }
            }
            if (!hovered.isEmpty()) {
                if (ru.sink_q.ppltrades.price.ItemVariants.isShulkerBox(hovered)) {
                    List<Component> lines = new ArrayList<>(Screen.getTooltipFromItem(minecraft, hovered));
                    lines.addAll(Math.min(1, lines.size()), ShopText.shulkerLines(hoveredSlot));
                    g.setComponentTooltipForNextFrame(font, lines, mx, my);
                } else {
                    g.setTooltipForNextFrame(font, hovered, mx, my);
                }
            }
            y += 3 * CELL + 8;
        } else {
            g.text(font, clip(tr("detail.no_preview"), w), x, y, MUTED, false);
            y += line + 4;
        }

        // Продажи
        y = sectionTitle(g, x, y, w, tr("detail.sales"));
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
        g.text(font, clip(pace, w), x, y, MUTED, false);
        y += line + 6;

        // Конкуренция
        if (showCompetition(b)) {
            y = renderCompetition(g, b, index, now, x, y, w, line);
        }

        for (List<String> sign : b.signs()) {
            String text = String.join(" ", sign.stream().filter(l -> !l.isBlank()).toList());
            g.text(font, clip(Component.literal("✎ " + text), w), x, y, MUTED, false);
            y += line;
        }
        return y + 4;
    }

    private int renderCompetition(GuiGraphicsExtractor g, ShopData.Barrel b, int index, long now,
                                  int x, int y, int w, int line) {
        ShopData.Competition c = b.competition();
        y = sectionTitle(g, x, y, w, tr("detail.competition"));
        if (c.partial()) {
            g.text(font, clip(Component.translatable("ppltrades.market.partial"), w), x, y, WARN, false);
            y += line;
        }
        if (c.offers() == 0 && !c.partial()) {
            g.text(font, clip(tr("detail.no_competitors"), w), x, y, GOOD, false);
            y += line;
        } else {
            MutableComponent rank = c.rank() != null ? tr("detail.rank", c.rank(), c.offers() + 1)
                    : tr("detail.offers", c.offers());
            if (c.median() != null) {
                rank.append(" · ").append(tr("detail.median", ShopText.price(c.median())));
            }
            g.text(font, clip(rank, w), x, y, MUTED, false);
            y += line;
            if (c.cheaper() > 0 && c.cheapest() != null) {
                ShopData.Cheapest best = c.cheapest();
                g.text(font, clip(tr("detail.cheaper", c.cheaper(), ShopText.price(best.price()),
                        ShopText.coords(best.x(), best.y(), best.z())), w), x, y, BAD, false);
                y += line;
                if (b.price() != null && best.price() > 0) {
                    double diff = (b.price() - best.price()) * 100.0 / best.price();
                    g.text(font, clip(tr("detail.price_gap", fmt(diff)), w), x, y, MUTED, false);
                    y += line;
                }
                if (c.undercutSince() != null) {
                    g.text(font, clip(tr("detail.undercut_since", TimeText.agoSince(c.undercutSince())), w), x, y, WARN, false);
                    y += line;
                    ShopStats.UndercutImpact impact = ShopStats.undercutImpact(data, index, now);
                    if (impact != null) {
                        Double change = impact.changePercent();
                        Component text = change == null
                                ? tr("detail.impact.no_before", fmt(impact.afterPerDay()))
                                : tr("detail.impact", fmt(impact.beforePerDay()), fmt(impact.afterPerDay()), signed(change));
                        g.text(font, clip(text, w), x, y,
                                change == null ? MUTED : change < -10 ? BAD : change > 10 ? GOOD : MUTED, false);
                    } else {
                        g.text(font, clip(tr("detail.impact.too_early"), w), x, y, MUTED, false);
                    }
                    y += line;
                }
            } else if (c.rank() != null) {
                g.text(font, clip(tr("detail.best_price"), w), x, y, GOOD, false);
                y += line;
            }
        }
        return y + 6;
    }

    /** Подзаголовок раздела с разделительной линией, как в окне предмета. */
    private int sectionTitle(GuiGraphicsExtractor g, int x, int y, int w, Component title) {
        g.text(font, clip(title, w), x, y, TEXT, false);
        g.fill(x, y + font.lineHeight + 2, x + w, y + font.lineHeight + 3, ROW_BORDER);
        return y + font.lineHeight + 6;
    }

    private int windowLine(GuiGraphicsExtractor g, int x, int y, int w, String label, ShopData.Totals t) {
        MutableComponent line = Component.empty().append(tr(label).withColor(MUTED)).append(": ")
                .append(tr("window.value", t.quantity(), ShopText.money(t.revenue(), false), t.sales()));
        if (t.buyers() > 0) {
            line.append(" · ").append(tr("window.buyers", t.buyers()));
        }
        g.text(font, clip(line, w - 4), x + 4, y, t.sales() > 0 ? TEXT : MUTED, false);
        return y + font.lineHeight + 2;
    }

    // --- вкладка «История» ------------------------------------------------------------------------

    private void renderHistory(GuiGraphicsExtractor g, int mx, int my) {
        if (history == null) {
            drawMessage(g, tr(historyLoading ? "loading" : "error"), historyLoading ? MUTED : ERROR);
            return;
        }
        if (history.isEmpty()) {
            drawEmpty(g, "empty.history");
            return;
        }
        Rect clip = ShopLayout.clip(layout.content());
        int detailHeight = font.lineHeight + 4;
        int contentHeight = history.size() * HISTORY_ROW;
        for (var event : history) if (event.underpayment() != null) contentHeight += detailHeight;
        heights.put(Area.HISTORY, contentHeight);
        int offset = scroll(Area.HISTORY);
        g.enableScissor(clip.x(), clip.y(), clip.right(), clip.bottom());
        int nextY = clip.y() - offset;
        for (int i = 0; i < history.size(); i++) {
            int y = nextY;
            if (y >= clip.bottom()) {
                break;
            }
            ShopData.Event e = history.get(i);
            nextY += HISTORY_ROW + (e.underpayment() == null ? 0 : detailHeight);
            if (nextY <= clip.y()) continue;
            if ((i & 1) == 0) {
                g.fill(clip.x(), y, clip.right(), nextY, STRIPE);
            }
            g.item(ShopText.stack(e.item()), clip.x() + 1, y + 1);
            int color = e.isSoldOut() ? BAD : e.isUndercut() || e.underpayment() != null ? WARN : TEXT;
            Component text = e.underpayment() == null ? ShopText.event(e, true)
                    : ShopText.when(e.ts(), e.since()).append(" · ").append(ShopText.underpaymentTitle(e));
            int textWidth = clip.width() - 24;
            g.text(font, clip(text, textWidth), clip.x() + 22,
                    y + (HISTORY_ROW - font.lineHeight + 1) / 2, color, false);
            if (e.underpayment() != null) {
                var details = ShopText.underpaymentDetail(e.underpayment());
                g.text(font, clip(details, textWidth), clip.x() + 22, y + HISTORY_ROW, TEXT, false);
                if (clip.contains(mx, my) && my >= y && my < nextY) {
                    g.setComponentTooltipForNextFrame(font, List.of(ShopText.underpaymentTitle(e),
                            details, ShopText.coords(e.x(), e.y(), e.z())), mx, my);
                }
            }
        }
        g.disableScissor();
        drawScrollbar(g, Area.HISTORY, mx, my);
    }

    // --- ввод -------------------------------------------------------------------------------------

    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (scrollY != 0) {
            for (Area area : activeAreas()) {
                Rect bounds = areaBounds(area);
                if (bounds.contains(mouseX, mouseY)
                        && ShopLayout.maxScroll(heights.getOrDefault(area, 0), bounds.height()) > 0) {
                    int step = minecraft.hasShiftDown() ? bounds.height() : WHEEL_STEP;
                    scrolls.put(area, scroll(area) - (int) Math.signum(scrollY) * step);
                    scroll(area);
                    return true;
                }
            }
        }
        return super.mouseScrolled(mouseX, mouseY, scrollX, scrollY);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (finishInput(super.mouseClicked(event, doubleClick))) {
            return true;
        }
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return false;
        }
        for (Area area : activeAreas()) {
            Rect bounds = areaBounds(area);
            int content = heights.getOrDefault(area, 0);
            Rect track = ShopLayout.track(bounds);
            if (ShopLayout.maxScroll(content, bounds.height()) > 0 && track.contains(event.x(), event.y())) {
                Rect thumb = ShopLayout.thumb(track, content, scroll(area));
                dragging = area;
                dragGrab = event.y() >= thumb.y() && event.y() < thumb.bottom()
                        ? (int) event.y() - thumb.y() : thumb.height() / 2;
                scrolls.put(area, ShopLayout.dragScroll(track, content, event.y(), dragGrab));
                return true;
            }
        }
        if (tab == Tab.BARRELS && status == Status.READY) {
            int index = listRowAt(event.x(), event.y());
            if (index >= 0) {
                select(index);
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double deltaX, double deltaY) {
        if (dragging != null && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            Rect bounds = areaBounds(dragging);
            scrolls.put(dragging, ShopLayout.dragScroll(ShopLayout.track(bounds),
                    heights.getOrDefault(dragging, 0), event.y(), dragGrab));
            return true;
        }
        return super.mouseDragged(event, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (dragging != null && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            dragging = null;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        return finishInput(super.keyPressed(event));
    }

    private boolean finishInput(boolean handled) {
        if (pending != null) {
            Runnable action = pending;
            pending = null;
            action.run();
            return true;
        }
        return handled;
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

    private Component clip(Component text, int maxWidth) {
        return TextFit.styled(font, text, maxWidth);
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
