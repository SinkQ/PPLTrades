package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonObject;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.ConfirmLinkScreen;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.TextFit;
import ru.sink_q.ppltrades.TradeEditBox;
import ru.sink_q.ppltrades.price.PriceApi;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;

import static ru.sink_q.ppltrades.TradeScreenTheme.*;

/** Office deposits are physical. Only an authenticated withdrawal can reserve diamonds. */
public final class ExchangeWalletScreen extends Screen {
    private final Screen parent;
    private final String origin;
    private int x, y, w, h;
    private boolean withdrawal, bank, confirming, sending;
    private static final DateTimeFormatter MOVEMENT_TIME = DateTimeFormatter.ofPattern("dd.MM HH:mm")
            .withZone(ZoneId.systemDefault());
    private boolean history, ledgerHistory;
    private List<SpotExchangeData.Withdrawal> requests = List.of();
    private List<SpotExchangeData.WalletMovement> movements = List.of();
    private int page, generation;
    private JsonObject bankInfo, operation;
    private String amount = "", reference, player, state = "loading";
    private SpotExchangeData.Wallet wallet;
    private TradeEditBox input;
    private ExchangeButton deposit, withdraw, orders, historyButton, max, action, office, moh, previous, next;
    private long nextRefresh;

    public ExchangeWalletScreen(Screen parent) {
        this(parent, PriceApi.spotPilotOrigin());
    }

    ExchangeWalletScreen(Screen parent, String origin) {
        super(Component.translatable("ppltrades.spot.wallet"));
        this.parent = parent;
        this.origin = origin;
    }

    private static Component tr(String key, Object... args) {
        return Component.translatable("ppltrades.wallet." + key, args);
    }

    private ExchangeButton button(Component label, int left, int top, int width, ButtonStyle style, Runnable action) {
        var b = addRenderableWidget(new ExchangeButton(font, label, style, action));
        b.place(left, top, width, 20, true);
        return b;
    }

    @Override
    protected void init() {
        w = Math.min(390, width - 12);
        h = Math.min(266, height - 6);
        x = (width - w) / 2;
        y = (height - h) / 2;
        int split = (w - 24) / 2;
        button(Component.translatable("gui.back"), x + w - 68, y + 4, 60, ButtonStyle.STANDARD, this::onClose);
        int tab = (w - 32) / 4;
        deposit = button(tr("deposit"), x + 10, y + 50, tab, ButtonStyle.TAB, () -> select(false));
        withdraw = button(tr("withdraw"), x + 14 + tab, y + 50, tab, ButtonStyle.TAB, () -> select(true));
        orders = button(tr("requests"), x + 18 + 2 * tab, y + 50, tab, ButtonStyle.TAB, this::showRequests);
        historyButton = button(tr("history"), x + 22 + 3 * tab, y + 50, w - 32 - 3 * tab,
                ButtonStyle.TAB, this::showHistory);
        office = button(tr("office"), x + 10, y + 74, split, ButtonStyle.STANDARD, () -> method(false));
        moh = button(tr("bank"), x + 14 + split, y + 74, split, ButtonStyle.STANDARD, () -> method(true));
        previous = button(Component.literal("<"), x + 10, y + h - 28, 24, ButtonStyle.STANDARD, () -> { page--; update(); });
        next = button(Component.literal(">"), x + w - 34, y + h - 28, 24, ButtonStyle.STANDARD, () -> { page++; update(); });
        input = addRenderableWidget(new TradeEditBox(font, x + 10, y + h - 70, w - 84, 20, tr("amount")));
        input.setMaxLength(12);
        input.setHint(tr("amount"));
        input.setValue(amount);
        input.setResponder(value -> {
            amount = value;
            reference = null;
            confirming = false;
            update();
        });
        max = button(tr("max"), x + w - 70, y + h - 70, 60, ButtonStyle.STANDARD, () -> {
            if (wallet != null) input.setValue(Long.toString(wallet.withdrawable()));
        });
        action = button(tr("submit"), x + 40, y + h - 28, w - 80, ButtonStyle.PRIMARY, this::act);
        update();
        if (nextRefresh == 0) refresh();
    }

