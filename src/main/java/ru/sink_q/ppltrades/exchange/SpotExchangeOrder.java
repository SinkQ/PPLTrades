package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.util.UUID;

/** Spot-ticket validation and exact diamond-to-cent conversion. */
public final class SpotExchangeOrder {
    public enum SubmissionResult {
        ACCEPTED,
        AMBIGUOUS,
        REJECTED
    }

    /** Server-calculated, authoritative preview; all money fields are integer hundredths. */
    public record Preview(String symbol, String side, String type, long quantity, long filledQuantity,
                          long remainingQuantity, String remainingAction, Long averagePrice,
                          long estimatedNotional, long estimatedFee, long estimatedTotal,
                          long reserveRequired, String reserveAsset, boolean executable, String blockReason) {
    }

    /** Immutable confirmation context tying the displayed preview to the exact later submission. */
    public static final class PreviewTicket {
        private final String origin;
        private final String account;
        private final String symbol;
        private final JsonObject orderBody;

        private PreviewTicket(String origin, String account, String symbol, JsonObject orderBody) {
            this.origin = origin;
            this.account = account;
            this.symbol = symbol;
            this.orderBody = orderBody.deepCopy();
        }

        public String origin() { return origin; }
        public String account() { return account; }
        public String symbol() { return symbol; }
        public JsonObject orderBody() { return orderBody.deepCopy(); }
        public JsonObject previewBody() {
            JsonObject body = orderBody.deepCopy();
            body.remove("clientOrderId");
            return body;
        }
    }

    /**
     * The exact order request retained for a manual idempotent retry after an ambiguous response.
     * JsonObject is mutable, so it is defensively copied both on construction and access.
     */
    public static final class PendingTicket {
        private final String origin;
        private final String path;
        private final String expectedAccount;
        private final String clientOrderId;
        private final JsonObject body;

        private PendingTicket(String origin, String expectedAccount, JsonObject body) {
            this.origin = origin;
            this.path = "/v1/exchange/orders";
            this.expectedAccount = expectedAccount;
            this.body = body.deepCopy();
            this.clientOrderId = body.get("clientOrderId").getAsString();
        }

        public String origin() {
            return origin;
        }

        public String path() {
            return path;
        }

        public String expectedAccount() {
            return expectedAccount;
        }

        public String clientOrderId() {
            return clientOrderId;
        }

        public JsonObject body() {
            return body.deepCopy();
        }
    }

    private SpotExchangeOrder() {
    }

    public static PendingTicket pendingTicket(String origin, String expectedAccount, JsonObject body) {
        if (origin == null || origin.isBlank()
                || expectedAccount == null || !expectedAccount.matches("[0-9a-f]{32}")
                || body == null || !body.has("clientOrderId")
                || !body.get("clientOrderId").isJsonPrimitive()
                || !body.getAsJsonPrimitive("clientOrderId").isString()
                || !body.get("clientOrderId").getAsString().matches("[A-Za-z0-9_-]{1,36}")) {
            throw new IllegalArgumentException("Invalid pending spot order");
        }
        return new PendingTicket(origin, expectedAccount, body);
    }

    public static PreviewTicket previewTicket(String origin, String expectedAccount, String symbol, JsonObject body) {
        if (origin == null || origin.isBlank()
                || expectedAccount == null || !expectedAccount.matches("[0-9a-f]{32}")
                || symbol == null || !symbol.matches("[A-Z][A-Z0-9]{1,7}")
                || body == null || !java.util.Objects.equals(symbol, string(body, "symbol"))
                || !"buy".equals(string(body, "side")) && !"sell".equals(string(body, "side"))
                || !"market".equals(string(body, "type")) && !"limit".equals(string(body, "type"))
                || positiveLong(body, "quantity") == null
                || !body.has("clientOrderId")) {
            throw new IllegalArgumentException("Invalid spot preview ticket");
        }
        return new PreviewTicket(origin, expectedAccount, symbol, body);
    }

