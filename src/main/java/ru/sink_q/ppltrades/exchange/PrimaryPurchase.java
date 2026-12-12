package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.math.BigDecimal;
import java.util.UUID;

/** Strict client-side tickets for fixed-price primary share purchases. */
public final class PrimaryPurchase {
    public enum SubmissionResult {
        ACCEPTED,
        AMBIGUOUS,
        REJECTED
    }

    public record Sale(long id, String symbol, long price, long quantity, long sold,
                       Long perPlayerLimit, String status, String phase, boolean enabled) {
        public long remaining() {
            return quantity - sold;
        }

        public boolean active() {
            return enabled && "open".equals(status) && "active".equals(phase) && remaining() > 0;
        }

        public boolean sameOffer(Sale other) {
            return other != null && id == other.id && price == other.price && symbol.equals(other.symbol);
        }
    }

    /** Exact integer-unit commission and total returned by the server's quote endpoint. */
    public record Quote(long quantity, long price, long fee, long total) {
    }

    /** Binds a preview to the pinned origin, account, sale, and quantity. */
    public static final class PreviewTicket {
        private final String origin;
        private final String account;
        private final Sale sale;
        private final long quantity;

        private PreviewTicket(String origin, String account, Sale sale, long quantity) {
            this.origin = origin;
            this.account = account;
            this.sale = sale;
            this.quantity = quantity;
        }

        public String origin() { return origin; }
        public String account() { return account; }
        public Sale sale() { return sale; }
        public long quantity() { return quantity; }

        public JsonObject body() {
            JsonObject body = new JsonObject();
            body.addProperty("quantity", quantity);
            return body;
        }
    }

    /** Immutable buy payload retained verbatim for a safe retry after an ambiguous response. */
    public static final class PendingTicket {
        private final String origin;
        private final String account;
        private final Sale sale;
        private final long quantity;
        private final String clientOrderId;
        private final JsonObject body;

        private PendingTicket(PreviewTicket preview, String clientOrderId) {
            this.origin = preview.origin();
            this.account = preview.account();
            this.sale = preview.sale();
            this.quantity = preview.quantity();
            this.clientOrderId = clientOrderId;
            this.body = new JsonObject();
            this.body.addProperty("quantity", quantity);
            this.body.addProperty("clientOrderId", clientOrderId);
        }

        public String origin() { return origin; }
        public String account() { return account; }
        public Sale sale() { return sale; }
        public long quantity() { return quantity; }
        public String clientOrderId() { return clientOrderId; }
        public String path() { return "/v1/exchange/offerings/" + sale.id() + "/buy"; }
        public JsonObject body() { return body.deepCopy(); }
    }

    private PrimaryPurchase() {
    }

    /** Extracts the exchange's primarySale field without inferring one from a symbol or URL. */
    public static Sale saleFromMarket(JsonObject market) {
        JsonElement element = market == null ? null : market.get("primarySale");
        if (element == null || !element.isJsonObject()) return null;
        JsonObject value = element.getAsJsonObject();
        Long id = whole(value, "id"), price = whole(value, "price");
        Long quantity = whole(value, "quantity"), sold = whole(value, "sold");
        String symbol = string(value, "symbol"), status = string(value, "status"), phase = string(value, "phase");
        Boolean enabled = bool(value, "enabled");
        Long perPlayerLimit = null;
        if (!value.has("perPlayerLimit")) return null;
        JsonElement limit = value.get("perPlayerLimit");
        if (!limit.isJsonNull()) {
            perPlayerLimit = whole(value, "perPlayerLimit");
            if (perPlayerLimit == null || perPlayerLimit < 1) return null;
        }
        if (id == null || id < 1 || id > 999_999_999_999_999L
                || price == null || price < 1 || quantity == null || quantity < 1
                || sold == null || sold < 0 || sold > quantity
                || symbol == null || !symbol.matches("[A-Z][A-Z0-9]{1,7}")
                || status == null || !("open".equals(status) || "scheduled".equals(status)
                || "closed".equals(status) || "cancelled".equals(status))
                || phase == null || !("active".equals(phase) || "sold_out".equals(phase)
                || "scheduled".equals(phase) || "completed".equals(phase) || "cancelled".equals(phase))
                || enabled == null) {
            return null;
        }
        return new Sale(id, symbol, price, quantity, sold, perPlayerLimit, status, phase, enabled);
    }

