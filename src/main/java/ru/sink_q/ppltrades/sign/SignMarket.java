package ru.sink_q.ppltrades.sign;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import ru.sink_q.ppltrades.price.ListingJson;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.util.Json;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Лоты конкурентов ({@code /v1/listings}) и недельный график ({@code /v1/history}) для подсказки на табличке.
 * Кэш на 5 минут; запросы только из игрового потока, ответы приходят туда же.
 */
final class SignMarket {
    private static final long TTL_MS = 5 * 60 * 1000L;
    private static final long FAILED_TTL_MS = 20 * 1000L;
    private static final int MAX_ENTRIES = 64;
    private static final int MAX_LISTINGS = 600;
    private static final int MAX_POINTS = 200;

    record Listing(double unitPrice, int count, long lastSeen, String seller, String world, String dimension,
                   int x, int y, int z, int packSize) {
    }

    record Point(long t, double median, double min) {
    }

    static final class Data {
        List<Listing> listings;
        List<Point> history;
        boolean listingsFailed;
        boolean listingsComplete;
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
            PriceApi.fetchListings(key, MAX_LISTINGS, json -> {
                e.listingsLoading = false;
                e.listingsAt = System.currentTimeMillis();
                List<Listing> parsed = parseListings(json);
                e.listingsFailed = parsed == null;
                if (parsed != null) {
                    e.listings = parsed;
                    e.listingsComplete = PriceApi.listingsComplete(json);
                }
                version++;
            });
        }
        if (!e.historyLoading && (e.history == null && !e.historyFailed
                || now - e.historyAt > (e.historyFailed ? FAILED_TTL_MS : TTL_MS))) {
            e.historyLoading = true;
            PriceApi.fetchJson(PriceApi.historyPath("week", key), json -> {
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
                    l.x(), l.y(), l.z(), l.world(), l.dimension()));
        }
        return out;
    }

    static List<Listing> parseListings(JsonObject json) {
        JsonArray arr = Json.array(json, "listings");
        if (arr == null || arr.size() > MAX_LISTINGS) {
            return null;
        }
        List<Listing> out = new ArrayList<>(arr.size());
        long now = System.currentTimeMillis() / 1000;
        for (JsonElement el : arr) {
            if (!(el instanceof JsonObject l) || ListingJson.isRental(l)) {
                continue;
            }
            try {
                ListingJson.Core c = ListingJson.core(l, now);
                out.add(new Listing(c.price(), c.count(), c.lastSeen(), ListingJson.seller(ListingJson.sign(l)),
                        c.world(), c.dimension(), c.x(), c.y(), c.z(), c.packSize()));
            } catch (IllegalArgumentException ignored) {
                // пропускаем битый лот, остальные остаются
            }
        }
        return out;
    }

    private static List<Point> parseHistory(JsonObject json) {
        JsonArray arr = Json.array(json, "points");
        if (arr == null || arr.size() > MAX_POINTS) {
            return null;
        }
        List<Point> out = new ArrayList<>(arr.size());
        for (JsonElement el : arr) {
            if (!(el instanceof JsonObject p)) {
                continue;
            }
            try {
                out.add(new Point(Json.requireInteger(p, "t", 1, 4_102_444_800L), ListingJson.price(p, "median"),
                        ListingJson.price(p, "min")));
            } catch (IllegalArgumentException ignored) {
                // битая точка
            }
        }
        out.sort((a, b) -> Long.compare(a.t(), b.t()));
        return out;
    }
}