    /** Reject malformed/mismatched previews instead of accidentally confirming stale or substituted data. */
    public static Preview preview(JsonObject response, JsonObject request) {
        String requestSymbol = string(request, "symbol");
        String requestSide = string(request, "side");
        String requestType = string(request, "type");
        if (response == null || request == null
                || requestSymbol == null || !requestSymbol.matches("[A-Z][A-Z0-9]{1,7}")
                || !("buy".equals(requestSide) || "sell".equals(requestSide))
                || !("market".equals(requestType) || "limit".equals(requestType))
                || !java.util.Objects.equals(requestSymbol, string(response, "symbol"))
                || !java.util.Objects.equals(string(request, "side"), string(response, "side"))
                || !java.util.Objects.equals(string(request, "type"), string(response, "type"))) {
            return null;
        }
        Long quantity = positiveLong(request, "quantity");
        Long quotedQuantity = positiveLong(response, "quantity");
        Long filled = nonnegativeLong(response, "filledQuantity");
        Long remaining = nonnegativeLong(response, "remainingQuantity");
        Long notional = nonnegativeLong(response, "estimatedNotional");
        Long fee = nonnegativeLong(response, "estimatedFee");
        Long total = nonnegativeLong(response, "estimatedTotal");
        Long reserve = nonnegativeLong(response, "reserveRequired");
        String action = string(response, "remainingAction");
        String reserveAsset = string(response, "reserveAsset");
        String blockReason = nullableString(response, "blockReason");
        Long average = nullableNonnegativeLong(response, "averagePrice");
        long combined;
        try {
            combined = Math.addExact(filled == null ? 0 : filled, remaining == null ? 0 : remaining);
        } catch (ArithmeticException ignored) {
            return null;
        }
        if (quantity == null || !quantity.equals(quotedQuantity) || filled == null || remaining == null
                || combined != quantity || notional == null || fee == null || total == null || reserve == null
                || reserveAsset == null || reserveAsset.isBlank()
                || reserveAsset.length() > 16
                || !("rest".equals(action) || "cancel".equals(action) || "none".equals(action))
                || average != null && average == 0
                || !response.has("averagePrice")
                || average == null && !response.get("averagePrice").isJsonNull()
                || !response.has("blockReason")
                || !(response.get("blockReason").isJsonNull()
                || response.get("blockReason").isJsonPrimitive()
                && response.getAsJsonPrimitive("blockReason").isString())
                || !("no_liquidity".equals(blockReason) || "insufficient_balance".equals(blockReason)
                || "order_limit".equals(blockReason) || blockReason == null)) {
            return null;
        }
        Boolean executable = bool(response, "executable");
        if (executable == null || executable != (blockReason == null)
                || filled > 0 && average == null || filled == 0 && average != null) {
            return null;
        }
        return new Preview(string(response, "symbol"), string(response, "side"), string(response, "type"),
                quantity, filled, remaining, action, average, notional, fee, total, reserve,
                reserveAsset, executable, blockReason);
    }

