package ru.sink_q.ppltrades.sign;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import net.minecraft.core.BlockPos;
import ru.sink_q.ppltrades.price.PriceApi;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Лоты конкурентов ({@code /v1/listings}) и недельный график ({@code /v1/history}) для подсказки на табличке.
 * Кэш на 5 минут; запросы только из игрового потока, ответы приходят туда же.
 */
final class SignMarket {
    private static final long TTL_MS = 5 * 60 * 1000L;
    private static final long FAILED_TTL_MS = 20 * 1000L;
    private static final int MAX_ENTRIES = 64;
    private static final int MAX_LISTINGS = 2000;
    private static final int MAX_POINTS = 200;
    private static final Pattern NICK = Pattern.compile("[^A-Za-z0-9_]*([A-Za-z0-9_]{3,16})[^A-Za-z0-9_]*");

    record Listing(double unitPrice, int count, long lastSeen, String seller, String world, String dimension,
                   int x, int y, int z, int packSize) {
    }

    record Point(long t, double median, double min) {
    }

    static final class Data {
        List<Listing> listings;
        List<Point> history;
        boolean listingsFailed;
        boolean historyFailed;
        long listingsAt;
        long historyAt;
        boolean listingsLoading;
        boolean historyLoading;
    }

    private static final Map<String, Data> CACHE = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Data> eldest) {
            return size() > MAX_ENTRIES;
        }
    };
    private static int version;

    private SignMarket() {
    }

    /** Растёт, когда приходят новые данные: панель пересчитывает рекомендацию. */
    static int version() {
        return version;
    }

    static void clear() {
        CACHE.clear();
        version++;
    }

    /** Данные по ключу; при необходимости запускает загрузку. Никогда не null. */
    static Data get(String key) {
        Data e = CACHE.computeIfAbsent(key, k -> new Data());
        long now = System.currentTimeMillis();
        if (!e.listingsLoading && (e.listings == null && !e.listingsFailed
                || now - e.listingsAt > (e.listingsFailed ? FAILED_TTL_MS : TTL_MS))) {
            e.listingsLoading = true;
            PriceApi.fetchJson("/v1/listings?key=" + enc(key), json -> {
                e.listingsLoading = false;
                e.listingsAt = System.currentTimeMillis();
                List<Listing> parsed = parseListings(json);
                e.listingsFailed = parsed == null;
                if (parsed != null) {
                    e.listings = parsed;
                }
                version++;
            });
        }
        if (!e.historyLoading && (e.history == null && !e.historyFailed
                || now - e.historyAt > (e.historyFailed ? FAILED_TTL_MS : TTL_MS))) {
            e.historyLoading = true;
            PriceApi.fetchJson("/v1/history?range=week&key=" + enc(key), json -> {
                e.historyLoading = false;
                e.historyAt = System.currentTimeMillis();
                List<Point> parsed = parseHistory(json);
                e.historyFailed = parsed == null;
                if (parsed != null) {
                    e.history = parsed;
                }
                version++;
            });
        }
        return e;
    }

    static List<PriceAdvisor.Lot> lots(Data e, BlockPos barrel, String world, String dimension) {
        if (e.listings == null) {
            return List.of();
        }
        long now = System.currentTimeMillis() / 1000;
        List<PriceAdvisor.Lot> out = new ArrayList<>(e.listings.size());
        for (Listing l : e.listings) {
            boolean same = barrel != null && world != null && world.equals(l.world()) && dimension.equals(l.dimension())
                    && barrel.getX() == l.x() && barrel.getY() == l.y() && barrel.getZ() == l.z();
            out.add(new PriceAdvisor.Lot(l.unitPrice(), l.count(), Math.max(0, now - l.lastSeen()), l.seller(), same,
                    l.packSize()));
        }
        return out;
    }

    /** Лоты для оценки покупки: с координатами, чтобы показать, где дешевле. */
    static List<DealMath.Lot> dealLots(Data e) {
        if (e.listings == null) {
            return List.of();
        }
        long now = System.currentTimeMillis() / 1000;
        List<DealMath.Lot> out = new ArrayList<>(e.listings.size());
        for (Listing l : e.listings) {
            out.add(new DealMath.Lot(l.unitPrice(), l.count(), l.packSize(), l.seller(), Math.max(0, now - l.lastSeen()),
                    l.x(), l.y(), l.z()));
        }
        return out;
    }

    private static List<Listing> parseListings(JsonObject json) {
        if (json == null || !(json.get("listings") instanceof JsonArray arr) || arr.size() > MAX_LISTINGS) {
            return null;
        }
        List<Listing> out = new ArrayList<>(arr.size());
        long now = System.currentTimeMillis() / 1000;
        for (JsonElement el : arr) {
            if (!(el instanceof JsonObject l)) {
                continue;
            }
            try {
                double price = number(l, "price", 1e-6, 900_000);
                int count = (int) number(l, "count", 1, 100_000);
                long lastSeen = (long) number(l, "lastSeen", now - 8 * 86_400, now + 86_400);
                int x = (int) number(l, "x", -30_000_000, 30_000_000);
                int y = (int) number(l, "y", -2048, 2048);
                int z = (int) number(l, "z", -30_000_000, 30_000_000);
                int packSize = l.get("packSize") instanceof JsonPrimitive ps && ps.isNumber()
                        && ps.getAsDouble() >= 1 && ps.getAsDouble() <= 100_000 ? ps.getAsInt() : 0;
                out.add(new Listing(price, count, lastSeen, seller(l), string(l, "world"), string(l, "dimension"),
                        x, y, z, packSize));
            } catch (IllegalArgumentException ignored) {
                // пропускаем битый лот, остальные остаются
            }
        }
        return out;
    }

    private static String string(JsonObject object, String field) {
        return object.get(field) instanceof JsonPrimitive p && p.isString() ? p.getAsString() : "";
    }

    /** Продавец — последняя строка таблички, похожая на ник. */
    private static String seller(JsonObject l) {
        if (!(l.get("signs") instanceof JsonArray signs) || signs.isEmpty()) {
            return null;
        }
        int index = l.get("signIndex") instanceof JsonPrimitive p && p.isNumber() ? p.getAsInt() : 0;
        if (index < 0 || index >= signs.size() || !(signs.get(index) instanceof JsonArray lines)) {
            return null;
        }
        for (int i = Math.min(lines.size(), 4) - 1; i >= 0; i--) {
            if (lines.get(i) instanceof JsonPrimitive s && s.isString()) {
                var m = NICK.matcher(s.getAsString().strip());
                if (m.matches()) {
                    return m.group(1);
                }
            }
        }
        return null;
    }

    private static List<Point> parseHistory(JsonObject json) {
        if (json == null || !(json.get("points") instanceof JsonArray arr) || arr.size() > MAX_POINTS) {
            return null;
        }
        List<Point> out = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            if (!(el instanceof JsonObject p)) {
                continue;
            }
            try {
                out.add(new Point((long) number(p, "t", 1, 4_102_444_800L), number(p, "median", 1e-6, 900_000),
                        number(p, "min", 1e-6, 900_000)));
            } catch (IllegalArgumentException ignored) {
                // битая точка
            }
        }
        out.sort((a, b) -> Long.compare(a.t(), b.t()));
        return out;
    }

    private static double number(JsonObject o, String name, double min, double max) {
        if (!(o.get(name) instanceof JsonPrimitive p) || !p.isNumber()) {
            throw new IllegalArgumentException(name);
        }
        double v = p.getAsDouble();
        if (!Double.isFinite(v) || v < min || v > max) {
            throw new IllegalArgumentException(name);
        }
        return v;
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8);
    }
}
