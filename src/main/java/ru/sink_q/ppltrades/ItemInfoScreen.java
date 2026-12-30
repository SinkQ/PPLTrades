package ru.sink_q.ppltrades;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.item.ItemStack;
import ru.sink_q.ppltrades.ItemInfoLayout.LotTable;
import ru.sink_q.ppltrades.ItemInfoLayout.Rect;
import ru.sink_q.ppltrades.ItemInfoLayout.Scroll;
import ru.sink_q.ppltrades.ItemInfoLayout.Section;
import ru.sink_q.ppltrades.ItemInfoPrices.Data;
import ru.sink_q.ppltrades.ItemInfoPrices.Table;
import ru.sink_q.ppltrades.ItemInfoPrices.Toolbar;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.price.ItemVariants;
import ru.sink_q.ppltrades.price.ListingJson;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.price.PriceStats;
import ru.sink_q.ppltrades.sign.PriceAdvisor;
import ru.sink_q.ppltrades.sign.PriceSlider;
import ru.sink_q.ppltrades.sign.SignNicks;
import ru.sink_q.ppltrades.util.Json;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static ru.sink_q.ppltrades.ItemInfoLayout.*;
import static ru.sink_q.ppltrades.TradeScreenTheme.*;

public final class ItemInfoScreen extends Screen {
    private static final int CHART_HEIGHT = 72;
    private static final int MAX_HISTORY_POINTS = 32;
    private static final int MAX_LISTINGS = 500;
    private static final int MAX_CHART_LINE_STEPS = 4096;
    private static final int INVALID_COORDINATE = Integer.MIN_VALUE;

    private static final Component PRICES = text("prices");
    private static final Component HISTORY = text("history");
    private static final Component MARKET = text("market");
    private static final int MARKET_ROWS = 4;
    private static final List<Component> TAB_LABELS = List.of(Component.translatable("ppltrades.comments.lots"),
            Component.translatable("ppltrades.comments.tab"), text("sell.tab"));
    private static final List<Component> LOT_LABELS = List.of(text("col.price"), text("col.count"), text("col.coords"),
            text("col.seller"), text("col.sign"), text("col.age"));

    enum Range {
        DAY("day", 86_400), WEEK("week", 604_800), MONTH("month", 2_592_000);

        final String api;
        final long spanSeconds;

        Range(String api, long spanSeconds) {
            this.api = api;
            this.spanSeconds = spanSeconds;
        }

        Component label() {
            return text("range." + api);
        }
    }

    static final class ViewState {
        private Section section = Section.LOTS;
        Range range = Range.WEEK;
        /** За штуку, за стак или за шалкер (не AUTO). */
        PpltradesConfig.PriceUnit unit;
        PriceCurrency currency;

        ViewState(PpltradesConfig.PriceUnit unit, PriceCurrency currency) {
            this.unit = unit == PpltradesConfig.PriceUnit.AUTO ? PpltradesConfig.PriceUnit.PIECE : unit;
            this.currency = currency;
        }

        Section active() {
            return section;
        }

        void select(Section section) {
            this.section = section;
        }
    }

    private record Point(long t, double median, double min, double avg) {
    }

    private record History(List<Point> points, boolean failed) {
    }

    private record Listing(BlockPos pos, String world, String dimension, double price, int count,
                           String sign, String seller, long lastSeen, int packSize) {
        String coords() {
            return pos.getX() + " " + pos.getY() + " " + pos.getZ();
        }
    }

    private record PricePane(Scroll scroll, Toolbar controls, Table table, int tableY,
                             int marketY, Toolbar ranges, int chartY, Data data, List<Point> points) {
    }

    private record SellText(int x, int y, int color, List<FormattedCharSequence> lines) {
    }

    private record SellPane(Scroll scroll, List<SellText> lines, int sliderY, int[] track, PriceAdvisor.Quote quote) {
    }

    private final Screen parent;
    private final ItemStack stack;
    private final String key;
    private final boolean mapArt;
    private final ItemCommentsPane comments;
    private final ViewState view;
    private final Map<Range, History> histories = new EnumMap<>(Range.class);
    private final Map<Range, TradeScreenButton> rangeButtons = new EnumMap<>(Range.class);
    private final Map<Section, TradeScreenButton> tabButtons = new EnumMap<>(Section.class);
    private List<Listing> listings;
    private boolean listingsRequested, listingsFailed, listingsPartial;
    private boolean rentalListings;
    private Long saleStock;
    private ItemInfoMarket.Stats market;
    private boolean marketRequested, marketFailed;
    private int lotOffset, priceOffset, sellOffset;
    private double sellSlider = PriceAdvisor.OPTIMAL_AT;
    private SellFilterScreen.Filter sellFilter = SellFilterScreen.Filter.ALL;
    private List<PriceAdvisor.Lot> competitors = List.of();
    private TradeScreenButton filterButton;
    private boolean sellDragging;
    private java.util.function.DoubleConsumer scrollDrag;
    private ItemInfoLayout layout;
    private Component metadata;
    private int[] lotWidths;
    private int unitWidth, currencyWidth;
    private int[] rangeWidths;
    private TradeScreenButton unitButton, currencyButton, siteButton, copyButton, retryLotsButton;
    private Runnable pending;
    private PricePane prices;
    private LotTable lots;
    private List<Listing> visibleListings = List.of();
    private SellPane sell;
    private List<Component> hoverTip = List.of();
    private Table priceTable;
    private Map<PriceStats.Window, PriceStats.Trend> tableStats;
    private int tableWidth, tableUnit;
    private PriceCurrency tableCurrency;
    private PriceAdvisor.Anchors cachedAnchors;
    private List<Listing> anchorListings;
    private long anchorMinute = Long.MIN_VALUE;
    private Map<PriceStats.Window, PriceStats.Trend> anchorStats;

    public ItemInfoScreen(Screen parent, ItemStack stack) {
        super(stack.getHoverName());
        this.parent = parent;
        this.stack = stack.copyWithCount(1);
        key = ItemVariants.priceKey(stack);
        mapArt = ItemVariants.isMapArt(stack);
        comments = new ItemCommentsPane(key);
        Map<PriceStats.Window, PriceStats.Trend> prices = priceStats();
        double ref = prices == null ? 1 : referenceMedian(prices);
        PpltradesConfig config = PpltradesConfig.get();
        PpltradesConfig.PriceUnit unit = config.priceUnit;
        if (stack.getMaxStackSize() <= 1) {
            unit = PpltradesConfig.PriceUnit.PIECE;
        } else if (unit == PpltradesConfig.PriceUnit.AUTO) {
            unit = ref < 1 ? PpltradesConfig.PriceUnit.STACK : PpltradesConfig.PriceUnit.PIECE;
        }
        view = new ViewState(unit, config.priceCurrency);
    }