    /** Pinned HTTPS site URL; symbols are constrained before becoming a fragment query. */
    public static URI exchangeUri(String origin, String symbol) {
        if (origin == null || symbol == null || !symbol.matches("[A-Z][A-Z0-9]{1,7}")) return null;
        try {
            URI base = URI.create(origin);
            if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null
                    || base.getRawUserInfo() != null || base.getRawQuery() != null || base.getRawFragment() != null
                    || !(base.getRawPath().isEmpty() || "/".equals(base.getRawPath()))) return null;
            String baseOrigin = origin.endsWith("/") ? origin.substring(0, origin.length() - 1) : origin;
            return URI.create(baseOrigin + "/#/exchange?symbol=" + symbol);
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** An order response is accepted only when it acknowledges this ticket's idempotency key. */
    public static SubmissionResult submissionResult(int status, JsonObject response, PendingTicket ticket) {
        if (status == 0 || status >= 500) {
            return SubmissionResult.AMBIGUOUS;
        }
        if (status != 200) {
            return SubmissionResult.REJECTED;
        }
        JsonObject order = object(response, "order");
        if (ticket == null || order == null
                || !ticket.clientOrderId().equals(string(order, "clientOrderId"))
                || positiveLong(order, "id") == null) {
            return SubmissionResult.AMBIGUOUS;
        }
        return SubmissionResult.ACCEPTED;
    }

    public static boolean validOrderHistory(JsonObject response) {
        return response != null && response.has("orders") && response.get("orders").isJsonArray();
    }

    /** Matches a pending client id in a validated order-history response. */
    public static boolean historyContains(JsonObject response, PendingTicket ticket) {
        if (!validOrderHistory(response) || ticket == null) {
            return false;
        }
        JsonArray orders = response.getAsJsonArray("orders");
        for (JsonElement element : orders) {
            if (element != null && element.isJsonObject()
                    && ticket.clientOrderId().equals(string(element.getAsJsonObject(), "clientOrderId"))) {
                return true;
            }
        }
        return false;
    }

    private static JsonObject object(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private static String string(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
                ? element.getAsString() : null;
    }

    private static Long positiveLong(JsonObject value, String key) {
        Long number = exactLong(value, key);
        return number != null && number > 0 ? number : null;
    }

    private static Long nonnegativeLong(JsonObject value, String key) {
        Long number = exactLong(value, key);
        return number != null && number >= 0 ? number : null;
    }

    private static Long nullableNonnegativeLong(JsonObject value, String key) {
        return value != null && value.has(key) && value.get(key).isJsonNull()
                ? null : nonnegativeLong(value, key);
    }

    private static Long exactLong(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        try {
            return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()
                    ? new BigDecimal(element.getAsString()).longValueExact() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static Boolean bool(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isBoolean()
                ? element.getAsBoolean() : null;
    }

    private static String nullableString(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        if (element != null && element.isJsonNull()) return null;
        return string(value, key);
    }

    /** User-facing diamond amount to integer cents. Rejects precision beyond 2 decimals and non-positive values. */
    public static Long priceUnits(String text) {
        if (text == null || !text.matches("[0-9]{1,12}(?:\\.[0-9]{1,2})?")) {
            return null;
        }
        try {
            long units = new BigDecimal(text).setScale(2, RoundingMode.UNNECESSARY)
                    .movePointRight(2).longValueExact();
            return units > 0 ? units : null;
        } catch (ArithmeticException | NumberFormatException ignored) {
            return null;
        }
    }

    public static String diamonds(long units) {
        return BigDecimal.valueOf(units, 2).setScale(2, RoundingMode.UNNECESSARY).toPlainString();
    }

    public static Long quantity(String text, SpotExchangeData.Instrument instrument) {
        if (text == null || !text.matches("[0-9]{1,10}") || instrument == null) {
            return null;
        }
        try {
            long quantity = Long.parseLong(text);
            return quantity >= instrument.minQty() && quantity <= instrument.maxQty()
                    && instrument.lotSize() > 0 && quantity % instrument.lotSize() == 0 ? quantity : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public static boolean validLimit(SpotExchangeData.Instrument instrument, long quantity, long priceUnits) {
        if (instrument == null || priceUnits <= 0 || instrument.tickSize() <= 0
                || priceUnits % instrument.tickSize() != 0) {
            return false;
        }
        try {
            long notional = Math.multiplyExact(quantity, priceUnits);
            return notional >= instrument.minNotional() && notional <= instrument.maxNotional();
        } catch (ArithmeticException ignored) {
            return false;
        }
    }

    /** Builds a real spot order body. Margin is deliberately omitted (the API default is false). */
    public static JsonObject order(String symbol, String side, boolean market, long quantity,
                                  Long priceUnits, int maxSlippageBps, String clientOrderId) {
        if (symbol == null || !symbol.matches("[A-Z][A-Z0-9]{1,7}")
                || !("buy".equals(side) || "sell".equals(side)) || quantity <= 0
                || (market ? priceUnits != null : priceUnits == null)
                || clientOrderId == null || !clientOrderId.matches("[A-Za-z0-9_-]{1,36}")) {
            throw new IllegalArgumentException("Invalid spot order");
        }
        JsonObject body = new JsonObject();
        body.addProperty("clientOrderId", clientOrderId);
        body.addProperty("symbol", symbol);
        body.addProperty("side", side);
        body.addProperty("type", market ? "market" : "limit");
        body.addProperty("quantity", quantity);
        if (market) {
            if (maxSlippageBps < 1 || maxSlippageBps > 3000) {
                throw new IllegalArgumentException("Invalid slippage");
            }
            body.addProperty("maxSlippageBps", maxSlippageBps);
        } else {
            body.addProperty("price", priceUnits);
        }
        return body;
    }

    public static String newClientOrderId() {
        return UUID.randomUUID().toString();
    }
}
