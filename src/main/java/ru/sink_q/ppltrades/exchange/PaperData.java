package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Immutable, validated response data for the local paper exchange. */
public final class PaperData {
    private static final long MAX_PRICE = 1_000_000;
    private static final long MAX_LIQUIDATION_PRICE = 2_000_000;
    private static final long MAX_MARKET_QUANTITY = 1_000_000_000;
    private static final int MAX_JSON_DEPTH = 8;
    private static final int MAX_JSON_NODES = 4096;
    private static final int MAX_STRING_LENGTH = 1024;
    private static final int MAX_NUMBER_LENGTH = 64;
    private static final Pattern EVENT_KIND = Pattern.compile("[a-z][a-z0-9_]{0,31}");

    private PaperData() {
    }

    public record Snapshot(long mark, long balance, long equity, List<Long> prices, Position position,
                           List<Order> orders, List<Event> events, List<Candle> candles, Depth depth,
                           List<Trade> tape) {
        public Snapshot {
            prices = List.copyOf(prices);
            orders = List.copyOf(orders);
            events = List.copyOf(events);
            candles = List.copyOf(candles);
            tape = List.copyOf(tape);
        }

        /** Keep the original constructor available to existing callers. */
        public Snapshot(long mark, long balance, long equity, List<Long> prices, Position position,
                        List<Order> orders, List<Event> events) {
            this(mark, balance, equity, prices, position, orders, events, legacyCandles(prices), emptyDepth(),
                    List.of());
        }
    }

    public record Candle(long open, long high, long low, long close, long volume) {
    }

    public record Depth(List<Level> bids, List<Level> asks) {
        public Depth {
            bids = List.copyOf(bids);
            asks = List.copyOf(asks);
        }
    }

    public record Level(long price, long quantity) {
    }

    public record Trade(long price, long quantity, String side) {
    }

    public record Position(String side, int quantity, int leverage, long entry, long margin, long pnl,
                           Long liquidation, Long stopLoss, Long takeProfit) {
    }

    public record Order(long id, String side, int quantity, int leverage, long limitPrice, long margin,
                        Long stopLoss, Long takeProfit) {
    }

    public record Event(String kind, String side, int quantity, long price, long pnl) {
    }

    /**
     * Parse a complete paper snapshot. Invalid, ambiguous, or out-of-range JSON is rejected as a whole.
     */
    public static Snapshot parse(String json) {
        if (json == null || json.isEmpty() || json.length() > 64 * 1024) {
            throw new IllegalArgumentException("Invalid paper snapshot");
        }
        try (JsonReader reader = new JsonReader(new StringReader(json))) {
            reader.setStrictness(Strictness.STRICT);
            JsonElement root = readValue(reader, 0, new int[]{0});
            if (reader.peek() != JsonToken.END_DOCUMENT || !(root instanceof JsonObject object)) {
                throw new IllegalArgumentException("Invalid paper snapshot");
            }
            return snapshot(object);
        } catch (IOException | RuntimeException e) {
            if (e instanceof IllegalArgumentException invalid) {
                throw invalid;
            }
            throw new IllegalArgumentException("Invalid paper snapshot");
        }
    }

    private static JsonElement readValue(JsonReader reader, int depth, int[] nodes) throws IOException {
        if (depth > MAX_JSON_DEPTH || ++nodes[0] > MAX_JSON_NODES) {
            throw new IllegalArgumentException("JSON complexity limit");
        }
        return switch (reader.peek()) {
            case BEGIN_OBJECT -> {
                JsonObject object = new JsonObject();
                Set<String> names = new HashSet<>();
                reader.beginObject();
                while (reader.hasNext()) {
                    String name = reader.nextName();
                    if (name.length() > MAX_STRING_LENGTH || !names.add(name)) {
                        throw new IllegalArgumentException("Invalid JSON object");
                    }
                    object.add(name, readValue(reader, depth + 1, nodes));
                }
                reader.endObject();
                yield object;
            }
            case BEGIN_ARRAY -> {
                JsonArray array = new JsonArray();
                reader.beginArray();
                while (reader.hasNext()) {
                    array.add(readValue(reader, depth + 1, nodes));
                }
                reader.endArray();
                yield array;
            }
            case STRING -> {
                String value = reader.nextString();
                if (value.length() > MAX_STRING_LENGTH) {
                    throw new IllegalArgumentException("JSON string too long");
                }
                yield new JsonPrimitive(value);
            }
            case NUMBER -> {
                String value = reader.nextString();
                if (value.length() > MAX_NUMBER_LENGTH) {
                    throw new IllegalArgumentException("JSON number too long");
                }
                yield new JsonPrimitive(new BigDecimal(value));
            }
            case BOOLEAN -> new JsonPrimitive(reader.nextBoolean());
            case NULL -> {
                reader.nextNull();
                yield com.google.gson.JsonNull.INSTANCE;
            }
            default -> throw new IllegalArgumentException("Unexpected JSON token");
        };
    }