    public static PreviewTicket previewTicket(String origin, String account, Sale sale, long quantity) {
        if (origin == null || origin.isBlank() || account == null || !account.matches("[0-9a-f]{32}")
                || sale == null || !sale.active() || quantity < 1 || quantity > sale.remaining()
                || sale.perPlayerLimit() != null && quantity > sale.perPlayerLimit()) {
            throw new IllegalArgumentException("Invalid primary preview ticket");
        }
        return new PreviewTicket(origin, account, sale, quantity);
    }

    /** Rejects a missing, substituted, or arithmetically inconsistent server quote. */
    public static Quote quote(JsonObject response, PreviewTicket ticket) {
        Long quantity = whole(response, "quantity");
        Long price = whole(response, "price");
        Long fee = whole(response, "fee");
        Long total = whole(response, "total");
        if (ticket == null || quantity == null || price == null || fee == null || total == null
                || quantity != ticket.quantity() || price != ticket.sale().price() || fee < 0 || total < 1) {
            return null;
        }
        try {
            long notional = Math.multiplyExact(quantity, price);
            if (Math.addExact(notional, fee) != total) return null;
        } catch (ArithmeticException ignored) {
            return null;
        }
        return new Quote(quantity, price, fee, total);
    }

    public static PendingTicket pendingTicket(PreviewTicket preview, String clientOrderId) {
        if (preview == null || clientOrderId == null || !clientOrderId.matches("[A-Za-z0-9_-]{1,36}")) {
            throw new IllegalArgumentException("Invalid primary purchase ticket");
        }
        return new PendingTicket(preview, clientOrderId);
    }

    public static String newClientOrderId() {
        return UUID.randomUUID().toString();
    }

    public static SubmissionResult submissionResult(int status, JsonObject response, PendingTicket ticket) {
        if (status == 0 || status >= 500) return SubmissionResult.AMBIGUOUS;
        if (status != 200) return SubmissionResult.REJECTED;
        JsonObject order = object(response, "order");
        Long id = whole(order, "id"), quantity = whole(order, "quantity");
        Long filled = whole(order, "filled"), remaining = whole(order, "remaining");
        if (ticket == null || order == null || id == null || id < 1
                || !ticket.clientOrderId().equals(string(order, "clientOrderId"))
                || !ticket.sale().symbol().equals(string(order, "symbol"))
                || !"buy".equals(string(order, "side")) || !"limit".equals(string(order, "type"))
                || quantity == null || quantity != ticket.quantity()
                || filled == null || filled != ticket.quantity() || remaining == null || remaining != 0
                || !"filled".equals(string(order, "status"))) {
            return SubmissionResult.AMBIGUOUS;
        }
        return SubmissionResult.ACCEPTED;
    }

    /** Reconcile only an exact primary order identity in the authenticated account's history. */
    public static boolean historyContains(JsonObject response, PendingTicket ticket) {
        JsonElement ordersElement = response == null ? null : response.get("orders");
        if (ticket == null || ordersElement == null || !ordersElement.isJsonArray()) return false;
        JsonArray orders = ordersElement.getAsJsonArray();
        for (JsonElement element : orders) {
            if (!element.isJsonObject()) continue;
            JsonObject order = element.getAsJsonObject();
            Long quantity = whole(order, "quantity");
            if (ticket.clientOrderId().equals(string(order, "clientOrderId"))
                    && ticket.sale().symbol().equals(string(order, "symbol"))
                    && "buy".equals(string(order, "side"))
                    && quantity != null && quantity == ticket.quantity()) {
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

    private static Boolean bool(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isBoolean()
                ? element.getAsBoolean() : null;
    }

    private static Long whole(JsonObject value, String key) {
        JsonElement element = value == null ? null : value.get(key);
        try {
            return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber()
                    ? new BigDecimal(element.getAsString()).longValueExact() : null;
        } catch (RuntimeException ignored) {
            return null;
        }
    }
}
