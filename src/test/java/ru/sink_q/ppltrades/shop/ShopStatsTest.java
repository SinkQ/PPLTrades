package ru.sink_q.ppltrades.shop;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.time.DayOfWeek;
import java.time.ZoneOffset;

public final class ShopStatsTest {
    public static void main(String[] args) {
        parsesOverview();
        boundsShopResponses();
        summarizesWindowsBuyersAndPeaks();
        forecastsSellOut();
        comparesSalesBeforeAndAfterUndercut();
        tooRecentUndercutIsNotCompared();
        parsesShulkerContents();
        parsesBarrelOwner();
        System.out.println("ShopStatsTest: OK");
    }

    /** Missing contents = unknown (old rows), [] = empty box; junk entries are skipped and bounded. */
    private static void parsesShulkerContents() {
        String json = "{\"barrels\":[{\"item\":\"golden_carrot\",\"dimension\":\"minecraft:overworld\",\"x\":1,\"y\":2,\"z\":3,"
                + "\"slots\":[{\"slot\":0,\"item\":\"golden_carrot\",\"count\":64},"
                + "{\"slot\":4,\"item\":\"yellow_shulker_box\",\"count\":1,\"contents\":[{\"item\":\"golden_carrot\",\"count\":960}]},"
                + "{\"slot\":5,\"item\":\"shulker_box\",\"count\":1,\"contents\":[]},"
                + "{\"slot\":6,\"item\":\"red_shulker_box\",\"count\":1,\"contentsMore\":7,\"contents\":["
                + "{\"item\":\"enchanted_book\",\"variant\":\"mending=1\",\"count\":3},{\"count\":5},\"x\",{\"item\":\"dirt\",\"count\":0},"
                + "{\"item\":\"dirt\",\"count\":999999}]}]}]}";
        var slots = ShopData.overview(com.google.gson.JsonParser.parseString(json).getAsJsonObject()).barrels().getFirst().slots();
        assertNull(slots.get(0).contents());
        assertEquals(0, slots.get(0).contentsTotal());
        assertEquals(java.util.List.of(new ShopData.Content("golden_carrot", "", 960)), slots.get(1).contents());
        assertEquals(960, slots.get(1).contentsTotal());
        assertEquals(java.util.List.of(), slots.get(2).contents());
        assertEquals(java.util.List.of(new ShopData.Content("enchanted_book", "mending=1", 3),
                new ShopData.Content("dirt", "", ShopData.MAX_CONTENT_COUNT)), slots.get(3).contents());
        assertEquals(7, slots.get(3).contentsMore());
        assertEquals("960", ShopText.compactCount(960));
        assertEquals("1.7k", ShopText.compactCount(1728));
        assertEquals("2k", ShopText.compactCount(2000));
        assertEquals("12k", ShopText.compactCount(12_345));
    }