    private void select(boolean out) {
        if (!history && out == withdrawal) return;
        history = false;
        ledgerHistory = false;
        withdrawal = out;
        method(false);
    }

    private void showRequests() {
        history = true;
        ledgerHistory = false;
        method(false);
    }

    private void showHistory() {
        history = true;
        ledgerHistory = true;
        method(false);
    }

    private void method(boolean useBank) {
        bank = useBank;
        page = 0;
        confirming = false;
        update();
    }

    private String currentPlayer() {
        return minecraft.getUser().getProfileId().toString().replace("-", "");
    }

    private void refresh() {
        nextRefresh = System.currentTimeMillis() + 30_000;
        player = currentPlayer();
        String expected = player;
        int token = ++generation;
        PriceApi.exchangeRequest(origin, "/v1/config", null, null, (status, json) -> {
            if (token != generation || !expected.equals(currentPlayer())) return;
            bankInfo = status == 200 && json != null && json.has("mohBank") && json.get("mohBank").isJsonObject()
                    ? json.getAsJsonObject("mohBank") : null;
            if (bankText().isBlank()) bank = false;
            if (status != 200 || !SpotExchangeData.officeEnabled(json)) {
                wallet = null;
                operation = null;
                requests = List.of();
                movements = List.of();
                state = "unavailable";
                update();
                return;
            }
            PriceApi.exchangeRequest(origin, "/v1/exchange/wallet", null, expected, (code, account) -> {
                if (token != generation || !expected.equals(currentPlayer())) return;
                wallet = code == 200 ? SpotExchangeData.wallet(account, expected) : null;
                requests = wallet == null ? List.of() : SpotExchangeData.withdrawals(account);
                movements = wallet == null ? List.of() : SpotExchangeData.walletHistory(account);
                if (wallet != null) WalletNotifier.observe(minecraft, origin, expected, requests, movements,
                        SpotExchangeData.historyCursor(account));
                operation = wallet != null && account.has("withdrawal") && account.get("withdrawal").isJsonObject()
                        ? account.getAsJsonObject("withdrawal") : null;
                state = wallet == null ? "unavailable" : "ready";
                if (operation != null && reference != null && reference.equals(field(operation, "requestId"))) {
                    input.setValue("");
                    reference = null;
                }
                update();
            });
        });
    }

    @Override
    public void tick() {
        super.tick();
        if (!currentPlayer().equals(player)) {
            wallet = null;
            operation = null;
            requests = List.of();
            movements = List.of();
            sending = confirming = false;
            input.setValue("");
            reference = null;
            state = "loading";
            update();
            refresh();
        } else if (!sending && System.currentTimeMillis() >= nextRefresh) refresh();
    }

    private boolean validAmount() {
        return amount.matches("[1-9][0-9]{0,11}") && (!withdrawal || wallet != null
                && Long.parseLong(amount) <= wallet.withdrawable());
    }

    private void update() {
        deposit.selected = !history && !withdrawal;
        withdraw.selected = !history && withdrawal;
        orders.selected = history && !ledgerHistory;
        historyButton.selected = history && ledgerHistory;
        orders.active = !sending;
        historyButton.active = !sending;
        long active = requests.stream().filter(SpotExchangeData.Withdrawal::active).count();
        orders.setMessage(active == 0 ? tr("requests") : tr("requests.count", active));
        office.visible = moh.visible = !history;
        office.selected = !bank;
        moh.selected = bank;
        moh.active = !bankText().isBlank() && !sending;
        moh.setMessage(tr(moh.active ? "bank" : "bank.soon"));
        moh.setTooltip(Tooltip.create(tr(moh.active ? "bank.hint" : "bank.soon")));
        deposit.active = withdraw.active = office.active = !sending;
        input.visible = max.visible = !history && withdrawal && !bank && !pending();
        input.setEditable(!sending);
        max.active = !sending && wallet != null && wallet.enabled() && wallet.withdrawable() > 0;
        action.visible = !history && (bank || withdrawal);
        action.active = action.visible && !sending && (bank ? bankUrl(bankInfo) != null
                : pending() || wallet != null && wallet.enabled() && validAmount());
        action.setMessage(bank ? tr("bank.link") : pending() ? tr("requests")
                : sending ? tr("sending") : confirming ? tr("confirm", amount) : tr("submit"));
        int last = Math.max(0, history ? ledgerHistory
                ? (movements.size() - 1) / historyRowsPerPage() : (requests.size() - 1) / rowsPerPage()
                : (font.split(instructions(), w - 20).size() - 1) / linesPerPage());
        page = Math.clamp(page, 0, last);
        previous.visible = next.visible = last > 0;
        previous.active = page > 0;
        next.active = page < last;
    }

