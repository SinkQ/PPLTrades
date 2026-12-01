package ru.sink_q.ppltrades;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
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
    private static final Pattern NICK = Pattern.compile("[^A-Za-z0-9_]*([A-Za-z0-9_]{3,16})[^A-Za-z0-9_]*");
    private static final byte[] PNG_SIGNATURE = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'};

    /** Один лот: картинка карты (base64 PNG), подпись и цена за штуку в алмазах. */
    record Lot(String image, String title, double price, int count, String seller,
               String world, String dimension, int x, int y, int z) {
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
    }

    record Page(List<Lot> lots, String nextCursor) {
    }

    private ItemPickerGallery() {
    }

    static String request(String cursor) {
        String path = "/v1/listings?key=filled_map&limit=" + PAGE + "&includeMapPreviews=true";
        return cursor == null ? path : path + "&cursor=" + URLEncoder.encode(cursor, StandardCharsets.UTF_8);
    }

    /** Разбирает страницу {@code /v1/listings}; null, если ответ не похож на список лотов. */
    static Page parse(JsonObject json) {
        if (json == null || !(json.get("listings") instanceof JsonArray listings)
                || listings.size() > MAX_PAGE_LISTINGS) {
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
        String image = listing.get("mapPreview") instanceof JsonPrimitive p && p.isString() ? p.getAsString() : null;
        if (!validPreview(image)) {
            return null;
        }
        Double price = number(listing, "price", 1e-6, 900_000);
        Double x = number(listing, "x", -30_000_000, 30_000_000);
        Double y = number(listing, "y", -2048, 2048);
        Double z = number(listing, "z", -30_000_000, 30_000_000);
        if (price == null || x == null || y == null || z == null) {
            return null;
        }
        Double count = number(listing, "count", 1, 100_000);
        JsonArray sign = sign(listing);
        return new Lot(image, title(sign), price, count == null ? 1 : count.intValue(), seller(sign),
                text(listing, "world"), text(listing, "dimension"), x.intValue(), y.intValue(), z.intValue());
    }

    static boolean validPreview(String image) {
        return image != null && image.length() <= MAX_PREVIEW_CHARS && BASE64_PNG.matcher(image).matches();
    }

    /** Первая табличка лота (её же сайт берёт для названия). */
    private static JsonArray sign(JsonObject listing) {
        return listing.get("signs") instanceof JsonArray signs && !signs.isEmpty()
                && signs.get(0) instanceof JsonArray lines ? lines : null;
    }

    /** Название — первая строка первой таблички. */
    static String title(JsonArray sign) {
        if (sign == null || sign.isEmpty() || !(sign.get(0) instanceof JsonPrimitive line) || !line.isString()) {
            return null;
        }
        String title = line.getAsString().strip();
        if (title.length() > MAX_TEXT) {
            title = title.substring(0, MAX_TEXT);
        }
        return title.isEmpty() ? null : title;
    }

    /** Продавец — последняя строка таблички, похожая на ник. */
    static String seller(JsonArray sign) {
        if (sign == null) {
            return null;
        }
        for (int i = Math.min(sign.size(), 4) - 1; i >= 0; i--) {
            if (sign.get(i) instanceof JsonPrimitive line && line.isString()) {
                String nick = nick(line.getAsString());
                if (nick != null) {
                    return nick;
                }
            }
        }
        return null;
    }

    static String nick(String line) {
        if (line == null || line.length() > MAX_TEXT) {
            return null;
        }
        var matcher = NICK.matcher(line.strip());
        // «100 алм» — цена, а не ник: ник без единой буквы или «_» не принимаем.
        return matcher.matches() && matcher.group(1).chars().anyMatch(c -> !Character.isDigit(c))
                ? matcher.group(1) : null;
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
        Map<String, Art> arts = new LinkedHashMap<>();
        for (Lot lot : lots) {
            Art previous = arts.get(lot.image());
            if (previous == null) {
                if (arts.size() < MAX_ARTS) {
                    arts.put(lot.image(), new Art(lot.image(), lot.title(), lot, 1));
                }
            } else {
                Lot cheapest = lot.price() < previous.price() ? lot : previous.cheapest();
                String title = cheapest.title() != null ? cheapest.title() : previous.title();
                arts.put(lot.image(), new Art(lot.image(), title != null ? title : lot.title(), cheapest,
                        previous.lots() + 1));
            }
        }
        List<Art> sorted = new ArrayList<>(arts.values());
        sorted.sort(Comparator.comparingDouble(Art::price)
                .thenComparing(art -> art.title() == null ? "￿" : art.title().toLowerCase(Locale.ROOT)));
        return List.copyOf(sorted);
    }

    /** Поиск по названию; слова ищутся и в другой раскладке, как в остальном меню. */
    static List<Art> filter(List<Art> arts, String query, String fallbackTitle) {
        if (query == null || query.isBlank()) {
            return arts;
        }
        List<String[]> words = Arrays.stream(query.strip().split("\\s+"))
                .map(word -> new String[]{word.toLowerCase(Locale.ROOT),
                        ItemPickerCatalog.swapLayout(word).toLowerCase(Locale.ROOT)})
                .toList();
        String fallback = fallbackTitle.toLowerCase(Locale.ROOT);
        return arts.stream().filter(art -> {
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

    private static Double number(JsonObject object, String name, double min, double max) {
        if (!(object.get(name) instanceof JsonPrimitive p) || !p.isNumber()) {
            return null;
        }
        double value = p.getAsDouble();
        return Double.isFinite(value) && value >= min && value <= max ? value : null;
    }

    private static String text(JsonObject object, String name) {
        if (!(object.get(name) instanceof JsonPrimitive p) || !p.isString()) {
            return "";
        }
        String value = p.getAsString();
        return value.length() > MAX_TEXT ? "" : value;
    }
}
