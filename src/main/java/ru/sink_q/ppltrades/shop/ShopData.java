package ru.sink_q.ppltrades.shop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Ответы {@code /v1/shop} и {@code /v1/shop/events}: бочки игрока, продажи и уведомления.
 * Разбор терпит отсутствующие поля: неизвестная бочка или событие пропускается, а не роняет экран.
 */
public final class ShopData {
    private ShopData() {
    }

    /** @param sales число покупок, @param buyers разных покупателей (из тех, чей мод видел покупку) */
    public record Totals(int quantity, double revenue, int sales, int buyers, int anonymousSales) {
        static final Totals ZERO = new Totals(0, 0, 0, 0, 0);
    }

    public record Sales(Totals day, Totals week, Totals month) {
        static final Sales ZERO = new Sales(Totals.ZERO, Totals.ZERO, Totals.ZERO);
    }

    public record Slot(int slot, String item, int count) {
    }

    public record Cheapest(double price, int x, int y, int z, Integer count, Long lastSeen) {
    }

    /**
     * Текущие предложения того же товара у других продавцов.
     * @param rank место по цене (1 — самая низкая), null без цены на табличке
     * @param undercutSince с какого времени кто-то дешевле (null — никто)
     */
    public record Competition(int offers, int cheaper, Integer rank, Double median, Cheapest cheapest,
                              Long undercutSince) {
        static final Competition NONE = new Competition(0, 0, null, null, null, null);
    }

    public record Barrel(String world, String dimension, int x, int y, int z, String item, String variant,
                         int count, int maxStack, Integer payment, Double price, List<List<String>> signs,
                         List<Slot> slots, boolean soldOut, long lastSeen, long since, Sales sales,
                         Competition competition) {
    }

    /** Одна покупка за последние 30 дней; buyer — анонимный номер покупателя в этом ответе или null. */
    public record Sale(long ts, int barrel, int quantity, double revenue, boolean estimated, Integer buyer) {
    }

    public record Event(long id, long ts, Long since, String kind, String world, String dimension,
                        int x, int y, int z, String item, String variant, int quantity, Double revenue,
                        boolean estimated, Double price, Double myPrice, Integer cx, Integer cy, Integer cz) {
        public boolean isSale() {
            return "sale".equals(kind);
        }

        public boolean isSoldOut() {
            return "sold_out".equals(kind);
        }

        public boolean isUndercut() {
            return "undercut".equals(kind);
        }
    }

    public record Overview(long generatedAt, List<Barrel> barrels, Sales totals, List<Sale> history,
                           Long firstSale, int unread) {
    }

    public static Overview overview(JsonObject root) {
        List<Barrel> barrels = new ArrayList<>();
        JsonArray list = array(root, "barrels");
        if (list != null) {
            for (JsonElement element : list) {
                Barrel barrel = element.isJsonObject() ? barrel(element.getAsJsonObject()) : null;
                if (barrel != null) {
                    barrels.add(barrel);
                }
            }
        }
        List<Sale> history = new ArrayList<>();
        JsonArray sales = array(root, "history");
        if (sales != null) {
            for (JsonElement element : sales) {
                if (element.isJsonObject()) {
                    JsonObject o = element.getAsJsonObject();
                    history.add(new Sale((long) number(o, "ts", 0), (int) number(o, "barrel", -1),
                            (int) number(o, "quantity", 0), number(o, "revenue", 0), bool(o, "estimated"),
                            o.has("buyer") && !o.get("buyer").isJsonNull() ? (int) number(o, "buyer", 0) : null));
                }
            }
        }
        Long firstSale = o(root, "firstSale") ? (long) number(root, "firstSale", 0) : null;
        return new Overview((long) number(root, "generatedAt", System.currentTimeMillis() / 1000L),
                List.copyOf(barrels), sales(object(root, "totals")), List.copyOf(history), firstSale,
                (int) number(root, "unread", 0));
    }

    public static List<Event> events(JsonObject root) {
        List<Event> events = new ArrayList<>();
        JsonArray list = array(root, "events");
        if (list != null) {
            for (JsonElement element : list) {
                Event event = element.isJsonObject() ? event(element.getAsJsonObject()) : null;
                if (event != null) {
                    events.add(event);
                }
            }
        }
        return events;
    }

