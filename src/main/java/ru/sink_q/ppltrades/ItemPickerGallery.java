package ru.sink_q.ppltrades;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import ru.sink_q.ppltrades.price.ListingJson;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.util.Json;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * «Галерея» в меню поиска: лоты карт ({@code filled_map}) с превью, сгруппированные по одинаковой картинке, как на
 * сайте. Только данные и проверки, без Minecraft-классов, чтобы логику можно было проверить тестом.
 * Ответ сервера считается недоверенным: размеры превью, число лотов и картинок ограничены.
 */
final class ItemPickerGallery {
    static final int PAGE = 30;
    static final int MAX_PREVIEW_CHARS = 32_768;
    /** Сколько лотов храним за одно открытие меню: дальше «Показать ещё» не предлагается. */
    static final int MAX_LOTS = 450;
    static final int MAX_ARTS = 300;
    /** Страниц за одно открытие: даже если в лотах нет превью, лента не крутится бесконечно. */
    static final int MAX_PAGES = 30;
    static final int MAP_SIZE = 128;
    private static final int MAX_PAGE_LISTINGS = 200;
    private static final int MAX_CURSOR = 256;
    private static final int MAX_TEXT = 64;
    private static final Pattern BASE64_PNG = Pattern.compile("iVBORw0KGgo[A-Za-z0-9+/]*={0,2}");
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    record MapSet(String kind, int count) {
    }

    /** Один лот карты или набора: превью, подпись, полная цена предложения и координаты бочки. */
    record Lot(String image, String title, double price, int count, String seller,
               String world, String dimension, int x, int y, int z, MapSet mapSet) {
        Lot(String image, String title, double price, int count, String seller,
            String world, String dimension, int x, int y, int z) {
            this(image, title, price, count, seller, world, dimension, x, y, z, null);
        }

        String coords() {
            return x + " " + y + " " + z;
        }

        String identity() {
            return world + '\n' + dimension + '\n' + x + '\n' + y + '\n' + z;
        }
    }

    /** Карточка арта: одинаковые картинки складываются, цена — самого дешёвого лота. */
    record Art(String image, String title, Lot cheapest, int lots) {
        double price() {
            return cheapest.price();
        }

        MapSet mapSet() {
            return cheapest.mapSet();
        }
    }

    enum TypeFilter {
        ALL, SINGLES, SETS;

        boolean includes(Art art) {
            return switch (this) {
                case ALL -> true;
                case SINGLES -> art.mapSet() == null;
                case SETS -> art.mapSet() != null;
            };
        }
    }

    record Page(List<Lot> lots, String nextCursor) {
    }

    private ItemPickerGallery() {
    }

    static String request(String cursor) {
        String path = "/v1/listings?key=filled_map&limit=" + PAGE
                + "&includeMapPreviews=true&includeMapSets=true";
        return cursor == null ? path : path + "&cursor=" + PriceApi.query(cursor);
    }

    /** Разбирает страницу {@code /v1/listings}; null, если ответ не похож на список лотов. */
    static Page parse(JsonObject json) {
        JsonArray listings = Json.array(json, "listings");
        if (listings == null || listings.size() > MAX_PAGE_LISTINGS) {
            return null;
        }
        List<Lot> lots = new ArrayList<>(listings.size());
        for (JsonElement element : listings) {
            if (element instanceof JsonObject listing) {
                Lot lot = lot(listing);
                if (lot != null) {
                    lots.add(lot);
                }
            }
        }
        String cursor = null;
        if (json.get("nextCursor") instanceof JsonPrimitive next && (next.isString() || next.isNumber())) {
            String value = next.getAsString();
            cursor = value.isEmpty() || value.length() > MAX_CURSOR ? null : value;
        }
        return new Page(List.copyOf(lots), cursor);
    }

    private static Lot lot(JsonObject listing) {
        String image = Json.string(listing, "mapPreview");
        if (!validPreview(image)) {
            return null;
        }
        int x;
        int y;
        int z;
        double price;
        MapSet mapSet;
        try {
            price = ListingJson.price(listing, "price");
            x = ListingJson.x(listing);
            y = ListingJson.y(listing);
            z = ListingJson.z(listing);
            mapSet = mapSet(listing);
        } catch (IllegalArgumentException e) {
            return null;
        }
        Double count = Json.number(listing, "count", 1, ListingJson.MAX_COUNT);
        List<String> sign = ListingJson.sign(listing, 0); // первая табличка: её же сайт берёт для названия
        return new Lot(image, title(sign), price, count == null ? 1 : count.intValue(), ListingJson.seller(sign),
                ListingJson.world(listing), ListingJson.dimension(listing), x, y, z, mapSet);
    }

    private static MapSet mapSet(JsonObject listing) {
        if (!Json.present(listing, "mapSet")) {
            return null;
        }
        JsonObject raw = Json.object(listing, "mapSet");
        String kind = Json.string(raw, "kind");
        Long count = Json.integer(raw, "count", 1, ListingJson.MAX_COUNT);
        if (raw == null || !("bundle".equals(kind) || "shulker".equals(kind)) || count == null) {
            throw new IllegalArgumentException("mapSet");
        }
        return new MapSet(kind, count.intValue());
    }