    private static Snapshot snapshot(JsonObject root) {
        long mark = integer(root, "mark", 1, MAX_PRICE);
        long balance = integer(root, "balance", 0, Long.MAX_VALUE);
        long equity = integer(root, "equity", 0, Long.MAX_VALUE);

        JsonArray rawPrices = array(root, "prices");
        if (rawPrices.isEmpty() || rawPrices.size() > 96) {
            throw new IllegalArgumentException("Invalid prices");
        }
        List<Long> prices = new ArrayList<>(rawPrices.size());
        for (JsonElement element : rawPrices) {
            prices.add(integer(element, 1, MAX_PRICE));
        }
        if (prices.getLast() != mark) {
            throw new IllegalArgumentException("History must end at the current mark");
        }
        List<Candle> candles = candles(root, prices, mark);
        Depth depth = depth(root);
        List<Trade> tape = tape(root);

        JsonElement rawPosition = required(root, "position");
        Position position = rawPosition.isJsonNull() ? null : position(object(rawPosition));

        JsonArray rawOrders = array(root, "orders");
        if (rawOrders.size() > 1) {
            throw new IllegalArgumentException("Invalid orders");
        }
        List<Order> orders = new ArrayList<>(rawOrders.size());
        for (JsonElement element : rawOrders) {
            orders.add(order(object(element)));
        }
        if (position != null && !orders.isEmpty()) {
            throw new IllegalArgumentException("A position and a pending order cannot coexist");
        }

        JsonArray rawEvents = array(root, "events");
        if (rawEvents.size() > 32) {
            throw new IllegalArgumentException("Invalid events");
        }
        List<Event> events = new ArrayList<>(rawEvents.size());
        for (JsonElement element : rawEvents) {
            events.add(event(object(element)));
        }
        return new Snapshot(mark, balance, equity, prices, position, orders, events, candles, depth, tape);
    }

    private static List<Candle> candles(JsonObject root, List<Long> prices, long mark) {
        if (!root.has("candles")) {
            return legacyCandles(prices);
        }
        JsonArray rawCandles = array(root, "candles");
        if (rawCandles.isEmpty() || rawCandles.size() > 96) {
            throw new IllegalArgumentException("Invalid candles");
        }
        List<Candle> result = new ArrayList<>(rawCandles.size());
        for (JsonElement element : rawCandles) {
            JsonObject value = object(element);
            long open = integer(value, "open", 1, MAX_PRICE);
            long high = integer(value, "high", 1, MAX_PRICE);
            long low = integer(value, "low", 1, MAX_PRICE);
            long close = integer(value, "close", 1, MAX_PRICE);
            long volume = integer(value, "volume", 0, MAX_MARKET_QUANTITY);
            if (low > open || low > close || open > high || close > high) {
                throw new IllegalArgumentException("Invalid candle range");
            }
            result.add(new Candle(open, high, low, close, volume));
        }
        if (result.getLast().close() != mark) {
            throw new IllegalArgumentException("Candles must end at the current mark");
        }
        return result;
    }

    private static List<Candle> legacyCandles(List<Long> prices) {
        List<Candle> result = new ArrayList<>(prices.size());
        for (long price : prices) {
            result.add(new Candle(price, price, price, price, 0));
        }
        return List.copyOf(result);
    }

    private static Depth depth(JsonObject root) {
        if (!root.has("depth")) {
            return emptyDepth();
        }
        JsonObject value = object(required(root, "depth"));
        return new Depth(levels(value, "bids"), levels(value, "asks"));
    }

    private static List<Level> levels(JsonObject depth, String field) {
        JsonArray rawLevels = array(depth, field);
        if (rawLevels.size() > 32) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        List<Level> result = new ArrayList<>(rawLevels.size());
        for (JsonElement element : rawLevels) {
            JsonObject value = object(element);
            result.add(new Level(integer(value, "price", 1, MAX_PRICE),
                    integer(value, "quantity", 1, MAX_MARKET_QUANTITY)));
        }
        return result;
    }

    private static Depth emptyDepth() {
        return new Depth(List.of(), List.of());
    }

