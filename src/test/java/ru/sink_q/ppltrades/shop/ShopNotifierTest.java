package ru.sink_q.ppltrades.shop;

import java.util.List;

public final class ShopNotifierTest {
    public static void main(String[] args) {
        filtersDisabledUndercutsWithoutBlockingTheCursor();
        unsupportedEventsBlockCursorAdvancement();
        undercutsRemainAcknowledgableWhenEnabled();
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

    private static ShopData.Event event(long id, String kind) {
        return new ShopData.Event(id, 0, null, kind, "", "", 0, 0, 0, "stone", "", 1,
                null, false, null, null, null, null, null);
    }

    private static void assertEquals(Object expected, Object actual) {
        if (!java.util.Objects.equals(expected, actual)) {
            throw new AssertionError("expected " + expected + ", got " + actual);
        }
    }
}