    static boolean validPreview(String image) {
        return image != null && image.length() <= MAX_PREVIEW_CHARS && BASE64_PNG.matcher(image).matches();
    }

    /** Название — первая строка первой таблички. */
    static String title(List<String> sign) {
        if (sign.isEmpty()) {
            return null;
        }
        String title = sign.getFirst().strip();
        if (title.length() > MAX_TEXT) {
            title = title.substring(0, MAX_TEXT);
        }
        return title.isEmpty() ? null : title;
    }

    /**
     * Добавляет страницу к уже загруженным лотам без повторов (по миру и координатам бочки).
     *
     * @return сколько лотов добавлено
     */
    static int append(Map<String, Lot> lots, List<Lot> page) {
        int added = 0;
        for (Lot lot : page) {
            if (lots.size() >= MAX_LOTS) {
                break;
            }
            if (lots.putIfAbsent(lot.identity(), lot) == null) {
                added++;
            }
        }
        return added;
    }

    /** Карточки по одинаковой картинке, дешёвые первыми; не больше {@link #MAX_ARTS}. */
    static List<Art> group(Iterable<Lot> lots) {
        Map<ArtKey, Art> arts = new LinkedHashMap<>();
        for (Lot lot : lots) {
            MapSet mapSet = lot.mapSet();
            ArtKey key = new ArtKey(lot.image(), mapSet == null ? null : mapSet.kind(),
                    mapSet == null ? 0 : mapSet.count());
            Art previous = arts.get(key);
            if (previous == null) {
                if (arts.size() < MAX_ARTS) {
                    arts.put(key, new Art(lot.image(), lot.title(), lot, 1));
                }
            } else {
                Lot cheapest = lot.price() < previous.price() ? lot : previous.cheapest();
                String title = cheapest.title() != null ? cheapest.title() : previous.title();
                arts.put(key, new Art(lot.image(), title != null ? title : lot.title(), cheapest,
                        previous.lots() + 1));
            }
        }
        List<Art> sorted = new ArrayList<>(arts.values());
        sorted.sort(Comparator.comparingDouble(Art::price)
                .thenComparing(art -> art.title() == null ? "￿" : art.title().toLowerCase(Locale.ROOT)));
        return List.copyOf(sorted);
    }

    private record ArtKey(String image, String mapSetKind, int mapSetCount) {
    }

    /** Поиск по названию; слова ищутся и в другой раскладке, как в остальном меню. */
    static List<Art> filter(List<Art> arts, String query, String fallbackTitle) {
        return filter(arts, query, fallbackTitle, TypeFilter.ALL);
    }

    static List<Art> filter(List<Art> arts, String query, String fallbackTitle, TypeFilter typeFilter) {
        if (query == null || query.isBlank()) {
            return typeFilter == TypeFilter.ALL ? arts : arts.stream().filter(typeFilter::includes).toList();
        }
        List<String[]> words = Arrays.stream(query.strip().split("\\s+"))
                .map(word -> new String[]{word.toLowerCase(Locale.ROOT),
                        ItemPickerCatalog.swapLayout(word).toLowerCase(Locale.ROOT)})
                .toList();
        String fallback = fallbackTitle.toLowerCase(Locale.ROOT);
        return arts.stream().filter(art -> {
            if (!typeFilter.includes(art)) {
                return false;
            }
            String title = art.title() == null ? fallback : art.title().toLowerCase(Locale.ROOT);
            return words.stream().allMatch(word -> title.contains(word[0]) || title.contains(word[1]));
        }).toList();
    }

    /** Байты PNG из base64 превью, только если заголовок обещает картинку не больше карты; иначе null. */
    static byte[] png(String image) {
        if (!validPreview(image)) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(image);
        } catch (IllegalArgumentException e) {
            return null;
        }
        return pngHeaderOk(bytes) ? bytes : null;
    }

    /** Проверка сигнатуры и IHDR до декодирования: огромные размеры в заголовке не должны съесть память. */
    static boolean pngHeaderOk(byte[] png) {
        if (png == null || png.length < 33) {
            return false;
        }
        for (int i = 0; i < PNG_SIGNATURE.length; i++) {
            if (png[i] != PNG_SIGNATURE[i]) {
                return false;
            }
        }
        if (png[12] != 'I' || png[13] != 'H' || png[14] != 'D' || png[15] != 'R') {
            return false;
        }
        long width = readInt(png, 16);
        long height = readInt(png, 20);
        return width >= 1 && height >= 1 && width <= MAP_SIZE && height <= MAP_SIZE;
    }

    private static long readInt(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xFFL) << 24) | ((bytes[offset + 1] & 0xFFL) << 16)
                | ((bytes[offset + 2] & 0xFFL) << 8) | (bytes[offset + 3] & 0xFFL);
    }
}
