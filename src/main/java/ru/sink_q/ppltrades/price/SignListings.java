package ru.sink_q.ppltrades.price;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * {@code signListings} из {@code /v1/listings}: бочки, известные только по табличке. Цена есть, остатка нет —
 * бочку с модом не открывали. Битые записи пропускаются, ответ без поля — пустой список.
 */
public final class SignListings {
    private static final int MAX = 500;
    private static final double MAX_PRICE = 900_000;
    private static final Pattern CONTROL = Pattern.compile("[§\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");
    /** Ник или несколько ников: «Steve», «☀ Silphy08 ☀», «snrGID &amp; GIDCORP». */
    private static final Pattern NICKS = Pattern.compile(
            "[^A-Za-z0-9_]*[A-Za-z0-9_]{3,16}(?:\\s*[/,&+]\\s*[A-Za-z0-9_]{3,16})*[^A-Za-z0-9_\\p{L}]*");

    private SignListings() {
    }

    /**
     * @param sign   текст таблички без строки с ником, строки через « / »
     * @param seller строка с ником продавца или ""
     */
    public record Entry(int x, int y, int z, String world, String dimension, double price, String sign,
                        String seller, long lastSeen, int packSize) {
    }

    public static List<Entry> parse(JsonObject response, long nowSeconds) {
        if (response == null || !(response.get("signListings") instanceof JsonArray array)) {
            return List.of();
        }
        List<Entry> out = new ArrayList<>(Math.min(array.size(), MAX));
        for (int i = 0; i < Math.min(array.size(), MAX); i++) {
            if (array.get(i) instanceof JsonObject l) {
                try {
                    if (!ListingJson.isRental(l)) {
                        out.add(entry(l, nowSeconds));
                    }
                } catch (IllegalArgumentException ignored) {
                    // битая запись не мешает остальным
                }
            }
        }
        return out;
    }

    private static Entry entry(JsonObject l, long now) {
        int x = (int) integer(l, "x", -30_000_000, 30_000_000);
        int y = (int) integer(l, "y", -2048, 2048);
        int z = (int) integer(l, "z", -30_000_000, 30_000_000);
        double price = number(l, "price");
        if (price <= 0 || price > MAX_PRICE) {
            throw new IllegalArgumentException("price");
        }
        long lastSeen = integer(l, "lastSeen", Math.max(1, now - 8 * 86_400), now + 86_400);
        int packSize = l.has("packSize") ? (int) integer(l, "packSize", 1, 100_000) : 0;
        List<String> lines = new ArrayList<>(4);
        for (String raw : sign(l)) {
            String line = CONTROL.matcher(raw).replaceAll(" ").strip();
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        String seller = "";
        for (int j = lines.size() - 1; j >= 0; j--) {
            if (NICKS.matcher(lines.get(j)).matches()) {
                seller = lines.remove(j);
                break;
            }
        }
        return new Entry(x, y, z, string(l, "world"), string(l, "dimension"), price,
                String.join(" / ", lines), seller, lastSeen, packSize);
    }

    /** Табличка с ценой ({@code signIndex}, иначе первая), строки не длиннее 90 символов. */
    private static List<String> sign(JsonObject l) {
        if (!(l.get("signs") instanceof JsonArray signs) || signs.isEmpty()) {
            return List.of();
        }
        int index = l.has("signIndex") ? (int) integer(l, "signIndex", 0, signs.size() - 1) : 0;
        if (!(signs.get(index) instanceof JsonArray raw)) {
            return List.of();
        }
        List<String> lines = new ArrayList<>(4);
        for (int i = 0; i < Math.min(4, raw.size()); i++) {
            if (raw.get(i) instanceof JsonPrimitive p && p.isString()) {
                String s = p.getAsString();
                lines.add(s.length() > 90 ? s.substring(0, 90) : s);
            }
        }
        return lines;
    }

    private static String string(JsonObject l, String field) {
        return l.get(field) instanceof JsonPrimitive p && p.isString() && p.getAsString().length() <= 128
                ? p.getAsString() : "";
    }

    private static double number(JsonObject l, String field) {
        JsonElement e = l.get(field);
        if (!(e instanceof JsonPrimitive p) || !p.isNumber() || !Double.isFinite(p.getAsDouble())) {
            throw new IllegalArgumentException(field);
        }
        return p.getAsDouble();
    }

    private static long integer(JsonObject l, String field, long min, long max) {
        double v = number(l, field);
        if (v < min || v > max || v != Math.rint(v)) {
            throw new IllegalArgumentException(field);
        }
        return (long) v;
    }
}
