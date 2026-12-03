package ru.sink_q.ppltrades.util;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

/**
 * Чтение полей из JSON-ответов сервера и локальных файлов. Одни правила для всего мода: поле неверного
 * типа считается отсутствующим, нечисловые и бесконечные числа не принимаются.
 * <p>
 * {@code string}/{@code number}/... возвращают null, если поля нет; {@code require...} бросают
 * {@link IllegalArgumentException} — так удобно пропускать битую запись целиком.
 */
public final class Json {
    private Json() {
    }

    /** Поле есть и не {@code null}. */
    public static boolean present(JsonObject o, String field) {
        return o != null && o.get(field) != null && !o.get(field).isJsonNull();
    }

    public static String string(JsonObject o, String field) {
        return o != null && o.get(field) instanceof JsonPrimitive p && p.isString() ? p.getAsString() : null;
    }

    /** Строка не длиннее {@code maxLength}, иначе null. */
    public static String string(JsonObject o, String field, int maxLength) {
        String s = string(o, field);
        return s != null && s.length() <= maxLength ? s : null;
    }

    /** Строка или {@code ""}, если поля нет или оно длиннее {@code maxLength}. */
    public static String stringOrEmpty(JsonObject o, String field, int maxLength) {
        String s = string(o, field, maxLength);
        return s == null ? "" : s;
    }

    public static String stringOrEmpty(JsonObject o, String field) {
        String s = string(o, field);
        return s == null ? "" : s;
    }

    public static String requireString(JsonObject o, String field) {
        String s = string(o, field);
        if (s == null) {
            throw new IllegalArgumentException(field);
        }
        return s;
    }

    /** Конечное число или null. */
    public static Double number(JsonObject o, String field) {
        if (!(o != null && o.get(field) instanceof JsonPrimitive p) || !p.isNumber()) {
            return null;
        }
        double v = p.getAsDouble();
        return Double.isFinite(v) ? v : null;
    }

    /** Конечное число в {@code [min, max]} или null. */
    public static Double number(JsonObject o, String field, double min, double max) {
        Double v = number(o, field);
        return v != null && v >= min && v <= max ? v : null;
    }

    /** Число, обрезанное до int, или null. */
    public static Integer optInt(JsonObject o, String field) {
        Double v = number(o, field);
        return v == null ? null : v.intValue();
    }

    /** Число, обрезанное до long, или null. */
    public static Long optLong(JsonObject o, String field) {
        Double v = number(o, field);
        return v == null ? null : v.longValue();
    }

    public static double numberOr(JsonObject o, String field, double fallback) {
        Double v = number(o, field);
        return v == null ? fallback : v;
    }

    public static double requireNumber(JsonObject o, String field, double min, double max) {
        Double v = number(o, field, min, max);
        if (v == null) {
            throw new IllegalArgumentException(field);
        }
        return v;
    }

    /** Целое в {@code [min, max]} или null (дробное — тоже null). */
    public static Long integer(JsonObject o, String field, long min, long max) {
        Double v = number(o, field, min, max);
        return v != null && v == Math.rint(v) ? v.longValue() : null;
    }

    public static long requireInteger(JsonObject o, String field, long min, long max) {
        Long v = integer(o, field, min, max);
        if (v == null) {
            throw new IllegalArgumentException(field);
        }
        return v;
    }

    public static boolean bool(JsonObject o, String field) {
        return o != null && o.get(field) instanceof JsonPrimitive p && p.isBoolean() && p.getAsBoolean();
    }

    public static JsonObject object(JsonObject o, String field) {
        return o != null && o.get(field) instanceof JsonObject value ? value : null;
    }

    public static JsonArray array(JsonObject o, String field) {
        return o != null && o.get(field) instanceof JsonArray value ? value : null;
    }

    /** Элемент как объект или null. */
    public static JsonObject asObject(JsonElement e) {
        return e instanceof JsonObject o ? o : null;
    }
}
