package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** Small, defensive view of the public spot-market response; monetary values stay in integer units. */
public final class SpotExchangeData {
    public record Instrument(String symbol, String name, String status, String haltReason,
                             long tickSize, long lotSize, long minQty, long maxQty,
                             long minNotional, long maxNotional, int marketSlippageBps, Long markPrice,
                             Long last, Long bestBid, Long bestAsk) {
        public boolean active() {
            return "active".equals(status);
        }
    }

    public record Level(long price, long quantity, long orders) {
    }

    public record Order(long id, String symbol, String side, String type, Long price, long quantity,
                        long filled, Long averagePrice, long feesPaid, long filledNotional,
                        long remaining, String status, String cancelReason) {
    }

    public record Holding(String symbol, long available, long reserved) {
    }

    public record Trade(long id, long price, long quantity, String side, long createdAt) {
    }

    public record Candle(long time, long open, long high, long low, long close, long volume) {
    }

    public record Snapshot(boolean exchangeEnabled, boolean accountAllowed, String accountUuid, Instrument instrument,
                           Long last, Long bestBid, Long bestAsk,
                           List<Level> bids, List<Level> asks,
                           Long diamondsAvailable, Long diamondsReserved, Long holdingAvailable,
                            List<Holding> holdings, List<Order> openOrders, List<Trade> trades, boolean primarySale) {
    }

    private SpotExchangeData() {
    }

    public static List<Instrument> instruments(JsonObject root) {
        JsonArray values = array(root, "instruments");
        if (values == null) {
            return List.of();
        }
        List<Instrument> result = new ArrayList<>();
        for (JsonElement value : values) {
            if (!value.isJsonObject()) {
                continue;
            }
            Instrument instrument = instrument(value.getAsJsonObject(), null);
            if (instrument != null) {
                result.add(instrument);
            }
        }
        return List.copyOf(result);
    }

    record Wallet(String available, long withdrawable, boolean enabled) {}

    record Withdrawal(long id, long diamonds, String status) {
        boolean active() { return "reserved".equals(status) || "ready".equals(status); }
    }

    record WalletMovement(long id, String kind, long createdAt, long delta, long fee, String symbol, String side) {}