    private static Barrel barrel(JsonObject o) {
        String item = string(o, "item");
        String dimension = string(o, "dimension");
        if (item == null || dimension == null || !o.has("x") || !o.has("y") || !o.has("z")) {
            return null;
        }
        List<List<String>> signs = new ArrayList<>();
        JsonArray signArray = array(o, "signs");
        if (signArray != null) {
            for (JsonElement sign : signArray) {
                if (sign.isJsonArray()) {
                    List<String> lines = new ArrayList<>();
                    for (JsonElement line : sign.getAsJsonArray()) {
                        lines.add(line.isJsonPrimitive() ? line.getAsString() : "");
                    }
                    signs.add(List.copyOf(lines));
                }
            }
        }
        List<Slot> slots = null;
        JsonArray slotArray = array(o, "slots");
        if (slotArray != null) {
            slots = new ArrayList<>();
            for (JsonElement element : slotArray) {
                if (element.isJsonObject()) {
                    JsonObject s = element.getAsJsonObject();
                    String slotItem = string(s, "item");
                    int index = (int) number(s, "slot", -1);
                    int count = (int) number(s, "count", 0);
                    if (slotItem != null && index >= 0 && index < 54 && count > 0) {
                        slots.add(new Slot(index, slotItem, count));
                    }
                }
            }
            slots = List.copyOf(slots);
        }
        Integer payment = o.has("payment") && !o.get("payment").isJsonNull() ? (int) number(o, "payment", 0) : null;
        Double price = o.has("price") && !o.get("price").isJsonNull() ? number(o, "price", 0) : null;
        return new Barrel(nonNull(string(o, "world")), dimension, (int) number(o, "x", 0), (int) number(o, "y", 0),
                (int) number(o, "z", 0), item, nonNull(string(o, "variant")), (int) number(o, "count", 0),
                (int) number(o, "maxStack", 64), payment, price, List.copyOf(signs), slots,
                bool(o, "soldOut"), (long) number(o, "lastSeen", 0), (long) number(o, "since", 0),
                sales(object(o, "sales")), competition(object(o, "competition")));
    }

    private static Competition competition(JsonObject o) {
        if (o == null) {
            return Competition.NONE;
        }
        Cheapest cheapest = null;
        JsonObject c = object(o, "cheapest");
        if (c != null && o(c, "price")) {
            cheapest = new Cheapest(number(c, "price", 0), (int) number(c, "x", 0), (int) number(c, "y", 0),
                    (int) number(c, "z", 0), o(c, "count") ? (int) number(c, "count", 0) : null,
                    o(c, "lastSeen") ? (long) number(c, "lastSeen", 0) : null);
        }
        return new Competition((int) number(o, "offers", 0), (int) number(o, "cheaper", 0),
                o(o, "rank") ? (int) number(o, "rank", 0) : null, o(o, "median") ? number(o, "median", 0) : null,
                cheapest, o(o, "undercutSince") ? (long) number(o, "undercutSince", 0) : null);
    }

    /** Поле есть и это число. */
    private static boolean o(JsonObject o, String field) {
        JsonElement e = o.get(field);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber();
    }

    private static Event event(JsonObject o) {
        String kind = string(o, "kind");
        String item = string(o, "item");
        if (kind == null || item == null || !o.has("id")) {
            return null;
        }
        Long since = o.has("since") && !o.get("since").isJsonNull() ? (long) number(o, "since", 0) : null;
        Double revenue = o.has("revenue") && !o.get("revenue").isJsonNull() ? number(o, "revenue", 0) : null;
        JsonObject c = object(o, "competitor");
        return new Event((long) number(o, "id", 0), (long) number(o, "ts", 0), since, kind,
                nonNull(string(o, "world")), nonNull(string(o, "dimension")), (int) number(o, "x", 0),
                (int) number(o, "y", 0), (int) number(o, "z", 0), item, nonNull(string(o, "variant")),
                (int) number(o, "quantity", 0), revenue, bool(o, "estimated"),
                o(o, "price") ? number(o, "price", 0) : null, o(o, "myPrice") ? number(o, "myPrice", 0) : null,
                c != null && o(c, "x") ? (int) number(c, "x", 0) : null,
                c != null && o(c, "y") ? (int) number(c, "y", 0) : null,
                c != null && o(c, "z") ? (int) number(c, "z", 0) : null);
    }

    private static Sales sales(JsonObject o) {
        if (o == null) {
            return Sales.ZERO;
        }
        return new Sales(totals(object(o, "day")), totals(object(o, "week")), totals(object(o, "month")));
    }

    private static Totals totals(JsonObject o) {
        return o == null ? Totals.ZERO : new Totals((int) number(o, "quantity", 0), number(o, "revenue", 0),
                (int) number(o, "sales", 0), (int) number(o, "buyers", 0), (int) number(o, "anonymousSales", 0));
    }

    private static JsonArray array(JsonObject o, String field) {
        JsonElement e = o == null ? null : o.get(field);
        return e != null && e.isJsonArray() ? e.getAsJsonArray() : null;
    }

    private static JsonObject object(JsonObject o, String field) {
        JsonElement e = o == null ? null : o.get(field);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }

    private static String string(JsonObject o, String field) {
        JsonElement e = o.get(field);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    /**
     * Необязательный счётчик ({@code tracked}/{@code unread} в ответах новых серверов): null, если поля нет
     * или оно некорректно — тогда клиент считает состояние неизвестным.
     */
    public static Integer optionalCount(JsonObject o, String field) {
        JsonElement e = o == null ? null : o.get(field);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
            return null;
        }
        double value = e.getAsDouble();
        if (!Double.isFinite(value) || value < 0 || value != Math.rint(value)) {
            return null;
        }
        return (int) Math.min(value, Integer.MAX_VALUE);
    }

    private static double number(JsonObject o, String field, double fallback) {
        JsonElement e = o.get(field);
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
            return fallback;
        }
        double value = e.getAsDouble();
        return Double.isFinite(value) ? value : fallback;
    }

    private static boolean bool(JsonObject o, String field) {
        JsonElement e = o.get(field);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() && e.getAsBoolean();
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }
}
