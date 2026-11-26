package ru.sink_q.ppltrades.compat.litematica;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.price.PriceStats;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Client-side, bounded cache of reported market supply for material quotes. */
public final class MaterialMarket {
    private static final long SUCCESS_TTL_NANOS = 5 * 60 * 1_000_000_000L;
    private static final long FAILURE_TTL_NANOS = 15 * 1_000_000_000L;
    private static final long REQUEST_SPACING_NANOS = 500_000_000L;
    private static final int MAX_CACHE_ENTRIES = 4096;
    private static final int MAX_LISTINGS = 10_000;
    private static final long MAX_REPORTED_COUNT = 100_000L;
    private static final List<PriceStats.Window> PRICE_WINDOW_PRIORITY =
            List.of(PriceStats.Window.WEEK, PriceStats.Window.DAY, PriceStats.Window.HOUR);

    record Snapshot(long stock, List<PurchasePlan.Lot> lots, boolean unknownTerms) {}

    private record StockEntry(Snapshot snapshot, long storedAtNanos, long ttlNanos) {
        boolean isFresh(long now) {
            long age = now - storedAtNanos;
            return age >= 0 && age < ttlNanos;
        }
    }

    private static final LinkedHashMap<String, StockEntry> STOCK =
            new LinkedHashMap<>(32, 0.75f, false);

    private static boolean requestInFlight;
    private static long inFlightId;
    private static long nextRequestId;
    private static long cacheGeneration;
    private static long lastRequestAtNanos;
    private static boolean hasStartedRequest;

    private MaterialMarket() {
    }

    /**
     * Returns the best available recent median and cached supply for the exact API key.
     * Supply is based only on reported listings, not live shop inventories. An authoritative empty
     * listings response means zero observed supply, not proof that no unreported shop exists.
     */
    public static synchronized MaterialQuote quote(String key, long needed) {
        Snapshot s = snapshot(key);
        return new MaterialQuote(needed, priceFor(key), s == null ? null : s.stock());
    }

    static synchronized Snapshot snapshot(String key) {
        if (key != null) {
            StockEntry entry = STOCK.get(key);
            if (entry != null && entry.isFresh(System.nanoTime())) {
                // Promote live quotes explicitly; stale entries remain available to scheduling
                // tiering and repeated stale UI reads do not keep them alive in the LRU.
                STOCK.remove(key);
                STOCK.put(key, entry);
                return entry.snapshot();
            }
        }
        return null;
    }

    static synchronized boolean checked(String key) {
        StockEntry entry = STOCK.get(key);
        return entry != null && entry.isFresh(System.nanoTime());
    }

    /**
     * Starts at most one low-priority listings request for the first stale key in caller order.
     * Invoke from the active Litematica screen/tick; this method never performs network I/O itself.
     */
    public static synchronized void tick(Collection<String> orderedKeys) {
        if (orderedKeys == null || requestInFlight) {
            return;
        }

        long now = System.nanoTime();
        if (hasStartedRequest && now - lastRequestAtNanos < REQUEST_SPACING_NANOS) {
            return;
        }

        // Keep moving through large visible lists: a continuous stream of fresh keys must not
        // starve keys whose successful entries merely expired at the front of the list.
        if (startFirstStale(orderedKeys, now, 0)
                || startFirstStale(orderedKeys, now, 1)) {
            return;
        }
        startFirstStale(orderedKeys, now, 2);
    }

    private static boolean startFirstStale(Collection<String> orderedKeys, long now, int tier) {
        for (String key : orderedKeys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            StockEntry entry = STOCK.get(key);
            if (tier == 0) {
                if (entry != null) {
                    continue;
                }
            } else {
                if (entry == null || entry.isFresh(now)) {
                    continue;
                }
                boolean failed = entry.snapshot() == null;
                if ((tier == 1) != failed) {
                    continue;
                }
                STOCK.remove(key);
            }
            startRequest(key, now);
            return true;
        }
        return false;
    }

    /** Clears cached observations, e.g. after a server/API change or disconnect. */
    public static synchronized void clear() {
        STOCK.clear();
        cacheGeneration++;
    }

    private static Double priceFor(String key) {
        if (key == null) {
            return null;
        }
        Map<PriceStats.Window, PriceStats.Trend> windows = PriceApi.getPrices(key);
        if (windows == null) {
            return null;
        }
        for (PriceStats.Window window : PRICE_WINDOW_PRIORITY) {
            PriceStats.Trend trend = windows.get(window);
            PriceStats current = trend == null ? null : trend.current();
            if (current != null && Double.isFinite(current.median()) && current.median() > 0) {
                return current.median();
            }
        }
        return null;
    }

    private static void startRequest(String key, long now) {
        requestInFlight = true;
        inFlightId = ++nextRequestId;
        long requestId = inFlightId;
        long generation = cacheGeneration;
        lastRequestAtNanos = now;
        hasStartedRequest = true;

        String path = "/v1/listings?key=" + URLEncoder.encode(key, StandardCharsets.UTF_8);
        try {
            PriceApi.fetchJson(path, response -> finishRequest(key, requestId, generation, response));
        } catch (RuntimeException exception) {
            finishRequest(key, requestId, generation, null);
        }
    }

