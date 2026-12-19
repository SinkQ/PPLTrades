package ru.sink_q.ppltrades.shop;

import com.google.gson.JsonParser;

import java.util.List;

public final class ShopNotifierTest {
    public static void main(String[] args) {
        filtersDisabledUndercutsWithoutBlockingTheCursor();
        unsupportedEventsBlockCursorAdvancement();
        undercutsRemainAcknowledgableWhenEnabled();
        optionalUnderpaymentKeepsOldSalesCompatible();
        lowStockOnlyOnCrossing();
        System.out.println("ShopNotifierTest: OK");
    }

    private static void filtersDisabledUndercutsWithoutBlockingTheCursor() {
        Long upTo = ShopNotifier.acknowledgedThrough(
                List.of(event(1, "sale"), event(2, "undercut"), event(3, "sold_out")), false);
        assertEquals(3L, upTo);
    }

    private static void unsupportedEventsBlockCursorAdvancement() {
        Long upTo = ShopNotifier.acknowledgedThrough(
                List.of(event(1, "sale"), event(2, "future_kind"), event(3, "sale")), true);
        assertEquals(1L, upTo);
        assertEquals(null, ShopNotifier.acknowledgedThrough(List.of(event(1, "future_kind")), true));
    }

    private static void undercutsRemainAcknowledgableWhenEnabled() {
        assertEquals(2L, ShopNotifier.acknowledgedThrough(
                List.of(event(1, "sale"), event(2, "undercut")), true));
    }

    private static void optionalUnderpaymentKeepsOldSalesCompatible() {
        List<ShopData.Event> events = ShopData.events(JsonParser.parseString("""
                {"events":[
                  {"id":1,"kind":"sale","item":"stone","quantity":3,"revenue":27},
                  {"id":2,"kind":"sale","item":"stone","quantity":3,"revenue":18,
                   "underpayment":{"expected":27,"actual":18,"difference":9}},
                  {"id":3,"kind":"sale","item":"stone","quantity":3,"revenue":18,
                   "underpayment":{"expected":27}}
                ]}
                """).getAsJsonObject());
        assertEquals(3, events.size());
        assertEquals(null, events.get(0).underpayment());
        assertEquals(new ShopData.Underpayment(27, 18, 9), events.get(1).underpayment());
        assertEquals(null, events.get(2).underpayment());
        assertEquals(3L, ShopNotifier.acknowledgedThrough(events, true));
    }

    private static void lowStockOnlyOnCrossing() {
        var rows = ShopData.events(JsonParser.parseString("""
                {"events":[
                  {"id":1,"kind":"sale","item":"stone","quantity":3,"remaining":8},
                  {"id":2,"kind":"sale","item":"stone","quantity":2,"remaining":6},
                  {"id":3,"kind":"sale","item":"stone","quantity":6,"remaining":0},
                  {"id":4,"kind":"sold_out","item":"stone"}
                ]}
                """).getAsJsonObject());
        assertEquals(List.of(rows.getFirst()), ShopNotifier.lowStock(rows.subList(0, 1), 8));
        assertEquals(List.of(rows.get(1)), ShopNotifier.lowStock(rows.subList(0, 2), 8));
        assertEquals(List.of(), ShopNotifier.lowStock(rows.subList(0, 2), 0));
        assertEquals(List.of(), ShopNotifier.lowStock(rows.subList(1, 2), 8));
        assertEquals(List.of(), ShopNotifier.lowStock(rows, 8));
        assertEquals(List.of(), ShopNotifier.lowStock(List.of(event(5, "sale")), 8));
    }

    private static ShopData.Event event(long id, String kind) {
        return new ShopData.Event(id, 0, null, kind, "", "", 0, 0, 0, "stone", "", 1,
                null, false, null, null, null, null, null, null, null);
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("expected " + expected + ", got " + actual);
        }
    }
}
