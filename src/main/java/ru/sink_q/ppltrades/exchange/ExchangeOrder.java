package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonObject;

/** Ticket validation and payload construction, independent of Minecraft and of the real market. */
public final class ExchangeOrder {
    public record Ticket(JsonObject body, long margin, Long liquidation, String error) {
        public boolean valid() {
            return error == null;
        }
    }

    private ExchangeOrder() {}

    public static Ticket ticket(boolean advanced, String side, String quantity, int leverage,
                                boolean limitOrder, String limit, String stop, String target,
                                long mark, long balance) {
        Integer qty = number(quantity, 1000);
        if (qty == null) {
            return invalid("quantity");
        }
        if (!"long".equals(side) && !"short".equals(side)) {
            return invalid("side");
        }
        // Simple mode never inherits hidden limits or brackets. Its leverage is visible.
        int lev = leverage;
        if (lev != 1 && lev != 2 && lev != 3 && lev != 5) {
            return invalid("leverage");
        }
        Integer limitPrice = advanced && limitOrder ? number(limit, 1_000_000) : null;
        Integer stopLoss = advanced && !stop.isBlank() ? number(stop, 1_000_000) : null;
        Integer takeProfit = advanced && !target.isBlank() ? number(target, 1_000_000) : null;
        if (advanced && (limitOrder && limitPrice == null
                || !stop.isBlank() && stopLoss == null || !target.isBlank() && takeProfit == null)) {
            return invalid("price");
        }
        boolean isLong = "long".equals(side);
        long entry = limitPrice != null && (isLong ? limitPrice < mark : limitPrice > mark) ? limitPrice : mark;
        if (stopLoss != null && (isLong ? stopLoss >= entry : stopLoss <= entry)
                || takeProfit != null && (isLong ? takeProfit <= entry : takeProfit >= entry)) {
            return invalid("stops");
        }
        long margin = (qty * entry + lev - 1) / lev;
        long distance = (margin + qty - 1) / qty;
        long threshold = isLong ? entry - distance : entry + distance;
        Long liquidation = threshold >= 1 && threshold <= 1_000_000 ? threshold : null;
        if (margin > balance) {
            return new Ticket(null, margin, liquidation, "balance");
        }
        JsonObject body = new JsonObject();
        body.addProperty("action", "open");
        body.addProperty("side", side);
        body.addProperty("quantity", qty);
        body.addProperty("leverage", lev);
        if (limitPrice != null) {
            body.addProperty("limitPrice", limitPrice);
        }
        if (stopLoss != null) {
            body.addProperty("stopLoss", stopLoss);
        }
        if (takeProfit != null) {
            body.addProperty("takeProfit", takeProfit);
        }
        return new Ticket(body, margin, liquidation, null);
    }

    public static Integer number(String text, int max) {
        if (text == null || !text.matches("[0-9]{1,7}")) {
            return null;
        }
        int value = Integer.parseInt(text);
        return value >= 1 && value <= max ? value : null;
    }

    private static Ticket invalid(String reason) {
        return new Ticket(null, 0, null, reason);
    }
}
