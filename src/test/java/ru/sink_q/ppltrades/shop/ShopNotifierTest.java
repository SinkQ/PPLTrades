package ru.sink_q.ppltrades.shop;

import com.google.gson.JsonParser;

import java.util.List;

public final class ShopNotifierTest {
    public static void main(String[] args) {
        filtersDisabledUndercutsWithoutBlockingTheCursor();
        mapCompetitionDoesNotHideSales();
        unsupportedEventsBlockCursorAdvancement();
        undercutsRemainAcknowledgableWhenEnabled();
        optionalUnderpaymentKeepsOldSalesCompatible();
        lowStockOnlyOnCrossing();
        System.out.println("ShopNotifierTest: OK");
    }

    private static void mapCompetitionDoesNotHideSales() {
        List<ShopData.Event> events = ShopData.events(JsonParser.parseString("""
                {"events":[
                  {"id":1,"kind":"undercut","item":"filled_map"},
                  {"id":2,"kind":"undercut","item":"bundle","variant":"map_art"},
                  {"id":3,"kind":"undercut","item":"shulker_box","dimension":"overworld","x":1},
                  {"id":4,"kind":"undercut","item":"minecraft:red_shulker_box","dimension":"overworld","x":2},
                  {"id":5,"kind":"undercut","item":"blue_bundle"},
                  {"id":6,"kind":"sale","item":"filled_map"},
                  {"id":7,"kind":"sold_out","item":"bundle","variant":"map_art"},
                  {"id":8,"kind":"undercut","item":"stone"}
                ]}
                """).getAsJsonObject());
        var shop = ShopData.overview(JsonParser.parseString("""
                {"barrels":[
                  {"dimension":"overworld","x":1,"y":0,"z":0,"item":"shulker_box",
                   "slots":[{"slot":0,"item":"red_shulker_box","count":1,"contents":[{"item":"filled_map","count":27}]}]},
                  {"dimension":"overworld","x":2,"y":0,"z":0,"item":"red_shulker_box",
                   "slots":[{"slot":0,"item":"red_shulker_box","count":1,"contents":[{"item":"stone","count":1728}]}]}
                ]}
                """).getAsJsonObject());
        assertEquals(true, ShopData.isMapArt(shop.barrels().get(0)));
        assertEquals(false, ShopData.isMapArt(shop.barrels().get(1)));
        assertEquals(List.of(4L, 5L, 6L, 7L, 8L), events.stream().filter(e -> e.visibleForCompetition(false, shop))
                .map(ShopData.Event::id).toList());
        assertEquals(8L, events.stream().filter(e -> e.visibleForCompetition(true, shop)).count());
        assertEquals(5L, ShopNotifier.acknowledgedThrough(events.subList(0, 5), true));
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