    @Override
    protected void init() {
        int searchWidth = buttonWidth(text("search"));
        int siteWidth = buttonWidth(text("site"));
        metadata = metadata();
        lotWidths = LOT_LABELS.stream().mapToInt(font::width).toArray();
        lotWidths[0] = Math.max(43, lotWidths[0]);
        lotWidths[2] = Math.max(64, lotWidths[2]);
        lotWidths[4] = Math.max(65, lotWidths[4]);
        lotWidths[5] = Math.max(30, lotWidths[5]);
        layout = ItemInfoLayout.fit(width, height, new Metrics(font.lineHeight,
                Math.max(font.width(title), font.width(metadata)), searchWidth, siteWidth,
                ItemInfoPrices.preferredWidth(font::width), lotMinimum(), TAB_LABELS.stream().mapToInt(this::buttonWidth).toArray()));
        sellDragging = false;
        scrollDrag = null;
        priceTable = null;

        addButton(Component.translatable("gui.back"), null, ButtonStyle.CLOSE, this::onClose).place(layout.close(), true);
        addButton(text("search"), text("search.tooltip"), ButtonStyle.PRIMARY,
                () -> SignSearch.search(stack, () -> SignSearch.returnToWorld(this))).place(layout.search(), true);
        siteButton = addButton(text("site"), text("site.tooltip"), ButtonStyle.STANDARD, () -> {
            URI uri = itemUrl();
            if (uri != null) {
                ConfirmLinkScreen.confirmLinkNow(this, uri, false);
            }
        });
        siteButton.place(layout.site(), true);

        tabButtons.clear();
        rangeButtons.clear();
        for (int i = 0; i < layout.sections().size(); i++) {
            Section section = layout.sections().get(i);
            Component label = TAB_LABELS.get(section.ordinal());
            TradeScreenButton button = addButton(label, section == Section.SELL ? text("sell.tab.tooltip") : null,
                    ButtonStyle.TAB, () -> selectSection(section));
            Rect tab = layout.tabs().get(i);
            button.place(new Rect(tab.x() + TAB_INSET, tab.y() + TAB_INSET,
                    Math.max(0, tab.width() - 2 * TAB_INSET), Math.max(0, tab.height() - 2 * TAB_INSET)), true);
            tabButtons.put(section, button);
        }
        unitWidth = Math.max(Math.max(buttonWidth(text("unit.piece")), buttonWidth(text("unit.stack"))),
                buttonWidth(text("unit.shulker")));
        currencyWidth = Arrays.stream(PriceCurrency.values()).map(PriceDisplay::currencyLabel)
                .mapToInt(this::buttonWidth).max().orElseThrow();
        rangeWidths = Arrays.stream(Range.values()).map(Range::label).mapToInt(this::buttonWidth).toArray();
        unitButton = addButton(unitLabel(), text("unit.tooltip"), ButtonStyle.STANDARD, () -> view.unit = view.unit.next());
        currencyButton = addButton(PriceDisplay.currencyLabel(view.currency), text("currency.tooltip"), ButtonStyle.STANDARD, () ->
                view.currency = switch (view.currency) {
                    case DIAMONDS -> PriceCurrency.BLOCKS;
                    case BLOCKS -> PriceCurrency.MIXED;
                    case MIXED -> PriceCurrency.EXACT;
                    case EXACT -> PriceCurrency.DIAMONDS;
                });
        for (Range range : Range.values()) {
            rangeButtons.put(range, addButton(range.label(), null, ButtonStyle.STANDARD, () -> {
                view.range = range;
                requestHistory(true);
            }));
        }
        copyButton = addButton(text("sell.copy"), text("sell.copy.tooltip"), ButtonStyle.PRIMARY, this::copySellLine);
        filterButton = addButton(text("sell.filter.button"), text("sell.filter.tip"), ButtonStyle.STANDARD,
                () -> openSearchFilters(this));
        retryLotsButton = addButton(text("retry_lots"), null, ButtonStyle.STANDARD, this::loadListings);
        comments.init(font, this::addRenderableWidget);
        updateTabs();
        syncContent();
        requestHistory(false);
        if (key != null && !listingsRequested) {
            listingsRequested = true;
            loadListings();
        }
        if (key != null && !marketRequested) {
            marketRequested = true;
            PriceApi.fetchJson(PriceApi.analysisPath(key), json -> {
                market = ItemInfoMarket.parse(json);
                marketFailed = market == null;
            });
        }
    }

    private void selectSection(Section section) {
        view.select(section);
        updateTabs();
    }

    private void updateTabs() {
        Section active = view.active();
        tabButtons.forEach((tab, button) -> button.selected = tab == active);
        sellDragging = false;
        scrollDrag = null;
        comments.layout(active == Section.COMMENTS, layout.work());
    }

    private TradeScreenButton addButton(Component label, Component tip, ButtonStyle style, Runnable action) {
        TradeScreenButton button = addRenderableWidget(new TradeScreenButton(font, label, style, () -> pending = action));
        button.setTooltip(Tooltip.create(tip != null ? tip : label));
        return button;
    }

    private int buttonWidth(Component label) {
        return font.width(label) + 14;
    }

    private Component metadata() {
        TradeCategories.Entry entry = TradeCategories.get(stack);
        MutableComponent line = entry == null ? Component.empty()
                : Component.translatable("ppltrades.category." + entry.categoryId());
        if (key != null) {
            if (entry != null) {
                line.append(" · ");
            }
            line.append(key);
        }
        return line;
    }