    private static List<Trade> tape(JsonObject root) {
        if (!root.has("tape")) {
            return List.of();
        }
        JsonArray rawTrades = array(root, "tape");
        if (rawTrades.size() > 32) {
            throw new IllegalArgumentException("Invalid tape");
        }
        List<Trade> result = new ArrayList<>(rawTrades.size());
        for (JsonElement element : rawTrades) {
            JsonObject value = object(element);
            result.add(new Trade(integer(value, "price", 1, MAX_PRICE),
                    integer(value, "quantity", 1, MAX_MARKET_QUANTITY), tradeSide(value, "side")));
        }
        return result;
    }

    private static Position position(JsonObject value) {
        return new Position(
                side(value, "side"),
                (int) integer(value, "quantity", 1, 1000),
                (int) leverage(value, "leverage"),
                integer(value, "entry", 1, MAX_PRICE),
                integer(value, "margin", 0, Long.MAX_VALUE),
                integer(value, "pnl", Long.MIN_VALUE, Long.MAX_VALUE),
                nullableInteger(value, "liquidation", 1, MAX_LIQUIDATION_PRICE),
                nullableInteger(value, "stopLoss", 1, MAX_PRICE),
                nullableInteger(value, "takeProfit", 1, MAX_PRICE));
    }

    private static Order order(JsonObject value) {
        return new Order(
                integer(value, "id", 1, Long.MAX_VALUE),
                side(value, "side"),
                (int) integer(value, "quantity", 1, 1000),
                (int) leverage(value, "leverage"),
                integer(value, "limitPrice", 1, MAX_PRICE),
                integer(value, "margin", 0, Long.MAX_VALUE),
                nullableInteger(value, "stopLoss", 1, MAX_PRICE),
                nullableInteger(value, "takeProfit", 1, MAX_PRICE));
    }

    private static Event event(JsonObject value) {
        String kind = string(value, "kind", 32);
        if (!EVENT_KIND.matcher(kind).matches()) {
            throw new IllegalArgumentException("Invalid event kind");
        }
        return new Event(
                kind,
                side(value, "side"),
                (int) integer(value, "quantity", 1, 1000),
                integer(value, "price", 1, MAX_PRICE),
                integer(value, "pnl", Long.MIN_VALUE, Long.MAX_VALUE));
    }

    private static long leverage(JsonObject value, String field) {
        long leverage = integer(value, field, 1, 5);
        if (leverage != 1 && leverage != 2 && leverage != 3 && leverage != 5) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return leverage;
    }

    private static String side(JsonObject value, String field) {
        String side = string(value, field, 5);
        if (!side.equals("long") && !side.equals("short")) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return side;
    }

    private static String tradeSide(JsonObject value, String field) {
        String side = string(value, field, 4);
        if (!side.equals("buy") && !side.equals("sell")) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return side;
    }

    private static String string(JsonObject value, String field, int maxLength) {
        JsonElement element = required(value, field);
        if (!(element instanceof JsonPrimitive primitive) || !primitive.isString()) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        String result = primitive.getAsString();
        if (result.isEmpty() || result.length() > maxLength) {
            throw new IllegalArgumentException("Invalid " + field);
        }
        return result;
    }

    private static long integer(JsonObject value, String field, long min, long max) {
        return integer(required(value, field), min, max);
    }

    private static Long nullableInteger(JsonObject value, String field, long min, long max) {
        JsonElement element = required(value, field);
        return element.isJsonNull() ? null : integer(element, min, max);
    }

    private static long integer(JsonElement element, long min, long max) {
        if (!(element instanceof JsonPrimitive primitive) || !primitive.isNumber()) {
            throw new IllegalArgumentException("Invalid integer");
        }
        try {
            long value = primitive.getAsBigDecimal().longValueExact();
            if (value < min || value > max) {
                throw new IllegalArgumentException("Integer out of range");
            }
            return value;
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalArgumentException("Invalid integer");
        }
    }

    private static JsonElement required(JsonObject object, String field) {
        JsonElement value = object.get(field);
        if (value == null) {
            throw new IllegalArgumentException("Missing " + field);
        }
        return value;
    }

    private static JsonObject object(JsonElement element) {
        if (element instanceof JsonObject object) {
            return object;
        }
        throw new IllegalArgumentException("JSON object required");
    }

    private static JsonArray array(JsonObject object, String field) {
        JsonElement element = required(object, field);
        if (element instanceof JsonArray array) {
            return array;
        }
        throw new IllegalArgumentException("JSON array required");
    }
}