    static List<Withdrawal> withdrawals(JsonObject account) {
        JsonArray rows = array(account, "withdrawals");
        if (rows == null) {
            rows = new JsonArray();
            JsonObject single = object(account, "withdrawal");
            if (single != null) rows.add(single);
        }
        List<Withdrawal> result = new ArrayList<>();
        for (JsonElement element : rows) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            Long id = whole(row, "id"), amount = whole(row, "diamonds");
            String status = string(row, "status");
            if (id == null || id < 1 || amount == null || amount < 1 || status == null
                    || !List.of("reserved", "ready", "completed", "cancelled").contains(status)) continue;
            result.add(new Withdrawal(id, amount, status));
            if (result.size() == 10) break;
        }
        return List.copyOf(result);
    }

    static List<WalletMovement> walletHistory(JsonObject account) {
        JsonArray rows = array(account, "history");
        if (rows == null) return List.of();
        List<WalletMovement> result = new ArrayList<>();
        for (JsonElement element : rows) {
            if (!element.isJsonObject()) continue;
            JsonObject row = element.getAsJsonObject();
            Long id = whole(row, "id"), createdAt = whole(row, "createdAt"), delta = whole(row, "delta");
            Long fee = whole(row, "fee");
            String kind = string(row, "kind"), symbol = string(row, "symbol"), side = string(row, "side");
            if (id == null || id < 1 || createdAt == null || createdAt < 0 || createdAt > 253402300799L
                    || delta == null || delta == 0
                    || kind == null || kind.isBlank() || fee != null && fee < 0
                    || symbol != null && !symbol.matches("[A-Z][A-Z0-9]{1,7}")
                    || side != null && !List.of("buy", "sell").contains(side)) continue;
            result.add(new WalletMovement(id, kind, createdAt, delta, fee == null ? 0 : fee, symbol, side));
            if (result.size() == 100) break;
        }
        return List.copyOf(result);
    }

    static long historyCursor(JsonObject account) {
        Long cursor = whole(account, "historyCursor");
        return cursor == null || cursor < 0 ? 0 : cursor;
    }

    static Wallet wallet(JsonObject account, String expectedUuid) {
        if (expectedUuid == null || !expectedUuid.equals(string(account, "uuid"))
                || !Long.valueOf(100).equals(whole(account, "unitsPerDiamond"))) return null;
        JsonObject diamonds = object(account, "diamonds");
        Long available = whole(diamonds, "available");
        if (available == null || available < 0) return null;
        Long limit = whole(diamonds, "withdrawableDiamonds");
        long withdrawable = limit == null || limit < 0 ? 0 : Math.min(limit, available / 100);
        return new Wallet(java.math.BigDecimal.valueOf(available, 2).stripTrailingZeros().toPlainString(),
                withdrawable, officeEnabled(account) || bool(account, "exchangeEnabled") && bool(account, "allowed"));
    }

    static boolean officeEnabled(JsonObject value) {
        return bool(value, "officeWallet");
    }

    private static Long whole(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) return null;
        try {
            return element.getAsBigDecimal().longValueExact();
        } catch (ArithmeticException | NumberFormatException invalid) {
            return null;
        }
    }

    static String availableDiamonds(JsonObject account, String expectedUuid) {
        Wallet wallet = wallet(account, expectedUuid);
        return wallet == null ? null : wallet.available();
    }

    public static Order order(JsonObject value) {
        if (value == null || number(value, "id", 0) <= 0) return null;
        return new Order(number(value, "id", 0), string(value, "symbol"), string(value, "side"), string(value, "type"),
                nullableLong(value, "price"), number(value, "quantity", 0), number(value, "filled", 0),
                nullableLong(value, "averagePrice"), number(value, "feesPaid", 0),
                number(value, "filledNotional", 0), number(value, "remaining", 0),
                string(value, "status"), string(value, "cancelReason"));
    }

    public static boolean validReceipt(JsonObject value) {
        Long filled = nullableLong(value, "filled");
        Long average = nullableLong(value, "averagePrice");
        Long fee = nullableLong(value, "feesPaid");
        Long notional = nullableLong(value, "filledNotional");
        Long remaining = nullableLong(value, "remaining");
        String status = string(value, "status");
        JsonElement cancelReason = value == null ? null : value.get("cancelReason");
        return number(value, "id", 0) > 0 && value.has("filled") && value.has("averagePrice")
                && value.has("feesPaid") && value.has("filledNotional") && value.has("remaining")
                && value.has("cancelReason") && filled != null && filled >= 0
                && (average == null || average >= 0) && fee != null && fee >= 0
                && notional != null && notional >= 0 && remaining != null && remaining >= 0
                && status != null && !status.isBlank()
                && (cancelReason != null && cancelReason.isJsonNull()
                || cancelReason != null && cancelReason.isJsonPrimitive()
                && cancelReason.getAsJsonPrimitive().isString());
    }

    public static Snapshot snapshot(JsonObject root) {
        if (root == null || !root.has("instrument") || !root.get("instrument").isJsonObject()) {
            return null;
        }
        JsonObject ticker = object(root, "ticker");
        Instrument instrument = instrument(object(root, "instrument"), ticker);
        if (instrument == null) {
            return null;
        }
        JsonObject book = object(root, "book");
        JsonObject account = object(root, "account");
        JsonObject diamonds = account == null ? null : object(account, "diamonds");
        Long available = nullableLong(diamonds, "available");
        Long reserved = nullableLong(diamonds, "reserved");
        Long holding = null;
        List<Holding> accountHoldings = new ArrayList<>();
        if (account != null) {
            JsonArray holdings = array(account, "holdings");
            if (holdings != null) {
                for (JsonElement value : holdings) {
                    if (value.isJsonObject()) {
                        JsonObject asset = value.getAsJsonObject();
                        String symbol = string(asset, "symbol");
                        Long assetAvailable = nullableLong(asset, "available");
                        Long held = nullableLong(asset, "reserved");
                        if (held == null && !asset.has("reserved")) held = 0L;
                        if (symbol != null && symbol.matches("[A-Z][A-Z0-9]{1,7}")
                                && assetAvailable != null && assetAvailable >= 0 && held != null && held >= 0) {
                            accountHoldings.add(new Holding(symbol, assetAvailable, held));
                            if (instrument.symbol().equals(symbol)) {
                                holding = assetAvailable;
                            }
                        }
                    }
                }
            }
        }
        JsonArray orderValues = account == null ? null : array(account, "openOrders");
        List<Order> orders = new ArrayList<>();
        if (orderValues != null) {
            for (JsonElement value : orderValues) {
                if (!value.isJsonObject()) {
                    continue;
                }
                JsonObject order = value.getAsJsonObject();
                orders.add(new Order(number(order, "id", 0),
                        Objects.requireNonNullElse(string(order, "symbol"), instrument.symbol()),
                        string(order, "side"), string(order, "type"),
                        nullableLong(order, "price"), number(order, "quantity", 0), number(order, "filled", 0),
                        nullableLong(order, "averagePrice"), number(order, "feesPaid", 0),
                        number(order, "filledNotional", 0), number(order, "remaining", 0),
                        string(order, "status"), string(order, "cancelReason")));
            }
        }
        JsonArray tradeValues = array(root, "trades");
        List<Trade> trades = new ArrayList<>();
        if (tradeValues != null) {
            for (JsonElement value : tradeValues) {
                if (!value.isJsonObject()) {
                    continue;
                }
                JsonObject trade = value.getAsJsonObject();
                trades.add(new Trade(number(trade, "id", 0), number(trade, "price", 0),
                        number(trade, "quantity", 0), string(trade, "takerSide"),
                        number(trade, "createdAt", 0)));
            }
        }
        String uuid = string(account, "uuid");
        return new Snapshot(bool(root, "exchangeEnabled"), bool(account, "allowed"), uuid, instrument,
                nullableLong(ticker, "last"), nullableLong(ticker, "bestBid"), nullableLong(ticker, "bestAsk"),
                levels(book == null ? null : array(book, "bids")), levels(book == null ? null : array(book, "asks")),
                 available, reserved, holding, List.copyOf(accountHoldings), List.copyOf(orders), List.copyOf(trades),
                 root.has("primarySale") && root.get("primarySale").isJsonObject());
    }

    public static List<Candle> candles(JsonObject root, String symbol, String interval) {
        if (root == null || !symbol.equals(string(root, "symbol")) || !interval.equals(string(root, "interval"))) {
            return List.of();
        }
        JsonArray values = array(root, "candles");
        if (values == null || values.size() > 500) {
            return List.of();
        }
        List<Candle> result = new ArrayList<>();
        for (JsonElement value : values) {
            if (!value.isJsonObject()) {
                continue;
            }
            JsonObject candle = value.getAsJsonObject();
            Long time = nullableLong(candle, "t"), open = nullableLong(candle, "o");
            Long high = nullableLong(candle, "h"), low = nullableLong(candle, "l");
            Long close = nullableLong(candle, "c"), volume = nullableLong(candle, "v");
            if (time == null || open == null || high == null || low == null || close == null || volume == null
                    || open <= 0 || high <= 0 || low <= 0 || close <= 0 || volume < 0
                    || low > Math.min(open, close) || high < Math.max(open, close)) {
                return List.of();
            }
            result.add(new Candle(time, open, high, low, close, volume));
        }
        return List.copyOf(result);
    }

    private static Instrument instrument(JsonObject value, JsonObject ticker) {
        String symbol = string(value, "symbol");
        if (symbol == null || !symbol.matches("[A-Z][A-Z0-9]{1,7}")) {
            return null;
        }
        JsonObject marketTicker = ticker == null ? object(value, "ticker") : ticker;
        return new Instrument(symbol, string(value, "name"), string(value, "status"),
                string(value, "haltReason"), number(value, "tickSize", 1), number(value, "lotSize", 1),
                number(value, "minQty", 1), number(value, "maxQty", Long.MAX_VALUE),
                number(value, "minNotional", 0), number(value, "maxNotional", Long.MAX_VALUE),
                (int) number(value, "marketSlippageBps", 500),
                nullableLong(value, "markPrice"), nullableLong(marketTicker, "last"),
                nullableLong(marketTicker, "bestBid"), nullableLong(marketTicker, "bestAsk"));
    }

    private static List<Level> levels(JsonArray values) {
        if (values == null) {
            return List.of();
        }
        List<Level> result = new ArrayList<>();
        for (JsonElement value : values) {
            if (value.isJsonObject()) {
                JsonObject level = value.getAsJsonObject();
                result.add(new Level(number(level, "price", 0), number(level, "quantity", 0),
                        number(level, "orders", 0)));
            }
        }
        return List.copyOf(result);
    }

    private static JsonObject object(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static JsonArray array(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        return element != null && element.isJsonArray() ? element.getAsJsonArray() : null;
    }

    private static String string(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                ? element.getAsString() : null;
    }

    private static long number(JsonObject value, String key, long fallback) {
        Long number = nullableLong(value, key);
        return number == null ? fallback : number;
    }

    private static Long nullableLong(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        try {
            return element == null || element.isJsonNull() || !element.isJsonPrimitive()
                    || !element.getAsJsonPrimitive().isNumber() ? null : element.getAsLong();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static boolean bool(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isBoolean()
                && element.getAsBoolean();
    }
}
