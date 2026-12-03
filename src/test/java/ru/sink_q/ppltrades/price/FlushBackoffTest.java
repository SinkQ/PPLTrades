package ru.sink_q.ppltrades.price;

import com.google.gson.JsonParser;

public final class FlushBackoffTest {
    private static final long S = 1000L;

    public static void main(String[] args) {
        exponentialUpToTenMinutes();
        successResets();
        retryAfterIsRespected();
        parsesRetryAfter();
        reportsResponseShopState();
        System.out.println("FlushBackoffTest: OK");
    }

    private static void exponentialUpToTenMinutes() {
        FlushBackoff b = new FlushBackoff();
        assertTrue(b.ready(0));
        long[] expected = {15, 30, 60, 120, 240, 480, 600, 600};
        long now = 1_000 * S;
        for (long seconds : expected) {
            assertEquals(seconds * S, b.onFailure(now, null));
            assertFalse(b.ready(now + seconds * S - 1));
            assertTrue(b.ready(now + seconds * S));
            now += seconds * S;
        }
        for (int i = 0; i < 100; i++) {
            assertEquals(600 * S, b.onFailure(now, null)); // no overflow after many failures
        }
    }

    private static void successResets() {
        FlushBackoff b = new FlushBackoff();
        b.onFailure(0, null);
        b.onFailure(15 * S, null);
        b.onSuccess();
        assertTrue(b.ready(16 * S));
        assertEquals(15 * S, b.onFailure(16 * S, null));
    }

    private static void retryAfterIsRespected() {
        FlushBackoff b = new FlushBackoff();
        assertEquals(120 * S, b.onFailure(0, 120 * S));
        assertEquals(30 * S, b.onFailure(0, 5 * S)); // shorter than our own schedule: keep ours
        assertEquals(3600 * S, new FlushBackoff().onFailure(0, 86_400 * S)); // capped at an hour
    }

    private static void parsesRetryAfter() {
        assertEquals(120 * S, FlushBackoff.parseRetryAfter("120", 0));
        assertEquals(null, FlushBackoff.parseRetryAfter(null, 0));
        assertEquals(null, FlushBackoff.parseRetryAfter("soon", 0));
        long now = java.time.ZonedDateTime.parse("Wed, 21 Oct 2026 07:28:00 GMT",
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
        assertEquals(60 * S, FlushBackoff.parseRetryAfter("Wed, 21 Oct 2026 07:29:00 GMT", now));
        assertEquals(0L, FlushBackoff.parseRetryAfter("Wed, 21 Oct 2026 07:27:00 GMT", now));
    }

    private static void reportsResponseShopState() {
        var old = JsonParser.parseString("{\"accepted\":1,\"duplicates\":0,\"unparsed\":0,\"ignored\":0}")
                .getAsJsonObject();
        assertEquals(null, PriceApi.shopState(old));
        assertEquals(null, PriceApi.shopState(null));
        var partial = JsonParser.parseString("{\"accepted\":1,\"shop\":{\"tracked\":2}}").getAsJsonObject();
        assertEquals(null, PriceApi.shopState(partial));
        var full = JsonParser.parseString("{\"accepted\":1,\"shop\":{\"tracked\":2,\"unread\":1}}").getAsJsonObject();
        int[] state = PriceApi.shopState(full);
        assertEquals(2, state[0]);
        assertEquals(1, state[1]);
    }

    private static void assertTrue(boolean value) {
        if (!value) {
            throw new AssertionError("expected true");
        }
    }

    private static void assertFalse(boolean value) {
        assertTrue(!value);
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("expected " + expected + ", got " + actual);
        }
    }
}
