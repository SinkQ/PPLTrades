package ru.sink_q.ppltrades.shop;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import ru.sink_q.ppltrades.util.Json;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * Ответы {@code /v1/shop} и {@code /v1/shop/events}: бочки игрока, продажи и уведомления.
 * Разбор терпит отсутствующие поля: неизвестная бочка или событие пропускается, а не роняет экран.
 */
public final class ShopData {
    // Same bounds as the shop API; configured price mirrors are not trusted inputs.
    private static final int MAX_PER_OWNER = 200;
    private static final int MAX_FRIENDS = 10;
    private static final int MAX_HISTORY = 5000;
    private static final int MAX_EVENTS = 200;
    private static final int MAX_SIGNS = 4;
    private static final int MAX_SIGN_LINES = 4;
    private static final int MAX_LINE_UTF16 = 180; // 90 server-side Unicode code points
    private static final int MAX_SLOTS = 54;
    private static final int MAX_ITEM = 80;

    private ShopData() {
    }

    /** @param sales число покупок, @param buyers разных покупателей (из тех, чей мод видел покупку) */
    public record Totals(int quantity, double revenue, int sales, int buyers, int anonymousSales) {
        static final Totals ZERO = new Totals(0, 0, 0, 0, 0);
    }

    public record Sales(Totals day, Totals week, Totals month) {
        static final Sales ZERO = new Sales(Totals.ZERO, Totals.ZERO, Totals.ZERO);
    }

    /** Товар внутри шалкера в ячейке бочки. */
    public record Content(String item, String variant, int count) {
    }

    /**
     * Ячейка бочки.
     * @param contents содержимое шалкера: null — неизвестно (старый мод, старая запись), пустой список — пустой шалкер
     * @param contentsMore сколько предметов шалкера не перечислено в {@code contents}
     */
    public record Slot(int slot, String item, int count, List<Content> contents, int contentsMore) {
        public Slot(int slot, String item, int count) {
            this(slot, item, count, null, 0);
        }

        /** Сколько всего предметов известно внутри шалкера (0 — пуст или неизвестно). */
        public int contentsTotal() {
            if (contents == null) {
                return 0;
            }
            long total = contentsMore;
            for (Content c : contents) {
                total += c.count();
            }
            return (int) Math.min(total, Integer.MAX_VALUE);
        }
    }

    /** Не больше стольких записей содержимого на ячейку: защищает экран от раздутого ответа. */
    static final int MAX_CONTENTS = 8;
    /** 27 ячеек шалкера по 99 предметов. */
    static final int MAX_CONTENT_COUNT = 27 * 99;

    public record Cheapest(double price, int x, int y, int z, Integer count, Long lastSeen) {
    }

    /**
     * Текущие предложения того же товара у других продавцов.
     * @param rank место по цене (1 — самая низкая), null без цены на табличке
     * @param undercutSince с какого времени кто-то дешевле (null — никто)
     */
    public record Competition(int offers, int cheaper, Integer rank, Double median, Cheapest cheapest,
                              Long undercutSince, boolean partial) {
        public Competition(int offers, int cheaper, Integer rank, Double median, Cheapest cheapest, Long undercutSince) {
            this(offers, cheaper, rank, median, cheapest, undercutSince, false);
        }
        static final Competition NONE = new Competition(0, 0, null, null, null, null);
    }

    public record Barrel(String world, String dimension, int x, int y, int z, String item, String variant,
                         int count, int maxStack, Integer payment, Double price, List<List<String>> signs,
                         List<Slot> slots, boolean soldOut, long lastSeen, long since, Sales sales,
                         Competition competition, String owner) {
        /** owner — ник связанного аккаунта («/ppltrades friend»), чья это бочка; null — своя. */
    }

    /** Одна покупка за последние 30 дней; buyer — анонимный номер покупателя в этом ответе или null. */
    public record Sale(long ts, int barrel, int quantity, double revenue, boolean estimated, Integer buyer) {
    }

    public record Underpayment(double expected, double actual, double difference) {
    }

    private static String id(String item) {
        return item.startsWith("minecraft:") ? item.substring(10) : item;
    }

    private static boolean shulker(String item) {
        return id(item).equals("shulker_box") || item.endsWith("_shulker_box");
    }

