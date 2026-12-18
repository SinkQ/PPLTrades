package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.TextFit;
import ru.sink_q.ppltrades.TradeEditBox;
import ru.sink_q.ppltrades.exchange.ExchangeLayout.Rect;
import ru.sink_q.ppltrades.price.PriceApi;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;

import static ru.sink_q.ppltrades.TradeScreenTheme.*;
import static ru.sink_q.ppltrades.exchange.ExchangeLayout.CARD_HEAD;

/**
 * Release terminal. Only server-authorized spot trading is accessible to players.
 */
public final class ExchangeScreen extends Screen {
    private static final class Practice {
        private static final PaperSim SIM = new PaperSim();
    }
    private static KeyMapping key;
    private static boolean checkingShortcut;
    private static boolean fullMode;
    private final boolean spotMode = true;
    /** Last selected instrument, remembered between openings during the session. */
    private static String selected = PaperSim.INSTRUMENTS.getFirst().symbol();
    private static String selectedSpot;
    private static SpotExchangeOrder.PendingTicket spotPending;
    private static boolean spotPendingUncertain;
    private static PrimaryPurchase.PendingTicket primaryPending;
    private static boolean spotWriteInFlight;
    private boolean spotPreviewInFlight;
    private boolean primaryPreviewInFlight;
    private long selectedSpotOrderId = -1;
    private String selectedSpotOrderAccount;
    private String selectedSpotOrderOrigin;
    private static long nextSpotMarketAt;
    private static long nextSpotCandlesAt;
    private long nextSpotInstrumentsAt;
    private boolean spotClosed;
    private static long nextEntryCheck, entryValidUntil;
    private static boolean checkingEntry;

    private static String pickerBalance;
    private static java.util.UUID balancePlayer;
    private static long balanceValidUntil;

    public static String entryBalance() {
        return pickerBalance != null && System.currentTimeMillis() < balanceValidUntil
                && Objects.equals(balancePlayer, Minecraft.getInstance().getUser().getProfileId()) ? pickerBalance : "—";
    }

    /** Check public status before asking the pinned exchange for the current player's balance. */
    public static boolean entryOpen() {
        long now = System.currentTimeMillis();
        if (!checkingEntry && now >= nextEntryCheck) {
            nextEntryCheck = now + 15_000;
            String origin = PriceApi.spotPilotOrigin();
            if (origin.isBlank()) {
                entryValidUntil = balanceValidUntil = 0;
                return false;
            }
            checkingEntry = true;
            PriceApi.exchangeRequest(origin, "/v1/exchange/instruments", null, null, (status, json) -> {
                entryValidUntil = status == 200 && spotEnabled(json) && origin.equals(PriceApi.spotPilotOrigin())
                        ? System.currentTimeMillis() + 30_000 : 0;
            });
            PriceApi.exchangeRequest(origin, "/v1/config", null, null, (status, json) -> {
                if (status != 200 || !SpotExchangeData.officeEnabled(json) || !origin.equals(PriceApi.spotPilotOrigin())) {
                    checkingEntry = false;
                    balanceValidUntil = 0;
                    return;
                }
                var player = Minecraft.getInstance().getUser().getProfileId();
                String uuid = player.toString().replace("-", "");
                PriceApi.exchangeRequest(origin, "/v1/exchange/wallet", null, uuid, (code, account) -> {
                    checkingEntry = false;
                    balancePlayer = player;
                    pickerBalance = code == 200 && origin.equals(PriceApi.spotPilotOrigin())
                            ? SpotExchangeData.availableDiamonds(account, uuid) : null;
                    balanceValidUntil = System.currentTimeMillis() + 30_000;
                });
            });
        }
        return now < entryValidUntil;
    }

    private final Screen parent;
    private final String spotOrigin;
    /** Soft green/red, the same as the price table of the item window. */
    private static final int UP = GOOD;
    private static final int DOWN = BAD;
    private static final int FIELD_BG = 0xFF101012;
    private static final int TRACK = 0xFF1C1C1F;
    private static final int GRID = 0xFF202024;
    private static final int GRID_V = 0xFF1B1B1E;
    private static final int CROSSHAIR = 0x88A8A8B1;
    /** Amber «warning» pill, as in the sign panels. */
    private static final int WARN_FILL = 0xFF2A261F, WARN_BORDER = 0xFF6E5B3A, WARN_TEXT = 0xFFF5CF8A;
    private static final int PILL_H = 12;
    /** Compact table row: font height + 4. */
    private static final int ROW = 13;

    /** A segmented control: touching segments in screen coordinates and their buttons. */
    private record Track(List<Rect> segments, List<ExchangeButton> buttons) {
    }

    private final List<ExchangeButton> contentButtons = new ArrayList<>();
    private final Map<Integer, ExchangeButton> leverageButtons = new LinkedHashMap<>();
    private final Map<Integer, ExchangeButton> rangeButtons = new LinkedHashMap<>();
    private final List<Track> tracks = new ArrayList<>();
    private Track modeTrack;
    private ExchangeLayout layout;
    private PaperData.Snapshot data;
    private List<PaperSim.Quote> quotes = List.of();
    private List<SpotExchangeData.Instrument> spotInstruments = List.of();
    private SpotExchangeData.Snapshot spotSnapshot;
    private PrimaryPurchase.Sale spotPrimarySale;
    private List<SpotExchangeData.Candle> spotCandles = List.of();
    private List<JsonObject> spotHistory = List.of();
    private SpotExchangeData.Order spotReceipt;
    private boolean spotInstrumentsLoading;
    private boolean spotMarketLoading;
    private boolean spotCandlesLoading;
    private boolean spotHistoryLoading;
    private String spotCandleSymbol;
    private boolean healthy;
    private boolean autoTicks;
    private int accountTab;
    private int marketView;
    private boolean limitOrder;
    private String side = "long";
    private int leverage = 1;
    private int range = 48;
    private int scroll;
    private int historyScroll;
    private int autoClock;
    private boolean draggingScroll;
    private boolean pickerFocused;
    private int scrollGrab;
    private long resetUntil;
    private Runnable pending;
    private Component notice;
    private int noticeColor = MUTED;

    private ExchangeButton simple, full, refresh, reset, close;
    private ExchangeButton retrySpot, reconcileSpot, discardSpot, spotSite, wallet;
    private ExchangeButton longSide, shortSide, market, limit, submit;
    private ExchangeButton tickDown, tickUp, runTicks, applyPrice, closePosition, cancelOrder;
    private ExchangeButton positionTab, ordersTab, historyTab, chartTab, depthTab, tapeTab, jumpToTicket;
    private TradeEditBox quantity, limitPrice, stopLoss, takeProfit, tickPrice;
    private String quantityValue = "1", limitValue = "", stopValue = "", targetValue = "", tickValue = "";

    public ExchangeScreen(Screen parent) {
        super(Component.translatable("ppltrades.spot.title"));
        this.parent = parent;
        this.spotOrigin = PriceApi.spotPilotOrigin();
    }

