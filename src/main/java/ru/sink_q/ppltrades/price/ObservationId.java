package ru.sink_q.ppltrades.price;

import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.UUID;
import java.util.regex.Pattern;

/** A local capture has a stable nonce. The outbox binds it to a server window before first upload. */
final class ObservationId {
    static final long RETRY_SECONDS = 7 * 86_400L;
    private static final Pattern DRAFT = Pattern.compile("draft-([0-9a-f]{32})-0{24}");
    private static final Pattern WINDOW = Pattern.compile("[0-9a-f]{8}[A-Za-z0-9_-]{20}");
    private static final long START = System.nanoTime();
    private static final String CLOCK = nonce();

    private ObservationId() {}

    private static String nonce() { return UUID.randomUUID().toString().replace("-", ""); }

    static void stamp(JsonObject report, long wallTime) {
        report.addProperty("observationId", "draft-" + nonce() + "-" + "0".repeat(24));
        report.addProperty("observedAtMs", wallTime);
        report.addProperty("captureClock", CLOCK);
        report.addProperty("captureMs", elapsedMs());
    }

    static boolean draft(String id) { return DRAFT.matcher(id).matches(); }
    static boolean validWindow(String window) { return WINDOW.matcher(window).matches(); }

    static String bind(String id, String window) {
        var match = DRAFT.matcher(id);
        if (!match.matches() || !validWindow(window)) throw new IllegalArgumentException("invalid delivery window");
        // Both forms are 63 ASCII bytes, so binding requires no new spooling reservation.
        return "v3-" + window.substring(0, 8) + match.group(1) + window.substring(8);
    }

    static void encodeAge(JsonObject copy, long wallTime) {
        var observed = copy.remove("observedAtMs");
        if (observed instanceof JsonPrimitive p && p.isNumber()) {
            long age = Math.clamp(wallTime - p.getAsLong(), 0L, 60L * 86_400_000L);
            if (copy.get("captureClock") instanceof JsonPrimitive clock && clock.isString()
                    && CLOCK.equals(clock.getAsString()) && copy.get("captureMs") instanceof JsonPrimitive ms && ms.isNumber()) {
                age = Math.clamp(elapsedMs() - ms.getAsLong(), 0L, 60L * 86_400_000L);
            }
            copy.addProperty("age", age / 1000);
            if (copy.has("captureClock")) copy.addProperty("ageMs", age);
        }
    }

    private static long elapsedMs() { return (System.nanoTime() - START) / 1_000_000L; }
}