    private static void parsesBarrelOwner() {
        String json = """
                {"barrels":[
                  {"item":"stone","dimension":"minecraft:overworld","x":1,"y":64,"z":2,"owner":"Friend_01"},
                  {"item":"dirt","dimension":"minecraft:overworld","x":3,"y":64,"z":4}
                ]}
                """;
        var barrels = ShopData.overview(JsonParser.parseString(json).getAsJsonObject()).barrels();
        assertEquals("Friend_01", barrels.get(0).owner());
        assertNull(barrels.get(1).owner());
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("expected " + expected + ", got " + actual);
        }
    }

    private static void assertEquals(double expected, double actual, double delta) {
        if (Math.abs(expected - actual) > delta) {
            throw new AssertionError("expected " + expected + ", got " + actual);
        }
    }

    private static void assertNull(Object value) {
        assertEquals(null, value);
    }

    private static void assertNotNull(Object value) {
        assertTrue(value != null);
    }

    private static void assertTrue(boolean value) {
        if (!value) {
            throw new AssertionError("expected true");
        }
    }

    // 2026-12-01 12:00 UTC, Tuesday
    private static final long NOW = 1_796_126_400L;
    private static final long H = 3600, D = 86400;

    private static ShopData.Overview overview(String history, String competition) {
        String json = """
                {"generatedAt": %d, "firstSale": %d, "unread": 2,
                 "totals": {"day": {"quantity": 3, "revenue": 27, "sales": 1, "buyers": 1, "anonymousSales": 0}},
                 "barrels": [{"world": "abc", "dimension": "minecraft:overworld", "x": 1, "y": 64, "z": 2,
                   "item": "netherite_ingot", "variant": "", "count": 10, "maxStack": 64, "payment": 5,
                   "price": 9.0, "signs": [["Незерит", "1 шт - 9 алм", "", "Seller"]],
                   "slots": [{"slot": 0, "item": "netherite_ingot", "count": 10}],
                   "soldOut": false, "lastSeen": %d, "since": %d, "competition": %s}],
                 "history": [%s]}
                """.formatted(NOW, NOW - 20 * D, NOW, NOW - 20 * D, competition, history);
        return ShopData.overview(JsonParser.parseString(json).getAsJsonObject());
    }

    private static String sale(long ts, int quantity, double revenue, Integer buyer) {
        return """
                {"ts": %d, "barrel": 0, "quantity": %d, "revenue": %s, "estimated": false, "buyer": %s}"""
                .formatted(ts, quantity, revenue, buyer);
    }

    private static void parsesOverview() {
        ShopData.Overview o = overview(sale(NOW - H, 3, 27, 1), "{\"offers\": 2, \"cheaper\": 1, \"rank\": 2, "
                + "\"median\": 9.5, \"cheapest\": {\"price\": 7, \"x\": 30, \"y\": 64, \"z\": -5}, \"undercutSince\": null}");
        ShopData.Barrel b = o.barrels().getFirst();
        assertEquals((Object) 10, b.count());
        assertEquals(1, b.slots().size());
        assertEquals(2, b.competition().rank());
        assertEquals(7.0, b.competition().cheapest().price());
        assertNull(b.competition().undercutSince());
        assertEquals(1, o.totals().day().buyers());
        assertEquals(1, o.history().size());
    }

    private static void boundsShopResponses() {
        JsonArray lines = new JsonArray();
        lines.add("корректный текст");
        lines.add("x".repeat(181));
        lines.add("");
        lines.add("");
        lines.add("лишняя строка");
        JsonArray signs = repeated(lines, 5);
        JsonObject slot = JsonParser.parseString("{\"slot\":1,\"item\":\"stone\",\"count\":64}").getAsJsonObject();
        JsonObject barrel = JsonParser.parseString(
                "{\"item\":\"stone\",\"dimension\":\"minecraft:overworld\",\"x\":0,\"y\":64,\"z\":0}").getAsJsonObject();
        barrel.add("signs", signs);
        barrel.add("slots", repeated(slot, 55));
        JsonObject root = new JsonObject();
        root.add("barrels", repeated(barrel, 201));
        root.add("history", repeated(new JsonObject(), 5001));
        root.add("events", repeated(JsonParser.parseString("{\"kind\":\"sale\",\"item\":\"stone\",\"id\":1}").getAsJsonObject(), 201));
        var overview = ShopData.overview(root);
        assertEquals(200, overview.barrels().size());
        var shared = barrel.deepCopy();
        shared.addProperty("owner", "Friend_01");
        root.getAsJsonArray("barrels").add(shared);
        root.add("history", JsonParser.parseString("[{\"barrel\":200},{\"barrel\":201}]"));
        var combined = ShopData.overview(root);
        assertEquals(201, combined.barrels().size());
        assertEquals(-1, combined.history().getFirst().barrel());
        assertEquals(200, combined.history().getLast().barrel());
        assertEquals(5000, overview.history().size());
        assertEquals(200, ShopData.events(root).size());
        var parsed = overview.barrels().getFirst();
        assertEquals(54, parsed.slots().size());
        assertEquals(4, parsed.signs().size());
        assertEquals(java.util.List.of("корректный текст", "", "", ""), parsed.signs().getFirst());
    }

    private static JsonArray repeated(com.google.gson.JsonElement element, int count) {
        JsonArray result = new JsonArray(count);
        for (int i = 0; i < count; i++) result.add(element);
        return result;
    }

    private static void summarizesWindowsBuyersAndPeaks() {
        String history = String.join(",",
                sale(NOW - 2 * H, 2, 18, 1),          // today 10:00
                sale(NOW - D - 2 * H, 4, 36, 1),      // yesterday 10:00, same buyer
                sale(NOW - 2 * D + 6 * H, 1, 9, 2),   // 2 days ago 18:00
                sale(NOW - 10 * D, 5, 45, null));     // previous week, unknown buyer
        ShopStats.Summary s = ShopStats.summarize(overview(history, "null"), NOW, ZoneOffset.UTC);
        assertEquals(30, s.days().size());
        assertEquals(new ShopStats.Bucket(1, 2, 18), s.today());
        assertEquals(3, s.week().sales());
        assertEquals(63, s.week().revenue(), 1e-9);
        assertEquals(45, s.previousWeek().revenue(), 1e-9);
        assertEquals(40.0, s.weekOverWeek(), 1e-9);
        assertEquals(2, s.buyers());
        assertEquals(1, s.returningBuyers());
        assertEquals(1, s.anonymousSales());
        assertEquals(10, s.bestHour());
        assertEquals(3.0 / 7, s.salesPerDay(), 1e-9);
        assertEquals(3, s.averageQuantity(), 1e-9);
        assertEquals(3, s.streakDays());
        assertEquals(0, s.bestBarrel());
        assertEquals(2 + 4, s.daily()[29].quantity() + s.daily()[28].quantity());
        assertNotNull(s.bestWeekday());
        assertTrue(s.bestWeekday() instanceof DayOfWeek);
    }

    private static void forecastsSellOut() {
        // 7 items over the last week = 1 per day; 10 left -> 240 hours.
        ShopData.Overview o = overview(sale(NOW - D, 7, 63, null), "null");
        assertEquals(1.0, ShopStats.itemsPerDay(o, 0, NOW), 1e-9);
        assertEquals(240.0, ShopStats.hoursUntilSoldOut(o, 0, NOW), 1e-9);
    }

    private static void comparesSalesBeforeAndAfterUndercut() {
        long since = NOW - 2 * D;
        String history = String.join(",",
                sale(since - 3 * D, 7, 63, null), sale(since - D, 7, 63, null), // 14 items in 7 days before
                sale(since + D, 1, 9, null));                                   // 1 item in 2 days after
        ShopData.Overview o = overview(history, "{\"offers\": 1, \"cheaper\": 1, \"rank\": 2, \"undercutSince\": "
                + since + "}");
        ShopStats.UndercutImpact impact = ShopStats.undercutImpact(o, 0, NOW);
        assertNotNull(impact);
        assertEquals(2.0, impact.beforePerDay(), 1e-9);
        assertEquals(0.5, impact.afterPerDay(), 1e-9);
        assertEquals(-75.0, impact.changePercent(), 1e-9);
    }

    private static void tooRecentUndercutIsNotCompared() {
        ShopData.Overview o = overview(sale(NOW - D, 1, 9, null),
                "{\"offers\": 1, \"cheaper\": 1, \"rank\": 2, \"undercutSince\": " + (NOW - H) + "}");
        assertNull(ShopStats.undercutImpact(o, 0, NOW));
    }
}