    public static void register() {
        key = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.exchange",
                InputConstants.Type.KEYBOARD, InputConstants.UNKNOWN.getValue(), Ppltrades.KEY_CATEGORY));
    }

    /** A hotkey must not bypass the launch gate or replace a newly opened screen. */
    public static void tickOpen(Minecraft mc) {
        while (key != null && key.consumeClick()) {
            if (checkingShortcut || mc.player == null || mc.gui.screen() != null
                    || !PpltradesConfig.get().exchangeEnabled) continue;
            var player = mc.player;
            String origin = PriceApi.spotPilotOrigin();
            checkingShortcut = true;
            PriceApi.exchangeRequest(origin, "/v1/exchange/instruments", null, null, (status, json) -> {
                checkingShortcut = false;
                if (mc.player != player || mc.gui.screen() != null || !origin.equals(PriceApi.spotPilotOrigin())) return;
                if (status == 200 && spotEnabled(json)) mc.gui.setScreen(new ExchangeScreen(null));
                else player.sendSystemMessage(trSpot("closed"));
            });
        }
    }

    @Override
    protected void init() {
        contentButtons.clear();
        leverageButtons.clear();
        rangeButtons.clear();
        tracks.clear();
        draggingScroll = false;
        if (!PaperSim.known(selected)) selected = PaperSim.INSTRUMENTS.getFirst().symbol();
        close = button(Component.translatable(parent == null ? "ppltrades.config.close" : "gui.back"),
                ButtonStyle.CLOSE, this::onClose, false);
        refresh = button(tr("refresh"), ButtonStyle.STANDARD, this::load, false);
        reset = button(tr("reset"), ButtonStyle.STANDARD, this::reset, false);
        wallet = button(trSpot("wallet"), ButtonStyle.STANDARD,
                () -> minecraft.gui.setScreen(new ExchangeWalletScreen(this, spotOrigin)), false);
        wallet.setTooltip(Tooltip.create(trSpot("wallet.hint")));
        reset.setTooltip(Tooltip.create(tr("reset.hint")));
        simple = button(tr("simple"), ButtonStyle.TAB, () -> mode(false), false);
        full = button(tr("full"), ButtonStyle.TAB, () -> mode(true), false);
        longSide = button(tr("long"), ButtonStyle.STANDARD, () -> side = "long", true);
        shortSide = button(tr("short"), ButtonStyle.STANDARD, () -> side = "short", true);
        longSide.tone = UP;
        shortSide.tone = DOWN;
        longSide.setTooltip(Tooltip.create(tr("long.hint")));
        shortSide.setTooltip(Tooltip.create(tr("short.hint")));
        market = button(tr("market"), ButtonStyle.TAB, () -> limitOrder = false, true);
        limit = button(tr("limit"), ButtonStyle.TAB, () -> limitOrder = true, true);
        submit = button(tr("open.long"), ButtonStyle.PRIMARY, this::openPosition, true);
        tickDown = button(Component.literal("-1"), ButtonStyle.STANDARD, () -> movePrice(-1), true);
        tickUp = button(Component.literal("+1"), ButtonStyle.STANDARD, () -> movePrice(1), true);
        tickDown.setTooltip(Tooltip.create(tr("tick.down")));
        tickUp.setTooltip(Tooltip.create(tr("tick.up")));
        runTicks = button(tr("run"), ButtonStyle.STANDARD, () -> {
            autoTicks = !autoTicks;
            autoClock = 0;
        }, true);
        runTicks.setTooltip(Tooltip.create(tr("run.hint")));
        applyPrice = button(tr("tick.apply"), ButtonStyle.STANDARD, () -> {
            Integer price = ExchangeOrder.number(tickValue, 1_000_000);
            if (price != null) {
                tick(price);
            }
        }, true);
        closePosition = button(tr("close_position"), ButtonStyle.DANGER, () -> action("close"), true);
        cancelOrder = button(tr("cancel_order"), ButtonStyle.DANGER, this::cancelOrder, true);
        cancelOrder.setTooltip(Tooltip.create(trSpot("cancel.hint")));
        retrySpot = button(trSpot("pending.retry"), ButtonStyle.PRIMARY, this::retrySpotOrder, true);
        reconcileSpot = button(trSpot("pending.reconcile"), ButtonStyle.STANDARD, this::reconcileSpotOrder, true);
        discardSpot = button(trSpot("pending.discard"), ButtonStyle.DANGER, this::confirmDiscardSpotOrder, true);
        spotSite = button(trSpot("site"), ButtonStyle.STANDARD, this::openSpotSite, true);
        positionTab = button(tr("position"), ButtonStyle.TAB, () -> activity(0), true);
        ordersTab = button(tr("orders"), ButtonStyle.TAB, () -> activity(1), true);
        historyTab = button(tr("history"), ButtonStyle.TAB, () -> activity(2), true);
        chartTab = button(tr("chart.tab"), ButtonStyle.TAB, () -> marketView = 0, true);
        depthTab = button(tr("depth.tab"), ButtonStyle.TAB, () -> marketView = 1, true);
        tapeTab = button(tr("tape.tab"), ButtonStyle.TAB, () -> marketView = 2, true);
        jumpToTicket = button(tr("ticket.jump"), ButtonStyle.STANDARD, () -> scroll = layout.ticket().y(), true);
        for (int lev : new int[]{1, 2, 3, 5}) {
            leverageButtons.put(lev, button(Component.literal(lev + "x"), ButtonStyle.TAB, () -> leverage = lev, true));
        }
        for (int count : new int[]{24, 48, 96}) {
            var button = button(count == 96 ? tr("all") : Component.literal(Integer.toString(count)),
                    ButtonStyle.TAB, () -> range = count, true);
            button.setTooltip(Tooltip.create(tr("chart.range", count)));
            rangeButtons.put(count, button);
        }
        quantity = field("quantity", quantityValue, value -> quantityValue = value);
        limitPrice = field("limit_price", limitValue, value -> limitValue = value);
        stopLoss = field("stop_loss", stopValue, value -> stopValue = value);
        takeProfit = field("take_profit", targetValue, value -> targetValue = value);
        tickPrice = field("tick.price", tickValue, value -> tickValue = value);
        tickPrice.setTooltip(Tooltip.create(tr("tick.price.hint")));
        stopLoss.setTooltip(Tooltip.create(tr("bracket.hint")));
        takeProfit.setTooltip(Tooltip.create(tr("bracket.hint")));
        limitPrice.setTooltip(Tooltip.create(tr("limit.hint")));
        if (spotMode) {
            longSide.setMessage(trSpot("buy"));
            shortSide.setMessage(trSpot("sell"));
            longSide.setTooltip(Tooltip.create(trSpot("buy.hint")));
            shortSide.setTooltip(Tooltip.create(trSpot("sell.hint")));
            positionTab.setMessage(trSpot("account"));
            ordersTab.setMessage(trSpot("orders"));
            historyTab.setMessage(trSpot("history"));
            market.setMessage(trSpot("market"));
            limit.setMessage(trSpot("limit"));
            quantity.setMaxLength(10);
            limitPrice.setMaxLength(16);
            limitOrder = true;
            side = "long";
            for (var entry : rangeButtons.entrySet()) {
                entry.getValue().setTooltip(Tooltip.create(trSpot("chart.range", entry.getKey())));
            }
        }
        load();
        if (spotMode && hasSpotPending()) {
            String pendingOrigin = spotPending != null ? spotPending.origin() : primaryPending.origin();
            notice = pendingOrigin.equals(spotOrigin)
                    ? trSpot("pending.uncertain") : trSpot("pending.origin_changed");
            noticeColor = WARN;
        }
        relayout();
        setInitialFocus(simple);
    }

    private ExchangeButton button(Component label, ButtonStyle style, Runnable action, boolean content) {
        var result = addRenderableWidget(new ExchangeButton(font, label, style, () -> pending = action));
        result.setTooltip(Tooltip.create(label));
        if (content) {
            contentButtons.add(result);
        }
        return result;
    }

    private TradeEditBox field(String label, String value, java.util.function.Consumer<String> responder) {
        var result = addRenderableWidget(new TradeEditBox(font, 0, 0, 80, 20, tr(label)));
        result.setMaxLength(7);
        result.setValue(value);
        result.setResponder(responder);
        result.setHint(tr(label));
        return result;
    }

    private void mode(boolean advanced) {
        fullMode = advanced;
        marketView = 0;
        scroll = 0;
        resetUntil = 0;
        relayout();
    }

    private void openSpotSite() {
        if (!spotMode || spotOrigin == null || !spotOrigin.equals(PriceApi.spotPilotOrigin())) {
            notice = trSpot("pending.origin_changed");
            noticeColor = ERROR;
            return;
        }
        URI uri = SpotExchangeOrder.exchangeUri(spotOrigin, selectedSpot);
        if (uri == null) {
            notice = trSpot("error");
            noticeColor = ERROR;
            return;
        }
        if (spotSnapshot != null && spotSnapshot.primarySale()) {
            uri = uri.resolve("#/offerings");
        }
        ConfirmLinkScreen.confirmLinkNow(this, uri, false);
    }

    private void activity(int tab) {
        accountTab = tab;
        historyScroll = 0;
        if (spotMode && tab == 2) loadSpotHistory();
        relayout();
    }

    /** Switch instrument; prices differ by orders of magnitude, so price inputs are cleared. */
    private void select(int index) {
        if (spotMode) {
            if (index < 0 || index >= spotInstruments.size()) return;
            String symbol = spotInstruments.get(index).symbol();
            if (symbol.equals(selectedSpot)) return;
            selectedSpot = symbol;
            clearSelectedSpotOrder();
            historyScroll = 0;
            spotSnapshot = null;
            spotPrimarySale = null;
            spotCandles = List.of();
            spotCandleSymbol = null;
            limitValue = "";
            limitPrice.setValue("");
            spotHistory = List.of();
            loadSpotMarket();
            loadSpotCandles();
            return;
        }
        if (index < 0 || index >= PaperSim.INSTRUMENTS.size()) return;
        String symbol = PaperSim.INSTRUMENTS.get(index).symbol();
        if (symbol.equals(selected)) return;
        selected = symbol;
        limitValue = stopValue = targetValue = tickValue = "";
        for (TradeEditBox box : List.of(limitPrice, stopLoss, takeProfit, tickPrice)) box.setValue("");
        historyScroll = 0;
        resetUntil = 0;
        load();
    }

    private int selectedIndex() {
        if (spotMode) {
            for (int i = 0; i < spotInstruments.size(); i++) {
                if (spotInstruments.get(i).symbol().equals(selectedSpot)) return i;
            }
            return 0;
        }
        for (int i = 0; i < PaperSim.INSTRUMENTS.size(); i++) {
            if (PaperSim.INSTRUMENTS.get(i).symbol().equals(selected)) return i;
        }
        return 0;
    }

    private boolean ready() {
        return spotMode ? spotSnapshot != null : healthy && data != null;
    }

    private ExchangeOrder.Ticket ticket() {
        return ExchangeOrder.ticket(fullMode, side, quantityValue, leverage, limitOrder,
                limitValue, stopValue, targetValue, data == null ? 100 : data.mark(), data == null ? 0 : data.balance());
    }

    private void load() {
        if (spotMode) {
            if (shownTab() == 2) loadSpotHistory();
            if (spotInstruments.isEmpty()) loadSpotInstruments();
            else {
                loadSpotMarket();
                loadSpotCandles();
            }
            return;
        }
        request(null);
    }

    private void loadSpotInstruments() {
        if (spotOrigin == null || spotOrigin.isBlank()) {
            notice = trSpot("unconfigured");
            noticeColor = ERROR;
            return;
        }
        if (spotInstrumentsLoading || System.currentTimeMillis() < nextSpotInstrumentsAt) return;
        spotInstrumentsLoading = true;
        nextSpotInstrumentsAt = System.currentTimeMillis() + 15_000;
        PriceApi.exchangeRequest(spotOrigin, "/v1/exchange/instruments", null, null, (status, json) -> {
            spotInstrumentsLoading = false;
            if (status == 429) nextSpotInstrumentsAt = System.currentTimeMillis() + 30_000;
            if (!visible()) return;
            if (closedResponse(status, json)) {
                closeSpotMarket();
            } else if (status == 200 && spotEnabled(json)) {
                boolean firstLoad = spotInstruments.isEmpty();
                spotClosed = false;
                spotInstruments = SpotExchangeData.instruments(json);
                if (selectedSpot == null || spotInstruments.stream().noneMatch(i -> i.symbol().equals(selectedSpot))) {
                    spotSnapshot = null;
                    spotPrimarySale = null;
                    spotCandles = List.of();
                    clearSelectedSpotOrder();
                    limitPrice.setValue("");
                    selectedSpot = spotInstruments.isEmpty() ? null : spotInstruments.getFirst().symbol();
                }
                if (selectedSpot == null) {
                    notice = trSpot("empty");
                    noticeColor = MUTED;
                } else if (firstLoad || spotSnapshot == null) {
                    notice = hasSpotPending() ? trSpot("pending.uncertain") : trSpot("ready");
                    noticeColor = MUTED;
                    loadSpotMarket();
                    loadSpotCandles();
                }
            } else {
                notice = spotStatus(status);
                noticeColor = ERROR;
            }
            relayout();
        });
    }

    private void loadSpotMarket() {
        if (spotInstruments.isEmpty() || spotOrigin == null || spotOrigin.isBlank() || selectedSpot == null || spotMarketLoading
                || System.currentTimeMillis() < nextSpotMarketAt) return;
        spotMarketLoading = true;
        nextSpotMarketAt = System.currentTimeMillis() + 5_000;
        String symbol = selectedSpot;
        PriceApi.exchangeRequest(spotOrigin, "/v1/exchange/market?symbol=" + symbol + "&depth=10",
                null, null, (status, json) -> {
                    spotMarketLoading = false;
                    if (status == 429 || status == 0 || status >= 500) {
                        nextSpotMarketAt = System.currentTimeMillis() + 12_000;
                    }
                    if (!visible() || spotInstruments.isEmpty() || !symbol.equals(selectedSpot)) return;
                    if (status == 200 && closedResponse(status, json)) {
                        closeSpotMarket();
                        relayout();
                        return;
                    }
                    SpotExchangeData.Snapshot loaded = status == 200 && spotEnabled(json)
                            ? SpotExchangeData.snapshot(json) : null;
                    if (loaded != null && symbol.equals(loaded.instrument().symbol())) {
                        spotSnapshot = loaded;
                        spotPrimarySale = PrimaryPurchase.saleFromMarket(json);
                        if (selectedSpotOrderId > 0 && (!Objects.equals(selectedSpotOrderAccount, loaded.accountUuid())
                                || !Objects.equals(selectedSpotOrderOrigin, spotOrigin)
                                || loaded.openOrders().stream().noneMatch(order ->
                                order.id() == selectedSpotOrderId && order.remaining() > 0
                                        && "open".equals(order.status())))) {
                            clearSelectedSpotOrder();
                        }
                        if (hasSpotPending()) {
                            String pendingOrigin = spotPending != null ? spotPending.origin() : primaryPending.origin();
                            notice = pendingOrigin.equals(spotOrigin)
                                    ? trSpot("pending.uncertain") : trSpot("pending.origin_changed");
                        } else if (notice == null || notice.equals(trSpot("loading"))) {
                            notice = trSpot("ready");
                        }
                        noticeColor = MUTED;
                    } else {
                        spotSnapshot = null;
                        spotPrimarySale = null;
                        notice = spotStatus(status);
                        noticeColor = ERROR;
                    }
                    relayout();
                });
    }

    private void loadSpotCandles() {
        if (spotInstruments.isEmpty() || spotOrigin == null || spotOrigin.isBlank() || selectedSpot == null || spotCandlesLoading
                || System.currentTimeMillis() < nextSpotCandlesAt) return;
        spotCandlesLoading = true;
        nextSpotCandlesAt = System.currentTimeMillis() + 15_000;
        String symbol = selectedSpot;
        // The API caps this route at 500 candles; 96 avoids excessive history and keeps refreshes modest.
        PriceApi.exchangeRequest(spotOrigin, "/v1/exchange/candles?symbol=" + symbol + "&interval=5m&limit=96",
                null, null, (status, json) -> {
                    spotCandlesLoading = false;
                    if (status == 429 || status == 0 || status >= 500) {
                        nextSpotCandlesAt = System.currentTimeMillis() + 30_000;
                    }
                    if (!visible() || spotInstruments.isEmpty() || !symbol.equals(selectedSpot)) return;
                    spotCandles = status == 200 ? SpotExchangeData.candles(json, symbol, "5m") : List.of();
                    spotCandleSymbol = symbol;
                    if (status != 200 && spotSnapshot == null) {
                        notice = spotStatus(status);
                        noticeColor = ERROR;
                    }
                    relayout();
                });
    }

    private void loadSpotHistory() {
        if (spotOrigin == null || spotOrigin.isBlank() || spotSnapshot == null
                || spotSnapshot.accountUuid() == null || spotHistoryLoading) return;
        spotHistoryLoading = true;
        PriceApi.exchangeRequest(spotOrigin, "/v1/exchange/orders?limit=100", null,
                spotSnapshot.accountUuid(), (status, json) -> {
                    spotHistoryLoading = false;
                    if (!visible()) return;
                    if (status == 200 && SpotExchangeOrder.validOrderHistory(json)) {
                        List<JsonObject> values = new ArrayList<>();
                        for (var item : json.getAsJsonArray("orders")) {
                            if (item != null && item.isJsonObject()) values.add(item.getAsJsonObject().deepCopy());
                        }
                        spotHistory = List.copyOf(values);
                    } else {
                        notice = spotStatus(status);
                        noticeColor = ERROR;
                    }
                    relayout();
                });
    }

    // The public proxy hides the exchange until launch. No date or local clock unlocks orders.
    static boolean closedResponse(int status, JsonObject json) {
        if (status == 404) return true;
        if (status != 200 || json == null) return false;
        var enabled = json.get("exchangeEnabled");
        return enabled != null && enabled.isJsonPrimitive() && enabled.getAsJsonPrimitive().isBoolean()
                && (!enabled.getAsBoolean() || !isSpotPilot(json));
    }

    private void closeSpotMarket() {
        entryValidUntil = 0;
        spotClosed = true;
        spotSnapshot = null;
        spotPrimarySale = null;
        spotInstruments = List.of();
        spotHistory = List.of();
        spotCandles = List.of();
        clearSelectedSpotOrder();
        notice = trSpot(hasSpotPending() ? "pending.uncertain" : "closed");
        noticeColor = WARN;
    }

    static boolean spotEnabled(JsonObject json) {
        return isSpotPilot(json) && json.has("exchangeEnabled") && json.get("exchangeEnabled").isJsonPrimitive()
                && json.getAsJsonPrimitive("exchangeEnabled").isBoolean() && json.get("exchangeEnabled").getAsBoolean();
    }

    private static boolean isSpotPilot(JsonObject json) {
        return json != null && json.has("spotPilot") && json.get("spotPilot").isJsonPrimitive()
                && json.getAsJsonPrimitive("spotPilot").isBoolean() && json.get("spotPilot").getAsBoolean();
    }

    private Component spotStatus(int status) {
        return trSpot(status == 401 ? "unauthorized" : status == 403 ? "forbidden"
                : status == 429 ? "rate" : status == 0 || status >= 500 ? "offline" : "error");
    }

    private void request(JsonObject body) {
        resetUntil = 0;
        PaperClient.Result result = body == null ? Practice.SIM.get(selected) : Practice.SIM.post(selected, body);
        quotes = Practice.SIM.quotes();
        if (result.status() == 200 && result.snapshot() != null) {
            data = result.snapshot();
            healthy = true;
            notice = tr("ready");
            noticeColor = MUTED;
        } else {
            autoTicks = false;
            notice = tr(switch (result.status()) {
                case 409 -> "error.conflict";
                case 429 -> "error.rate";
                default -> "error.invalid";
            });
            noticeColor = ERROR;
            // The book itself is still valid; show its current state next to the error.
            PaperClient.Result current = Practice.SIM.get(selected);
            if (current.snapshot() != null) data = current.snapshot();
        }
        if (minecraft != null && layout != null) relayout();
    }

    private void action(String name) {
        if (!ready()) {
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("action", name);
        request(body);
    }

    private void openPosition() {
        if (spotMode) {
            openSpotOrder();
            return;
        }
        ExchangeOrder.Ticket parsed = ticket();
        if (ready() && data.position() == null && data.orders().isEmpty() && parsed.valid()) {
            autoTicks = false; // The first fill is always inspectable before synthetic ticks resume.
            request(parsed.body());
        }
    }

    private void cancelOrder() {
        if (spotMode) {
            if (!spotCancelReady() || selectedSpotOrderId <= 0
                    || !Objects.equals(selectedSpotOrderAccount, spotSnapshot.accountUuid())
                    || !Objects.equals(selectedSpotOrderOrigin, spotOrigin)) return;
            SpotExchangeData.Order order = spotSnapshot.openOrders().stream()
                    .filter(item -> item.id() == selectedSpotOrderId && item.remaining() > 0
                            && "open".equals(item.status())).findFirst().orElse(null);
            if (order == null) return;
            String origin = spotOrigin;
            String account = spotSnapshot.accountUuid();
            long orderId = order.id();
            if (!origin.equals(PriceApi.spotPilotOrigin())) {
                notice = trSpot("pending.origin_changed");
                noticeColor = ERROR;
                return;
            }
            spotWriteInFlight = true;
            relayout();
            PriceApi.exchangeRequest(origin, "/v1/exchange/orders/" + orderId + "/cancel",
                    new JsonObject(), account, (status, json) -> {
                        spotWriteInFlight = false;
                        if (!visible()) return;
                        if (!origin.equals(PriceApi.spotPilotOrigin())) {
                            notice = trSpot("pending.origin_changed");
                            noticeColor = ERROR;
                        } else if (status == 200) {
                            clearSelectedSpotOrder();
                            notice = trSpot("cancel.result", orderId);
                            noticeColor = MUTED;
                        } else if (status == 0 || status >= 500) {
                            notice = trSpot("cancel.unknown", orderId);
                            noticeColor = WARN;
                        } else {
                            notice = spotStatus(status);
                            noticeColor = ERROR;
                        }
                        loadSpotMarket();
                        relayout();
                    });
            return;
        }
        if (!ready() || data.orders().isEmpty()) {
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("action", "cancel");
        body.addProperty("orderId", data.orders().getFirst().id());
        request(body);
    }

    private boolean spotOrderReady() {
        return spotMode && spotSnapshot != null && spotSnapshot.exchangeEnabled()
                && spotSnapshot.accountAllowed() && spotSnapshot.accountUuid() != null
                && spotSnapshot.accountUuid().matches("[0-9a-f]{32}")
                && !spotSnapshot.primarySale() && spotSnapshot.instrument().active()
                && !spotWriteInFlight && !spotPreviewInFlight && !primaryPreviewInFlight && !hasSpotPending()
                && spotOrigin != null && !spotOrigin.isBlank();
    }

    /** Cancellation is intentionally independent of allowlist and instrument status. */
    private boolean spotCancelReady() {
        return spotMode && spotSnapshot != null && spotSnapshot.exchangeEnabled()
                && spotSnapshot.accountUuid() != null && spotSnapshot.accountUuid().matches("[0-9a-f]{32}")
                && !spotWriteInFlight && !spotPreviewInFlight && !primaryPreviewInFlight && !hasSpotPending()
                && spotOrigin != null && !spotOrigin.isBlank();
    }

    private static boolean hasSpotPending() {
        return spotPending != null || primaryPending != null;
    }

    private boolean primaryPurchaseReady() {
        return spotMode && spotSnapshot != null && spotSnapshot.exchangeEnabled()
                && spotSnapshot.accountAllowed() && spotSnapshot.accountUuid() != null
                && spotSnapshot.accountUuid().matches("[0-9a-f]{32}")
                && spotSnapshot.primarySale() && spotPrimarySale != null && spotPrimarySale.active()
                && spotPrimarySale.symbol().equals(selectedSpot)
                && spotPrimarySale.symbol().equals(spotSnapshot.instrument().symbol())
                && !spotWriteInFlight && !spotPreviewInFlight && !primaryPreviewInFlight && !hasSpotPending()
                && spotOrigin != null && !spotOrigin.isBlank();
    }

    private void clearSelectedSpotOrder() {
        selectedSpotOrderId = -1;
        selectedSpotOrderAccount = null;
        selectedSpotOrderOrigin = null;
    }

    private void openSpotOrder() {
        if (spotSnapshot != null && spotSnapshot.primarySale()) previewPrimaryPurchase();
        else previewSpotOrder();
    }

    private void previewPrimaryPurchase() {
        if (!primaryPurchaseReady()) return;
        if (!spotOrigin.equals(PriceApi.spotPilotOrigin())) {
            notice = trSpot("pending.origin_changed");
            noticeColor = ERROR;
            return;
        }
        PrimaryPurchase.Sale sale = spotPrimarySale;
        SpotExchangeData.Instrument instrument = spotSnapshot.instrument();
        Long qty = SpotExchangeOrder.quantity(quantityValue, instrument);
        if (qty == null || qty > sale.remaining()
                || sale.perPlayerLimit() != null && qty > sale.perPlayerLimit()
                || !SpotExchangeOrder.validLimit(instrument, qty, sale.price())) {
            notice = trSpot("invalid_quantity");
            noticeColor = ERROR;
            return;
        }
        PrimaryPurchase.PreviewTicket ticket;
        try {
            ticket = PrimaryPurchase.previewTicket(spotOrigin, spotSnapshot.accountUuid(), sale, qty);
        } catch (IllegalArgumentException exception) {
            notice = trSpot("error");
            noticeColor = ERROR;
            return;
        }
        primaryPreviewInFlight = true;
        notice = trSpot("preview.loading");
        noticeColor = MUTED;
        relayout();
        try {
            PriceApi.exchangeRequest(ticket.origin(), "/v1/exchange/offerings/" + ticket.sale().id() + "/preview",
                    ticket.body(), ticket.account(), (status, json) -> {
                        primaryPreviewInFlight = false;
                        if (!visible()) return;
                        if (!ticket.origin().equals(PriceApi.spotPilotOrigin())) {
                            notice = trSpot("pending.origin_changed");
                            noticeColor = ERROR;
                            relayout();
                            return;
                        }
                        if (!primaryPreviewCurrent(ticket)) {
                            notice = trSpot("preview.stale");
                            noticeColor = WARN;
                            relayout();
                            return;
                        }
                        PrimaryPurchase.Quote quote = status == 200 ? PrimaryPurchase.quote(json, ticket) : null;
                        if (quote == null) {
                            notice = status == 200 ? trSpot("error") : spotStatus(status);
                            noticeColor = ERROR;
                            relayout();
                            return;
                        }
                        showPrimaryConfirmation(ticket, quote);
                    });
        } catch (RuntimeException exception) {
            primaryPreviewInFlight = false;
            notice = trSpot("error");
            noticeColor = ERROR;
            relayout();
        }
    }

    private boolean primaryPreviewCurrent(PrimaryPurchase.PreviewTicket ticket) {
        return ticket != null && spotSnapshot != null && spotSnapshot.exchangeEnabled()
                && spotSnapshot.accountAllowed() && ticket.origin().equals(spotOrigin)
                && ticket.origin().equals(PriceApi.spotPilotOrigin())
                && ticket.account().equals(spotSnapshot.accountUuid())
                && ticket.sale().sameOffer(spotPrimarySale) && spotPrimarySale.active()
                && ticket.sale().symbol().equals(selectedSpot)
                && ticket.sale().symbol().equals(spotSnapshot.instrument().symbol())
                && ticket.quantity() <= spotPrimarySale.remaining();
    }

    private void showPrimaryConfirmation(PrimaryPurchase.PreviewTicket ticket, PrimaryPurchase.Quote quote) {
        if (!visible() || !primaryPurchaseReady() || !primaryPreviewCurrent(ticket)) return;
        Component details = trSpot("primary.confirm.price", priceText(quote.price())).copy()
                .append("\n").append(trSpot("primary.confirm.fee", priceText(quote.fee())))
                .append("\n").append(trSpot("primary.confirm.total", priceText(quote.total())));
        Minecraft.getInstance().gui.setScreen(new ConfirmScreen(yes -> {
            Minecraft.getInstance().gui.setScreen(this);
            if (!yes || !visible() || !primaryPurchaseReady() || !primaryPreviewCurrent(ticket)) return;
            try {
                primaryPending = PrimaryPurchase.pendingTicket(ticket, PrimaryPurchase.newClientOrderId());
                notice = trSpot("pending.sending");
                noticeColor = WARN;
                sendPrimaryPending(primaryPending);
            } catch (IllegalArgumentException exception) {
                notice = trSpot("error");
                noticeColor = ERROR;
            }
        }, trSpot("confirm.title", trSpot("buy"), quote.quantity(), ticket.sale().symbol()), details,
                trSpot("confirm.place"), trSpot("confirm.cancel")) {
            @Override
            public boolean isPauseScreen() {
                return false;
            }
        });
    }

    private void sendPrimaryPending(PrimaryPurchase.PendingTicket ticket) {
        if (ticket == null || ticket != primaryPending || spotWriteInFlight) return;
        if (!ticket.origin().equals(spotOrigin) || !ticket.origin().equals(PriceApi.spotPilotOrigin())) {
            notice = trSpot("pending.origin_changed");
            noticeColor = ERROR;
            relayout();
            return;
        }
        if (!spotMode || spotSnapshot == null || !ticket.account().equals(spotSnapshot.accountUuid())) {
            notice = trSpot("pending.uncertain");
            noticeColor = WARN;
            relayout();
            return;
        }
        spotWriteInFlight = true;
        relayout();
        try {
            PriceApi.exchangeRequest(ticket.origin(), ticket.path(), ticket.body(), ticket.account(),
                    (status, json) -> {
                        if (ticket != primaryPending) return;
                        spotWriteInFlight = false;
                        PrimaryPurchase.SubmissionResult result =
                                PrimaryPurchase.submissionResult(status, json, ticket);
                        if (result == PrimaryPurchase.SubmissionResult.ACCEPTED) {
                            primaryPending = null;
                            JsonObject acceptedOrder = json.getAsJsonObject("order");
                            spotReceipt = SpotExchangeData.validReceipt(acceptedOrder)
                                    ? SpotExchangeData.order(acceptedOrder) : null;
                            notice = spotReceipt == null ? trSpot("receipt.acknowledged")
                                    : trSpot("receipt.summary", spotReceipt.id(),
                                    Objects.requireNonNullElse(spotReceipt.status(), "?"),
                                    spotReceipt.filled(), priceText(spotReceipt.averagePrice()),
                                    priceText(spotReceipt.filledNotional()), priceText(spotReceipt.feesPaid()),
                                    spotReceipt.remaining());
                            noticeColor = MUTED;
                        } else if (result == PrimaryPurchase.SubmissionResult.AMBIGUOUS) {
                            notice = trSpot("pending.uncertain");
                            noticeColor = WARN;
                        } else {
                            primaryPending = null;
                            notice = spotStatus(status);
                            noticeColor = ERROR;
                        }
                        loadSpotMarket();
                        relayout();
                    });
        } catch (RuntimeException exception) {
            spotWriteInFlight = false;
            notice = trSpot("pending.uncertain");
            noticeColor = WARN;
            relayout();
        }
    }

    private void previewSpotOrder() {
        if (!spotOrderReady()) return;
        if (!spotOrigin.equals(PriceApi.spotPilotOrigin())) {
            notice = trSpot("pending.origin_changed");
            noticeColor = ERROR;
            return;
        }
        SpotExchangeData.Instrument instrument = spotSnapshot.instrument();
        String confirmedAccount = spotSnapshot.accountUuid();
        Long qty = SpotExchangeOrder.quantity(quantityValue, instrument);
        if (qty == null) {
            notice = trSpot("invalid_quantity");
            noticeColor = ERROR;
            return;
        }
        Long priceUnits = limitOrder ? SpotExchangeOrder.priceUnits(limitValue) : null;
        if (limitOrder) {
            if (priceUnits == null || !SpotExchangeOrder.validLimit(instrument, qty, priceUnits)) {
                notice = trSpot("invalid_price");
                noticeColor = ERROR;
                return;
            }
        }
        String spotSide = "long".equals(side) ? "buy" : "sell";
        // Same 1% market-price tolerance as the web ticket, or less if the instrument requires it.
        int slippage = Math.clamp(instrument.marketSlippageBps(), 1, 100);
        try {
            JsonObject body = SpotExchangeOrder.order(instrument.symbol(), spotSide, !limitOrder,
                    qty, priceUnits, slippage, SpotExchangeOrder.newClientOrderId());
            SpotExchangeOrder.PreviewTicket ticket = SpotExchangeOrder.previewTicket(
                    spotOrigin, confirmedAccount, instrument.symbol(), body);
            spotPreviewInFlight = true;
            notice = trSpot("preview.loading");
            noticeColor = MUTED;
            relayout();
            PriceApi.exchangeRequest(ticket.origin(), "/v1/exchange/preview", ticket.previewBody(),
                    ticket.account(), (status, json) -> {
                        spotPreviewInFlight = false;
                        if (!visible()) return;
                        if (!ticket.origin().equals(PriceApi.spotPilotOrigin())) {
                            notice = trSpot("pending.origin_changed");
                            noticeColor = ERROR;
                            relayout();
                            return;
                        }
                        if (spotSnapshot == null || !ticket.account().equals(spotSnapshot.accountUuid())
                                || !ticket.symbol().equals(selectedSpot)
                                || !ticket.symbol().equals(spotSnapshot.instrument().symbol())) {
                            notice = trSpot("preview.stale");
                            noticeColor = WARN;
                            relayout();
                            return;
                        }
                        SpotExchangeOrder.Preview preview = status == 200
                                ? SpotExchangeOrder.preview(json, ticket.previewBody()) : null;
                        if (preview == null) {
                            notice = status == 200 ? trSpot("error") : spotStatus(status);
                            noticeColor = ERROR;
                            relayout();
                            return;
                        }
                        if (!preview.executable()) {
                            notice = trSpot("preview.blocked." + preview.blockReason());
                            noticeColor = WARN;
                            relayout();
                            return;
                        }
                         showSpotConfirmation(ticket, preview, priceUnits);
                    });
        } catch (RuntimeException exception) {
            spotPreviewInFlight = false;
            notice = trSpot("error");
            noticeColor = ERROR;
        }
    }

    private void showSpotConfirmation(SpotExchangeOrder.PreviewTicket ticket,
                                      SpotExchangeOrder.Preview quote, Long limitPrice) {
        if (!visible() || !ticket.origin().equals(PriceApi.spotPilotOrigin())
                || !spotOrderReady() || spotSnapshot == null
                || !ticket.account().equals(spotSnapshot.accountUuid())
                || !ticket.symbol().equals(selectedSpot)) return;
        Component action = trSpot(quote.side());
        boolean buying = "buy".equals(quote.side());
        var details = Component.empty();
        if (limitPrice != null) {
            details.append(trSpot("confirm.limit", priceText(limitPrice))).append("\n");
        }
        if (quote.filledQuantity() > 0) {
            details.append(trSpot(buying ? "confirm.pay" : "confirm.receive",
                    priceText(quote.estimatedTotal()), priceText(quote.estimatedFee())));
        }
        if (quote.remainingQuantity() > 0) {
            if (quote.filledQuantity() > 0) {
                details.append("\n").append(trSpot("confirm.partial", quote.filledQuantity(), quote.quantity())).append(" ");
            }
            details.append(trSpot("remaining." + quote.remainingAction(), quote.remainingQuantity()));
            if ("rest".equals(quote.remainingAction()) && buying) {
                details.append("\n").append(trSpot("confirm.reserve", priceText(quote.reserveRequired())));
            }
        }
        Minecraft.getInstance().gui.setScreen(new ConfirmScreen(yes -> {
            Minecraft.getInstance().gui.setScreen(this);
            if (!yes || !visible() || !spotOrderReady() || spotSnapshot == null
                    || !ticket.origin().equals(spotOrigin)
                    || !ticket.origin().equals(PriceApi.spotPilotOrigin())
                    || !ticket.account().equals(spotSnapshot.accountUuid())
                    || !ticket.symbol().equals(selectedSpot)
                    || !ticket.symbol().equals(spotSnapshot.instrument().symbol())) return;
            try {
                spotPending = SpotExchangeOrder.pendingTicket(
                        ticket.origin(), ticket.account(), ticket.orderBody());
                spotPendingUncertain = false;
                notice = trSpot("pending.sending");
                noticeColor = WARN;
                sendSpotPending(spotPending);
            } catch (IllegalArgumentException exception) {
                notice = trSpot("error");
                noticeColor = ERROR;
            }
        }, trSpot("confirm.title", action, quote.quantity(), quote.symbol()), details,
                limitPrice == null ? action : trSpot("confirm.place"), trSpot("confirm.cancel")) {
            @Override
            public boolean isPauseScreen() {
                return false;
            }
        });
    }

    private void sendSpotPending(SpotExchangeOrder.PendingTicket ticket) {
        if (ticket == null || ticket != spotPending || spotWriteInFlight) return;
        if (!ticket.origin().equals(PriceApi.spotPilotOrigin())) {
            notice = trSpot("pending.origin_changed");
            noticeColor = ERROR;
            relayout();
            return;
        }
        spotWriteInFlight = true;
        relayout();
        try {
            PriceApi.exchangeRequest(ticket.origin(), ticket.path(), ticket.body(), ticket.expectedAccount(),
                    (status, json) -> {
                        if (ticket != spotPending) return;
                        spotWriteInFlight = false;
                        SpotExchangeOrder.SubmissionResult result =
                                SpotExchangeOrder.submissionResult(status, json, ticket);
                        if (result == SpotExchangeOrder.SubmissionResult.ACCEPTED) {
                            spotPending = null;
                            spotPendingUncertain = false;
                            JsonObject acceptedOrder = json.getAsJsonObject("order");
                            spotReceipt = SpotExchangeData.validReceipt(acceptedOrder)
                                    ? SpotExchangeData.order(acceptedOrder) : null;
                            notice = spotReceipt == null ? trSpot("receipt.acknowledged")
                                    : trSpot("receipt.summary", spotReceipt.id(),
                                    Objects.requireNonNullElse(spotReceipt.status(), "?"),
                                    spotReceipt.filled(), priceText(spotReceipt.averagePrice()),
                                    priceText(spotReceipt.filledNotional()), priceText(spotReceipt.feesPaid()),
                                    spotReceipt.remaining());
                            if (spotReceipt != null && spotReceipt.cancelReason() != null
                                    && !spotReceipt.cancelReason().isBlank()) {
                                notice = notice.copy().append(" · ")
                                        .append(trSpot("receipt.cancel_reason", spotReceipt.cancelReason()));
                            }
                            noticeColor = MUTED;
                        } else if (result == SpotExchangeOrder.SubmissionResult.AMBIGUOUS || spotPendingUncertain) {
                            spotPendingUncertain = true;
                            notice = trSpot("pending.uncertain");
                            noticeColor = WARN;
                        } else {
                            spotPending = null;
                            notice = spotStatus(status);
                            noticeColor = ERROR;
                        }
                        loadSpotMarket();
                        relayout();
                    });
        } catch (RuntimeException exception) {
            spotWriteInFlight = false;
            spotPendingUncertain = true;
            notice = trSpot("pending.uncertain");
            noticeColor = WARN;
            relayout();
        }
    }

    private void retrySpotOrder() {
        if (spotWriteInFlight) return;
        if (primaryPending != null && primaryRetryReady()) sendPrimaryPending(primaryPending);
        else if (spotPending != null && spotOrderRetryReady()) sendSpotPending(spotPending);
    }

    private boolean primaryRetryReady() {
        return primaryPending != null && spotSnapshot != null && spotSnapshot.exchangeEnabled()
                && primaryPending.origin().equals(spotOrigin)
                && primaryPending.account().equals(spotSnapshot.accountUuid());
    }

    private boolean spotOrderRetryReady() {
        return spotPending != null && spotSnapshot != null && spotSnapshot.exchangeEnabled()
                && spotPending.origin().equals(spotOrigin) && spotPending.expectedAccount().equals(spotSnapshot.accountUuid());
    }

    private void reconcileSpotOrder() {
        if (primaryPending != null) {
            reconcilePrimaryOrder(primaryPending);
            return;
        }
        SpotExchangeOrder.PendingTicket ticket = spotPending;
        if (ticket == null || spotWriteInFlight || spotHistoryLoading) return;
        if (!ticket.origin().equals(PriceApi.spotPilotOrigin())) {
            notice = trSpot("pending.origin_changed");
            noticeColor = ERROR;
            return;
        }
        spotHistoryLoading = true;
        PriceApi.exchangeRequest(ticket.origin(), "/v1/exchange/orders?limit=100", null,
                ticket.expectedAccount(), (status, json) -> {
                    spotHistoryLoading = false;
                    if (!visible() || ticket != spotPending) return;
                    if (status == 200 && SpotExchangeOrder.validOrderHistory(json)) {
                        if (SpotExchangeOrder.historyContains(json, ticket)) {
                            spotPending = null;
                            spotPendingUncertain = false;
                            notice = trSpot("pending.reconciled");
                            noticeColor = MUTED;
                        } else {
                            notice = trSpot("pending.not_found");
                            noticeColor = WARN;
                        }
                    } else {
                        notice = status == 200 ? trSpot("error") : spotStatus(status);
                        noticeColor = ERROR;
                    }
                    relayout();
                });
    }

    private void reconcilePrimaryOrder(PrimaryPurchase.PendingTicket ticket) {
        if (ticket == null || spotWriteInFlight || spotHistoryLoading) return;
        if (!ticket.origin().equals(spotOrigin) || !ticket.origin().equals(PriceApi.spotPilotOrigin())) {
            notice = trSpot("pending.origin_changed");
            noticeColor = ERROR;
            return;
        }
        spotHistoryLoading = true;
        PriceApi.exchangeRequest(ticket.origin(), "/v1/exchange/orders?limit=100", null,
                ticket.account(), (status, json) -> {
                    spotHistoryLoading = false;
                    if (!visible() || ticket != primaryPending) return;
                    if (status == 200 && PrimaryPurchase.historyContains(json, ticket)) {
                        primaryPending = null;
                        notice = trSpot("pending.reconciled");
                        noticeColor = MUTED;
                    } else if (status == 200 && SpotExchangeOrder.validOrderHistory(json)) {
                        notice = trSpot("pending.not_found");
                        noticeColor = WARN;
                    } else {
                        notice = status == 200 ? trSpot("error") : spotStatus(status);
                        noticeColor = ERROR;
                    }
                    relayout();
                });
    }

    private void confirmDiscardSpotOrder() {
        SpotExchangeOrder.PendingTicket ticket = spotPending;
        PrimaryPurchase.PendingTicket primaryTicket = primaryPending;
        if (ticket == null && primaryTicket == null || spotWriteInFlight || spotHistoryLoading) return;
        Minecraft.getInstance().gui.setScreen(new ConfirmScreen(yes -> {
            Minecraft.getInstance().gui.setScreen(this);
            if (yes && !spotWriteInFlight && (ticket != null && ticket == spotPending
                    || primaryTicket != null && primaryTicket == primaryPending)) {
                if (ticket != null) spotPending = null;
                if (primaryTicket != null) primaryPending = null;
                spotPendingUncertain = false;
                notice = trSpot("pending.discarded");
                noticeColor = WARN;
                relayout();
            }
        }, trSpot("pending.discard.title"), trSpot("pending.discard.body"),
                trSpot("pending.discard.confirm"), trSpot("confirm.cancel")) {
            @Override
            public boolean isPauseScreen() {
                return false;
            }
        });
    }

    private void movePrice(int delta) {
        if (ready()) {
            tick(Math.clamp(data.mark() + delta, 1, 1_000_000));
        }
    }

    private void tick(long price) {
        if (!ready()) {
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("action", "tick");
        body.addProperty("price", price);
        request(body);
    }

    /** Two clicks within 5 s reset every instrument and the shared balance. */
    private void reset() {
        if (!ready()) {
            return;
        }
        long now = System.nanoTime();
        if (resetUntil > now) {
            autoTicks = false;
            action("reset");
        } else {
            autoTicks = false;
            resetUntil = now + 5_000_000_000L;
            notice = tr("reset.confirm_hint");
            noticeColor = WARN;
        }
    }

    @Override
    public void tick() {
        super.tick();
        if (spotMode && visible()) {
            long now = System.currentTimeMillis();
            if (!spotInstrumentsLoading && spotOrigin != null && !spotOrigin.isBlank()
                    && now >= nextSpotInstrumentsAt) {
                loadSpotInstruments();
            } else {
                if (!spotMarketLoading && now >= nextSpotMarketAt) loadSpotMarket();
                if (!spotCandlesLoading && now >= nextSpotCandlesAt) loadSpotCandles();
            }
        }
        if (!spotMode && autoTicks && ready() && ++autoClock >= 20) {
            autoClock = 0;
            long armed = resetUntil;
            Practice.SIM.step(ThreadLocalRandom.current());
            load();
            resetUntil = armed;
        }
        relayout();
    }

    // --- placement ---------------------------------------------------------------------------------

    private Rect screen(Rect r) {
        return layout.screen(r, scroll);
    }

    private void place(ExchangeButton button, int x, int y, int w, boolean show) {
        place(button, new Rect(x, y, Math.max(1, w), 20), show);
    }

    private void place(ExchangeButton button, Rect r, boolean show) {
        Rect bounds = screen(r);
        button.place(bounds.x(), bounds.y(), bounds.width(), bounds.height(), show && layout.fullyVisible(bounds));
    }

    private void place(TradeEditBox field, Rect r, boolean show) {
        place(field, r.x(), r.y(), r.width(), show);
    }

    private void place(TradeEditBox field, int x, int y, int w, boolean show) {
        Rect bounds = screen(new Rect(x, y, Math.max(1, w), 20));
        field.setX(bounds.x());
        field.setY(bounds.y());
        field.setWidth(bounds.width());
        field.visible = show && layout.fullyVisible(bounds);
        field.active = true;
        field.setEditable(true);
    }

    /**
     * Places TAB buttons inside touching content segments (inset like the item window tabs) and
     * remembers the track for painting. A track that is partly scrolled out hides with its buttons.
     */
    private void placeTrack(List<Rect> segments, List<ExchangeButton> buttons, boolean show) {
        List<Rect> onScreen = new ArrayList<>(segments.size());
        boolean all = show;
        for (Rect segment : segments) {
            Rect s = screen(segment);
            onScreen.add(s);
            all &= layout.fullyVisible(s);
        }
        for (int i = 0; i < buttons.size(); i++) {
            Rect s = onScreen.get(i);
            buttons.get(i).place(s.x() + TAB_INSET, s.y() + TAB_INSET, Math.max(1, s.width() - 2 * TAB_INSET),
                    Math.max(1, s.height() - 2 * TAB_INSET), all);
        }
        if (all) {
            tracks.add(new Track(List.copyOf(onScreen), List.copyOf(buttons)));
        }
    }

    private void relayout() {
        int resetW = spotMode ? font.width(trSpot("wallet")) + 16
                : Math.max(font.width(tr("reset")), font.width(tr("reset.confirm"))) + 16;
        int modeW = Math.max(font.width(tr("simple")), font.width(tr("full"))) + 16;
        layout = ExchangeLayout.fit(width, height, fullMode,
                spotMode ? Math.max(1, spotInstruments.size()) : PaperSim.INSTRUMENTS.size(),
                font.width(tr("refresh")) + 16, resetW, modeW);
        if (!layout.marketTabs()) marketView = 0;
        scroll = Math.clamp(scroll, 0, layout.maxScroll());
        historyScroll = Math.clamp(historyScroll, 0, maxHistoryScroll());
        tracks.clear();

        var header = layout.header();
        int panelBottom = layout.panel().bottom();
        placeHeader(close, header.close(), panelBottom);
        placeHeader(refresh, header.refresh(), panelBottom);
        placeHeader(reset, header.reset(), panelBottom);
        reset.visible &= !spotMode;
        placeHeader(wallet, header.reset(), panelBottom);
        boolean walletShown = spotMode && PpltradesConfig.get().walletEnabled;
        wallet.visible &= walletShown;
        wallet.active = walletShown;
        boolean armed = resetUntil > System.nanoTime();
        reset.setMessage(tr(armed ? "reset.confirm" : "reset"));
        reset.style = armed ? ButtonStyle.DANGER : ButtonStyle.STANDARD;
        refresh.active = true;
        reset.active = ready() && !spotMode;
        boolean modesShown = header.modes().getFirst().bottom() <= panelBottom;
        for (int i = 0; i < 2; i++) {
            Rect s = header.modes().get(i);
            (i == 0 ? simple : full).place(s.x() + TAB_INSET, s.y() + TAB_INSET, s.width() - 2 * TAB_INSET,
                    s.height() - 2 * TAB_INSET, modesShown);
        }
        modeTrack = modesShown ? new Track(header.modes(), List.of(simple, full)) : null;
        simple.selected = !fullMode;
        full.selected = fullMode;

        for (var button : contentButtons) {
            button.visible = false;
            button.active = ready();
        }
        placeSimulation();
        placeChartToolbar();
        placeTicket();
        placeAccount();
        // Never keep keyboard focus on a now-hidden advanced field or a clipped button.
        if (getFocused() instanceof net.minecraft.client.gui.components.AbstractWidget widget && !widget.visible) {
            setFocused(null);
        }
    }

    private void placeSimulation() {
        if (spotMode) {
            for (ExchangeButton button : List.of(tickDown, tickUp, runTicks, applyPrice)) button.visible = false;
            tickPrice.visible = false;
            return;
        }
        Rect s = layout.sim();
        int x = s.x(), y = s.y();
        runTicks.setMessage(tr(autoTicks ? "pause" : "run"));
        runTicks.selected = autoTicks;
        if (fullMode && !layout.stacked()) {
            // Terminal: two rows at the bottom of the instrument column.
            place(tickDown, x, y, 24, true);
            place(tickUp, x + 28, y, 24, true);
            place(runTicks, x + 56, y, s.width() - 56, true);
            place(tickPrice, x, y + 24, s.width() - 50, true);
            place(applyPrice, s.right() - 46, y + 24, 46, true);
        } else {
            place(tickDown, x, y, 26, true);
            place(tickUp, x + 30, y, 26, true);
            int runW = layout.stacked() ? 60 : s.width() - 60;
            place(runTicks, x + 60, y, runW, true);
            boolean wrap = s.height() > 28;
            int fx = wrap ? x : x + 64 + runW, fy = y + (wrap ? 24 : 0);
            place(tickPrice, fx, fy, 72, fullMode);
            place(applyPrice, fx + 76, fy, 56, fullMode);
        }
        tickDown.active = ready() && data.mark() > 1;
        tickUp.active = ready() && data.mark() < 1_000_000;
        applyPrice.active = ready() && ExchangeOrder.number(tickValue, 1_000_000) != null;
    }

    private void placeChartToolbar() {
        Rect chart = layout.chart();
        int rangeY = chart.y() + 2 + (layout.splitChartToolbar() ? 22 : 0);
        placeTrack(ExchangeLayout.segments(chart.right() - 6 - 96, rangeY, 96, 3),
                List.copyOf(rangeButtons.values()), marketView == 0);
        for (var entry : rangeButtons.entrySet()) {
            entry.getValue().active = spotMode ? !spotCandles.isEmpty() : data != null;
            entry.getValue().selected = entry.getKey() == range;
        }
        int reserve = layout.splitChartToolbar() ? 12 : 12 + 96 + 8;
        int tabW = Math.max(1, Math.min(64, (chart.width() - reserve) / 3));
        placeTrack(ExchangeLayout.segments(chart.x() + 6, chart.y() + 2, tabW * 3, 3),
                List.of(chartTab, depthTab, tapeTab), layout.marketTabs());
        chartTab.active = depthTab.active = tapeTab.active = true;
        chartTab.selected = marketView == 0;
        depthTab.selected = marketView == 1;
        tapeTab.selected = marketView == 2;
        // Only the stacked fallback can push the ticket below the fold.
        Rect q = layout.quote();
        boolean shortcut = layout.stacked() && layout.ticket().bottom() > layout.body().height();
        place(jumpToTicket, q.right() - 6 - 56, q.y() + (q.height() - 20) / 2, 56, shortcut);
        jumpToTicket.active = true;
        int siteWidth = Math.clamp(font.width(trSpot("site")) + 14, 78, 142);
        boolean siteFits = q.width() >= siteWidth + 92 && q.height() >= 26;
        place(spotSite, new Rect(q.right() - siteWidth - 6, q.y() + 4, siteWidth, 20),
                spotMode && siteFits);
        spotSite.active = spotMode && !spotInstruments.isEmpty() && SpotExchangeOrder.exchangeUri(spotOrigin, selectedSpot) != null;
    }

    private void placeTicket() {
        var f = layout.form();
        boolean primary = spotMode && spotSnapshot != null && spotSnapshot.primarySale();
        if (primary) side = "long";
        place(longSide, f.longSide(), !primary || !spotMode);
        place(shortSide, f.shortSide(), !primary);
        longSide.selected = "long".equals(side);
        shortSide.selected = "short".equals(side);
        place(quantity, f.quantity(), true);
        if (spotMode) {
            Rect typeRect = fullMode ? f.market() : f.leverage().getFirst();
            int typeX = typeRect.x(), typeY = typeRect.y(), typeW = fullMode ? typeRect.width() : f.leverage().getLast().right() - typeX;
            placeTrack(ExchangeLayout.segments(typeX, typeY, typeW, 2), List.of(market, limit), !primary);
        } else if (fullMode) placeTrack(List.of(f.market(), f.limit()), List.of(market, limit), true);
        market.selected = !limitOrder;
        limit.selected = limitOrder;
        placeTrack(f.leverage(), List.copyOf(leverageButtons.values()), !spotMode);
        for (var entry : leverageButtons.entrySet()) {
            entry.getValue().selected = entry.getKey() == leverage;
        }
        if (spotMode && !primary && !fullMode && limitOrder) {
            Rect estimate = f.estimate();
            place(limitPrice, estimate.x(), estimate.y(), estimate.width(), true);
        } else {
            place(limitPrice, f.price(), fullMode && !primary && limitOrder);
        }
        place(stopLoss, f.stop(), fullMode && !spotMode);
        place(takeProfit, f.target(), fullMode && !spotMode);
        place(submit, f.submit(), true);
        if (spotMode) {
            longSide.setMessage(primary ? trSpot("primary.buy") : trSpot("buy"));
            shortSide.setMessage(trSpot("sell"));
            submit.tone = "long".equals(side) ? GOOD : BAD;
            if (spotClosed) {
                submit.setMessage(trSpot("closed"));
                submit.setTooltip(Tooltip.create(trSpot("closed.hint")));
                submit.active = false;
                return;
            }
            submit.setMessage(trSpot("submit." + ("long".equals(side) ? "buy" : "sell")));
            if (primary) {
                submit.setMessage(trSpot("primary.buy"));
                Long qty = SpotExchangeOrder.quantity(quantityValue,
                        spotSnapshot == null ? null : spotSnapshot.instrument());
                submit.active = primaryPurchaseReady() && qty != null && qty <= spotPrimarySale.remaining()
                        && (spotPrimarySale.perPlayerLimit() == null || qty <= spotPrimarySale.perPlayerLimit())
                        && SpotExchangeOrder.validLimit(spotSnapshot.instrument(), qty, spotPrimarySale.price());
                submit.setTooltip(Tooltip.create(trSpot(submit.active ? "primary.buy.hint" : "primary.unavailable")));
                return;
            }
            var instrument = spotSnapshot == null ? null : spotSnapshot.instrument();
            Long qty = SpotExchangeOrder.quantity(quantityValue, instrument);
            Long price = limitOrder ? SpotExchangeOrder.priceUnits(limitValue) : null;
            boolean valid = qty != null && (!limitOrder || price != null && SpotExchangeOrder.validLimit(instrument, qty, price));
            submit.active = spotOrderReady() && valid;
            String hint = !valid ? (qty == null ? "invalid_quantity" : "invalid_price")
                    : hasSpotPending() ? "pending.uncertain"
                    : spotSnapshot == null ? "loading"
                    : !spotSnapshot.exchangeEnabled() ? "state.disabled"
                    : !spotSnapshot.accountAllowed() ? "account.denied"
                    : !spotSnapshot.instrument().active() ? "state." + Objects.requireNonNullElse(
                    spotSnapshot.instrument().status(), "unknown") : "confirm.hint";
            submit.setTooltip(Tooltip.create(trSpot(hint)));
            return;
        }
        // Long is the accent primary action; short is the same solid button in soft red.
        submit.tone = "long".equals(side) ? 0 : DOWN;
        submit.setMessage(tr("open." + side));
        var parsed = ticket();
        submit.active = ready() && data.position() == null && data.orders().isEmpty() && parsed.valid();
        submit.setTooltip(Tooltip.create(tr(!parsed.valid() ? "validation." + parsed.error()
                : data != null && (data.position() != null || !data.orders().isEmpty()) ? "one_position" : "submit.hint").copy()
                .append("\n").append(tr("ticket.risk", data == null ? "—" : data.balance(),
                        parsed.margin(), nullable(parsed.liquidation())))));
    }

    private void placeAccount() {
        Rect a = layout.account();
        if (spotMode && hasSpotPending()) {
            for (ExchangeButton button : List.of(positionTab, ordersTab, historyTab)) button.visible = false;
            int gap = 2, buttonW = Math.max(1, (a.width() - 12 - gap * 2) / 3);
            place(retrySpot, a.x() + 4, a.y() + 2, buttonW, true);
            place(reconcileSpot, a.x() + 4 + buttonW + gap, a.y() + 2, buttonW, true);
            place(discardSpot, a.x() + 4 + 2 * (buttonW + gap), a.y() + 2,
                    Math.max(1, a.width() - 12 - 2 * (buttonW + gap)), true);
            reconcileSpot.active = discardSpot.active = !spotWriteInFlight && !spotHistoryLoading;
            retrySpot.active = reconcileSpot.active && (primaryPending != null
                    ? primaryRetryReady() : spotOrderRetryReady());
            place(closePosition, accountAction(a), false);
            place(cancelOrder, accountAction(a), false);
            return;
        }
        boolean tabs = fullMode || spotMode;
        placeTrack(accountTabs(a), List.of(positionTab, ordersTab, historyTab), tabs);
        positionTab.active = ordersTab.active = historyTab.active = true;
        positionTab.selected = accountTab == 0;
        ordersTab.selected = accountTab == 1;
        historyTab.selected = accountTab == 2;
        int tab = shownTab();
        Rect act = accountAction(a);
        place(closePosition, act, !spotMode && tab == 0 && data != null && data.position() != null);
        boolean hasSpotOrders = spotMode && !openSpotOrders().isEmpty();
        place(cancelOrder, act, spotMode ? tab == 1 && hasSpotOrders : tab != 2 && data != null && !data.orders().isEmpty());
        if (spotMode) {
            cancelOrder.setMessage(trSpot("cancel.selected",
                    selectedSpotOrderId > 0 ? Long.toString(selectedSpotOrderId) : "—"));
            cancelOrder.active = spotCancelReady() && selectedSpotOrderId > 0
                    && Objects.equals(selectedSpotOrderAccount, spotSnapshot == null ? null : spotSnapshot.accountUuid())
                    && Objects.equals(selectedSpotOrderOrigin, spotOrigin)
                    && openSpotOrders().stream().anyMatch(order -> order.id() == selectedSpotOrderId);
        } else {
            cancelOrder.active = true;
        }
    }

    /** Simple mode always shows the position card (with a pending order when there is one). */
    private int shownTab() {
        return fullMode || spotMode ? accountTab : 0;
    }

    private static void placeHeader(ExchangeButton button, Rect r, int panelBottom) {
        button.place(r.x(), r.y(), r.width(), r.height(), r.bottom() <= panelBottom);
    }

    private static Rect accountAction(Rect a) {
        int w = Math.min(100, Math.max(40, a.width() / 3));
        return new Rect(a.right() - 4 - w, a.y() + 2, w, 20);
    }

    private static List<Rect> accountTabs(Rect a) {
        int tabW = Math.max(1, Math.min(84, (a.width() - 12 - 108) / 3));
        return ExchangeLayout.segments(a.x() + 4, a.y() + 2, tabW * 3, 3);
    }

    // --- painting ----------------------------------------------------------------------------------

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        if (minecraft.level == null) {
            super.extractBackground(g, mouseX, mouseY, partialTick);
        }
        Rect p = layout.panel();
        panel(g, p.x(), p.y(), p.width(), p.height(), layout.header().bottom());
        drawHeader(g);
        if (modeTrack != null) drawTrack(g, modeTrack, mouseX, mouseY);
        drawFooter(g);
        Rect body = layout.body();
        if (body.height() <= 0) {
            return;
        }
        g.enableScissor(body.x(), body.y(), body.right(), body.bottom());
        drawPicker(g, mouseX, mouseY);
        drawQuote(g);
        if (marketView == 0) drawChart(g, mouseX, mouseY);
        else if (marketView == 1) drawDepth(g, screen(layout.chart()));
        else drawTape(g, screen(layout.chart()));
        drawTicket(g);
        drawAccount(g, mouseX, mouseY);
        for (Track track : tracks) {
            drawTrack(g, track, mouseX, mouseY);
        }
        g.disableScissor();
        drawScroll(g, mouseX, mouseY);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        relayout();
        super.extractRenderState(g, mouseX, mouseY, partialTick);
        Rect plot = plot();
        int hoveredInstrument = layout.instrumentAt(mouseX, mouseY, scroll);
        if (hoveredInstrument >= 0) {
            if (spotMode && hoveredInstrument < spotInstruments.size()) {
                var instrument = spotInstruments.get(hoveredInstrument);
                g.setComponentTooltipForNextFrame(font, List.of(Component.literal(instrument.symbol() + " · "
                        + (instrument.name() == null ? "" : instrument.name())), trSpot("picker.hint")),
                        mouseX, mouseY);
            } else if (!spotMode && hoveredInstrument < PaperSim.INSTRUMENTS.size()) {
                String symbol = PaperSim.INSTRUMENTS.get(hoveredInstrument).symbol();
                g.setComponentTooltipForNextFrame(font, List.of(Component.literal(symbol + " · ").append(asset(symbol)),
                        tr("asset.hint"), tr("picker.keys")), mouseX, mouseY);
            }
        } else if (spotMode && !spotCandles.isEmpty() && marketView == 0
                && layout.body().contains(mouseX, mouseY) && plot.contains(mouseX, mouseY)) {
            var window = chartWindow();
            int index = window.index(mouseX, plot.x(), plot.width());
            int source = Math.min(spotCandles.size() - 1, window.firstTick()
                    + (index + 1) * window.sourceCount() / window.candles().size() - 1);
            var c = window.candles().get(index);
            g.setComponentTooltipForNextFrame(font, List.of(trSpot("chart.time", spotTime(spotCandles.get(source).time())),
                    tr("chart.ohlc", c.open(), c.high(), c.low(), c.close()),
                    trSpot("chart.volume", c.volume())), mouseX, mouseY);
        } else if (!spotMode && data != null && marketView == 0 && layout.body().contains(mouseX, mouseY) && plot.contains(mouseX, mouseY)) {
            var window = chartWindow();
            int index = window.index(mouseX, plot.x(), plot.width());
            var c = window.candles().get(index);
            g.setComponentTooltipForNextFrame(font, List.of(tr("chart.tick", window.tick(index)),
                    tr("chart.ohlc", c.open(), c.high(), c.low(), c.close()),
                    tr("chart.volume", c.volume()), tr("chart.synthetic")), mouseX, mouseY);
        } else if (!spotMode && layout.body().contains(mouseX, mouseY) && marketView != 0
                && screen(layout.chart()).contains(mouseX, mouseY)) {
            g.setComponentTooltipForNextFrame(font, List.of(tr("market.synthetic"), tr("disclaimer")), mouseX, mouseY);
        } else if (layout.footer().height() > 0 && layout.footer().contains(mouseX, mouseY)) {
            Component status = notice == null ? tr("loading") : notice;
            g.setComponentTooltipForNextFrame(font, spotMode ? List.of(status)
                    : List.of(status, tr("disclaimer"), tr("submit.hint")), mouseX, mouseY);
        }
    }

    /** Shared track behind TAB segments, like {@code TradeScreenTheme.tabTrack}. */
    private static void drawTrack(GuiGraphicsExtractor g, Track track, int mx, int my) {
        var segments = track.segments();
        Rect first = segments.getFirst(), last = segments.getLast();
        surface(g, first.x(), first.y(), last.right() - first.x(), first.height(), TRACK, BORDER);
        for (int i = 1; i < segments.size(); i++) {
            if (!emphasised(track, i - 1, mx, my) && !emphasised(track, i, mx, my)) {
                int dx = segments.get(i).x();
                g.fill(dx, first.y() + 5, dx + 1, first.bottom() - 5, BORDER);
            }
        }
    }

    private static boolean emphasised(Track track, int i, int mx, int my) {
        var button = track.buttons().get(i);
        return button.selected || button.active && track.segments().get(i).contains(mx, my);
    }

    private int headerBalanceWidth(Rect area) {
        return Math.clamp(area.width() - 105, 0, font.width(tr("account.balance.short", "9999999.99")) + 12);
    }

    private void drawHeader(GuiGraphicsExtractor g) {
        var h = layout.header();
        Rect t = h.title();
        if (t.width() <= 0 || t.bottom() > layout.panel().bottom()) {
            return;
        }
        boolean icon = t.width() >= 60;
        if (icon) drawLogo(g, t.x(), h.close().y() + (h.close().height() - 16) / 2);
        int tx = icon ? t.x() + 20 : t.x();
        int balanceWidth = headerBalanceWidth(t);
        int contentRight = t.right() - balanceWidth;
        int tw = Math.max(0, contentRight - tx);
        String amount = spotMode ? priceText(spotSnapshot == null ? null : spotSnapshot.diamondsAvailable())
                : Long.toString(Practice.SIM.balance());
        Component balance = tr("account.balance.short", amount);
        if (font.width(balance) + 6 > balanceWidth) balance = tr("credits", amount);
        if (font.width(balance) + 6 <= balanceWidth) {
            rightText(g, balance, t.right(), t.y() + (t.height() - font.lineHeight) / 2 + 1,
                    balanceWidth - 6, ACCENT_TEXT);
        }
        boolean twoLines = h.rowHeight() >= 36;
        int titleY = twoLines ? t.y() : t.y() + (t.height() - font.lineHeight) / 2 + 1;
        String shownTitle = TextFit.plain(font, title, tw);
        g.text(font, shownTitle, tx, titleY, TEXT, false);
        if (!spotMode) {
            Component badge = tr("badge");
            int bx = tx + font.width(shownTitle) + 6;
            if (shownTitle.equals(title.getString()) && font.width(badge) + 10 <= contentRight - bx) {
                pill(g, bx, titleY - 2, contentRight - bx, badge, WARN_FILL, WARN_BORDER, WARN_TEXT);
            } else if (h.badge().width() >= 40) {
                pill(g, h.badge().x(), h.badge().y(), h.badge().width(), badge, WARN_FILL, WARN_BORDER, WARN_TEXT);
            }
        }
        if (twoLines) {
            text(g, spotMode ? trSpot("subtitle")
                    : tr("subtitle", PaperSim.INSTRUMENTS.size()), tx, titleY + font.lineHeight + 2, tw, MUTED);
        }
    }

    /** 16px pixel candlestick mark: native geometry, no external texture. */
    private static void drawLogo(GuiGraphicsExtractor g, int x, int y) {
        int[][] candles = {{3, 13, 5, 11}, {1, 12, 2, 8}, {4, 15, 6, 12}};
        for (int i = 0; i < 3; i++) {
            int cx = x + 2 + i * 5;
            int color = i == 2 ? DOWN : ACCENT;
            g.fill(cx + 1, y + candles[i][0], cx + 2, y + candles[i][1], color);
            g.fill(cx, y + candles[i][2], cx + 3, y + candles[i][3], color);
        }
    }

    /** Small rounded pill sized to its text (at most {@code maxW}); returns its width, 0 if it does not fit. */
    private int pill(GuiGraphicsExtractor g, int x, int y, int maxW, Component value, int fill, int border, int ink) {
        if (maxW < 16) return 0;
        String shown = TextFit.plain(font, value, maxW - 10);
        if (shown.isEmpty()) return 0;
        int w = Math.min(maxW, font.width(shown) + 10);
        surface(g, x, y, w, PILL_H, fill, border);
        g.text(font, shown, x + 5, y + 2, ink, false);
        return w;
    }

    private int pillWidth(Component value) {
        return font.width(value) + 10;
    }

    private void drawFooter(GuiGraphicsExtractor g) {
        Rect fr = layout.footer();
        if (fr.height() < 12) {
            return;
        }
        Rect p = layout.panel();
        g.fill(fr.x(), fr.y(), fr.right(), fr.y() + 1, ROW_BORDER);
        int ty = fr.y() + (fr.height() - font.lineHeight) / 2 + 1;
        int status = spotMode ? (spotSnapshot != null ? UP : DOWN) : healthy ? (autoTicks ? ACCENT : UP) : DOWN;
        g.fill(p.x() + 12, ty + 2, p.x() + 16, ty + 6, status);
        int right = p.right() - 12;
        if (layout.maxScroll() > 0) {
            Component hint = tr("scroll.hint");
            int hw = font.width(hint);
            if (hw <= (right - p.x()) * 2 / 5) {
                g.text(font, hint, right - hw, ty, MUTED, false);
                right -= hw + 12;
            }
        }
        text(g, notice == null ? (spotMode ? trSpot("loading") : tr("loading")) : notice,
                p.x() + 22, ty, right - p.x() - 22, noticeColor);
    }

    private long delta() {
        return data == null ? 0 : data.mark() - data.candles().getFirst().open();
    }

    private String change() {
        if (data == null) return "—";
        double pct = delta() * 100.0 / data.candles().getFirst().open();
        return signed(delta()) + " / " + percent(pct);
    }

    private static String percent(double pct) {
        return String.format(java.util.Locale.ROOT, "%+.1f%%", pct);
    }

    // --- instrument picker -------------------------------------------------------------------------

    private void drawPicker(GuiGraphicsExtractor g, int mx, int my) {
        if (spotMode) {
            drawSpotPicker(g, mx, my);
            return;
        }
        Rect p = screen(layout.picker());
        List<Rect> rows = layout.instrumentRows();
        int hovered = layout.instrumentAt(mx, my, scroll);
        int current = selectedIndex();
        if (layout.pickerList()) {
            surface(g, p.x(), p.y(), p.width(), p.height(), SURFACE, pickerFocused ? FOCUS : ROW_BORDER);
            text(g, tr("instruments"), p.x() + 6, p.y() + 6, p.width() - 12, TEXT);
            g.fill(p.x() + 1, p.y() + ExchangeLayout.LIST_HEAD, p.right() - 1, p.y() + ExchangeLayout.LIST_HEAD + 1, ROW_BORDER);
            // Simulation block caption above the −1/+1/Run rows.
            Rect sim = screen(layout.sim());
            g.fill(p.x() + 1, sim.y() - 4, p.right() - 1, sim.y() - 3, ROW_BORDER);
            for (int i = 0; i < rows.size() && i < quotes.size(); i++) {
                listRow(g, screen(rows.get(i)), quotes.get(i), i == current, i == hovered);
            }
            return;
        }
        surface(g, p.x(), p.y(), p.width(), p.height(), TRACK, pickerFocused ? FOCUS : BORDER);
        for (int i = 0; i < rows.size() && i < quotes.size(); i++) {
            Rect r = screen(rows.get(i));
            boolean sel = i == current, hover = i == hovered;
            boolean emphasised = sel || hover;
            if (i > 0 && !emphasised && i - 1 != current && i - 1 != hovered) {
                g.fill(r.x(), r.y() + 5, r.x() + 1, r.bottom() - 5, BORDER);
            }
            if (emphasised) {
                surface(g, r.x() + TAB_INSET, r.y() + TAB_INSET, r.width() - 2 * TAB_INSET, r.height() - 2 * TAB_INSET,
                        sel ? (hover ? ACCENT_TEXT : ACCENT) : 0xFF26262A, sel ? ACCENT : 0xFF26262A);
            }
            chip(g, r, quotes.get(i), sel);
        }
    }

    private void listRow(GuiGraphicsExtractor g, Rect r, PaperSim.Quote q, boolean sel, boolean hover) {
        if (sel || hover) {
            surface(g, r.x(), r.y(), r.width(), r.height(), highlightFill(sel, hover), sel ? withAlpha(ACCENT, 90) : 0);
            if (sel) g.fill(r.x(), r.y() + 2, r.x() + 2, r.bottom() - 2, ACCENT);
        }
        int changeColor = q.mark() >= q.open() ? UP : DOWN;
        String change = percent(q.changePercent());
        String price = Long.toString(q.mark());
        int x = r.x() + 6, right = r.right() - 4;
        int tickerW = font.width(q.symbol());
        if (r.height() >= ExchangeLayout.ROW_TALL) {
            int y1 = r.y() + 3, y2 = r.y() + 13;
            g.text(font, q.symbol(), x, y1, sel ? ACCENT_TEXT : TEXT, false);
            marker(g, q, x + tickerW + 3, y1 + 2);
            rightText(g, Component.literal(price), right, y1, r.width() - tickerW - 20, TEXT);
            int cw = font.width(change);
            g.text(font, change, right - cw, y2, changeColor, false);
            text(g, asset(q.symbol()), x, y2, r.width() - cw - 16, MUTED);
        } else {
            int y = r.y() + (r.height() - font.lineHeight) / 2 + 1;
            g.text(font, q.symbol(), x, y, sel ? ACCENT_TEXT : TEXT, false);
            marker(g, q, x + tickerW + 2, y + 2);
            int cw = font.width(change);
            g.text(font, change, right - cw, y, changeColor, false);
            int priceRight = right - Math.max(cw, 34) - 4;
            if (priceRight - font.width(price) > x + tickerW + 8) {
                g.text(font, price, priceRight - font.width(price), y, TEXT, false);
            }
        }
    }

    private void chip(GuiGraphicsExtractor g, Rect r, PaperSim.Quote q, boolean sel) {
        int y = r.y() + (r.height() - font.lineHeight) / 2 + 1;
        String change = percent(q.changePercent());
        int tw = font.width(q.symbol()), cw = font.width(change);
        boolean withChange = tw + 5 + cw <= r.width() - 10;
        int total = withChange ? tw + 5 + cw : Math.min(tw, r.width() - 6);
        int x = r.x() + (r.width() - total) / 2;
        g.text(font, TextFit.plain(font, q.symbol(), r.width() - 6), x, y, sel ? ACCENT_INK : TEXT, false);
        if (withChange) {
            g.text(font, change, x + tw + 5, y, sel ? ACCENT_INK : q.mark() >= q.open() ? UP : DOWN, false);
        }
        if (q.position() || q.order()) {
            int dot = sel ? ACCENT_INK : q.position() ? ACCENT : INFO;
            g.fill(r.right() - 7, r.y() + 5, r.right() - 4, r.y() + 8, dot);
        }
    }

    /** Small dot next to a ticker: teal for an open position, blue for a pending order. */
    private static void marker(GuiGraphicsExtractor g, PaperSim.Quote q, int x, int y) {
        if (q.position() || q.order()) {
            g.fill(x, y, x + 3, y + 3, q.position() ? ACCENT : INFO);
        }
    }

    private void drawSpotPicker(GuiGraphicsExtractor g, int mx, int my) {
        Rect p = screen(layout.picker());
        List<Rect> rows = layout.instrumentRows();
        int hovered = layout.instrumentAt(mx, my, scroll), current = selectedIndex();
        if (layout.pickerList()) {
            surface(g, p.x(), p.y(), p.width(), p.height(), SURFACE, pickerFocused ? FOCUS : ROW_BORDER);
            text(g, tr("instruments"), p.x() + 6, p.y() + 6, p.width() - 12, TEXT);
            g.fill(p.x() + 1, p.y() + ExchangeLayout.LIST_HEAD, p.right() - 1,
                    p.y() + ExchangeLayout.LIST_HEAD + 1, ROW_BORDER);
            for (int i = 0; i < rows.size() && i < spotInstruments.size(); i++) {
                drawSpotInstrument(g, screen(rows.get(i)), spotInstruments.get(i), i == current, i == hovered);
            }
        } else {
            surface(g, p.x(), p.y(), p.width(), p.height(), TRACK, pickerFocused ? FOCUS : BORDER);
            for (int i = 0; i < rows.size() && i < spotInstruments.size(); i++) {
                Rect r = screen(rows.get(i));
                boolean selected = i == current, hover = i == hovered;
                if (selected || hover) {
                    surface(g, r.x() + TAB_INSET, r.y() + TAB_INSET, r.width() - 2 * TAB_INSET,
                            r.height() - 2 * TAB_INSET, selected ? ACCENT : 0xFF26262A,
                            selected ? ACCENT : 0xFF26262A);
                }
                String symbol = spotInstruments.get(i).symbol();
                String shown = TextFit.plain(font, Component.literal(symbol), r.width() - 6);
                g.text(font, shown, r.x() + (r.width() - font.width(shown)) / 2,
                        r.y() + (r.height() - font.lineHeight) / 2 + 1,
                        selected ? ACCENT_INK : TEXT, false);
            }
        }
        if (spotInstruments.isEmpty()) {
            text(g, trSpot(spotClosed ? "closed" : spotInstrumentsLoading ? "loading" : "empty"),
                    p.x() + 6, p.y() + (layout.pickerList() ? ExchangeLayout.LIST_HEAD + 5 : 4),
                    p.width() - 12, MUTED);
        }
    }

    private void drawSpotInstrument(GuiGraphicsExtractor g, Rect r, SpotExchangeData.Instrument instrument,
                                    boolean selected, boolean hover) {
        if (selected || hover) {
            surface(g, r.x(), r.y(), r.width(), r.height(), highlightFill(selected, hover),
                    selected ? withAlpha(ACCENT, 90) : 0);
            if (selected) g.fill(r.x(), r.y() + 2, r.x() + 2, r.bottom() - 2, ACCENT);
        }
        int x = r.x() + 6, right = r.right() - 4;
        int ink = !instrument.active() ? WARN : selected ? ACCENT_TEXT : TEXT;
        int y = r.y() + (r.height() - font.lineHeight) / 2 + 1;
        g.text(font, instrument.symbol(), x, y, ink, false);
        Long price = instrument.last() != null ? instrument.last()
                : instrument.markPrice() != null ? instrument.markPrice() : instrument.bestBid();
        if (price != null && right - x - font.width(instrument.symbol()) > 10) {
            rightText(g, Component.literal(SpotExchangeOrder.diamonds(price)), right, y,
                    right - x - font.width(instrument.symbol()) - 8, MUTED);
        }
    }

    // --- quote -------------------------------------------------------------------------------------

    private void drawSpotQuote(GuiGraphicsExtractor g) {
        Rect r = screen(layout.quote());
        surface(g, r.x(), r.y(), r.width(), r.height(), SURFACE, ROW_BORDER);
        SpotExchangeData.Instrument instrument = spotSnapshot == null ? null : spotSnapshot.instrument();
        if (instrument == null && selectedSpot != null) {
            instrument = spotInstruments.stream().filter(i -> i.symbol().equals(selectedSpot)).findFirst().orElse(null);
        }
        String symbol = instrument == null ? "-" : instrument.symbol();
        Long last = spotSnapshot != null ? spotSnapshot.last()
                : instrument == null ? null : instrument.last() != null ? instrument.last() : instrument.markPrice();
        String state = instrument == null ? trSpot(spotClosed ? "closed" : "loading").getString()
                : !instrument.active() ? trSpot("state." + Objects.requireNonNullElse(instrument.status(), "unknown")).getString()
                : trSpot("state.active").getString();
        if (spotSnapshot != null && !spotSnapshot.exchangeEnabled()) {
            state += " · " + trSpot("state.disabled").getString();
        }
        int max = Math.max(1, r.width() - 16 - (spotSite.visible ? spotSite.getWidth() + 8 : 0));
        g.text(font, TextFit.plain(font, Component.literal(symbol + " · " + state), max),
                r.x() + 8, r.y() + 5, TEXT, false);
        text(g, trSpot("quote.prices", priceText(last),
                        priceText(spotSnapshot == null ? null : spotSnapshot.bestBid()),
                        priceText(spotSnapshot == null ? null : spotSnapshot.bestAsk())),
                r.x() + 8, r.y() + 17, max, ACCENT_TEXT);
    }

    private void drawQuote(GuiGraphicsExtractor g) {
        if (spotMode) {
            drawSpotQuote(g);
            return;
        }
        Rect s = screen(layout.quote());
        surface(g, s.x(), s.y(), s.width(), s.height(), SURFACE, ROW_BORDER);
        Component price = data == null ? Component.literal("—") : tr("credits", data.mark());
        int deltaColor = delta() >= 0 ? UP : DOWN;
        if (!fullMode) {
            // Simple: ticker and name, a double-size price and the change; −1/+1/Run on the right.
            int reserve = layout.stacked() ? 0 : layout.sim().width() + 16;
            int w = s.width() - 16 - reserve;
            Component name = Component.literal(selected + "  ").append(Component.empty().append(asset(selected)).withColor(rgb(MUTED)));
            g.text(font, TextFit.styled(font, name, w), s.x() + 8, s.y() + 7, TEXT, false);
            int scale = s.height() >= 48 && font.width(price) * 2 + 8 <= w ? 2 : 1;
            int py = s.y() + 20;
            String shown = TextFit.plain(font, price, w / scale);
            var pose = g.pose();
            pose.pushMatrix();
            pose.translate(s.x() + 8, py);
            pose.scale(scale, scale);
            g.text(font, shown, 0, 0, ACCENT_TEXT, false);
            pose.popMatrix();
            int cx = s.x() + 8 + font.width(shown) * scale + 8;
            String change = change();
            if (data != null && font.width(change) <= s.x() + 8 + w - cx) {
                g.text(font, change, cx, py + (scale == 2 ? 7 : 0), deltaColor, false);
            }
            return;
        }
        int reserve = layout.stacked() && jumpToTicket.visible ? 66 : 0;
        int firstW = Math.min(s.width() - reserve, Math.clamp(s.width() * 40 / 100, 120, 190));
        Component name = Component.literal(selected + "  ").append(Component.empty().append(asset(selected)).withColor(rgb(MUTED)));
        g.text(font, TextFit.styled(font, name, firstW - 16), s.x() + 8, s.y() + 5, TEXT, false);
        String shownPrice = TextFit.plain(font, price, firstW - 16);
        g.text(font, shownPrice, s.x() + 8, s.y() + 17, ACCENT_TEXT, false);
        if (data != null) {
            int cx = s.x() + 8 + font.width(shownPrice) + 6;
            String change = change();
            if (font.width(change) <= s.x() + firstW - 6 - cx) {
                g.text(font, change, cx, s.y() + 17, deltaColor, false);
            }
        }
        long high = 0, low = Long.MAX_VALUE, volume = 0;
        if (data != null) {
            for (var c : data.candles()) {
                high = Math.max(high, c.high());
                low = Math.min(low, c.low());
                volume += c.volume();
            }
        }
        // Narrow strips drop cells from the end: equity stays longest.
        String[] labels = {"equity", "session.high", "session.low", "volume"};
        long[] values = {data == null ? 0 : data.equity(), high, low, volume};
        int remaining = s.width() - firstW - reserve;
        int cells = Math.min(4, remaining / 60);
        for (int i = 0; i < cells; i++) {
            int cellW = remaining / cells;
            int x = s.x() + firstW + i * cellW;
            g.fill(x, s.y() + 6, x + 1, s.bottom() - 6, ROW_BORDER);
            text(g, tr(labels[i]), x + 7, s.y() + 5, cellW - 10, MUTED);
            text(g, Component.literal(data == null ? "—" : compact(values[i])), x + 7, s.y() + 17, cellW - 10, TEXT);
        }
    }

    // --- chart -------------------------------------------------------------------------------------

    private Rect plot() {
        return screen(layout.plot());
    }

    private ExchangeChart.Window chartWindow() {
        if (!spotMode) return ExchangeChart.window(data.candles(), range, layout.plot().width());
        List<PaperData.Candle> actualCandles = spotCandles.stream()
                .map(c -> new PaperData.Candle(c.open(), c.high(), c.low(), c.close(), c.volume())).toList();
        return ExchangeChart.window(actualCandles, range, layout.plot().width());
    }

    private void chartFrame(GuiGraphicsExtractor g, Rect c) {
        surface(g, c.x(), c.y(), c.width(), c.height(), SURFACE, BORDER);
        g.fill(c.x() + 1, c.y() + layout.chartHeaderHeight() - 1, c.right() - 1,
                c.y() + layout.chartHeaderHeight(), ROW_BORDER);
    }

    private void drawChart(GuiGraphicsExtractor g, int mx, int my) {
        if (spotMode) {
            drawSpotChart(g, mx, my);
            return;
        }
        Rect c = screen(layout.chart());
        chartFrame(g, c);
        if (!layout.marketTabs()) {
            text(g, tr("chart.short").copy().append(" · " + selected), c.x() + 8, c.y() + 8, c.width() - 120, TEXT);
        }
        if (layout.splitChartToolbar()) text(g, tr("candles"), c.x() + 8, c.y() + 30, c.width() - 120, MUTED);
        Rect plot = plot();
        int volBottom = c.bottom() - 14;
        if (data == null) {
            drawChartGrid(g, plot, volBottom, 0, 100);
            text(g, tr("loading"), plot.x() + 3, plot.y() + 10, plot.width() - 6, MUTED);
            return;
        }
        var window = chartWindow();
        int count = window.candles().size();
        double lo = window.low(), hi = window.high();
        drawChartGrid(g, plot, volBottom, lo, hi);
        boolean hover = layout.body().contains(mx, my) && plot.contains(mx, my);
        int sel = hover ? window.index(mx, plot.x(), plot.width()) : count - 1;
        var hovered = window.candles().get(sel);
        text(g, tr("chart.ohlc", hovered.open(), hovered.high(), hovered.low(), hovered.close()),
                plot.x(), plot.y() - 12, c.width() - 16, hovered.close() >= hovered.open() ? UP : DOWN);
        int volTop = plot.bottom() + 6;
        g.fill(plot.x(), volTop - 3, plot.right(), volTop - 2, ROW_BORDER);
        for (int i = 0; i < count; i++) {
            var candle = window.candles().get(i);
            int x = plot.x() + (2 * i + 1) * plot.width() / (2 * count);
            int bodyW = Math.clamp(plot.width() / count * 3 / 5, 2, 11);
            int color = candle.close() >= candle.open() ? UP : DOWN;
            g.fill(x, chartY(candle.high(), plot, lo, hi), x + 1, chartY(candle.low(), plot, lo, hi) + 1, color);
            int top = chartY(Math.max(candle.open(), candle.close()), plot, lo, hi);
            int bottom = chartY(Math.min(candle.open(), candle.close()), plot, lo, hi);
            g.fill(x - bodyW / 2, top, x - bodyW / 2 + bodyW, Math.max(top + 1, bottom + 1), color);
            int volumeH = window.maxVolume() == 0 ? 0
                    : (int) (candle.volume() * (volBottom - volTop) / window.maxVolume());
            if (volumeH > 0) g.fill(x - bodyW / 2, volBottom - volumeH,
                    x - bodyW / 2 + bodyW, volBottom, withAlpha(color, 90));
        }
        if (data.position() != null) {
            var position = data.position();
            guide(g, position.entry(), plot, lo, hi, INFO);
            guide(g, position.stopLoss(), plot, lo, hi, DOWN);
            guide(g, position.takeProfit(), plot, lo, hi, UP);
            guide(g, position.liquidation(), plot, lo, hi, WARN);
        }
        int markY = chartY(data.mark(), plot, lo, hi);
        guide(g, data.mark(), plot, lo, hi, withAlpha(ACCENT, 170));
        badge(g, Long.toString(data.mark()), plot.right() + 2, markY - 6, ACCENT, ACCENT_INK);
        text(g, Component.literal(compact(hovered.volume())), plot.right() + 5, volTop, 48, MUTED);
        int axisCount = Math.max(2, Math.min(5, plot.width() / 65));
        for (int i = 0; i < axisCount; i++) {
            int bucket = i * (count - 1) / (axisCount - 1);
            int x = plot.x() + i * (plot.width() - 25) / (axisCount - 1);
            text(g, Component.literal("#" + window.tick(bucket)), x, c.bottom() - 11, 42, MUTED);
        }
        if (hover) {
            int x = plot.x() + (2 * sel + 1) * plot.width() / (2 * count);
            for (int y = plot.y(); y < volBottom; y += 4) g.fill(x, y, x + 1, Math.min(y + 2, volBottom), CROSSHAIR);
            for (int px = plot.x(); px < plot.right(); px += 4) g.fill(px, my, Math.min(px + 2, plot.right()), my + 1, CROSSHAIR);
            long price = Math.round(hi - (my - plot.y()) * (hi - lo) / Math.max(1, plot.height() - 1));
            badge(g, Long.toString(price), plot.right() + 2, my - 6, BORDER_HOVER, TEXT);
            String tick = "#" + window.tick(sel);
            int tw = font.width(tick) + 6;
            badge(g, tick, Math.clamp(x - tw / 2, plot.x(), plot.right() - tw), c.bottom() - 13, BORDER_HOVER, TEXT);
        }
    }

    private void drawSpotChart(GuiGraphicsExtractor g, int mx, int my) {
        Rect c = screen(layout.chart());
        chartFrame(g, c);
        if (spotClosed) {
            centered(g, plot(), trSpot("closed"), trSpot("closed.hint"));
            return;
        }
        Component heading = trSpot("chart.title", Objects.requireNonNullElse(selectedSpot, ""));
        text(g, heading, c.x() + 8, c.y() + 8, c.width() - 112, TEXT);
        pill(g, c.right() - 68, c.y() + 5, 60, trSpot("chart.interval"), TRACK, ROW_BORDER, MUTED);
        Rect p = plot();
        int volumeBottom = c.bottom() - 14;
        if (spotCandles.isEmpty() || !Objects.equals(spotCandleSymbol, selectedSpot)) {
            text(g, trSpot(spotCandlesLoading ? "loading" : "chart.empty"),
                    p.x() + 4, p.y() + 10, p.width() - 8, MUTED);
            return;
        }
        ExchangeChart.Window window = chartWindow();
        int count = window.candles().size();
        double lo = window.low(), hi = window.high();
        drawChartGrid(g, p, volumeBottom, lo, hi);
        boolean hover = layout.body().contains(mx, my) && p.contains(mx, my);
        int selectedCandle = hover ? window.index(mx, p.x(), p.width()) : count - 1;
        PaperData.Candle hovered = window.candles().get(selectedCandle);
        text(g, tr("chart.ohlc", hovered.open(), hovered.high(), hovered.low(), hovered.close()),
                p.x(), p.y() - 12, c.width() - 16, hovered.close() >= hovered.open() ? UP : DOWN);
        int volumeTop = p.bottom() + 6;
        g.fill(p.x(), volumeTop - 3, p.right(), volumeTop - 2, ROW_BORDER);
        for (int i = 0; i < count; i++) {
            PaperData.Candle candle = window.candles().get(i);
            int x = p.x() + (2 * i + 1) * p.width() / (2 * count);
            int bodyW = Math.clamp(p.width() / count * 3 / 5, 2, 11);
            int color = candle.close() >= candle.open() ? UP : DOWN;
            g.fill(x, chartY(candle.high(), p, lo, hi), x + 1,
                    chartY(candle.low(), p, lo, hi) + 1, color);
            int top = chartY(Math.max(candle.open(), candle.close()), p, lo, hi);
            int bottom = chartY(Math.min(candle.open(), candle.close()), p, lo, hi);
            g.fill(x - bodyW / 2, top, x - bodyW / 2 + bodyW, Math.max(top + 1, bottom + 1), color);
            int volumeH = window.maxVolume() == 0 ? 0
                    : (int) (candle.volume() * (volumeBottom - volumeTop) / window.maxVolume());
            if (volumeH > 0) g.fill(x - bodyW / 2, volumeBottom - volumeH,
                    x - bodyW / 2 + bodyW, volumeBottom, withAlpha(color, 90));
        }
        Long last = spotSnapshot == null ? spotCandles.getLast().close()
                : spotSnapshot.last() == null ? spotCandles.getLast().close() : spotSnapshot.last();
        if (last >= lo && last <= hi) {
            guide(g, last, p, lo, hi, withAlpha(ACCENT, 170));
            badge(g, SpotExchangeOrder.diamonds(last), p.right() + 2, chartY(last, p, lo, hi) - 6, ACCENT, ACCENT_INK);
        }
        text(g, Component.literal(compact(hovered.volume())), p.right() + 5, volumeTop, 48, MUTED);
        int axisCount = Math.max(2, Math.min(5, p.width() / 65));
        for (int i = 0; i < axisCount; i++) {
            int bucket = i * (count - 1) / (axisCount - 1);
            int first = window.firstTick() + bucket * window.sourceCount() / count;
            int x = p.x() + i * (p.width() - 25) / (axisCount - 1);
            text(g, Component.literal(spotTime(spotCandles.get(Math.min(first, spotCandles.size() - 1)).time())),
                    x, c.bottom() - 11, 42, MUTED);
        }
        if (hover) {
            int x = p.x() + (2 * selectedCandle + 1) * p.width() / (2 * count);
            for (int y = p.y(); y < volumeBottom; y += 4) {
                g.fill(x, y, x + 1, Math.min(y + 2, volumeBottom), CROSSHAIR);
            }
            for (int px = p.x(); px < p.right(); px += 4) {
                g.fill(px, my, Math.min(px + 2, p.right()), my + 1, CROSSHAIR);
            }
        }
    }

    private static String spotTime(long epochSeconds) {
        try {
            return java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm", java.util.Locale.ROOT)
                    .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochSecond(epochSeconds));
        } catch (RuntimeException ignored) {
            return "—";
        }
    }

    private void drawChartGrid(GuiGraphicsExtractor g, Rect plot, int volBottom, double lo, double hi) {
        int rows = plot.height() < 90 ? 2 : 4;
        for (int i = 1; i < 5; i++) {
            int x = plot.x() + i * plot.width() / 5;
            g.fill(x, plot.y(), x + 1, volBottom, GRID_V);
        }
        for (int i = 0; i <= rows; i++) {
            int y = plot.y() + i * (plot.height() - 1) / rows;
            g.fill(plot.x(), y, plot.right(), y + 1, GRID);
            text(g, Component.literal(Long.toString(Math.round(hi - (hi - lo) * i / rows))),
                    plot.right() + 5, y - 3, 46, MUTED);
        }
        g.fill(plot.right(), plot.y() - 13, plot.right() + 1, volBottom, ROW_BORDER);
    }

    /** Rounded price tag on the axis, at most 48px wide. */
    private void badge(GuiGraphicsExtractor g, String value, int x, int y, int fill, int ink) {
        String shown = TextFit.plain(font, value, 42);
        int w = Math.max(12, font.width(shown) + 6);
        surface(g, x, y, w, 12, fill, fill);
        g.text(font, shown, x + 3, y + 2, ink, false);
    }

    private static int chartY(long price, Rect plot, double lo, double hi) {
        return plot.y() + (int) Math.round((hi - price) / (hi - lo) * (plot.height() - 1));
    }

    private static void guide(GuiGraphicsExtractor g, Long price, Rect plot, double lo, double hi, int color) {
        if (price == null || price < lo || price > hi) {
            return;
        }
        int y = chartY(price, plot, lo, hi);
        for (int x = plot.x(); x < plot.right(); x += 6) {
            g.fill(x, y, Math.min(x + 3, plot.right()), y + 1, color);
        }
    }

    // --- ticket ------------------------------------------------------------------------------------

    /** Card: rounded surface, heading title with an optional pill on the right and a divider. */
    private void card(GuiGraphicsExtractor g, Rect r, Component heading, Component tag) {
        surface(g, r.x(), r.y(), r.width(), r.height(), SURFACE, ROW_BORDER);
        int tagW = 0;
        if (tag != null && pillWidth(tag) <= (r.width() - 16) / 2) {
            tagW = pillWidth(tag);
            pill(g, r.right() - 8 - tagW, r.y() + 6, tagW, tag, TRACK, ROW_BORDER, MUTED);
        }
        if (heading != null) {
            text(g, heading, r.x() + 8, r.y() + 8, r.width() - 16 - (tagW > 0 ? tagW + 6 : 0), TEXT);
        }
        g.fill(r.x() + 1, r.y() + CARD_HEAD - 1, r.right() - 1, r.y() + CARD_HEAD, ROW_BORDER);
    }

    private void drawTicket(GuiGraphicsExtractor g) {
        if (spotMode) {
            drawSpotTicket(g);
            return;
        }
        Rect t = screen(layout.ticket());
        card(g, t, tr("ticket"), Component.literal(selected));
        var f = layout.form();
        sideLabel(g, f.quantity(), tr("quantity"), f.labelWidth());
        sideLabel(g, f.leverage().getFirst(), tr("leverage"), f.labelWidth());
        if (fullMode) {
            sideLabel(g, f.price(), tr(limitOrder ? "limit_price" : "mark"), f.labelWidth());
            if (!limitOrder) {
                Rect price = screen(f.price());
                surface(g, price.x(), price.y(), price.width(), price.height(), FIELD_BG, BORDER);
                text(g, data == null ? Component.literal("—") : Component.literal(Long.toString(data.mark())),
                        price.x() + 5, price.y() + 6, price.width() - 10, ACCENT_TEXT);
                rightText(g, tr("market"), price.right() - 5, price.y() + 6, price.width() - 40, MUTED);
            }
        }
        var parsed = ticket();
        boolean marginShown = parsed.valid() || "balance".equals(parsed.error());
        Component margin = tr("credits", parsed.margin());
        Component available = data == null ? Component.literal("—") : tr("credits", compact(data.balance()));
        Component liquidation = Component.literal(nullable(parsed.liquidation()));
        Rect e = screen(f.estimate());
        int step = f.big() ? 14 : 12;
        int y = e.y() + Math.max(0, (e.height() - (fullMode || e.height() >= 3 * step ? 3 : 2) * step) / 2);
        if (fullMode || e.height() >= 3 * step) {
            keyValue(g, tr("field.available"), available, e.x(), y, e.width(), TEXT);
            y += step;
        }
        if (marginShown) {
            keyValue(g, tr("field.margin"), margin, e.x(), y, e.width(), parsed.valid() ? TEXT : WARN);
        } else {
            text(g, tr("validation." + parsed.error()), e.x(), y, e.width(), WARN);
        }
        keyValue(g, tr("field.liquidation"), liquidation, e.x(), y + step, e.width(), WARN);
    }

    private void drawSpotTicket(GuiGraphicsExtractor g) {
        Rect t = screen(layout.ticket());
        card(g, t, trSpot("ticket"), Component.literal(Objects.requireNonNullElse(selectedSpot, "")));
        var f = layout.form();
        sideLabel(g, f.quantity(), trSpot("quantity"), f.labelWidth());
        if (spotSnapshot == null || !spotSnapshot.accountAllowed()) {
            Rect e = screen(f.estimate());
            text(g, trSpot(spotClosed ? "closed" : spotSnapshot == null ? "loading" : "account.denied"),
                    e.x(), e.y() + 2, e.width(), spotSnapshot == null ? MUTED : WARN);
        }
        if (spotSnapshot != null && spotSnapshot.primarySale()) {
            Rect estimate = screen(f.estimate());
            if (!spotSnapshot.accountAllowed()) return;
            if (spotPrimarySale == null) {
                text(g, trSpot("primary.unavailable"), estimate.x(), estimate.y() + 2, estimate.width(), WARN);
                return;
            }
            keyValue(g, trSpot("primary.price"), Component.literal(priceText(spotPrimarySale.price())),
                    estimate.x(), estimate.y(), estimate.width(), TEXT);
            keyValue(g, trSpot("primary.remaining"), Component.literal(Long.toString(spotPrimarySale.remaining())),
                    estimate.x(), estimate.y() + ROW, estimate.width(), TEXT);
            if (fullMode && spotPrimarySale.perPlayerLimit() != null) {
                keyValue(g, trSpot("primary.player_limit"),
                        Component.literal(Long.toString(spotPrimarySale.perPlayerLimit())),
                        estimate.x(), estimate.y() + 2 * ROW, estimate.width(), MUTED);
            }
            return;
        }
        if (limitOrder) {
            Rect priceField = fullMode ? f.price() : f.estimate();
            sideLabel(g, priceField, trSpot("price"), f.labelWidth());
        } else {
            Rect priceField = fullMode ? f.price() : f.estimate();
            sideLabel(g, priceField, trSpot("market.hint"), f.labelWidth());
            if (fullMode) {
                Rect value = screen(f.price());
                surface(g, value.x(), value.y(), value.width(), value.height(), FIELD_BG, BORDER);
                Long quote = spotSnapshot == null ? null : "long".equals(side)
                        ? spotSnapshot.bestAsk() : spotSnapshot.bestBid();
                text(g, Component.literal(priceText(quote)), value.x() + 5, value.y() + 6, value.width() - 10, ACCENT_TEXT);
            }
        }
        Rect estimate = screen(f.estimate());
        if (fullMode) {
            Long diamonds = spotSnapshot == null ? null : spotSnapshot.diamondsAvailable();
            Long shares = spotSnapshot == null ? null : spotSnapshot.holdingAvailable();
            keyValue(g, trSpot("diamonds.available"), Component.literal(priceText(diamonds)),
                    estimate.x(), estimate.y(), estimate.width(), TEXT);
            keyValue(g, trSpot("holding.available"),
                    Component.literal(shares == null ? "—" : Long.toString(shares)),
                    estimate.x(), estimate.y() + ROW, estimate.width(), TEXT);
        } else if (!limitOrder) {
            Long quote = spotSnapshot == null ? null : "long".equals(side)
                    ? spotSnapshot.bestAsk() : spotSnapshot.bestBid();
            text(g, trSpot("market.preview", priceText(quote)), estimate.x(), estimate.y() + 2,
                    estimate.width(), MUTED);
        }
    }

    /** Muted label in the label column left of a control, vertically centred on it. */
    private void sideLabel(GuiGraphicsExtractor g, Rect control, Component label, int labelWidth) {
        Rect r = screen(control);
        text(g, label, r.x() - labelWidth, r.y() + (r.height() - font.lineHeight) / 2 + 1, labelWidth - 6, MUTED);
    }

    /** Muted label on the left, right-aligned value: the row style of the settings and price tables. */
    private void keyValue(GuiGraphicsExtractor g, Component label, Component value, int x, int y, int w, int color) {
        String shown = TextFit.plain(font, value, Math.max(0, w * 2 / 3));
        int vw = font.width(shown);
        g.text(font, shown, x + w - vw, y, color, false);
        text(g, label, x, y, w - vw - 6, MUTED);
    }

    // --- account -----------------------------------------------------------------------------------

    private void drawAccount(GuiGraphicsExtractor g, int mx, int my) {
        if (spotMode) {
            drawSpotAccount(g);
            return;
        }
        Rect a = screen(layout.account());
        surface(g, a.x(), a.y(), a.width(), a.height(), SURFACE, ROW_BORDER);
        g.fill(a.x() + 1, a.y() + CARD_HEAD - 1, a.right() - 1, a.y() + CARD_HEAD, ROW_BORDER);
        boolean actionShown = closePosition.visible || cancelOrder.visible;
        int headRight = actionShown ? closePosition.visible ? closePosition.getX() - 8 : cancelOrder.getX() - 8 : a.right() - 8;
        if (fullMode) {
            // Heading right of the tabs: instrument and account summary.
            int tabsRight = screen(accountTabs(layout.account()).getLast()).right() + 10;
            if (data != null) {
                Component summary = Component.literal(selected + " · ").append(
                        tr("account.balance", compact(data.balance()), compact(data.equity())));
                if (font.width(summary) > headRight - tabsRight) summary = Component.literal(selected);
                rightText(g, summary, headRight, a.y() + 8, headRight - tabsRight, MUTED);
            }
        } else {
            Component heading = tr(data != null && data.position() == null && !data.orders().isEmpty() ? "orders" : "position")
                    .copy().append(" · " + selected);
            String shown = TextFit.plain(font, heading, headRight - a.x() - 8);
            g.text(font, shown, a.x() + 8, a.y() + 8, TEXT, false);
            if (data != null && data.position() != null) {
                var p = data.position();
                int x = a.x() + 8 + font.width(shown) + 6;
                sidePill(g, x, a.y() + 6, headRight - x, tr("size", tr(p.side()), p.quantity(), p.leverage()), p.side());
            }
        }
        Rect content = new Rect(a.x(), a.y() + CARD_HEAD, a.width(), Math.max(0, a.height() - CARD_HEAD));
        switch (shownTab()) {
            case 0 -> drawPosition(g, a, content);
            case 1 -> drawOrders(g, a, content);
            default -> drawHistory(g, content, mx, my);
        }
    }

    private void drawSpotAccount(GuiGraphicsExtractor g) {
        Rect a = screen(layout.account());
        surface(g, a.x(), a.y(), a.width(), a.height(), SURFACE, ROW_BORDER);
        g.fill(a.x() + 1, a.y() + CARD_HEAD - 1, a.right() - 1, a.y() + CARD_HEAD, ROW_BORDER);
        Component heading = trSpot(hasSpotPending() ? "pending.title"
                : switch (shownTab()) {
                    case 1 -> "orders";
                    case 2 -> "history";
                    default -> "account";
                });
        if (hasSpotPending()) {
            String pendingId = spotPending != null ? spotPending.clientOrderId() : primaryPending.clientOrderId();
            text(g, trSpot("pending.label", pendingId), a.x() + 8, a.y() + 8,
                    a.width() - 16, WARN);
        } else {
            Component summary = spotReceipt != null
                    ? trSpot("receipt.heading", spotReceipt.id(), Objects.requireNonNullElse(spotReceipt.status(), "?"))
                    : spotSnapshot == null ? heading
                    : trSpot("account.summary", Objects.requireNonNullElse(selectedSpot, ""),
                    priceText(spotSnapshot.diamondsAvailable()));
            text(g, summary, a.x() + 8, a.y() + 8, a.width() - 122, TEXT);
        }
        Rect content = new Rect(a.x(), a.y() + CARD_HEAD, a.width(), Math.max(0, a.height() - CARD_HEAD));
        if (spotSnapshot == null) {
            centered(g, content, trSpot(spotClosed ? "closed" : "loading"), null);
            return;
        }
        if (!spotSnapshot.accountAllowed() && shownTab() != 1) {
            centered(g, content, trSpot("account.denied"), null);
            return;
        }
        int x = a.x() + 8, y = content.y() + 5, w = a.width() - 16;
        switch (shownTab()) {
            case 0 -> {
                keyValue(g, trSpot("diamonds.available"), Component.literal(priceText(spotSnapshot.diamondsAvailable())),
                        x, y, w, TEXT);
                y += ROW;
                keyValue(g, trSpot("diamonds.reserved"), Component.literal(priceText(spotSnapshot.diamondsReserved())),
                        x, y, w, MUTED);
                Rect rows = spotHoldingRows();
                if (spotSnapshot.holdings().isEmpty()) {
                    text(g, trSpot("holdings.empty"), rows.x(), rows.y(), rows.width(), MUTED);
                } else if (rows.height() > 0) {
                    g.enableScissor(rows.x(), rows.y(), rows.right(), rows.bottom());
                    int rowY = rows.y() - historyScroll;
                    for (int i = 0; i < spotSnapshot.holdings().size(); i++, rowY += ROW) {
                        SpotExchangeData.Holding holding = spotSnapshot.holdings().get(i);
                        if (rowY + ROW < rows.y() || rowY > rows.bottom()) continue;
                        if (i > 0) g.fill(rows.x(), rowY - 2, rows.right(), rowY - 1, ROW_BORDER);
                        text(g, trSpot("holding.row", holding.symbol(), holding.available(), holding.reserved()),
                                rows.x(), rowY, rows.width(), holding.symbol().equals(selectedSpot) ? TEXT : MUTED);
                    }
                    g.disableScissor();
                    if (maxHistoryScroll() > 0) {
                        int height = Math.max(10, rows.height() * rows.height()
                                / (rows.height() + maxHistoryScroll()));
                        int top = rows.y() + historyScroll * (rows.height() - height) / maxHistoryScroll();
                        scrollbar(g, rows.right() - 3, rows.y(), rows.bottom(), top, height, false);
                    }
                }
            }
            case 1 -> {
                List<SpotExchangeData.Order> orders = openSpotOrders();
                if (orders.isEmpty()) {
                    text(g, trSpot("orders.empty"), x, y, w, MUTED);
                } else {
                    Rect rows = spotOrderRows();
                    g.enableScissor(rows.x(), rows.y(), rows.right(), rows.bottom());
                    int rowY = rows.y() - historyScroll;
                    for (int i = 0; i < orders.size(); i++, rowY += ROW) {
                        var order = orders.get(i);
                        if (rowY + ROW < rows.y() || rowY > rows.bottom()) continue;
                        if (order.id() == selectedSpotOrderId) {
                            surface(g, rows.x(), rowY - 1, rows.width(), ROW, 0xFF20282A, withAlpha(ACCENT, 100));
                        } else if (i > 0) {
                            g.fill(rows.x(), rowY - 2, rows.right(), rowY - 1, ROW_BORDER);
                        }
                        Component row = trSpot("order.row", order.id(), order.symbol(), trSpot(order.side()),
                                order.remaining(), priceText(order.price()));
                        text(g, row, rows.x(), rowY, rows.width(),
                                "buy".equals(order.side()) ? UP : DOWN);
                    }
                    g.disableScissor();
                    if (maxHistoryScroll() > 0) {
                        int height = Math.max(10, rows.height() * rows.height()
                                / (rows.height() + maxHistoryScroll()));
                        int top = rows.y() + historyScroll * (rows.height() - height) / maxHistoryScroll();
                        scrollbar(g, rows.right() - 3, rows.y(), rows.bottom(), top, height, false);
                    }
                }
            }
            default -> {
                if (spotHistoryLoading && spotHistory.isEmpty()) {
                    text(g, trSpot("loading"), x, y, w, MUTED);
                } else if (spotHistory.isEmpty()) {
                    text(g, trSpot("history.empty"), x, y, w, MUTED);
                } else {
                    for (int i = 0; i < Math.min(spotHistory.size(), Math.max(1, (content.height() - 8) / ROW)); i++) {
                        JsonObject order = spotHistory.get(i);
                String row = "#" + stringValue(order, "id") + " " + stringValue(order, "side").toUpperCase(java.util.Locale.ROOT)
                                + " " + stringValue(order, "quantity") + " @ "
                                + (numberValue(order, "price") == null ? "—" : priceText(numberValue(order, "price")))
                                + " · " + stringValue(order, "status");
                        text(g, Component.literal(row), x, y + i * ROW, w, MUTED);
                    }
                }
            }
        }
    }

    private static String stringValue(JsonObject object, String key) {
        return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : "?";
    }

    private static Long numberValue(JsonObject object, String key) {
        try {
            return object.has(key) && object.get(key).isJsonPrimitive()
                    && object.getAsJsonPrimitive(key).isNumber() ? object.get(key).getAsLong() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private void drawPosition(GuiGraphicsExtractor g, Rect a, Rect content) {
        boolean pendingOrder = data != null && !data.orders().isEmpty();
        if (data == null || data.position() == null && !pendingOrder) {
            centered(g, content, tr(data == null ? "loading" : "position.empty"),
                    content.height() >= 44 ? tr("position.guide") : null);
            return;
        }
        if (data.position() == null) {
            drawOrders(g, a, content);
            return;
        }
        var position = data.position();
        int top = content.y() + 5;
        if (fullMode) {
            sidePill(g, a.x() + 8, top, a.width() - 16, tr("size", tr(position.side()), position.quantity(),
                    position.leverage()), position.side());
            top += PILL_H + 6;
        }
        grid(g, a, top, List.of(
                new Cell(tr("field.pnl"), Component.literal(signed(position.pnl())), position.pnl() >= 0 ? UP : DOWN),
                new Cell(tr("field.entry"), Component.literal(Long.toString(position.entry())), INFO),
                new Cell(tr("field.mark"), Component.literal(Long.toString(data.mark())), TEXT),
                new Cell(tr("field.liquidation"), Component.literal(nullable(position.liquidation())), WARN),
                new Cell(tr("field.margin"), Component.literal(Long.toString(position.margin())), TEXT),
                new Cell(tr("field.brackets"), Component.literal(nullable(position.stopLoss()) + " / "
                        + nullable(position.takeProfit())), TEXT)));
    }

    private void drawOrders(GuiGraphicsExtractor g, Rect a, Rect content) {
        if (data == null || data.orders().isEmpty()) {
            centered(g, content, tr(data == null ? "loading" : "orders.empty"),
                    content.height() >= 44 ? tr("one_position") : null);
            return;
        }
        var order = data.orders().getFirst();
        int top = content.y() + 5;
        sidePill(g, a.x() + 8, top, a.width() - 16 - (fullMode ? 0 : 0),
                tr("size", tr(order.side()), order.quantity(), order.leverage()), order.side());
        top += PILL_H + 6;
        grid(g, a, top, List.of(
                new Cell(tr("field.status"), tr("pending"), TEXT),
                new Cell(tr("field.limit"), Component.literal(Long.toString(order.limitPrice())), INFO),
                new Cell(tr("field.locked"), Component.literal(Long.toString(order.margin())), TEXT),
                new Cell(tr("field.order"), tr("order_id", order.id()), MUTED),
                new Cell(tr("field.brackets"), Component.literal(nullable(order.stopLoss()) + " / "
                        + nullable(order.takeProfit())), TEXT),
                new Cell(tr("leverage"), Component.literal(order.leverage() + "x"), TEXT)));
    }

    /** Side/size pill tinted soft green or red. */
    private void sidePill(GuiGraphicsExtractor g, int x, int y, int max, Component label, String side) {
        int tone = "long".equals(side) ? UP : DOWN;
        pill(g, x, y, max, label, withAlpha(tone, 40), withAlpha(tone, 140), tone);
    }

    private record Cell(Component label, Component value, int color) {
    }

    /** Key/value grid: two columns on wide cards, one on narrow; rows that don't fit are dropped. */
    private void grid(GuiGraphicsExtractor g, Rect a, int top, List<Cell> cells) {
        boolean twoColumns = a.width() >= 320;
        int columns = twoColumns ? 2 : 1;
        int inner = a.width() - 16;
        int colW = twoColumns ? (inner - 16) / 2 : inner;
        int fit = Math.max(0, (a.bottom() - 3 - top) / ROW);
        int rows = Math.min(fit, (cells.size() + columns - 1) / columns);
        for (int i = 0; i < Math.min(cells.size(), rows * columns); i++) {
            int row = i / columns, col = i % columns;
            int x = a.x() + 8 + col * (colW + 16);
            int y = top + row * ROW;
            Cell cell = cells.get(i);
            keyValue(g, cell.label(), cell.value(), x, y, colW, cell.color());
            if (row < rows - 1) {
                g.fill(x, y + ROW - 3, x + colW, y + ROW - 2, ROW_BORDER);
            }
        }
    }

    /** Short centred empty state, like «Мои бочки»: bold line, then a muted hint. */
    private void centered(GuiGraphicsExtractor g, Rect area, Component title, Component hint) {
        int total = font.lineHeight + (hint == null ? 0 : font.lineHeight + 4);
        int y = area.y() + Math.max(3, (area.height() - total) / 2);
        int w = Math.max(1, area.width() - 16);
        int cx = area.x() + area.width() / 2;
        Component bold = TextFit.styled(font, title.copy().withStyle(ChatFormatting.BOLD), w);
        g.text(font, bold, cx - font.width(bold) / 2, y, TEXT, false);
        if (hint != null) {
            String shown = TextFit.plain(font, hint, w);
            g.text(font, shown, cx - font.width(shown) / 2, y + font.lineHeight + 4, MUTED, false);
        }
    }

    /** History table rows area (screen coordinates) below the column header. */
    private Rect historyRows() {
        Rect a = screen(layout.account());
        int top = a.y() + CARD_HEAD + 17;
        return new Rect(a.x() + 2, top, a.width() - 4, Math.max(0, a.bottom() - 3 - top));
    }

    private Rect spotOrderRows() {
        Rect a = screen(layout.account());
        int top = a.y() + CARD_HEAD + 4;
        return new Rect(a.x() + 8, top, Math.max(0, a.width() - 16), Math.max(0, a.bottom() - 5 - top));
    }

    private Rect spotHoldingRows() {
        Rect a = screen(layout.account());
        int top = a.y() + CARD_HEAD + 5 + ROW * 2;
        return new Rect(a.x() + 8, top, Math.max(0, a.width() - 16), Math.max(0, a.bottom() - 5 - top));
    }

    private List<SpotExchangeData.Order> openSpotOrders() {
        return spotSnapshot == null ? List.of() : spotSnapshot.openOrders().stream()
                .filter(order -> order.remaining() > 0 && "open".equals(order.status())).toList();
    }

    private int maxHistoryScroll() {
        if (layout == null) return 0;
        if (spotMode) {
            return switch (shownTab()) {
                case 0 -> spotSnapshot == null ? 0
                        : Math.max(0, spotSnapshot.holdings().size() * ROW - spotHoldingRows().height());
                case 1 -> Math.max(0, openSpotOrders().size() * ROW - spotOrderRows().height());
                default -> 0;
            };
        }
        if (data == null || shownTab() != 2) return 0;
        return Math.max(0, data.events().size() * ROW - historyRows().height());
    }

    private void drawHistory(GuiGraphicsExtractor g, Rect content, int mx, int my) {
        if (data == null || data.events().isEmpty()) {
            centered(g, content, tr(data == null ? "loading" : "history.empty"),
                    content.height() >= 44 ? tr("one_position") : null);
            return;
        }
        int x0 = content.x() + 8, inner = content.width() - 16 - 4;
        int eventW = inner * 34 / 100, sizeW = inner * 28 / 100;
        int priceW = (inner - eventW - sizeW) / 2;
        int pnlW = inner - eventW - sizeW - priceW;
        int priceRight = x0 + eventW + sizeW + priceW - 6;
        int y = content.y() + 4;
        text(g, tr("column.event"), x0, y, eventW - 6, MUTED);
        text(g, tr("column.size"), x0 + eventW, y, sizeW - 6, MUTED);
        rightText(g, tr("column.price"), priceRight, y, priceW - 6, MUTED);
        rightText(g, tr("column.pnl"), x0 + inner, y, pnlW, MUTED);
        g.fill(content.x() + 2, y + 11, content.right() - 2, y + 12, ROW_BORDER);
        Rect rows = historyRows();
        if (rows.height() <= 0) return;
        // Nested scissor (intersected with the body clip): the account card scrolls on its own.
        g.enableScissor(rows.x(), rows.y(), rows.right(), rows.bottom());
        int ry = rows.y() + 1 - historyScroll;
        for (int i = 0; i < data.events().size(); i++, ry += ROW) {
            if (ry + ROW < rows.y() || ry > rows.bottom()) continue;
            var event = data.events().get(i);
            if (i > 0) g.fill(x0, ry - 3, x0 + inner, ry - 2, ROW_BORDER);
            text(g, tr("event." + event.kind()), x0, ry, eventW - 6, TEXT);
            text(g, tr("event.size", tr(event.side()), event.quantity()), x0 + eventW, ry, sizeW - 6,
                    "long".equals(event.side()) ? UP : DOWN);
            rightText(g, Component.literal(Long.toString(event.price())), priceRight, ry, priceW - 6, TEXT);
            rightText(g, Component.literal(signed(event.pnl())), x0 + inner, ry, pnlW,
                    event.pnl() > 0 ? UP : event.pnl() < 0 ? DOWN : MUTED);
        }
        g.disableScissor(); // pops back to the body clip set by the caller (scissors form a stack)
        int max = maxHistoryScroll();
        if (max > 0) {
            int h = Math.max(10, rows.height() * rows.height() / (rows.height() + max));
            int top = rows.y() + historyScroll * (rows.height() - h) / max;
            scrollbar(g, rows.right() - 3, rows.y(), rows.bottom(), top, h, rows.contains(mx, my));
        }
    }

    // --- market tabs (terminal) --------------------------------------------------------------------

    /** Section heading inside the chart area: title plus amber «synthetic» pill, then a divider. */
    private int marketHeading(GuiGraphicsExtractor g, Rect r, int y, Component title, Component tag) {
        int tagW = tag == null ? 0 : pillWidth(tag);
        boolean showTag = tag != null && tagW <= (r.width() - 16) / 2;
        if (showTag) pill(g, r.right() - 8 - tagW, y - 2, tagW, tag, WARN_FILL, WARN_BORDER, WARN_TEXT);
        text(g, title.copy().append(" · " + selected), r.x() + 8, y, r.width() - 16 - (showTag ? tagW + 6 : 0), TEXT);
        g.fill(r.x() + 1, y + 13, r.right() - 1, y + 14, ROW_BORDER);
        return y + 18;
    }

    private void drawSpotDepth(GuiGraphicsExtractor g, Rect r) {
        chartFrame(g, r);
        int y = marketHeading(g, r, r.y() + layout.chartHeaderHeight() + 5,
                 trSpot("book"), null);
        if (spotSnapshot == null || spotSnapshot.bids().isEmpty() && spotSnapshot.asks().isEmpty()) {
            text(g, trSpot("market.empty"), r.x() + 8, y + 4, r.width() - 16, MUTED);
            return;
        }
        var asks = spotSnapshot.asks().stream().sorted(java.util.Comparator.comparingLong(SpotExchangeData.Level::price)).toList();
        var bids = spotSnapshot.bids().stream()
                .sorted(java.util.Comparator.comparingLong(SpotExchangeData.Level::price).reversed()).toList();
        long peak = java.util.stream.Stream.concat(bids.stream(), asks.stream())
                .mapToLong(SpotExchangeData.Level::quantity).max().orElse(1);
        int col = (r.width() - 21) / 2;
        text(g, tr("depth.bids"), r.x() + 8, y, col, UP);
        text(g, tr("depth.asks"), r.x() + col + 14, y, col, DOWN);
        int rows = Math.max(0, (r.bottom() - y - 34) / ROW);
        for (int i = 0; i < Math.min(rows, Math.max(bids.size(), asks.size())); i++) {
            if (i < bids.size()) spotDepthRow(g, new Rect(r.x() + 6, y + 13 + i * ROW, col, ROW), bids.get(i), peak, UP);
            if (i < asks.size()) spotDepthRow(g, new Rect(r.x() + col + 13, y + 13 + i * ROW, col, ROW), asks.get(i), peak, DOWN);
        }
        long bidSize = bids.stream().mapToLong(SpotExchangeData.Level::quantity).sum();
        long askSize = asks.stream().mapToLong(SpotExchangeData.Level::quantity).sum();
        int bar = (int) ((r.width() - 16L) * bidSize / Math.max(1, bidSize + askSize));
        g.fill(r.x() + 8, r.bottom() - 19, r.right() - 8, r.bottom() - 16, withAlpha(DOWN, 150));
        g.fill(r.x() + 8, r.bottom() - 19, r.x() + 8 + bar, r.bottom() - 16, UP);
        Long spread = asks.isEmpty() || bids.isEmpty() ? null : asks.getFirst().price() - bids.getFirst().price();
        Component spreadText = trSpot("spread", spread == null ? "—" : SpotExchangeOrder.diamonds(spread));
        int sw = font.width(spreadText);
        g.text(font, spreadText, r.right() - 8 - sw, r.bottom() - 11, MUTED, false);
    }

    private void spotDepthRow(GuiGraphicsExtractor g, Rect r, SpotExchangeData.Level level, long peak, int color) {
        int bar = (int) (level.quantity() * (r.width() - 4) / Math.max(1, peak));
        g.fill(r.right() - bar, r.y() + 1, r.right(), r.bottom() - 1, withAlpha(color, 30));
        text(g, Component.literal(SpotExchangeOrder.diamonds(level.price())), r.x() + 5, r.y() + 3,
                r.width() / 2 - 7, color);
        rightText(g, Component.literal(compact(level.quantity())), r.right() - 5, r.y() + 3,
                r.width() / 2 - 7, TEXT);
    }

    private void drawSpotTape(GuiGraphicsExtractor g, Rect r) {
        chartFrame(g, r);
        int y = marketHeading(g, r, r.y() + layout.chartHeaderHeight() + 5,
                 trSpot("trades"), null);
        text(g, tr("column.price"), r.x() + 8, y, r.width() / 2 - 12, MUTED);
        rightText(g, tr("quantity"), r.right() - 8, y, r.width() / 2 - 12, MUTED);
        y += 14;
        List<SpotExchangeData.Trade> trades = spotSnapshot == null ? List.of() : spotSnapshot.trades();
        if (trades.isEmpty()) {
            text(g, trSpot("trades.empty"), r.x() + 8, y, r.width() - 16, MUTED);
        } else {
            int rows = Math.max(0, (r.bottom() - y - 16) / ROW);
            for (int i = 0; i < Math.min(rows, trades.size()); i++) {
                var trade = trades.get(i);
                int color = "buy".equals(trade.side()) ? UP : DOWN;
                if (i > 0) g.fill(r.x() + 8, y - 3, r.right() - 8, y - 2, ROW_BORDER);
                g.fill(r.x() + 8, y + 1, r.x() + 10, y + 7, color);
                text(g, Component.literal(SpotExchangeOrder.diamonds(trade.price())),
                        r.x() + 14, y, r.width() / 2 - 20, color);
                rightText(g, Component.literal(compact(trade.quantity())), r.right() - 8,
                        y, r.width() / 2 - 12, TEXT);
                y += ROW;
            }
        }
    }

    private void drawDepth(GuiGraphicsExtractor g, Rect r) {
        if (spotMode) {
            drawSpotDepth(g, r);
            return;
        }
        chartFrame(g, r);
        int y = marketHeading(g, r, r.y() + layout.chartHeaderHeight() + 5, tr("depth.title"), tr("depth.synthetic"));
        if (data == null || data.depth().bids().isEmpty() && data.depth().asks().isEmpty()) {
            text(g, tr("depth.empty"), r.x() + 8, y + 4, r.width() - 16, MUTED);
            return;
        }
        var asks = data.depth().asks().stream().sorted(java.util.Comparator.comparingLong(PaperData.Level::price)).toList();
        var bids = data.depth().bids().stream().sorted(java.util.Comparator.comparingLong(PaperData.Level::price).reversed()).toList();
        long peak = java.util.stream.Stream.concat(bids.stream(), asks.stream())
                .mapToLong(PaperData.Level::quantity).max().orElse(1);
        int col = (r.width() - 21) / 2;
        text(g, tr("depth.bids"), r.x() + 8, y, col, UP);
        text(g, tr("depth.asks"), r.x() + col + 14, y, col, DOWN);
        int rows = Math.max(0, (r.bottom() - y - 34) / ROW);
        for (int i = 0; i < Math.min(rows, Math.max(bids.size(), asks.size())); i++) {
            if (i < bids.size()) depthRow(g, new Rect(r.x() + 6, y + 13 + i * ROW, col, ROW), bids.get(i), peak, UP);
            if (i < asks.size()) depthRow(g, new Rect(r.x() + col + 13, y + 13 + i * ROW, col, ROW), asks.get(i), peak, DOWN);
        }
        long bidSize = bids.stream().mapToLong(PaperData.Level::quantity).sum();
        long askSize = asks.stream().mapToLong(PaperData.Level::quantity).sum();
        int bar = (int) ((r.width() - 16L) * bidSize / Math.max(1, bidSize + askSize));
        g.fill(r.x() + 8, r.bottom() - 19, r.right() - 8, r.bottom() - 16, withAlpha(DOWN, 150));
        g.fill(r.x() + 8, r.bottom() - 19, r.x() + 8 + bar, r.bottom() - 16, UP);
        long spread = asks.isEmpty() || bids.isEmpty() ? 0 : asks.getFirst().price() - bids.getFirst().price();
        Component spreadText = tr("depth.spread", spread);
        int sw = font.width(spreadText);
        g.text(font, spreadText, r.right() - 8 - sw, r.bottom() - 11, MUTED, false);
        text(g, tr("depth.notice"), r.x() + 8, r.bottom() - 11, r.width() - 24 - sw, MUTED);
    }

    private void depthRow(GuiGraphicsExtractor g, Rect r, PaperData.Level level, long peak, int color) {
        int bar = (int) (level.quantity() * (r.width() - 4) / Math.max(1, peak));
        g.fill(r.right() - bar, r.y() + 1, r.right(), r.bottom() - 1, withAlpha(color, 30));
        text(g, Component.literal(Long.toString(level.price())), r.x() + 5, r.y() + 3, r.width() / 2 - 7, color);
        rightText(g, Component.literal(compact(level.quantity())), r.right() - 5, r.y() + 3, r.width() / 2 - 7, TEXT);
    }

    private void drawTape(GuiGraphicsExtractor g, Rect r) {
        if (spotMode) {
            drawSpotTape(g, r);
            return;
        }
        chartFrame(g, r);
        int y = marketHeading(g, r, r.y() + layout.chartHeaderHeight() + 5, tr("tape.title"), tr("tape.synthetic"));
        int sizeX = r.x() + r.width() / 2;
        text(g, tr("column.price"), r.x() + 8, y, r.width() / 2 - 12, MUTED);
        rightText(g, tr("quantity"), r.right() - 8, y, r.width() / 2 - 12, MUTED);
        y += 14;
        if (data == null || data.tape().isEmpty()) {
            text(g, tr("tape.empty"), r.x() + 8, y, r.width() - 16, MUTED);
        } else {
            int rows = Math.max(0, (r.bottom() - y - 16) / ROW);
            for (int i = 0; i < Math.min(rows, data.tape().size()); i++) {
                var trade = data.tape().get(i);
                int color = "buy".equals(trade.side()) ? UP : DOWN;
                if (i > 0) g.fill(r.x() + 8, y - 3, r.right() - 8, y - 2, ROW_BORDER);
                g.fill(r.x() + 8, y + 1, r.x() + 10, y + 7, color);
                text(g, Component.literal(Long.toString(trade.price())), r.x() + 14, y, sizeX - r.x() - 18, color);
                rightText(g, Component.literal(compact(trade.quantity())), r.right() - 8, y, r.width() / 2 - 12, TEXT);
                y += ROW;
            }
        }
        text(g, tr("tape.notice"), r.x() + 8, r.bottom() - 11, r.width() - 16, MUTED);
    }

    private void rightText(GuiGraphicsExtractor g, Component value, int right, int y, int width, int color) {
        if (width <= 0) return;
        String fitted = TextFit.plain(font, value, width);
        g.text(font, fitted, right - font.width(fitted), y, color, false);
    }

    private static String compact(long value) {
        // Full integer prices remain on the chart; only large quantities/account summaries abbreviate.
        if (value >= 1_000_000_000) return String.format(java.util.Locale.ROOT, "%.1fB", value / 1e9);
        if (value >= 1_000_000) return String.format(java.util.Locale.ROOT, "%.1fM", value / 1e6);
        if (value >= 100_000) return String.format(java.util.Locale.ROOT, "%.0fK", value / 1e3);
        return Long.toString(value);
    }

    // --- scrolling and input -----------------------------------------------------------------------

    private Rect scrollTrack() {
        Rect b = layout.body();
        return new Rect(b.right() + 4, b.y(), 4, b.height());
    }

    private int thumbHeight() {
        return Math.min(layout.body().height(), Math.max(18, layout.body().height() * layout.body().height()
                / Math.max(1, layout.contentHeight())));
    }

    private void drawScroll(GuiGraphicsExtractor g, int mx, int my) {
        if (layout.maxScroll() <= 0 || layout.body().height() <= 0) {
            return;
        }
        Rect track = scrollTrack();
        int h = thumbHeight();
        int top = track.y() + scroll * (track.height() - h) / layout.maxScroll();
        scrollbar(g, track.x() + 1, track.y(), track.bottom(), top, h, draggingScroll || track.contains(mx, my));
    }

    private void dragScroll(double y) {
        Rect track = scrollTrack();
        scroll = Math.clamp((int) Math.round((y - track.y() - scrollGrab) * layout.maxScroll()
                / Math.max(1, track.height() - thumbHeight())), 0, layout.maxScroll());
        relayout();
    }

    @Override
    public boolean mouseScrolled(double x, double y, double horizontal, double vertical) {
        if (vertical != 0 && maxHistoryScroll() > 0 && layout.body().contains(x, y)
                && screen(layout.account()).contains(x, y)) {
            historyScroll = Math.clamp(historyScroll - (int) Math.signum(vertical) * ROW * 2, 0, maxHistoryScroll());
            return true;
        }
        if (vertical != 0 && layout.maxScroll() > 0 && (layout.body().contains(x, y) || scrollTrack().contains(x, y))) {
            scroll = Math.clamp(scroll - (int) Math.signum(vertical) * 32, 0, layout.maxScroll());
            relayout();
            return true;
        }
        return super.mouseScrolled(x, y, horizontal, vertical);
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (finishInput(super.mouseClicked(event, doubleClick))) {
            pickerFocused = false;
            return true;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            int index = layout.instrumentAt(event.x(), event.y(), scroll);
            if (index >= 0) {
                pickerFocused = true;
                setFocused(null);
                select(index);
                return true;
            }
            if (spotMode && shownTab() == 1 && spotSnapshot != null) {
                Rect rows = spotOrderRows();
                if (rows.contains(event.x(), event.y())) {
                    int row = ((int) event.y() - rows.y() + historyScroll) / ROW;
                    List<SpotExchangeData.Order> orders = openSpotOrders();
                    if (row >= 0 && row < orders.size()) {
                        selectedSpotOrderId = orders.get(row).id();
                        selectedSpotOrderAccount = spotSnapshot.accountUuid();
                        selectedSpotOrderOrigin = spotOrigin;
                        relayout();
                        return true;
                    }
                }
            }
        }
        pickerFocused = false;
        if (event.button() == InputConstants.MOUSE_BUTTON_LEFT && layout.maxScroll() > 0
                && scrollTrack().contains(event.x(), event.y())) {
            int top = scrollTrack().y() + scroll * (scrollTrack().height() - thumbHeight()) / layout.maxScroll();
            scrollGrab = event.y() >= top && event.y() < top + thumbHeight() ? (int) event.y() - top : thumbHeight() / 2;
            draggingScroll = true;
            dragScroll(event.y());
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double deltaX, double deltaY) {
        if (draggingScroll && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            dragScroll(event.y());
            return true;
        }
        return super.mouseDragged(event, deltaX, deltaY);
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (draggingScroll && event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            draggingScroll = false;
            return true;
        }
        return super.mouseReleased(event);
    }

    @Override
    public boolean keyPressed(KeyEvent event) {
        // Page keys always scroll, including while editing a ticket; no accidental trade shortcuts.
        if (event.key() == InputConstants.KEY_PAGEUP || event.key() == InputConstants.KEY_PAGEDOWN) {
            scroll = Math.clamp(scroll + (event.key() == InputConstants.KEY_PAGEUP ? -1 : 1)
                    * Math.max(32, layout.body().height() - 24), 0, layout.maxScroll());
            relayout();
            return true;
        }
        // A clicked instrument picker takes ↑/↓ (and ←/→ for chips) until another control is used.
        if (pickerFocused && getFocused() == null) {
            int step = switch (event.key()) {
                case InputConstants.KEY_UP, InputConstants.KEY_LEFT -> -1;
                case InputConstants.KEY_DOWN, InputConstants.KEY_RIGHT -> 1;
                default -> 0;
            };
            if (step != 0) {
                int count = spotMode ? spotInstruments.size() : PaperSim.INSTRUMENTS.size();
                if (count == 0) return true;
                select(Math.floorMod(selectedIndex() + step, count));
                return true;
            }
        }
        if (getFocused() != null) pickerFocused = false;
        return finishInput(super.keyPressed(event));
    }

    private boolean finishInput(boolean handled) {
        if (pending == null) {
            return handled;
        }
        Runnable action = pending;
        pending = null;
        action.run();
        relayout();
        return true;
    }

    private boolean visible() {
        return minecraft != null && minecraft.gui.screen() == this;
    }

    private static Component trSpot(String key, Object... args) {
        return Component.translatable("ppltrades.spot." + key, args);
    }

    @Override
    public void onClose() {
        autoTicks = false;
        minecraft.gui.setScreen(parent);
    }

    @Override
    public void removed() {
        autoTicks = false;
        super.removed();
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }

    private void text(GuiGraphicsExtractor g, Component value, int x, int y, int width, int color) {
        if (width > 0) {
            g.text(font, TextFit.plain(font, value, width), x, y, color, false);
        }
    }

    private static String signed(long value) {
        return value >= 0 ? "+" + value : Long.toString(value);
    }

    private static String nullable(Long value) {
        return value == null ? "—" : Long.toString(value);
    }

    private static String priceText(Long units) {
        return units == null ? "—" : SpotExchangeOrder.diamonds(units);
    }

    private static Component asset(String symbol) {
        return tr("asset." + symbol.toLowerCase(java.util.Locale.ROOT));
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ppltrades.exchange." + key, args);
    }
}