    private static boolean mapProduct(String item, String variant) {
        return id(item).equals("filled_map") || "map_art".equals(variant);
    }

    static boolean isMapArt(Barrel b) {
        if (mapProduct(b.item(), b.variant())) return true;
        if (!shulker(b.item()) || b.slots() == null) return false;
        boolean maps = false;
        for (Slot slot : b.slots()) {
            if (!shulker(slot.item())) continue;
            if (slot.contents() == null || slot.contentsMore() > 0) return false;
            for (Content content : slot.contents()) {
                if (mapProduct(content.item(), content.variant())) maps = true;
                else if (!id(content.item()).equals("diamond") && !id(content.item()).equals("diamond_block")) return false;
            }
        }
        return maps;
    }

    public record Event(long id, long ts, Long since, String kind, String world, String dimension,
                        int x, int y, int z, String item, String variant, int quantity, Double revenue,
                        boolean estimated, Double price, Double myPrice, Integer cx, Integer cy, Integer cz,
                        Underpayment underpayment, Integer remaining) {
        public boolean isSale() {
            return "sale".equals(kind);
        }

        public boolean isSoldOut() {
            return "sold_out".equals(kind);
        }

        public boolean isUndercut() {
            return "undercut".equals(kind);
        }

        boolean needsContents() {
            return isUndercut() && shulker(item) && !mapProduct(item, variant);
        }

        boolean visibleForCompetition(boolean includeMaps, Overview shop) {
            if (includeMaps || !isUndercut()) return true;
            if (mapProduct(item, variant)) return false;
            // Events don't carry shulker contents. Never hide an unknown product by container ID alone.
            return !needsContents() || shop == null || shop.barrels().stream().noneMatch(b ->
                    b.owner() == null && world.equals(b.world()) && dimension.equals(b.dimension())
                    && x == b.x() && y == b.y() && z == b.z() && shulker(b.item())
                    && ts >= b.since() && isMapArt(b));
        }
    }

    public record Overview(long generatedAt, List<Barrel> barrels, Sales totals, List<Sale> history,
                           Long firstSale, int unread) {
    }

    public static Overview overview(JsonObject root) {
        List<Barrel> barrels = new ArrayList<>();
        JsonArray list = Json.array(root, "barrels");
        int[] indices = new int[list == null ? 0 : Math.min(list.size(), MAX_PER_OWNER * (MAX_FRIENDS + 1))];
        var counts = new HashMap<String, Integer>();
        counts.put("", 0);
        for (int i = 0; i < indices.length; i++) {
            indices[i] = -1;
            JsonElement element = list.get(i);
            if (!element.isJsonObject()) continue;
            JsonObject raw = element.getAsJsonObject();
            String owner = raw.has("owner") ? Json.string(raw, "owner", 16) : "";
            if (owner == null || (raw.has("owner") && !owner.matches("[A-Za-z0-9_]{3,16}"))) continue;
            String key = owner.toLowerCase(java.util.Locale.ROOT);
            if (!counts.containsKey(key) && counts.size() >= MAX_FRIENDS + 1) continue;
            if (counts.getOrDefault(key, 0) >= MAX_PER_OWNER) continue;
            Barrel barrel = barrel(raw);
            if (barrel != null) {
                counts.merge(key, 1, Integer::sum);
                indices[i] = barrels.size();
                barrels.add(barrel);
            }
        }
        List<Sale> history = new ArrayList<>();
        JsonArray sales = Json.array(root, "history");
        if (sales != null) {
            for (int i = 0, end = Math.min(sales.size(), MAX_HISTORY); i < end; i++) {
                JsonElement element = sales.get(i);
                if (element.isJsonObject()) {
                    JsonObject o = element.getAsJsonObject();
                    int source = (int) Json.numberOr(o, "barrel", -1);
                    int index = source >= 0 && source < indices.length ? indices[source] : -1;
                    history.add(new Sale((long) Json.numberOr(o, "ts", 0), index,
                            (int) Json.numberOr(o, "quantity", 0), Json.numberOr(o, "revenue", 0), Json.bool(o, "estimated"),
                            Json.optInt(o, "buyer")));
                }
            }
        }
        Long firstSale = Json.optLong(root, "firstSale");
        return new Overview((long) Json.numberOr(root, "generatedAt", System.currentTimeMillis() / 1000L),
                List.copyOf(barrels), sales(Json.object(root, "totals")), List.copyOf(history), firstSale,
                (int) Json.numberOr(root, "unread", 0));
    }