    private static synchronized void finishRequest(String key, long requestId, long generation,
                                                   JsonObject response) {
        if (!requestInFlight || inFlightId != requestId) {
            return;
        }
        requestInFlight = false;
        if (generation != cacheGeneration) {
            return;
        }

        Snapshot snapshot = parseSnapshot(response);
        long now = System.nanoTime();
        long ttl = snapshot == null ? FAILURE_TTL_NANOS : SUCCESS_TTL_NANOS;
        STOCK.put(key, new StockEntry(snapshot, now, ttl));
        while (STOCK.size() > MAX_CACHE_ENTRIES) {
            STOCK.remove(STOCK.keySet().iterator().next());
        }
    }

    /**
     * Parses stock from /v1/listings. Null denotes an invalid or failed response; an empty array is
     * a valid zero, meaning no supplies were observed in reports.
     */
    static Long parseStock(JsonObject response) {
        Snapshot snapshot = parseSnapshot(response);
        return snapshot == null ? null : snapshot.stock();
    }

    static Snapshot parseSnapshot(JsonObject response) {
        if (response == null) {
            return null;
        }
        JsonElement listingsElement = response.get("listings");
        if (listingsElement == null || !listingsElement.isJsonArray()) {
            return null;
        }
        JsonArray listings = listingsElement.getAsJsonArray();
        if (listings.size() > MAX_LISTINGS) {
            return null;
        }

        long total = 0;
        boolean unknownTerms = false;
        var lots = new ArrayList<PurchasePlan.Lot>();
        var positions = new HashSet<Position>();
        for (JsonElement listingElement : listings) {
            if (!listingElement.isJsonObject()) {
                return null;
            }
            try {
                JsonObject listing = listingElement.getAsJsonObject();
                int count = integer(listing, "count", 1, (int) MAX_REPORTED_COUNT);
                total += count;
                PurchasePlan.Lot lot = readLot(listing, count);
                if (lot == null) {
                    unknownTerms = true;
                    continue;
                }
                Position position = new Position(lot.world(), lot.dimension(), lot.x(), lot.y(), lot.z());
                if (positions.add(position)) {
                    lots.add(lot);
                }
            } catch (IllegalArgumentException ex) {
                return null;
            }
        }
        return new Snapshot(total, List.copyOf(lots), unknownTerms);
    }

    private record Position(String world, String dimension, int x, int y, int z) {}

    private static PurchasePlan.Lot readLot(JsonObject listing, int count) {
        try {
            int packSize = integer(listing, "packSize", 1, 100_000 * 54 * 99);
            int packPrice = integer(listing, "packPrice", 1, 900_000);
            double unit = (double) packPrice / packSize;
            if (!(listing.get("price") instanceof JsonPrimitive price) || !price.isNumber()
                    || !Double.isFinite(price.getAsDouble()) || Math.abs(price.getAsDouble() / unit - 1) > 1e-8) {
                return null;
            }
            var world = string(listing, "world");
            if (!world.matches("[0-9a-f]{1,16}")) {
                world = "";
            }
            var dimension = string(listing, "dimension");
            if (!dimension.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
                dimension = "";
            }
            int x = integer(listing, "x", -30_000_000, 30_000_000);
            int y = integer(listing, "y", -2048, 2048);
            int z = integer(listing, "z", -30_000_000, 30_000_000);
            return new PurchasePlan.Lot(world, dimension, x, y, z, count, packSize, packPrice, readSign(listing));
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    private static List<String> readSign(JsonObject listing) {
        try {
            int index = integer(listing, "signIndex", 0, 3);
            JsonElement signs = listing.get("signs");
            if (signs == null || !signs.isJsonArray() || signs.getAsJsonArray().size() <= index) {
                return List.of();
            }
            JsonElement sign = signs.getAsJsonArray().get(index);
            if (!sign.isJsonArray() || sign.getAsJsonArray().size() > 4) {
                return List.of();
            }
            var lines = new ArrayList<String>(4);
            for (JsonElement line : sign.getAsJsonArray()) {
                if (!(line instanceof JsonPrimitive text) || !text.isString() || text.getAsString().length() > 90) {
                    return List.of();
                }
                lines.add(text.getAsString());
            }
            while (lines.size() < 4) {
                lines.add("");
            }
            return lines.stream().allMatch(String::isBlank) ? List.of() : List.copyOf(lines);
        } catch (IllegalArgumentException ex) {
            return List.of();
        }
    }

    private static String string(JsonObject listing, String key) {
        return listing.get(key) instanceof JsonPrimitive text && text.isString() && text.getAsString().length() <= 128
                ? text.getAsString() : "";
    }

    private static int integer(JsonObject listing, String key, int min, int max) {
        if (!(listing.get(key) instanceof JsonPrimitive num) || !num.isNumber()) {
            throw new IllegalArgumentException(key);
        }
        double value = num.getAsDouble();
        if (!Double.isFinite(value) || value < min || value > max || value != Math.rint(value)) {
            throw new IllegalArgumentException(key);
        }
        return (int) value;
    }
}
