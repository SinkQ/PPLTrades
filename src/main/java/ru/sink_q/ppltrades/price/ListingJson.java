package ru.sink_q.ppltrades.price;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import ru.sink_q.ppltrades.sign.SignNicks;
import ru.sink_q.ppltrades.sign.SignOfferParser;
import ru.sink_q.ppltrades.util.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Лот из {@code /v1/listings} и похожих ответов: одни пределы и один разбор таблички для всех экранов
 * (окно предмета, панель сделки, подсказки на табличке, галерея карт, Litematica).
 */
public final class ListingJson {
    /** Цена за 1 шт. в алмазах. */
    public static final double MIN_PRICE = 1e-6;
    public static final double MAX_PRICE = 900_000;
    public static final int MAX_COUNT = 100_000;
    public static final int MAX_PACK = 100_000;
    public static final int MAX_XZ = 30_000_000;
    public static final int MAX_Y = 2048;
    /** Сколько символов строки таблички храним: сборщик обрезает так же. */
    public static final int MAX_SIGN_LINE = 90;
    private static final int MAX_SIGNS = 4;
    public static final int SIGN_LINES = 4;
    /** Лоты старше недели сервер не отдаёт; сутки запаса на расхождение часов. */
    private static final long MAX_AGE = 8 * 86_400L;
    private static final long CLOCK_SKEW = 86_400L;
    private static final int MAX_WORLD = 128;
    private static final Pattern CONTROL = Pattern.compile("[§\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    private ListingJson() {
    }

    /** Общие поля лота. {@code packSize} — 0, если сервер не распознал партию. */
    public record Core(double price, int count, long lastSeen, String world, String dimension,
                       int x, int y, int z, int packSize) {
    }

    /** Общие поля лота; битый лот — {@link IllegalArgumentException}. */
    public static Core core(JsonObject l, long nowSeconds) {
        double price = price(l, "price");
        int count = (int) Json.requireInteger(l, "count", 1, MAX_COUNT);
        long lastSeen = Json.requireInteger(l, "lastSeen", Math.max(1, nowSeconds - MAX_AGE), nowSeconds + CLOCK_SKEW);
        int x = x(l);
        int y = y(l);
        int z = z(l);
        Long pack = Json.integer(l, "packSize", 1, MAX_PACK);
        return new Core(price, count, lastSeen, world(l), dimension(l), x, y, z, pack == null ? 0 : pack.intValue());
    }

    public static double price(JsonObject o, String field) {
        return Json.requireNumber(o, field, MIN_PRICE, MAX_PRICE);
    }

    public static int x(JsonObject l) {
        return (int) Json.requireInteger(l, "x", -MAX_XZ, MAX_XZ);
    }

    public static int y(JsonObject l) {
        return (int) Json.requireInteger(l, "y", -MAX_Y, MAX_Y);
    }

    public static int z(JsonObject l) {
        return (int) Json.requireInteger(l, "z", -MAX_XZ, MAX_XZ);
    }

    public static String world(JsonObject l) {
        return Json.stringOrEmpty(l, "world", MAX_WORLD);
    }

    public static String dimension(JsonObject l) {
        return Json.stringOrEmpty(l, "dimension", MAX_WORLD);
    }

    /**
     * Табличка, по которой сервер разобрал цену ({@code signIndex}, у старых лотов — первая): ровно 4 строки
     * как в игре, каждая обрезана до {@link #MAX_SIGN_LINE}. Пустой список — таблички нет или индекс неверный.
     */
    public static List<String> sign(JsonObject listing) {
        JsonArray signs = Json.array(listing, "signs");
        if (signs == null || signs.isEmpty()) {
            return List.of();
        }
        return sign(signs, signIndex(listing, signs));
    }

    /**
     * Whether any raw sign is a rental, using the shared parser's keyword/time-price rules.
     * This deliberately reads full JSON lines before {@link #sign(JsonObject)} truncates them;
     * rentals can be advertised on any of the four signs, including the back of a barrel.
     */
    public static boolean isRental(JsonObject listing) {
        JsonArray signs = Json.array(listing, "signs");
        if (signs == null || signs.isEmpty()) {
            return false;
        }
        for (int index = 0; index < Math.min(MAX_SIGNS, signs.size()); index++) {
            JsonArray raw = rawSign(signs, index);
            if (raw == null) {
                continue;
            }
            List<String> lines = new ArrayList<>(SIGN_LINES);
            for (int i = 0; i < Math.min(SIGN_LINES, raw.size()); i++) {
                lines.add(raw.get(i) instanceof JsonPrimitive p && p.isString() ? p.getAsString() : "");
            }
            if (SignOfferParser.isRental(lines)) {
                return true;
            }
        }
        return false;
    }

    private static int signIndex(JsonObject listing, JsonArray signs) {
        if (!listing.has("signIndex")) {
            return 0;
        }
        Long index = Json.integer(listing, "signIndex", 0, signs.size() - 1);
        return index == null ? -1 : index.intValue();
    }

    /** Табличка с номером {@code index} (галерея карт всегда берёт первую, как сайт). */
    public static List<String> sign(JsonObject listing, int index) {
        JsonArray signs = Json.array(listing, "signs");
        return signs == null ? List.of() : sign(signs, index);
    }

    private static List<String> sign(JsonArray signs, int index) {
        JsonArray raw = rawSign(signs, index);
        if (raw == null) {
            return List.of();
        }
        List<String> lines = new ArrayList<>(SIGN_LINES);
        for (int i = 0; i < SIGN_LINES; i++) {
            String line = i < raw.size() && raw.get(i) instanceof JsonPrimitive p && p.isString() ? p.getAsString() : "";
            lines.add(line.length() > MAX_SIGN_LINE ? line.substring(0, MAX_SIGN_LINE) : line);
        }
        return List.copyOf(lines);
    }

    private static JsonArray rawSign(JsonArray signs, int index) {
        return index < 0 || index >= signs.size() || !(signs.get(index) instanceof JsonArray raw) ? null : raw;
    }

    /** Строка для показа: без «§», управляющих и невидимых символов, без пробелов по краям. */
    public static String displayLine(String line) {
        return CONTROL.matcher(line).replaceAll(" ").strip();
    }

    /** Номер строки с владельцами — последней, похожей на ники, — или -1. */
    public static int sellerLine(List<String> lines) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (!SignNicks.parse(lines.get(i)).isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    /** Владельцы таблички («Steve», «snrGID &amp; GIDCORP») или null. */
    public static String seller(List<String> lines) {
        int i = sellerLine(lines);
        return i < 0 ? null : SignNicks.seller(lines.get(i));
    }
}
