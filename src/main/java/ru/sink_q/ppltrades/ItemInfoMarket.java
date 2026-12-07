package ru.sink_q.ppltrades;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.util.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Supply and turnover of one key from {@code /v1/analysis}. The backend sends raw material (every estimated sale
 * and when each seller listed the key); every figure is derived here, so new ones need no backend update. Against
 * an older backend without the raw lists, sales come from its {@code soldPerDay} and turnover from the week median.
 */
final class ItemInfoMarket {
    static final long DAY = 86_400;
    /** Days the per-day figures average over. */
    static final int WINDOW_DAYS = 14;
    private static final double MAX_VALUE = 1e12;
    private static final int MAX_SALES = 10_000;
    private static final int MAX_SELLERS = 10_000;

    private ItemInfoMarket() {
    }

    /** One estimated sale: {@code items} sold at {@code price} diamonds each, {@code seller} may be {@code null}. */
    record Sale(long t, String seller, long items, double price) {
    }

    /** First and last time {@code seller} was seen listing the key with a price. */
    record Seen(String seller, long first, long last) {
    }

    /**
     * @param stock      items in all priced barrels seen during the last week
     * @param soldPerDay the backend's items sold per day, used only without raw sales
     * @param sellers    sellers whose barrels currently hold the item
     * @param sales      raw sales, or {@code null} from an older backend
     * @param activity   raw seller activity, or {@code null} from an older backend
     * @param since      first observation the raw data covers, or {@code null}
     */
    record Stats(long stock, Double soldPerDay, int sellers, List<Sale> sales, List<Seen> activity, Long since) {
        boolean raw() {
            return sales != null && activity != null;
        }
    }

    /** What the screen shows, derived at {@code now}. */
    record Figures(long stock, Double soldPerDay, Double turnoverPerDay, Double turnoverPerSellerDay, int sellers,
                   boolean exact) {
    }

    record Row(Component label, Component value) {
    }

    /** {@code null} when the response is not a usable analysis. */
    static Stats parse(JsonObject json) {
        if (json == null) {
            return null;
        }
        Double stock = Json.number(json, "stock", 0, MAX_VALUE);
        if (stock == null) {
            return null;
        }
        Double sellers = Json.number(json, "sellers", 0, 1e6);
        Double since = Json.number(json, "observedSince", 0, 1e11);
        return new Stats(stock.longValue(), Json.number(json, "soldPerDay", 0, MAX_VALUE),
                sellers == null ? 0 : sellers.intValue(), sales(json.get("sales")),
                activity(json.get("sellerActivity")), since == null ? null : since.longValue());
    }

    private static List<Sale> sales(JsonElement element) {
        if (element == null || !element.isJsonArray()) {
            return null;
        }
        JsonArray array = element.getAsJsonArray();
        List<Sale> out = new ArrayList<>(Math.min(array.size(), MAX_SALES));
        for (int i = Math.max(0, array.size() - MAX_SALES); i < array.size(); i++) {
            if (!(array.get(i) instanceof JsonObject o)) {
                continue;
            }
            Double t = Json.number(o, "t", 0, 1e11);
            Double items = Json.number(o, "items", 1, MAX_VALUE);
            Double price = Json.number(o, "price", 0, MAX_VALUE);
            if (t != null && items != null && price != null) {
                out.add(new Sale(t.longValue(), Json.string(o, "seller", 16), items.longValue(), price));
            }
        }
        return List.copyOf(out);
    }

    private static List<Seen> activity(JsonElement element) {
        if (element == null || !element.isJsonArray()) {
            return null;
        }
        JsonArray array = element.getAsJsonArray();
        List<Seen> out = new ArrayList<>(Math.min(array.size(), MAX_SELLERS));
        for (int i = 0; i < Math.min(array.size(), MAX_SELLERS); i++) {
            if (!(array.get(i) instanceof JsonObject o)) {
                continue;
            }
            String seller = Json.string(o, "seller", 16);
            Double first = Json.number(o, "first", 0, 1e11);
            Double last = Json.number(o, "last", 0, 1e11);
            if (seller != null && first != null && last != null && first <= last) {
                out.add(new Seen(seller, first.longValue(), last.longValue()));
            }
        }
        return List.copyOf(out);
    }

    /**
     * Averages over the last {@link #WINDOW_DAYS} days (or since the first observation, if more recent).
     * Turnover per seller splits the total between everyone who listed the key in that window.
     */
    static Figures figures(Stats stats, long now, Double medianPerItem) {
        if (!stats.raw()) {
            Double turnover = stats.soldPerDay() == null || medianPerItem == null || !(medianPerItem >= 0)
                    ? null : stats.soldPerDay() * medianPerItem;
            return new Figures(stats.stock(), stats.soldPerDay(), turnover,
                    turnover == null || stats.sellers() <= 0 ? null : turnover / stats.sellers(), stats.sellers(), false);
        }
        long start = now - WINDOW_DAYS * DAY;
        double days = stats.since() == null ? WINDOW_DAYS
                : Math.clamp((now - stats.since()) / (double) DAY, 1.0, WINDOW_DAYS);
        long items = 0;
        double turnover = 0;
        java.util.Set<String> sellers = new java.util.HashSet<>();
        for (Sale sale : stats.sales()) {
            if (sale.t() >= start && sale.t() <= now) {
                items += sale.items();
                turnover += sale.items() * sale.price();
                if (sale.seller() != null) {
                    sellers.add(sale.seller());
                }
            }
        }
        for (Seen seen : stats.activity()) {
            if (seen.last() >= start && seen.first() <= now) {
                sellers.add(seen.seller());
            }
        }
        Double perDay = turnover > 0 ? turnover / days : null;
        return new Figures(stats.stock(), items > 0 ? items / days : null, perDay,
                perDay == null || sellers.isEmpty() ? null : perDay / sellers.size(), sellers.size(), true);
    }

    static List<Row> rows(Figures f, PriceCurrency currency) {
        return List.of(
                new Row(label("stock"), pieces(Component.literal(group(f.stock())))),
                new Row(label("sold"), f.soldPerDay() == null ? dash() : pieces(Component.literal(count(f.soldPerDay())))),
                new Row(label("turnover"), money(f.turnoverPerDay(), currency)),
                new Row(label("turnover_seller"), money(f.turnoverPerSellerDay(), currency)));
    }

    static Component tooltip(Figures f) {
        return Component.translatable(f.exact() ? "ppltrades.info.market.tooltip"
                : "ppltrades.info.market.tooltip.estimate", f.sellers());
    }

    /** "0.4", "3.5", "12", "1 250": a fraction only where it still matters. */
    static String count(double value) {
        if (value < 10) {
            String text = String.format(Locale.ROOT, "%.1f", value);
            return text.endsWith(".0") ? text.substring(0, text.length() - 2) : text;
        }
        return group(Math.round(value));
    }

    static String group(long value) {
        return String.format(Locale.ROOT, "%,d", value).replace(',', ' ');
    }

    private static Component money(Double diamonds, PriceCurrency currency) {
        return diamonds == null ? dash() : PriceDisplay.withUnit(diamonds, currency);
    }

    private static Component pieces(Component amount) {
        return Component.translatable("ppltrades.info.market.pieces", amount);
    }

    private static Component dash() {
        return Component.literal("—");
    }

    private static Component label(String key) {
        return Component.translatable("ppltrades.info.market." + key);
    }
}