    public static List<Event> events(JsonObject root) {
        List<Event> events = new ArrayList<>();
        JsonArray list = Json.array(root, "events");
        if (list != null) {
            for (int i = 0, end = Math.min(list.size(), MAX_EVENTS); i < end; i++) {
                JsonElement element = list.get(i);
                Event event = element.isJsonObject() ? event(element.getAsJsonObject()) : null;
                if (event != null) {
                    events.add(event);
                }
            }
        }
        return events;
    }

    private static Barrel barrel(JsonObject o) {
        String item = Json.string(o, "item", MAX_ITEM);
        String dimension = Json.string(o, "dimension", 64);
        String world = Json.stringOrEmpty(o, "world");
        String variant = Json.stringOrEmpty(o, "variant");
        if (item == null || dimension == null || world.length() > 16 || variant.length() > 160
                || !o.has("x") || !o.has("y") || !o.has("z")) {
            return null;
        }
        List<List<String>> signs = new ArrayList<>();
        JsonArray signArray = Json.array(o, "signs");
        if (signArray != null) {
            for (int i = 0, end = Math.min(signArray.size(), MAX_SIGNS); i < end; i++) {
                JsonElement sign = signArray.get(i);
                if (sign.isJsonArray()) {
                    List<String> lines = new ArrayList<>();
                    JsonArray text = sign.getAsJsonArray();
                    for (int j = 0, lineEnd = Math.min(text.size(), MAX_SIGN_LINES); j < lineEnd; j++) {
                        JsonElement line = text.get(j);
                        String value = line.isJsonPrimitive() && line.getAsJsonPrimitive().isString()
                                ? line.getAsString() : "";
                        lines.add(value.length() <= MAX_LINE_UTF16 ? value : "");
                    }
                    signs.add(List.copyOf(lines));
                }
            }
        }
        List<Slot> slots = null;
        JsonArray slotArray = Json.array(o, "slots");
        if (slotArray != null) {
            slots = new ArrayList<>();
            for (int i = 0, end = Math.min(slotArray.size(), MAX_SLOTS); i < end; i++) {
                JsonElement element = slotArray.get(i);
                if (element.isJsonObject()) {
                    JsonObject s = element.getAsJsonObject();
                    String slotItem = Json.string(s, "item", MAX_ITEM);
                    int index = (int) Json.numberOr(s, "slot", -1);
                    int count = (int) Json.numberOr(s, "count", 0);
                    if (slotItem != null && index >= 0 && index < MAX_SLOTS && count > 0 && count <= 99) {
                        slots.add(new Slot(index, slotItem, count, contents(s),
                                (int) Math.max(0, Math.min(Json.numberOr(s, "contentsMore", 0), MAX_CONTENT_COUNT))));
                    }
                }
            }
            slots = List.copyOf(slots);
        }
        Integer payment = Json.optInt(o, "payment");
        Double price = Json.number(o, "price");
        return new Barrel(world, dimension, (int) Json.numberOr(o, "x", 0), (int) Json.numberOr(o, "y", 0),
                (int) Json.numberOr(o, "z", 0), item, variant, (int) Json.numberOr(o, "count", 0),
                (int) Json.numberOr(o, "maxStack", 64), payment, price, List.copyOf(signs), slots,
                Json.bool(o, "soldOut"), (long) Json.numberOr(o, "lastSeen", 0), (long) Json.numberOr(o, "since", 0),
                sales(Json.object(o, "sales")), competition(Json.object(o, "competition")),
                Json.string(o, "owner", 16));
    }