    private static String field(JsonObject obj, String key) {
        return obj != null && obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString().strip() : "";
    }

    private String bankText() { return field(bankInfo, withdrawal ? "withdraw" : "deposit"); }

    static URI bankUrl(JsonObject info) {
        try {
            URI url = URI.create(field(info, "url"));
            return "https".equalsIgnoreCase(url.getScheme()) && url.getHost() != null
                    && url.getRawUserInfo() == null && (url.getPort() == -1 || url.getPort() == 443) ? url : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private boolean pending() {
        String status = field(operation, "status");
        return "reserved".equals(status) || "ready".equals(status);
    }

    private Component instructions() {
        if (bank) return Component.literal((field(bankInfo, "description") + "\n" + bankText()).strip());
        return tr("coords").copy().append("\n").append(tr(withdrawal ? "withdraw.help" : "deposit.help"));
    }

    private int linesPerPage() {
        return Math.max(1, (h - (input.visible ? 176 : 150)) / (font.lineHeight + 2));
    }

    private void act() {
        if (!action.active) return;
        if (withdrawal && !bank && pending()) {
            showRequests();
            return;
        }
        if (bank) {
            URI url = bankUrl(bankInfo);
            if (url != null) ConfirmLinkScreen.confirmLinkNow(this, url, false);
            return;
        }
        if (!player.equals(currentPlayer()) || !origin.equals(PriceApi.spotPilotOrigin())) return;
        if (!confirming) {
            confirming = true;
            update();
            return;
        }
        if (reference == null) reference = UUID.randomUUID().toString().replace("-", "");
        var body = new JsonObject();
        body.addProperty("requestId", reference);
        body.addProperty("diamonds", Long.parseLong(amount));
        sending = true;
        confirming = false;
        int token = ++generation;
        update();
        PriceApi.exchangeRequest(origin, "/v1/exchange/wallet/withdrawals", body, player, (code, reply) -> {
            if (generation != token || !player.equals(currentPlayer())) return;
            sending = false;
            if (code == 200 && reference.equals(field(reply, "requestId")) && amount.equals(field(reply, "diamonds"))) {
                operation = reply;
                var accepted = SpotExchangeData.withdrawals(wrapWithdrawal(reply));
                if (!accepted.isEmpty()) {
                    requests = accepted;
                    WalletNotifier.observe(minecraft, origin, player, requests);
                }
                input.setValue("");
                reference = null;
                showRequests();
                refresh();
            } else {
                state = code == 409 ? "conflict" : "uncertain";
                nextRefresh = System.currentTimeMillis() + 8_000;
            }
            update();
        });
    }

    private static JsonObject wrapWithdrawal(JsonObject reply) {
        var result = new JsonObject();
        result.add("withdrawal", reply);
        return result;
    }

    private int rowsPerPage() { return Math.max(1, (h - 143) / 24); }

    private int footerY() { return y + h - (action.visible || previous.visible ? 43 : 20); }

    private void drawRequests(GuiGraphicsExtractor g) {
        int count = rowsPerPage();
        int first = page * count;
        Component heading = pending() ? tr("requests.active") : tr("requests.none");
        if (wallet == null) heading = tr(state);
        g.text(font, TextFit.plain(font, heading, w - 20), x + 10, y + 78, pending() ? ACCENT_TEXT : MUTED, false);
        for (int i = 0; i < count && first + i < requests.size(); i++) {
            var row = requests.get(first + i);
            int top = y + 93 + 24 * i;
            int color = switch (row.status()) {
                case "ready" -> ACCENT_TEXT;
                case "reserved" -> WARN;
                default -> MUTED;
            };
            surface(g, x + 10, top, w - 20, 22, SURFACE, row.active() ? color : ROW_BORDER);
            Component label = tr("status." + row.status(), row.id(), row.diamonds());
            g.text(font, TextFit.plain(font, label, w - 32), x + 16, top + 7, color, false);
        }
        Component footer = pending() ? tr("pickup") : tr("requests.recent");
        g.text(font, TextFit.plain(font, footer, w - 20), x + 10, footerY(), MUTED, false);
    }

    private void drawWalletHistory(GuiGraphicsExtractor g) {
        int count = historyRowsPerPage();
        int first = page * count;
        g.text(font, TextFit.plain(font, tr("history.title"), w - 20), x + 10, y + 78, ACCENT_TEXT, false);
        if (movements.isEmpty()) {
            g.text(font, TextFit.plain(font, tr(wallet == null ? state : "history.empty"), w - 20),
                    x + 10, y + 101, MUTED, false);
        }
        for (int i = 0; i < count && first + i < movements.size(); i++) {
            var movement = movements.get(first + i);
            int top = y + 94 + 29 * i;
            surface(g, x + 10, top, w - 20, 27, SURFACE, ROW_BORDER);
            Component label = switch (movement.kind()) {
                case "deposit" -> tr("history.deposit");
                case "withdraw" -> tr("history.withdraw");
                case "trade" -> tr("history.trade." + ("sell".equals(movement.side()) ? "sell" : "buy"),
                        movement.symbol() == null ? "" : movement.symbol());
                default -> tr("history.other");
            };
            String time = MOVEMENT_TIME.format(Instant.ofEpochSecond(movement.createdAt()));
            int timeX = x + w - 16 - font.width(time);
            g.text(font, TextFit.plain(font, label, timeX - x - 22), x + 16, top + 3, TEXT, false);
            g.text(font, time, timeX, top + 3, MUTED, false);
            String delta = (movement.delta() > 0 ? "+" : "")
                    + BigDecimal.valueOf(movement.delta(), 2).stripTrailingZeros().toPlainString();
            Component detail = tr("history.delta", delta);
            if (movement.fee() > 0) {
                detail = detail.copy().append(Component.literal(" · "))
                        .append(tr("history.fee", BigDecimal.valueOf(movement.fee(), 2)
                                .stripTrailingZeros().toPlainString()));
            }
            g.text(font, TextFit.plain(font, detail, w - 32), x + 16, top + 15,
                    movement.delta() > 0 ? ACCENT_TEXT : MUTED, false);
        }
        g.text(font, TextFit.plain(font, tr("history.recent"), w - 20), x + 10, footerY(), MUTED, false);
    }

    private int historyRowsPerPage() { return Math.max(1, (h - 153) / 29); }

    @Override
    public void extractBackground(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        if (minecraft.level == null) super.extractBackground(g, mouseX, mouseY, partialTick);
        panel(g, x, y, w, h, y + 28);
        g.text(font, title, x + 10, y + 10, TEXT, false);
        Component funds = withdrawal ? tr("limit", wallet == null ? "—" : wallet.withdrawable())
                : tr("balance", wallet == null ? "—" : wallet.available());
        g.text(font, TextFit.plain(font, funds, w - 20), x + 10, y + 35, ACCENT_TEXT, false);
        if (history) {
            if (ledgerHistory) drawWalletHistory(g);
            else drawRequests(g);
            return;
        }
        var lines = font.split(instructions(), w - 20);
        int count = linesPerPage();
        for (int i = 0; i < count && page * count + i < lines.size(); i++) {
            g.text(font, lines.get(page * count + i), x + 10, y + 101 + i * (font.lineHeight + 2), TEXT, false);
        }
        Component note = bank ? tr("bank.hint") : !withdrawal ? tr("manual")
                : !"ready".equals(state) ? tr(state)
                : !amount.isEmpty() && !validAmount() ? tr("invalid")
                : operation != null ? tr("status." + field(operation, "status"), field(operation, "id"), field(operation, "diamonds"))
                : tr("ready");
        g.text(font, TextFit.plain(font, note, w - 20), x + 10, footerY(), pending() ? ACCENT_TEXT : WARN, false);
    }

    @Override public boolean isPauseScreen() { return false; }
    @Override public void onClose() { minecraft.gui.setScreen(parent); }
}
