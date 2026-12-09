package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.TextFit;
import ru.sink_q.ppltrades.TradeEditBox;
import ru.sink_q.ppltrades.exchange.ExchangeLayout.Rect;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static ru.sink_q.ppltrades.TradeScreenTheme.*;
import static ru.sink_q.ppltrades.exchange.ExchangeLayout.CARD_HEAD;

/**
 * Native paper-trading terminal over the in-process {@link PaperSim}: several fake instruments, one fake
 * credit balance. No PriceApi, Minecraft identity, inventory, spot account, network or file participates.
 */
public final class ExchangeScreen extends Screen {
    /** Lives for the game session, like the loopback simulator's in-memory session. */
    private static final PaperSim SIM = new PaperSim();
    private static KeyMapping key;
    private static boolean openRequested;
    private static Boolean requestedMode;
    private static boolean fullMode;
    /** Last selected instrument, remembered between openings during the session. */
    private static String selected = PaperSim.INSTRUMENTS.getFirst().symbol();

    private final Screen parent;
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
    private ExchangeButton longSide, shortSide, market, limit, submit;
    private ExchangeButton tickDown, tickUp, runTicks, applyPrice, closePosition, cancelOrder;
    private ExchangeButton positionTab, ordersTab, historyTab, chartTab, depthTab, tapeTab, jumpToTicket;
    private TradeEditBox quantity, limitPrice, stopLoss, takeProfit, tickPrice;
    private String quantityValue = "1", limitValue = "", stopValue = "", targetValue = "", tickValue = "";

    public ExchangeScreen(Screen parent) {
        super(tr("title"));
        this.parent = parent;
    }

