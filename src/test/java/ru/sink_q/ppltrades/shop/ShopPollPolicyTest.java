package ru.sink_q.ppltrades.shop;

import com.google.gson.JsonParser;

import java.util.List;

public final class ShopPollPolicyTest {
    private static final long S = 1000L;
    private static final long MIN = 60 * S;

    public static void main(String[] args) {
        firstCheckSoonAfterJoin();
        noBarrelsStopsPollingUntilSafetyNet();
        reportWithBarrelsResumesPolling();
        reportWithUnreadFetchesRightAway();
        stuckUnreadDoesNotRefetchOnEveryReport();
        ownBarrelTriggersOneCheckWhenIdle();
        shopScreenWithBarrelsResumes();
        adaptiveBackoffAndResetOnEvent();
        unknownServerUsesModerateAdaptivePoll();
        errorsBackOffFiveMinutes();
        reportWithZeroStateIdlesActivePolling();
        intervalSchedule();
        optionalCountsTolerateOldServers();
        signsMentionWholeWordsOnly();
        ackedCountFollowsCursor();
        System.out.println("ShopPollPolicyTest: OK");
    }

    private static void firstCheckSoonAfterJoin() {
        ShopPollPolicy p = new ShopPollPolicy(0);
        assertFalse(p.due(9 * S));
        assertTrue(p.due(10 * S));
        assertEquals(ShopPollPolicy.Mode.UNKNOWN, p.mode());
    }

    private static ShopPollPolicy idleAfterFirstCheck(long at) {
        ShopPollPolicy p = new ShopPollPolicy(at - 10 * S);
        p.onCheckStarted(at);
        p.onCheckResult(at, 0, 0, 0, 0);
        return p;
    }

    private static void noBarrelsStopsPollingUntilSafetyNet() {
        ShopPollPolicy p = idleAfterFirstCheck(10 * S);
        assertEquals(ShopPollPolicy.Mode.IDLE, p.mode());
        assertFalse(p.due(10 * S + 29 * MIN));
        assertTrue(p.due(10 * S + 30 * MIN));
        // The safety-net check finds nothing again: next one in another 30 min.
        long t = 10 * S + 30 * MIN;
        p.onCheckStarted(t);
        p.onCheckResult(t, 0, 0, 0, 0);
        assertEquals(t + 30 * MIN, p.nextAtMs());
    }

    private static void reportWithBarrelsResumesPolling() {
        ShopPollPolicy p = idleAfterFirstCheck(10 * S);
        p.onReportState(5 * MIN, 1, 0);
        assertEquals(ShopPollPolicy.Mode.ACTIVE, p.mode());
        assertEquals(5 * MIN + 120 * S, p.nextAtMs());
        // Further reports do not keep pushing the timer.
        p.onReportState(6 * MIN, 1, 0);
        assertEquals(5 * MIN + 120 * S, p.nextAtMs());
    }

    private static void reportWithUnreadFetchesRightAway() {
        ShopPollPolicy p = idleAfterFirstCheck(10 * S);
        p.onReportState(5 * MIN, 1, 2);
        assertTrue(p.due(5 * MIN));
        // ...but never sooner than 30 s after the previous check.
        ShopPollPolicy q = new ShopPollPolicy(0);
        q.onCheckStarted(100 * S);
        q.onCheckResult(100 * S, 0, 0, 1, 0);
        q.onReportState(110 * S, 1, 1);
        assertEquals(130 * S, q.nextAtMs());
    }

    private static void stuckUnreadDoesNotRefetchOnEveryReport() {
        ShopPollPolicy p = new ShopPollPolicy(0);
        p.onCheckStarted(10 * S);
        // Two events came back, only one could be acknowledged (an unknown future kind stays unread).
        p.onCheckResult(10 * S, 2, 1, 1, 2);
        long next = p.nextAtMs();
        p.onReportState(60 * S, 1, 1);
        assertEquals(next, p.nextAtMs());
        p.onReportState(70 * S, 1, 2); // a genuinely new event
        assertEquals(70 * S, p.nextAtMs());
    }

    private static void ownBarrelTriggersOneCheckWhenIdle() {
        ShopPollPolicy p = idleAfterFirstCheck(10 * S);
        p.onOwnBarrel(5 * MIN);
        assertEquals(5 * MIN + 45 * S, p.nextAtMs());
        ShopPollPolicy active = new ShopPollPolicy(0);
        active.onCheckStarted(10 * S);
        active.onCheckResult(10 * S, 0, 0, 3, 0);
        long next = active.nextAtMs();
        active.onOwnBarrel(20 * S);
        assertEquals(next, active.nextAtMs());
    }

    private static void shopScreenWithBarrelsResumes() {
        ShopPollPolicy p = idleAfterFirstCheck(10 * S);
        p.onShopLoaded(5 * MIN, 0, 0);
        assertEquals(ShopPollPolicy.Mode.IDLE, p.mode());
        p.onShopLoaded(5 * MIN, 2, 0);
        assertEquals(ShopPollPolicy.Mode.ACTIVE, p.mode());
        assertEquals(5 * MIN + 120 * S, p.nextAtMs());
        ShopPollPolicy q = idleAfterFirstCheck(10 * S);
        q.onShopLoaded(5 * MIN, 2, 1);
        assertTrue(q.due(5 * MIN));
    }