    private URI itemUrl() {
        String url = PriceApi.commentsSiteUrl();
        if (key == null || url == null || url.isBlank()) {
            return null;
        }
        try {
            URI uri = URI.create(url + "/#/item/" + PriceApi.query(key).replace("+", "%20"));
            return uri.getHost() != null && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    ? uri : null;
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private int unit() {
        return view.unit.size(stack.getMaxStackSize());
    }

    private Component unitLabel() {
        return text(switch (view.unit) {
            case STACK -> "unit.stack";
            case SHULKER -> "unit.shulker";
            case AUTO, PIECE -> "unit.piece";
        });
    }

    private Map<PriceStats.Window, PriceStats.Trend> priceStats() {
        return key == null ? null : PriceApi.getPrices(key);
    }

    private void requestHistory(boolean retry) {
        Range requested = view.range;
        History last = histories.get(requested);
        if (key == null || last != null && (!retry || !last.failed())) {
            return;
        }
        histories.put(requested, new History(null, false));
        loadHistory(requested);
    }


    private void loadHistory(Range requested) {
        PriceApi.fetchJson(PriceApi.historyPath(requested.api, key), json -> {
            if (json == null) {
                histories.put(requested, new History(null, true));
                return;
            }
            JsonElement pointsElement = json.get("points");
            if (pointsElement == null || !pointsElement.isJsonArray()) {
                histories.put(requested, new History(null, true));
                return;
            }
            JsonArray pointsJson = pointsElement.getAsJsonArray();
            if (pointsJson.size() > MAX_HISTORY_POINTS) {
                histories.put(requested, new History(null, true));
                return;
            }
            long now = System.currentTimeMillis() / 1000;
            long oldestAllowed = now - requested.spanSeconds - 86_400;
            long newestAllowed = now + 86_400;
            List<Point> points = new ArrayList<>(pointsJson.size());
            for (JsonElement el : pointsJson) {
                try {
                    if (el == null || !el.isJsonObject()) {
                        continue;
                    }
                    JsonObject p = el.getAsJsonObject();
                    long t = Json.requireInteger(p, "t", oldestAllowed, newestAllowed);
                    double median = ListingJson.price(p, "median");
                    double min = ListingJson.price(p, "min");
                    double avg = ListingJson.price(p, "avg");
                    if (min > median || min > avg) {
                        continue;
                    }
                    points.add(new Point(t, median, min, avg));
                } catch (RuntimeException ignored) {
                    // Ignore an invalid sample while retaining valid samples from the response.
                }
            }
            points.sort(Comparator.comparingLong(Point::t));
            List<Point> ordered = new ArrayList<>(points.size());
            long previousTime = Long.MIN_VALUE;
            for (Point point : points) {
                if (point.t() > previousTime) {
                    ordered.add(point);
                    previousTime = point.t();
                }
            }
            histories.put(requested, new History(List.copyOf(ordered), false));
        });
    }


    void openSearchFilters(Screen origin) {
        if (key != null && !listingsRequested) {
            listingsRequested = true;
            loadListings();
        }
        net.minecraft.client.Minecraft.getInstance().gui.setScreen(new SellFilterScreen(origin, this, sellFilter,
                stack, competitors, origin != this ? null : filter -> {
                    sellFilter = filter;
                    sellOffset = 0;
                    anchorMinute = Long.MIN_VALUE;
                }));
    }

    boolean waitingForStock() {
        return key != null && listings == null && !listingsFailed;
    }

    Map<BlockPos, PriceAdvisor.Lot> searchStock() {
        Map<BlockPos, PriceAdvisor.Lot> result = new java.util.HashMap<>();
        long now = System.currentTimeMillis() / 1000;
        if (listings != null) for (Listing l : listings) {
            if (inListingWorld(l) && l.count() > 0) {
                result.put(l.pos(), new PriceAdvisor.Lot(l.price(), l.count(), Math.max(0, now - l.lastSeen()),
                        l.seller(), false, l.packSize()));
            }
        }
        return result;
    }

    private void loadListings() {
        listingsFailed = false;
        PriceApi.fetchListings(key, MAX_LISTINGS, json -> {
            if (json == null) {
                listingsFailed = true;
                return;
            }
            JsonElement listingsElement = json.get("listings");
            if (listingsElement == null || !listingsElement.isJsonArray()) {
                listingsFailed = true;
                return;
            }
            JsonArray listingsJson = listingsElement.getAsJsonArray();
            List<Listing> out = new ArrayList<>(Math.min(listingsJson.size(), MAX_LISTINGS));
            rentalListings = false;
            boolean completeStock = PriceApi.listingsComplete(json) && listingsJson.size() <= MAX_LISTINGS;
            long now = System.currentTimeMillis() / 1000;
            for (int i = 0; i < Math.min(listingsJson.size(), MAX_LISTINGS); i++) {
                try {
                    JsonElement el = listingsJson.get(i);
                    if (el == null || !el.isJsonObject()) {
                        completeStock = false;
                        continue;
                    }
                    JsonObject l = el.getAsJsonObject();
                    // Оценка продавца и рекомендации должны опираться только на продажу, а не на аренду.
                    // Проверяем сырые строки таблички до отображаемого усечения в ListingJson.sign().
                    if (ListingJson.isRental(l)) {
                        rentalListings = true;
                        continue;
                    }
                    ListingJson.Core c = ListingJson.core(l, now);
                    List<String> lines = new ArrayList<>();
                    for (String raw : ListingJson.sign(l)) {
                        String line = ListingJson.displayLine(raw);
                        if (!line.isEmpty()) {
                            lines.add(line);
                        }
                    }
                    // продавец — последняя строка, похожая на ник; в тексте таблички её не повторяем
                    int sellerLine = ListingJson.sellerLine(lines);
                    String seller = sellerLine < 0 ? "" : SignNicks.seller(lines.remove(sellerLine));
                    out.add(new Listing(new BlockPos(c.x(), c.y(), c.z()), c.world(), c.dimension(), c.price(),
                            c.count(), String.join(" / ", lines), seller, c.lastSeen(), c.packSize()));
                } catch (RuntimeException ignored) {
                    // Skip malformed or out-of-range entries without failing the whole listing response.
                    completeStock = false;
                }
            }
            listingsPartial = !PriceApi.listingsComplete(json) || Json.bool(json, "signListingsPartial");
            out.addAll(signOnlyListings(json, now));
            // Live pagination may repeat a barrel if its price changes while we page.
            var places = new java.util.HashSet<List<Object>>();
            out.removeIf(l -> !places.add(List.of(l.world(), l.dimension(), l.pos())));
            out.sort(java.util.Comparator.comparingDouble(Listing::price));
            listings = List.copyOf(out);
            // Older servers include rentals in the aggregate. Never substitute a partial page.
            saleStock = rentalListings && completeStock ? out.stream().mapToLong(Listing::count).sum() : null;
        });
    }



    private void syncContent() {
        Section active = view.active();
        siteButton.active = itemUrl() != null;
        unitButton.setMessage(unitLabel());
        unitButton.active = stack.getMaxStackSize() > 1;
        currencyButton.setMessage(PriceDisplay.currencyLabel(view.currency));
        prices = pricePane();
        priceOffset = prices.scroll().offset();
        placeInScroll(unitButton, prices.scroll(), prices.controls().buttons().getFirst());
        placeInScroll(currencyButton, prices.scroll(), prices.controls().buttons().getLast());
        for (Range range : Range.values()) {
            var button = rangeButtons.get(range);
            button.selected = range == view.range;
            placeInScroll(button, prices.scroll(), prices.ranges().buttons().get(range.ordinal()));
        }
        if (active == Section.LOTS) {
            visibleListings = listings == null ? List.of() : listings;
            lots = LotTable.fit(layout.work(), font.lineHeight, lotMinimum(), lotWidths, visibleListings.size(), lotOffset);
            lotOffset = lots.scroll().offset();
        }
        Rect work = scrollContent(layout.work());
        int retryWidth = Math.min(work.width(), buttonWidth(text("retry_lots")));
        Rect retry = new Rect(work.right() - retryWidth, work.y(), retryWidth, Math.min(CONTROL, work.height()));
        retryLotsButton.place(retry, active == Section.LOTS && listingsFailed);
        if (active == Section.SELL) {
            sell = sellPane();
            sellOffset = sell.scroll().offset();
        } else {
            copyButton.visible = false;
            filterButton.visible = false;
        }
        if (getFocused() instanceof AbstractWidget widget && !widget.visible) {
            clearFocus();
        }
    }

    private static void placeInScroll(TradeScreenButton button, Scroll scroll, Rect local) {
        Rect bounds = scroll.place(local);
        button.place(bounds, scroll.accepts(bounds, true));
    }

    private PricePane pricePane() {
        Rect clip = scrollContent(layout.prices());
        int width = clip.width();
        int line = font.lineHeight;
        Toolbar controls = Toolbar.fit(0, width, line, font.width(PRICES), unitWidth, currencyWidth);
        int tableY = controls.bottom() + 6;
        var stats = priceStats();
        if (priceTable == null || stats != tableStats || width != tableWidth || unit() != tableUnit
                || view.currency != tableCurrency) {
            tableStats = stats;
            tableWidth = width;
            tableUnit = unit();
            tableCurrency = view.currency;
            priceTable = ItemInfoPrices.table(stats, tableUnit, tableCurrency, width, line, font::width);
        }
        Toolbar ranges = Toolbar.fit(tableY + priceTable.height() + 9, width, line, font.width(HISTORY), rangeWidths);
        int chartY = ranges.bottom() + 5;
        History history = histories.get(view.range);
        List<Point> points = history == null ? null : history.points();
        Data data = Data.history(key != null, history != null && history.failed(), points == null ? -1 : points.size());
        int chartHeight = data.height(line, CHART_HEIGHT);
        // the market figures sit under the chart, separated by the same 9px as the table above it
        int marketY = chartY + chartHeight + 9;
        int contentHeight = key == null ? chartY + chartHeight : marketY + marketHeight(line);
        return new PricePane(new Scroll(clip, contentHeight, priceOffset), controls, priceTable,
                tableY, marketY, ranges, chartY, data, points);
    }

    private int lotMinimum() {
        return Arrays.stream(lotWidths).sum() + lotWidths.length * 2 + (lotWidths.length - 1) * GAP;
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        if (minecraft.level == null) {
            super.extractBackground(g, mouseX, mouseY, partialTick);
        }
        Rect bounds = layout.panel();
        panel(g, bounds.x(), bounds.y(), bounds.width(), bounds.height(), layout.bodyTop());
        if (!layout.compact()) {
            g.fill(bounds.x() + 1, layout.bodyTop(), layout.divider(), bounds.bottom() - 1, SIDEBAR);
            g.fill(layout.divider(), layout.bodyTop(), layout.divider() + 1, bounds.bottom() - 1, ROW_BORDER);
        }
        // drawn before the widgets: the tab buttons are segments inside this shared track
        List<Section> sections = layout.sections();
        boolean[] emphasised = new boolean[sections.size()];
        for (int i = 0; i < emphasised.length; i++) {
            TradeScreenButton tab = tabButtons.get(sections.get(i));
            emphasised[i] = tab != null && (tab.selected || tab.isMouseOver(mouseX, mouseY));
        }
        tabTrack(g, layout.tabs(), emphasised);
    }

    @Override
    public void tick() {
        super.tick();
        syncContent();
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        hoverTip = List.of();
        drawHeader(g, mouseX, mouseY);
        Section active = view.active();
        drawPrices(g, mouseX, mouseY);
        switch (active) {
            case LOTS -> drawListings(g, mouseX, mouseY);
            case COMMENTS -> comments.draw(g, mouseX, mouseY);
            case SELL -> drawSell(g, mouseX, mouseY);
        }
        if (!hoverTip.isEmpty()) {
            drawTooltip(g, mouseX, mouseY);
        }
    }

    private void drawHeader(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        Rect bounds = layout.identity();
        int iconY = layout.close().y() + (layout.close().height() - 16) / 2;
        g.item(stack, bounds.x() - 22, iconY);
        boolean hasMetadata = !metadata.getString().isEmpty();
        int nameY = hasMetadata ? bounds.y() : bounds.y() + (bounds.height() - font.lineHeight) / 2;
        g.text(font, TextFit.plain(font, title, bounds.width()), bounds.x(), nameY, TEXT, false);
        if (hasMetadata) {
            g.text(font, TextFit.plain(font, metadata, bounds.width()),
                    bounds.x(), bounds.y() + font.lineHeight + 2, MUTED, false);
        }
        if (bounds.contains(mouseX, mouseY) && (font.width(title) > bounds.width() || font.width(metadata) > bounds.width())) {
            hoverTip = hasMetadata ? List.of(title, metadata) : List.of(title);
        }
    }

    private void drawPrices(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        Scroll scroll = prices.scroll();
        Rect clip = scroll.clip();
        if (clip.height() == 0 || clip.width() == 0) {
            return;
        }
        scissor(g, clip);
        try {
            drawToolbarTitle(g, PRICES, scroll.place(prices.controls().title()));
            drawPriceTable(g);
            if (key != null) {
                drawMarket(g, mouseX, mouseY);
            }
            drawToolbarTitle(g, HISTORY, scroll.place(prices.ranges().title()));
            if (prices.data().plot()) {
                drawChart(g, mouseX, mouseY);
            } else {
                Component state = switch (prices.data()) {
                    case UNSUPPORTED -> text("key_unavailable");
                    case LOADING -> text("loading");
                    case FAILED -> text("load_failed");
                    default -> text("history_empty");
                };
                int y = scroll.y(prices.chartY());
                g.text(font, TextFit.plain(font, state, clip.width()), clip.x(), y, MUTED, false);
                if (clip.contains(mouseX, mouseY) && mouseY >= y && mouseY < y + font.lineHeight
                        && font.width(state) > clip.width()) {
                    hoverTip = List.of(state);
                }
            }
        } finally {
            g.disableScissor();
        }
        drawThumb(g, scroll, mouseX, mouseY);
    }

    /** Title line plus one row per figure. */
    private static int marketHeight(int line) {
        return line + 4 + MARKET_ROWS * (line + 3);
    }

    private void drawMarket(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        Scroll scroll = prices.scroll();
        Rect clip = scroll.clip();
        int line = font.lineHeight;
        int top = scroll.y(prices.marketY());
        g.text(font, TextFit.plain(font, MARKET, clip.width()), clip.x(), top, TEXT, false);
        int y = top + line + 4;
        if (market == null) {
            Component state = text(marketFailed ? "load_failed" : "loading");
            g.text(font, TextFit.plain(font, state, clip.width()), clip.x(), y, MUTED, false);
            return;
        }
        var figures = ItemInfoMarket.figures(market, System.currentTimeMillis() / 1000, weekMedian());
        if (saleStock != null) {
            figures = new ItemInfoMarket.Figures(saleStock, figures.soldPerDay(), figures.turnoverPerDay(),
                    figures.turnoverPerSellerDay(), figures.sellers(), figures.exact());
        }
        for (ItemInfoMarket.Row row : ItemInfoMarket.rows(figures, view.currency)) {
            int valueWidth = Math.min(font.width(row.value()), clip.width() * 3 / 5);
            drawFit(g, row.label(), clip.x() + 3, y, clip.width() - valueWidth - GAP - 3, MUTED);
            drawCell(g, row.value(), clip.right() - valueWidth - 3, y, valueWidth, true, TEXT);
            y += line + 3;
        }
        Rect block = Rect.edges(clip.x(), top, clip.right(), y);
        if (block.contains(mouseX, mouseY) && clip.contains(mouseX, mouseY)) {
            hoverTip = List.of(ItemInfoMarket.tooltip(figures));
        }
    }

    private void drawToolbarTitle(GuiGraphicsExtractor g, Component label, Rect bounds) {
        g.text(font, TextFit.plain(font, label, bounds.width()), bounds.x(), bounds.y(), TEXT, false);
    }

    private void drawPriceTable(GuiGraphicsExtractor g) {
        Scroll scroll = prices.scroll();
        Rect clip = scroll.clip();
        Table table = prices.table();
        int y = scroll.y(prices.tableY());
        if (table.rows().isEmpty()) {
            Component empty = text(key == null ? "key_unavailable" : "prices_empty");
            g.text(font, TextFit.plain(font, empty, clip.width()), clip.x(), y, MUTED, false);
            return;
        }
        int headerY = y + (table.headerHeight() - font.lineHeight + 1) / 2;
        surface(g, clip.x(), y, clip.width(), table.headerHeight(), SURFACE, ROW_BORDER);
        for (int i = 0; i < table.columns().size(); i++) {
            Rect col = table.columns().get(i);
            drawCell(g, ItemInfoPrices.HEADERS.get(i), clip.x() + col.x(), headerY, col.width(),
                    ItemInfoPrices.numeric(i), MUTED);
        }
        y += table.headerHeight();
        boolean first = true;
        for (var row : table.rows()) {
            if (!first) {
                g.fill(clip.x() + 2, y, clip.right() - 2, y + 1, ROW_BORDER);
            }
            first = false;
            // all cells start at the top of the row's centred text block, so first lines share a baseline
            // (the pixel row at y is the separator; the glyphs fill the top line-1 pixels of each text line)
            int top = y + 1 + (row.height() - row.block()) / 2;
            for (int i = 0; i < row.values().size(); i++) {
                Rect col = table.columns().get(i);
                int x = clip.x() + col.x();
                int w = col.width();
                boolean median = i == 1;
                if (median && table.inlineChange()) {
                    w -= ItemInfoPrices.CHANGE_GAP + table.changeWidth();
                    if (row.change() != null) {
                        drawFit(g, row.change(), x + w + ItemInfoPrices.CHANGE_GAP, top, table.changeWidth(), TEXT);
                    }
                }
                int textY = top;
                for (Component value : row.values().get(i)) {
                    drawCell(g, value, x, textY, w, ItemInfoPrices.numeric(i), median ? ACCENT_TEXT : TEXT);
                    textY += font.lineHeight;
                }
                if (median && !table.inlineChange() && row.change() != null) {
                    drawCell(g, row.change(), x, textY, w, true, TEXT);
                }
            }
            y += row.height();
        }
        g.fill(clip.x() + 2, y, clip.right() - 2, y + 1, ROW_BORDER);
    }

    private void drawCell(GuiGraphicsExtractor g, Component text, int x, int y, int width, boolean right, int color) {
        int w = font.width(text);
        drawFit(g, text, right && w < width ? x + width - w : x, y, width, color);
    }

    private void drawChart(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        List<Point> points = prices.points();
        Rect clip = prices.scroll().clip();
        int y = prices.scroll().y(prices.chartY());
        Rect bounds = new Rect(clip.x(), y, clip.width(), CHART_HEIGHT);
        int unit = unit();
        double lo = Double.MAX_VALUE;
        double hi = 0;
        for (Point point : points) {
            lo = Math.min(lo, point.min() * unit);
            hi = Math.max(hi, Math.max(point.median(), point.avg()) * unit);
        }
        if (hi - lo < 1e-9) {
            hi = lo * 1.1 + 1e-6;
            lo *= 0.9;
        }
        Component high = PriceDisplay.format(hi, view.currency);
        Component low = PriceDisplay.format(lo, view.currency);
        var geometry = ItemInfoPrices.Chart.fit(bounds, Math.max(font.width(high), font.width(low)));
        Rect labels = geometry.labels();
        Rect plot = geometry.plot();
        if (plot.width() < 3) {
            return;
        }
        surface(g, bounds.x(), bounds.y(), bounds.width(), bounds.height(), SURFACE, BORDER);
        g.fill(plot.x() - 3, plot.y(), plot.x() - 2, plot.bottom(), ROW_BORDER);
        drawFit(g, high, labels.x(), labels.y(), labels.width(), MUTED);
        drawFit(g, low, labels.x(), labels.bottom() - font.lineHeight, labels.width(), MUTED);

        long t0 = points.getFirst().t();
        long t1 = Math.max(t0 + 1, points.getLast().t());
        int px = plot.x() + 1, rx = plot.right() - 2;
        int py = plot.y() + 1, by = plot.bottom() - 2;
        int prevX = -1, prevMedian = 0, prevMin = 0;
        int nearest = 4;
        Point hover = null;
        boolean hovered = plot.contains(mouseX, mouseY) && clip.contains(mouseX, mouseY);
        for (Point point : points) {
            int x = points.size() == 1 ? (px + rx) / 2
                    : chartCoordinate(px + (double) (point.t() - t0) / (t1 - t0) * (rx - px), px, rx);
            int med = chartCoordinate(by - (point.median() * unit - lo) / (hi - lo) * (by - py), py, by);
            int min = chartCoordinate(by - (point.min() * unit - lo) / (hi - lo) * (by - py), py, by);
            if (x == INVALID_COORDINATE || med == INVALID_COORDINATE || min == INVALID_COORDINATE) {
                continue;
            }
            if (prevX >= 0) {
                line(g, prevX, prevMin, x, min, MUTED, px, rx, py, by);
                line(g, prevX, prevMedian, x, med, ACCENT, px, rx, py, by);
            } else if (points.size() == 1) {
                g.fill(x - 1, min - 1, x + 2, min + 2, MUTED);
            }
            g.fill(x - 1, med - 1, x + 2, med + 2, ACCENT);
            prevX = x;
            prevMedian = med;
            prevMin = min;
            int distance = Math.abs(mouseX - x);
            if (hovered && distance < nearest) {
                nearest = distance;
                hover = point;
            }
        }
        if (prices.data() == Data.SINGLE_POINT) {
            g.text(font, TextFit.plain(font, text("one_point"), bounds.width()),
                    bounds.x(), bounds.bottom() + GAP, MUTED, false);
        }
        if (hover != null) {
            hoverTip = List.of(text("point", TimeText.duration(System.currentTimeMillis() / 1000 - hover.t()),
                    priceText(hover.median()), priceText(hover.min())));
        }
    }

    private Component priceText(double perItem) {
        return PriceDisplay.format(perItem * unit(), view.currency);
    }

    private void drawListings(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        Rect pane = scrollContent(layout.work());
        if (pane.width() == 0 || pane.height() == 0) {
            return;
        }
        scissor(g, pane);
        try {
            if (lots.title() && !listingsFailed) {
                Component count = visibleListings.isEmpty() ? Component.empty()
                        : Component.literal(Integer.toString(visibleListings.size()) + (listingsPartial ? "+" : ""));
                int countWidth = font.width(count);
                g.text(font, TextFit.plain(font, listingsPartial ? Component.translatable("ppltrades.market.partial") : text("listings"),
                                pane.width() - countWidth - GAP),
                        pane.x(), pane.y(), TEXT, false);
                g.text(font, count, pane.right() - countWidth, pane.y(), MUTED, false);
            }
            if (visibleListings.isEmpty()) {
                Component status = text(key == null ? "key_unavailable" : listingsFailed ? "load_failed"
                        : listings == null ? "loading" : "lots_empty");
                if (listingsPartial) {
                    status = Component.translatable("ppltrades.market.partial");
                }
                int y = listingsFailed ? retryLotsButton.getBottom() + GAP : pane.y() + font.lineHeight + 6;
                g.text(font, TextFit.plain(font, status, pane.width()),
                        pane.x(), y, MUTED, false);
                if (pane.contains(mouseX, mouseY) && mouseY >= y && mouseY < y + font.lineHeight
                        && font.width(status) > pane.width()) {
                    hoverTip = List.of(status);
                }
                return;
            }
            drawLotHeadings(g);
            Scroll scroll = lots.scroll();
            if (scroll.clip().height() > 0) {
                drawLotRows(g, mouseX, mouseY, scroll);
            }
        } finally {
            g.disableScissor();
        }
        drawThumb(g, lots.scroll(), mouseX, mouseY);
    }

    private void drawLotHeadings(GuiGraphicsExtractor g) {
        Rect bounds = lots.headings();
        surface(g, bounds.x(), bounds.y(), bounds.width(), bounds.height(), SURFACE, ROW_BORDER);
        for (int i = 0; i < LOT_LABELS.size(); i++) {
            Rect col = lots.columns().get(i);
            drawFit(g, LOT_LABELS.get(i), col.x() + 2, col.y() + lotLine(i), col.width() - 4, MUTED);
        }
    }

    private int lotLine(int column) {
        return 3 + (lots.stacked() && (column == 3 || column == 4) ? font.lineHeight + 2 : 0);
    }

    private void drawLotRows(GuiGraphicsExtractor g, int mouseX, int mouseY, Scroll scroll) {
        Rect clip = scroll.clip();
        int hover = scroll.rowAt(mouseX, mouseY, lots.rowHeight(), visibleListings.size());
        long now = System.currentTimeMillis() / 1000;
        scissor(g, clip);
        try {
            for (int i = scroll.offset() / lots.rowHeight(); i < visibleListings.size(); i++) {
                int y = scroll.y(i * lots.rowHeight());
                if (y >= clip.bottom()) {
                    break;
                }
                Listing listing = visibleListings.get(i);
                boolean local = inListingWorld(listing);
                boolean selected = local && BarrelHighlight.isShown(listing.pos());
                if (selected || i == hover) {
                    fill(g, new Rect(clip.x(), y, clip.width(), lots.rowHeight()), highlightFill(selected, i == hover));
                    if (selected) {
                        g.fill(clip.x(), y + 1, clip.x() + 2, y + lots.rowHeight() - 1, ACCENT);
                    }
                }
                g.fill(clip.x(), y + lots.rowHeight() - 1, clip.right(), y + lots.rowHeight(), ROW_BORDER);
                boolean stockUnknown = listing.count() <= 0;
                List<Component> info = List.of(priceText(listing.price()), Component.literal(stockUnknown ? "?" : Integer.toString(listing.count())),
                        Component.literal(listing.coords()), Component.literal(listing.seller()),
                        Component.literal(listing.sign()), TimeText.duration(now - listing.lastSeen()));
                for (int col = 0; col < info.size(); col++) {
                    Rect bounds = lots.columns().get(col);
                    String visible = TextFit.plain(font, info.get(col), bounds.width() - 4);
                    int color = col == 0 ? ACCENT_TEXT : col == 4 || col == 5 ? MUTED : TEXT;
                    if (col == 5) {
                        long age = now - listing.lastSeen();
                        color = age < 3600 ? GOOD : age < 86400 ? WARN : age < 259200 ? 0xFFFFAB61 : BAD;
                    }
                    if (col == 0 && stockUnknown) {
                        color = SIGN_ONLY_PRICE; // остаток неизвестен — цена только с таблички
                    }
                    g.text(font, visible, bounds.x() + 2, y + lotLine(col), color, false);
                }
                if (i == hover) {
                    hoverTip = listingTip(info, local, selected, stockUnknown);
                }
            }
        } finally {
            g.disableScissor();
        }
    }

    private List<Component> listingTip(List<Component> info, boolean local, boolean selected, boolean stockUnknown) {
        List<Component> lines = new ArrayList<>();
        lines.add(PriceDisplay.header(unit(), stack.getMaxStackSize(), view.currency).append("  ").append(info.getFirst()));
        for (int i = 1; i < info.size(); i++) {
            if (!info.get(i).getString().isEmpty()) {
                lines.add(LOT_LABELS.get(i).copy().append(" · ").append(info.get(i)));
            }
        }
        if (stockUnknown) {
            lines.add(text("lot_sign_only.tip").withStyle(ChatFormatting.YELLOW));
        }
        lines.add(text(!local ? "lot_copy.tip" : selected ? "lot_clear.tip" : "lot_highlight.tip"));
        return lines;
    }

    private PriceAdvisor.Anchors sellAnchors() {
        if (key == null || listings == null && !listingsFailed) {
            return null;
        }
        long now = System.currentTimeMillis() / 1000;
        var stats = priceStats();
        if (anchorMinute == now / 60 && stats == anchorStats && listings == anchorListings) {
            return cachedAnchors;
        }
        List<PriceAdvisor.Lot> lots = listings == null ? List.of() : listings.stream()
                .filter(listing -> listing.count() > 0) // без остатка (только табличка) — не опора для цены
                .map(listing -> new PriceAdvisor.Lot(listing.price(), listing.count(), Math.max(0, now - listing.lastSeen()),
                        listing.seller().isEmpty() ? null : listing.seller(), false, listing.packSize())).toList();
        var week = stats == null ? null : stats.get(PriceStats.Window.WEEK);
        Double median = weekMedian();
        Double trend = median == null || week.previous() == null || week.previous().median() <= 0
                ? null : median / week.previous().median() - 1;
        String player = minecraft.getUser().getName();
        competitors = PriceAdvisor.activeLots(lots, player);
        if (!sellFilter.equals(SellFilterScreen.Filter.ALL)) {
            lots = lots.stream().filter(sellFilter::matches).toList();
            // A whole-market fallback would silently ignore an empty or narrow selection.
            median = null;
            trend = null;
        }
        cachedAnchors = PriceAdvisor.anchors(new PriceAdvisor.Market(lots, median, trend), player);
        anchorMinute = now / 60;
        anchorStats = stats;
        anchorListings = listings;
        return cachedAnchors;
    }

    private Double weekMedian() {
        if (rentalListings) return null; // Legacy aggregate prices may contain rental fees.
        var stats = priceStats();
        var week = stats == null ? null : stats.get(PriceStats.Window.WEEK);
        return week == null || week.current() == null ? null : week.current().median();
    }

    private SellPane sellPane() {
        Rect clip = scrollContent(layout.work());
        int w = clip.width();
        int maxStack = stack.getMaxStackSize();
        List<SellText> lines = new ArrayList<>();
        if (mapArt && !PpltradesConfig.get().shopMapCompetition) {
            copyButton.visible = false;
            filterButton.visible = false;
            int height = wrapSellText(lines, text("sell.map_comparison_off"), 0, 5, w, MUTED);
            return new SellPane(new Scroll(clip, height, 0), lines, -1, null, null);
        }
        boolean filtered = !sellFilter.equals(SellFilterScreen.Filter.ALL);
        filterButton.selected = filtered;
        int fw = Math.min(w, buttonWidth(filterButton.getMessage()));
        boolean inline = font.width(text("sell.title")) + fw + GAP <= w;
        int y = wrapSellText(lines, text("sell.title"), 0, inline ? 5 : 0, w, TEXT);
        Rect filterRect = new Rect(w - fw, inline ? 0 : y + 2, fw, CONTROL);
        y = filterRect.bottom();
        if (filtered) {
            Component range = text("sell.filter.summary",
                    PriceDisplay.format(sellFilter.min(), PriceCurrency.DIAMONDS),
                    Double.isInfinite(sellFilter.max()) ? "∞" : PriceDisplay.format(sellFilter.max(), PriceCurrency.DIAMONDS),
                    sellFilter.unit(), sellFilter.stock(), sellFilter.hours(), sellFilter.seller());
            y = wrapSellText(lines, range, 0, y + GAP, w, ACCENT_TEXT);
        }
        if (listingsPartial) {
            y = wrapSellText(lines, Component.translatable("ppltrades.market.partial"), 0, y + GAP, w, MUTED);
        }
        var anchors = sellAnchors();
        var quote = PriceSlider.quote(anchors, sellSlider, maxStack, null, 0);
        if (quote == null) {
            y = wrapSellText(lines, text(key == null ? "key_unavailable" : listings == null && !listingsFailed
                    ? "loading" : filtered && !listingsFailed ? "sell.filter.empty" : "sell.no_data"), 0, y + GAP, w, MUTED);
            copyButton.visible = false;
            Scroll empty = new Scroll(clip, y, sellOffset);
            placeInScroll(filterButton, empty, filterRect);
            return new SellPane(empty, lines, -1, null, null);
        }

        Component basis = filtered ? text("sell.filter.matches", anchors.active().size(), competitors.size())
                : text(anchors.fromListings() ? "sell.basis.lots" : "sell.basis.stats", anchors.active().size());
        y = wrapSellText(lines, basis, 0, y + 2, w, MUTED);
        int sliderY = y + 6;
        y = sliderY + PriceSlider.HEIGHT + 7;
        Component sign = Component.literal(PriceAdvisor.signLine(quote, maxStack)).withStyle(ChatFormatting.BOLD);
        Double reference = filtered ? null : weekMedian();
        var speed = PriceAdvisor.position(anchors, quote.unit(), reference).speed();
        Component speedLabel = PriceSlider.speed(speed);
        int speedX = font.width(sign) + GAP + 5;
        if (speedX + font.width(speedLabel) <= w) {
            wrapSellText(lines, speedLabel, speedX, y, w - speedX, PriceSlider.speedColor(speed));
            y = wrapSellText(lines, sign, 0, y, speedX - GAP, ACCENT_TEXT);
        } else {
            y = wrapSellText(lines, sign, 0, y, w, ACCENT_TEXT);
            y = wrapSellText(lines, speedLabel, 0, y + 1, w, PriceSlider.speedColor(speed));
        }
        Rect copy = new Rect(0, y + GAP, Math.min(w, buttonWidth(text("sell.copy"))), CONTROL);
        y = wrapSellText(lines, PriceSlider.position(anchors, quote.unit(), reference), 0, copy.bottom() + 6, w, MUTED);
        if (filtered) {
            y = wrapSellText(lines, text("sell.filter.comparison"), 0, y + 6, w, TEXT);
            for (var lot : anchors.queue().stream().limit(3).toList()) {
                y = wrapSellText(lines, text("sell.filter.row", lot.seller() == null ? "—" : lot.seller(),
                        PriceDisplay.format(lot.unitPrice() * sellFilter.unit(), PriceCurrency.DIAMONDS),
                        lot.count(), TimeText.duration(lot.ageSeconds())), 0, y + 2, w, MUTED);
            }
        }
        Component why = PriceSlider.why(anchors, maxStack);
        if (!why.getString().isEmpty()) {
            y = wrapSellText(lines, why, 0, y + 3, w, MUTED);
        }
        y = recommendations(lines, anchors, maxStack, y + 7, w);
        int have = inventoryCount();
        if (have > 0) {
            y = wrapSellText(lines, text("sell.inventory", have, PriceDisplay.amount(Math.round(have * quote.unit()), view.currency)), 0, y + 6, w, TEXT);
        }
        y = wrapSellText(lines, text("sell.tip"), 0, y + 6, w, MUTED);
        Scroll scroll = new Scroll(clip, y, sellOffset);
        placeInScroll(copyButton, scroll, copy);
        placeInScroll(filterButton, scroll, filterRect);
        int[] track = PriceSlider.trackBounds(clip.x(), scroll.y(sliderY), w);
        return new SellPane(scroll, lines, sliderY, track, quote);
    }

    private int recommendations(List<SellText> lines, PriceAdvisor.Anchors anchors, int maxStack, int y, int width) {
        String[] names = {"fast", "optimal", "max"};
        double[] targets = {PriceAdvisor.FAST_AT, PriceAdvisor.OPTIMAL_AT, PriceAdvisor.MAX_AT};
        List<Component> labels = new ArrayList<>();
        List<Component> signs = new ArrayList<>();
        int[] preferred = new int[3];
        for (int i = 0; i < targets.length; i++) {
            Component label = Component.translatable("ppltrades.sign." + names[i]);
            var quote = PriceSlider.quote(anchors, targets[i], maxStack, null, 0);
            Component sign = quote == null ? Component.literal("—") : Component.literal(PriceAdvisor.signLine(quote, maxStack));
            labels.add(label);
            signs.add(sign);
            preferred[i] = Math.max(font.width(label), font.width(sign));
        }
        if (Arrays.stream(preferred).sum() + 2 * GAP <= width) {
            List<Rect> columns = row(new Rect(0, y, width, 0), GAP, preferred);
            for (int i = 0; i < columns.size(); i++) {
                Rect col = columns.get(i);
                int next = wrapSellText(lines, labels.get(i), col.x(), y, col.width(), MUTED);
                wrapSellText(lines, signs.get(i), col.x(), next + 1, col.width(), TEXT);
            }
            return y + 2 * (font.lineHeight + 1) + 1;
        }
        for (int i = 0; i < labels.size(); i++) {
            Component line = labels.get(i).copy().append(" · ").append(signs.get(i));
            y = wrapSellText(lines, line, 0, y, width, TEXT) + 2;
        }
        return y;
    }

    private int wrapSellText(List<SellText> output, Component text, int x, int y, int width, int color) {
        List<FormattedCharSequence> lines = font.split(text, Math.max(1, width));
        output.add(new SellText(x, y, color, lines));
        return y + lines.size() * (font.lineHeight + 1);
    }

    private int inventoryCount() {
        int have = 0;
        if (minecraft.player != null) {
            var inventory = minecraft.player.getInventory();
            for (int i = 0; i < inventory.getContainerSize(); i++) {
                ItemStack item = inventory.getItem(i);
                if (!item.isEmpty() && key.equals(ItemVariants.priceKey(item))) {
                    have += item.getCount();
                }
            }
        }
        return have;
    }

    private void drawSell(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        Scroll view = sell.scroll();
        if (view.clip().height() == 0 || view.clip().width() == 0) {
            return;
        }
        scissor(g, view.clip());
        try {
            for (SellText text : sell.lines()) {
                int y = view.y(text.y());
                for (FormattedCharSequence line : text.lines()) {
                    g.text(font, line, view.clip().x() + text.x(), y, text.color(), false);
                    y += font.lineHeight + 1;
                }
            }
            if (sell.track() != null) {
                PriceSlider.draw(g, font, view.clip().x(), view.y(sell.sliderY()), view.clip().width(),
                        sellSlider, cachedAnchors, null, sellDragging);
            }
        } finally {
            g.disableScissor();
        }
        drawThumb(g, view, mouseX, mouseY);
    }

    private void copySellLine() {
        if (sell != null && sell.quote() != null) {
            String line = PriceAdvisor.signLine(sell.quote(), stack.getMaxStackSize());
            minecraft.keyboardHandler.setClipboard(line);
            if (minecraft.player != null) {
                minecraft.player.sendOverlayMessage(text("sell.copied", line));
            }
        }
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        if (view.active() == Section.COMMENTS && event.isConfirmation() && comments.submitFocused()) {
            return true;
        }
        return finishInput(super.keyPressed(event));
    }

    @Override
    public boolean mouseScrolled(double x, double y, double scrollX, double delta) {
        if (delta == 0) {
            return super.mouseScrolled(x, y, scrollX, delta);
        }
        Section active = view.active();
        if (layout.prices().contains(x, y)) {
            priceOffset = scroll(prices.scroll(), delta);
        } else if (active == Section.COMMENTS && comments.mouseScrolled(x, y, delta)) {
            return true;
        } else if (active == Section.SELL && layout.work().contains(x, y)) {
            if (overSlider(x, y)) {
                sellSlider = PriceSlider.scroll(sellSlider, delta);
            } else {
                sellOffset = scroll(sell.scroll(), delta);
            }
        } else if (active == Section.LOTS && layout.work().contains(x, y)) {
            lotOffset = scroll(lots.scroll(), delta);
        } else {
            return super.mouseScrolled(x, y, scrollX, delta);
        }
        syncContent();
        return true;
    }

    private int scroll(Scroll scroll, double delta) {
        int page = Math.max(1, scroll.clip().height() - CONTROL);
        int step = minecraft.hasShiftDown() ? page : Math.min(page, (font.lineHeight + 2) * 2);
        return Math.clamp(scroll.offset() - (int) Math.signum(delta) * step, 0, scroll.limit());
    }

    private boolean startScroll(MouseButtonEvent event, Scroll scroll, java.util.function.IntConsumer apply) {
        if (scroll == null || scroll.limit() == 0 || !scroll.track().contains(event.x(), event.y())) {
            return false;
        }
        Rect thumb = scroll.thumb();
        boolean onThumb = event.y() >= thumb.y() && event.y() < thumb.bottom();
        double grab = onThumb ? event.y() - thumb.y() : thumb.height() / 2.0;
        scrollDrag = y -> {
            apply.accept(scroll.offsetAt(y, grab));
            syncContent();
        };
        if (!onThumb) scrollDrag.accept(event.y());
        return true;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (finishInput(super.mouseClicked(event, doubleClick))) {
            return true;
        }
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT) {
            return false;
        }
        if (startScroll(event, prices.scroll(), value -> priceOffset = value)) return true;
        return switch (view.active()) {
            case COMMENTS -> startScroll(event, comments.currentScroll(), comments::setOffset)
                    || comments.mouseClicked(event, this);
            case SELL -> {
                if (startScroll(event, sell.scroll(), value -> sellOffset = value)) yield true;
                if (overSlider(event.x(), event.y())) {
                    sellDragging = true;
                    sellSlider = PriceSlider.valueAt(sell.track(), event.x());
                    syncContent();
                    yield true;
                }
                yield false;
            }
            case LOTS -> startScroll(event, lots.scroll(), value -> lotOffset = value)
                    || clickLot(event.x(), event.y());
        };
    }

    private boolean clickLot(double x, double y) {
        int index = lots.scroll().rowAt(x, y, lots.rowHeight(), visibleListings.size());
        if (index < 0) {
            return false;
        }
        Listing listing = visibleListings.get(index);
        Component message;
        if (!inListingWorld(listing)) {
            minecraft.keyboardHandler.setClipboard(listing.coords());
            message = text("lot_copied", listing.coords());
        } else if (BarrelHighlight.isShown(listing.pos())) {
            BarrelHighlight.clear();
            message = text("highlight_cleared");
        } else {
            minecraft.keyboardHandler.setClipboard(listing.coords());
            BarrelHighlight.show(listing.pos(), text("highlighted", listing.coords()));
            return true;
        }
        if (minecraft.player != null) {
            minecraft.player.sendOverlayMessage(message);
        }
        return true;
    }

    private boolean inListingWorld(Listing listing) {
        return BarrelHighlight.inCurrentWorld(listing.world(), listing.dimension());
    }

    /** Цена лота, у которого известна только табличка (остаток в бочке — «?»). */
    private static final int SIGN_ONLY_PRICE = 0xFFFFD27F;

    /** Бочки, которые с модом не открывали, — известна только табличка; count = 0 значит «остаток неизвестен». */
    private static List<Listing> signOnlyListings(JsonObject json, long now) {
        List<Listing> out = new ArrayList<>();
        for (var e : ru.sink_q.ppltrades.price.SignListings.parse(json, now)) {
            out.add(new Listing(new BlockPos(e.x(), e.y(), e.z()), e.world(), e.dimension(), e.price(), 0,
                    e.sign(), e.seller(), e.lastSeen(), e.packSize()));
        }
        return out;
    }

    private boolean overSlider(double x, double y) {
        return sell != null && sell.scroll().clip().contains(x, y) && PriceSlider.contains(sell.track(), x, y);
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (scrollDrag != null && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            scrollDrag.accept(event.y());
            return true;
        }
        if (sellDragging && sell.track() != null) {
            sellSlider = PriceSlider.valueAt(sell.track(), event.x());
            syncContent();
            return true;
        }
        return super.mouseDragged(event, dx, dy);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (scrollDrag != null && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            scrollDrag = null;
            return true;
        }
        if (sellDragging && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            sellDragging = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    private boolean finishInput(boolean handled) {
        if (pending == null) {
            return handled;
        }
        Runnable action = pending;
        pending = null;
        action.run();
        if (minecraft.gui.screen() == this) {
            syncContent();
        }
        return true;
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void drawFit(GuiGraphicsExtractor g, Component text, int x, int y, int availableWidth, int color) {
        if (availableWidth <= 0) {
            return;
        }
        int w = font.width(text);
        if (w <= availableWidth) {
            g.text(font, text, x, y, color, false);
            return;
        }
        float scale = availableWidth / (float) w;
        g.pose().pushMatrix();
        g.pose().translate(x, y + Math.round(font.lineHeight * (1 - scale) / 2));
        g.pose().scale(scale);
        g.text(font, text, 0, 0, color, false);
        g.pose().popMatrix();
    }

    private void drawTooltip(GuiGraphicsExtractor g, int mouseX, int mouseY) {
        int line = font.lineHeight + 1;
        int maxWidth = Math.max(1, Math.min(290, layout.panel().width() - 12));
        var lines = hoverTip.stream().flatMap(text -> font.split(text, maxWidth).stream()).toList();
        if (lines.isEmpty()) {
            return;
        }
        int height = lines.size() * line;
        float scale = Math.min(1f, Math.max(1, layout.panel().height() - 12) / (float) height);
        int w = lines.stream().mapToInt(font::width).max().orElse(0);
        Rect bounds = ItemInfoLayout.tooltip(layout.panel(), mouseX, mouseY,
                (int) Math.ceil(w * scale) + 8, (int) Math.ceil(height * scale) + 8);
        g.nextStratum();
        surface(g, bounds.x(), bounds.y(), bounds.width(), bounds.height(), SURFACE, BORDER);
        g.pose().pushMatrix();
        g.pose().translate(bounds.x() + 4, bounds.y() + 4);
        g.pose().scale(scale);
        int y = 0;
        for (FormattedCharSequence text : lines) {
            g.text(font, text, 0, y, TEXT, false);
            y += line;
        }
        g.pose().popMatrix();
    }

    private static void drawThumb(GuiGraphicsExtractor g, Scroll scroll, int mouseX, int mouseY) {
        Rect thumb = scroll.thumb();
        if (thumb.height() > 0) {
            scrollbar(g, thumb.x(), scroll.clip().y(), scroll.clip().bottom(), thumb.y(), thumb.height(),
                    scroll.track().contains(mouseX, mouseY));
        }
    }

    private static void scissor(GuiGraphicsExtractor g, Rect bounds) {
        g.enableScissor(bounds.x(), bounds.y(), bounds.right(), bounds.bottom());
    }

    private static void fill(GuiGraphicsExtractor g, Rect bounds, int color) {
        g.fill(bounds.x(), bounds.y(), bounds.right(), bounds.bottom(), color);
    }

    private static MutableComponent text(String name, Object... args) {
        return Component.translatable("ppltrades.info." + name, args);
    }

    /** Линия из квадратиков 1x1 (в GUI нет примитива линии под углом). */
    private static void line(GuiGraphicsExtractor g, int x1, int y1, int x2, int y2, int color,
                             int minX, int maxX, int minY, int maxY) {
        if (x1 < minX || x1 > maxX || x2 < minX || x2 > maxX
                || y1 < minY || y1 > maxY || y2 < minY || y2 > maxY) {
            return;
        }
        long dx = (long) x2 - x1;
        long dy = (long) y2 - y1;
        long rawSteps = Math.max(Math.abs(dx), Math.abs(dy));
        if (rawSteps > MAX_CHART_LINE_STEPS) {
            return;
        }
        int steps = (int) rawSteps;
        for (int s = 0; s <= steps; s++) {
            int x = x1 + (steps == 0 ? 0 : (int) (dx * s / steps));
            int y = y1 + (steps == 0 ? 0 : (int) (dy * s / steps));
            g.fill(x, y, x + 1, y + 1, color);
        }
    }

    private static int chartCoordinate(double value, int min, int max) {
        if (!Double.isFinite(value) || min > max) {
            return INVALID_COORDINATE;
        }
        double clipped = Math.max(min, Math.min(max, value));
        return (int) Math.round(clipped);
    }

    private static double referenceMedian(Map<PriceStats.Window, PriceStats.Trend> prices) {
        for (PriceStats.Window w : new PriceStats.Window[]{PriceStats.Window.WEEK, PriceStats.Window.DAY, PriceStats.Window.HOUR}) {
            PriceStats.Trend t = prices.get(w);
            if (t != null) {
                return (t.current() != null ? t.current() : t.previous()).median();
            }
        }
        return 1;
    }
}