    public static void register() {
        key = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.exchange",
                InputConstants.Type.KEYBOARD, InputConstants.UNKNOWN.getValue(), Ppltrades.KEY_CATEGORY));
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) ->
                // Brigadier merges this literal with the existing login/barrels command tree.
                dispatcher.register(ClientCommands.literal("ppltrades")
                        .then(ClientCommands.literal("exchange")
                                .executes(context -> requestOpen(null))
                                .then(ClientCommands.literal("simple").executes(context -> requestOpen(false)))
                                .then(ClientCommands.literal("full").executes(context -> requestOpen(true))))));
    }

    private static int requestOpen(Boolean advanced) {
        openRequested = true;
        requestedMode = advanced;
        return 1;
    }

    /** A submitted client command closes chat first; never replace an unrelated screen. */
    public static void tickOpen(Minecraft mc) {
        boolean open = openRequested;
        openRequested = false;
        while (key != null && key.consumeClick()) {
            open |= mc.gui.screen() == null;
        }
        if (open && mc.player != null && mc.gui.screen() == null) {
            if (requestedMode != null) {
                fullMode = requestedMode;
            }
            mc.gui.setScreen(new ExchangeScreen(null));
        }
        requestedMode = null;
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
        load();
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

    private void activity(int tab) {
        accountTab = tab;
        historyScroll = 0;
        relayout();
    }

    /** Switch instrument; prices differ by orders of magnitude, so price inputs are cleared. */
    private void select(int index) {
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
        for (int i = 0; i < PaperSim.INSTRUMENTS.size(); i++) {
            if (PaperSim.INSTRUMENTS.get(i).symbol().equals(selected)) return i;
        }
        return 0;
    }

    private boolean ready() {
        return healthy && data != null;
    }

    private ExchangeOrder.Ticket ticket() {
        return ExchangeOrder.ticket(fullMode, side, quantityValue, leverage, limitOrder,
                limitValue, stopValue, targetValue, data == null ? 100 : data.mark(), data == null ? 0 : data.balance());
    }

    private void load() {
        request(null);
    }

    private void request(JsonObject body) {
        resetUntil = 0;
        PaperClient.Result result = body == null ? SIM.get(selected) : SIM.post(selected, body);
        quotes = SIM.quotes();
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
            PaperClient.Result current = SIM.get(selected);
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
        ExchangeOrder.Ticket parsed = ticket();
        if (ready() && data.position() == null && data.orders().isEmpty() && parsed.valid()) {
            autoTicks = false; // The first fill is always inspectable before synthetic ticks resume.
            request(parsed.body());
        }
    }

    private void cancelOrder() {
        if (!ready() || data.orders().isEmpty()) {
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("action", "cancel");
        body.addProperty("orderId", data.orders().getFirst().id());
        request(body);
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
        if (autoTicks && ready() && ++autoClock >= 20) {
            autoClock = 0;
            long armed = resetUntil;
            SIM.step(ThreadLocalRandom.current());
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
        int resetW = Math.max(font.width(tr("reset")), font.width(tr("reset.confirm"))) + 16;
        int modeW = Math.max(font.width(tr("simple")), font.width(tr("full"))) + 16;
        layout = ExchangeLayout.fit(width, height, fullMode, PaperSim.INSTRUMENTS.size(),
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
        boolean armed = resetUntil > System.nanoTime();
        reset.setMessage(tr(armed ? "reset.confirm" : "reset"));
        reset.style = armed ? ButtonStyle.DANGER : ButtonStyle.STANDARD;
        refresh.active = true;
        reset.active = ready();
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
            entry.getValue().active = data != null;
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
    }

    private void placeTicket() {
        var f = layout.form();
        place(longSide, f.longSide(), true);
        place(shortSide, f.shortSide(), true);
        longSide.selected = "long".equals(side);
        shortSide.selected = "short".equals(side);
        place(quantity, f.quantity(), true);
        if (fullMode) placeTrack(List.of(f.market(), f.limit()), List.of(market, limit), true);
        market.selected = !limitOrder;
        limit.selected = limitOrder;
        placeTrack(f.leverage(), List.copyOf(leverageButtons.values()), true);
        for (var entry : leverageButtons.entrySet()) {
            entry.getValue().selected = entry.getKey() == leverage;
        }
        place(limitPrice, f.price(), fullMode && limitOrder);
        place(stopLoss, f.stop(), fullMode);
        place(takeProfit, f.target(), fullMode);
        place(submit, f.submit(), true);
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
        boolean tabs = fullMode;
        placeTrack(accountTabs(a), List.of(positionTab, ordersTab, historyTab), tabs);
        positionTab.active = ordersTab.active = historyTab.active = true;
        positionTab.selected = accountTab == 0;
        ordersTab.selected = accountTab == 1;
        historyTab.selected = accountTab == 2;
        int tab = shownTab();
        Rect act = accountAction(a);
        place(closePosition, act, tab == 0 && data != null && data.position() != null);
        place(cancelOrder, act, tab != 2 && data != null && !data.orders().isEmpty());
    }

    /** Simple mode always shows the position card (with a pending order when there is one). */
    private int shownTab() {
        return fullMode ? accountTab : 0;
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
            String symbol = PaperSim.INSTRUMENTS.get(hoveredInstrument).symbol();
            g.setComponentTooltipForNextFrame(font, List.of(Component.literal(symbol + " · ").append(asset(symbol)),
                    tr("asset.hint"), tr("picker.keys")), mouseX, mouseY);
        } else if (data != null && marketView == 0 && layout.body().contains(mouseX, mouseY) && plot.contains(mouseX, mouseY)) {
            var window = chartWindow();
            int index = window.index(mouseX, plot.x(), plot.width());
            var c = window.candles().get(index);
            g.setComponentTooltipForNextFrame(font, List.of(tr("chart.tick", window.tick(index)),
                    tr("chart.ohlc", c.open(), c.high(), c.low(), c.close()),
                    tr("chart.volume", c.volume()), tr("chart.synthetic")), mouseX, mouseY);
        } else if (layout.body().contains(mouseX, mouseY) && marketView != 0
                && screen(layout.chart()).contains(mouseX, mouseY)) {
            g.setComponentTooltipForNextFrame(font, List.of(tr("market.synthetic"), tr("disclaimer")), mouseX, mouseY);
        } else if (layout.footer().height() > 0 && layout.footer().contains(mouseX, mouseY)) {
            g.setComponentTooltipForNextFrame(font, List.of(notice == null ? tr("loading") : notice,
                    tr("disclaimer"), tr("submit.hint")), mouseX, mouseY);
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

    private void drawHeader(GuiGraphicsExtractor g) {
        var h = layout.header();
        Rect t = h.title();
        if (t.width() <= 0 || t.bottom() > layout.panel().bottom()) {
            return;
        }
        boolean icon = t.width() >= 60;
        if (icon) drawLogo(g, t.x(), h.close().y() + (h.close().height() - 16) / 2);
        int tx = icon ? t.x() + 20 : t.x();
        int tw = t.right() - tx;
        boolean twoLines = h.rowHeight() >= 36;
        int titleY = twoLines ? t.y() : t.y() + (t.height() - font.lineHeight) / 2 + 1;
        String shownTitle = TextFit.plain(font, title, tw);
        g.text(font, shownTitle, tx, titleY, TEXT, false);
        Component badge = tr("badge");
        int bx = tx + font.width(shownTitle) + 6;
        if (shownTitle.equals(title.getString()) && font.width(badge) + 10 <= t.right() - bx) {
            pill(g, bx, titleY - 2, t.right() - bx, badge, WARN_FILL, WARN_BORDER, WARN_TEXT);
        } else if (h.badge().width() >= 40) {
            pill(g, h.badge().x(), h.badge().y(), h.badge().width(), badge, WARN_FILL, WARN_BORDER, WARN_TEXT);
        }
        if (twoLines) {
            text(g, tr("subtitle", PaperSim.INSTRUMENTS.size()), tx, titleY + font.lineHeight + 2, tw, MUTED);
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
        int status = healthy ? (autoTicks ? ACCENT : UP) : DOWN;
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
        text(g, notice == null ? tr("loading") : notice, p.x() + 22, ty, right - p.x() - 22, noticeColor);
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

    // --- quote -------------------------------------------------------------------------------------

    private void drawQuote(GuiGraphicsExtractor g) {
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
        return ExchangeChart.window(data.candles(), range, layout.plot().width());
    }

    private void chartFrame(GuiGraphicsExtractor g, Rect c) {
        surface(g, c.x(), c.y(), c.width(), c.height(), SURFACE, BORDER);
        g.fill(c.x() + 1, c.y() + layout.chartHeaderHeight() - 1, c.right() - 1,
                c.y() + layout.chartHeaderHeight(), ROW_BORDER);
    }

    private void drawChart(GuiGraphicsExtractor g, int mx, int my) {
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

    private int maxHistoryScroll() {
        if (data == null || shownTab() != 2 || layout == null) return 0;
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
        int tagW = pillWidth(tag);
        boolean showTag = tagW <= (r.width() - 16) / 2;
        if (showTag) pill(g, r.right() - 8 - tagW, y - 2, tagW, tag, WARN_FILL, WARN_BORDER, WARN_TEXT);
        text(g, title.copy().append(" · " + selected), r.x() + 8, y, r.width() - 16 - (showTag ? tagW + 6 : 0), TEXT);
        g.fill(r.x() + 1, y + 13, r.right() - 1, y + 14, ROW_BORDER);
        return y + 18;
    }

    private void drawDepth(GuiGraphicsExtractor g, Rect r) {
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
                int count = PaperSim.INSTRUMENTS.size();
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

    private static Component asset(String symbol) {
        return tr("asset." + symbol.toLowerCase(java.util.Locale.ROOT));
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ppltrades.exchange." + key, args);
    }
}