    private static void adaptiveBackoffAndResetOnEvent() {
        ShopPollPolicy p = new ShopPollPolicy(0);
        long t = 10 * S;
        long[] expected = {120, 120, 180, 240, 300, 300};
        for (long seconds : expected) {
            p.onCheckStarted(t);
            p.onCheckResult(t, 0, 0, 2, 0);
            assertEquals(t + seconds * S, p.nextAtMs());
            t = p.nextAtMs();
        }
        p.onCheckStarted(t);
        p.onCheckResult(t, 1, 1, 2, 1);
        assertEquals(t + 120 * S, p.nextAtMs());
    }

    private static void unknownServerUsesModerateAdaptivePoll() {
        ShopPollPolicy p = new ShopPollPolicy(0);
        long t = 10 * S;
        long gap = 0;
        for (int i = 0; i < 10; i++) {
            p.onCheckStarted(t);
            p.onCheckResult(t, 0, 0, null, null);
            assertEquals(ShopPollPolicy.Mode.UNKNOWN, p.mode());
            gap = p.nextAtMs() - t;
            assertTrue(gap >= 120 * S && gap <= 300 * S);
            t = p.nextAtMs();
        }
        assertEquals(300 * S, gap);
        // Without the server's counts a report changes nothing (old servers never send them anyway).
        p.onOwnBarrel(t);
        assertEquals(t, p.nextAtMs());
    }

    private static void errorsBackOffFiveMinutes() {
        ShopPollPolicy p = new ShopPollPolicy(0);
        p.onCheckStarted(10 * S);
        p.onCheckFailed(11 * S);
        assertEquals(11 * S + 5 * MIN, p.nextAtMs());
        // A report-driven request does not cut the error pause short.
        p.onReportState(20 * S, 1, 3);
        assertEquals(11 * S + 5 * MIN, p.nextAtMs());
    }

    private static void reportWithZeroStateIdlesActivePolling() {
        ShopPollPolicy p = new ShopPollPolicy(0);
        p.onCheckStarted(10 * S);
        p.onCheckResult(10 * S, 0, 0, 1, 0);
        p.onReportState(20 * S, 0, 0); // the seller removed the last barrel
        assertEquals(ShopPollPolicy.Mode.IDLE, p.mode());
        assertEquals(10 * S + 30 * MIN, p.nextAtMs());
    }

    private static void intervalSchedule() {
        assertEquals(120 * S, ShopPollPolicy.interval(0));
        assertEquals(120 * S, ShopPollPolicy.interval(2));
        assertEquals(180 * S, ShopPollPolicy.interval(3));
        assertEquals(300 * S, ShopPollPolicy.interval(1000));
    }

    private static void optionalCountsTolerateOldServers() {
        var old = JsonParser.parseString("{\"events\":[]}").getAsJsonObject();
        assertEquals(null, ShopData.optionalCount(old, "tracked"));
        var bad = JsonParser.parseString("{\"tracked\":\"3\",\"unread\":-1}").getAsJsonObject();
        assertEquals(null, ShopData.optionalCount(bad, "tracked"));
        assertEquals(null, ShopData.optionalCount(bad, "unread"));
        var ok = JsonParser.parseString("{\"tracked\":3,\"unread\":0}").getAsJsonObject();
        assertEquals(3, ShopData.optionalCount(ok, "tracked"));
        assertEquals(0, ShopData.optionalCount(ok, "unread"));
    }

    private static void signsMentionWholeWordsOnly() {
        assertTrue(ShopNotifier.signsMention(List.of(List.of("", "", "", "seller_1")), "Seller_1"));
        assertTrue(ShopNotifier.signsMention(List.of(List.of("Продавец: Seller_1!")), "Seller_1"));
        assertFalse(ShopNotifier.signsMention(List.of(List.of("Seller_12")), "Seller_1"));
        assertFalse(ShopNotifier.signsMention(List.of(List.of("xSeller_1")), "Seller_1"));
        assertTrue(ShopNotifier.signsMention(List.of(List.of("xSeller_1 Seller_1")), "Seller_1"));
        assertFalse(ShopNotifier.signsMention(List.of(List.of("Seller_1")), ""));
    }

    private static void ackedCountFollowsCursor() {
        List<ShopData.Event> events = List.of(event(1), event(2), event(3));
        assertEquals(0, ShopNotifier.ackedCount(events, null));
        assertEquals(2, ShopNotifier.ackedCount(events, 2L));
        assertEquals(3, ShopNotifier.ackedCount(events, 3L));
    }

    private static ShopData.Event event(long id) {
        return new ShopData.Event(id, 0, null, "sale", "", "", 0, 0, 0, "stone", "", 1,
                null, false, null, null, null, null, null, null, null);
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