    /** Содержимое шалкера ячейки: null, если поля нет (неизвестно); некорректные записи пропускаются. */
    static List<Content> contents(JsonObject slot) {
        JsonArray array = Json.array(slot, "contents");
        if (array == null) {
            return null;
        }
        List<Content> contents = new ArrayList<>();
        for (JsonElement element : array) {
            if (contents.size() >= MAX_CONTENTS) {
                break;
            }
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject c = element.getAsJsonObject();
            String item = Json.string(c, "item");
            double count = Json.numberOr(c, "count", 0);
            if (item != null && !item.isEmpty() && count >= 1) {
                contents.add(new Content(item, Json.stringOrEmpty(c, "variant"), (int) Math.min(count, MAX_CONTENT_COUNT)));
            }
        }
        return List.copyOf(contents);
    }

    private static Competition competition(JsonObject o) {
        if (o == null) {
            return Competition.NONE;
        }
        Cheapest cheapest = null;
        JsonObject c = Json.object(o, "cheapest");
        if (Json.number(c, "price") != null) {
            cheapest = new Cheapest(Json.numberOr(c, "price", 0), (int) Json.numberOr(c, "x", 0), (int) Json.numberOr(c, "y", 0),
                    (int) Json.numberOr(c, "z", 0), Json.optInt(c, "count"),
                    Json.optLong(c, "lastSeen"));
        }
        return new Competition((int) Json.numberOr(o, "offers", 0), (int) Json.numberOr(o, "cheaper", 0),
                Json.optInt(o, "rank"), Json.number(o, "median"),
                cheapest, Json.optLong(o, "undercutSince"), Json.bool(o, "partial"));
    }

    private static Event event(JsonObject o) {
        String kind = Json.string(o, "kind", 32);
        String item = Json.string(o, "item", MAX_ITEM);
        String world = Json.stringOrEmpty(o, "world");
        String dimension = Json.stringOrEmpty(o, "dimension");
        String variant = Json.stringOrEmpty(o, "variant");
        if (kind == null || item == null || world.length() > 16 || dimension.length() > 64
                || variant.length() > 160 || !o.has("id")) {
            return null;
        }
        Long since = Json.optLong(o, "since");
        Double revenue = Json.number(o, "revenue");
        boolean estimated = Json.bool(o, "estimated");
        JsonObject c = Json.object(o, "competitor");
        return new Event((long) Json.numberOr(o, "id", 0), (long) Json.numberOr(o, "ts", 0), since, kind,
                world, dimension, (int) Json.numberOr(o, "x", 0),
                (int) Json.numberOr(o, "y", 0), (int) Json.numberOr(o, "z", 0), item, variant,
                (int) Json.numberOr(o, "quantity", 0), revenue, estimated,
                Json.number(o, "price"), Json.number(o, "myPrice"),
                Json.optInt(c, "x"),
                Json.optInt(c, "y"),
                Json.optInt(c, "z"),
                "sale".equals(kind) && !estimated ? underpayment(Json.object(o, "underpayment")) : null,
                Json.optInt(o, "remaining"));
    }

    private static Underpayment underpayment(JsonObject o) {
        Double expected = Json.number(o, "expected");
        Double actual = Json.number(o, "actual");
        Double difference = Json.number(o, "difference");
        return expected != null && actual != null && difference != null
                && expected > actual && actual > 0 && difference > 0
                ? new Underpayment(expected, actual, difference) : null;
    }

    private static Sales sales(JsonObject o) {
        if (o == null) {
            return Sales.ZERO;
        }
        return new Sales(totals(Json.object(o, "day")), totals(Json.object(o, "week")), totals(Json.object(o, "month")));
    }

    private static Totals totals(JsonObject o) {
        return o == null ? Totals.ZERO : new Totals((int) Json.numberOr(o, "quantity", 0), Json.numberOr(o, "revenue", 0),
                (int) Json.numberOr(o, "sales", 0), (int) Json.numberOr(o, "buyers", 0), (int) Json.numberOr(o, "anonymousSales", 0));
    }

    /**
     * Необязательный счётчик ({@code tracked}/{@code unread} в ответах новых серверов): null, если поля нет
     * или оно некорректно — тогда клиент считает состояние неизвестным.
     */
    public static Integer optionalCount(JsonObject o, String field) {
        Long value = Json.integer(o, field, 0, Long.MAX_VALUE);
        return value == null ? null : (int) Math.min(value, Integer.MAX_VALUE);
    }
}
