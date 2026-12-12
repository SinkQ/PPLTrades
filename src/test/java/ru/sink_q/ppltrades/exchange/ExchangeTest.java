package ru.sink_q.ppltrades.exchange;

import java.util.ArrayList;
import java.util.List;

/** Pure ticket and viewport regression checks; run without launching the game. */
public final class ExchangeTest {
    public static void main(String[] args) {
        var simple = ExchangeOrder.ticket(false, "long", "10", 5, true, "90", "80", "120", 100, 10_000);
        check(simple.valid() && simple.margin() == 200 && simple.liquidation() == 80, "simple isolated margin");
        check(simple.body().get("leverage").getAsInt() == 5
                && !simple.body().has("limitPrice") && !simple.body().has("stopLoss")
                && !simple.body().has("takeProfit"), "hidden advanced fields leaked");
        var limit = ExchangeOrder.ticket(true, "long", "3", 2, true, "91", "90", "110", 100, 1000);
        check(limit.valid() && limit.margin() == 137, "pending limit uses rounded margin at limit");
        check("stops".equals(ExchangeOrder.ticket(true, "long", "3", 2, true, "91", "95", "", 100, 1000).error()),
                "bracket must be relative to limit entry");
        check("stops".equals(ExchangeOrder.ticket(true, "short", "3", 2, true, "90", "95", "", 100, 1000).error()),
                "marketable short limit must validate against current mark");
        check(ExchangeOrder.ticket(true, "short", "3", 5, false, "bad", "110", "90", 100, 1000).valid(),
                "market ignores disabled limit");
        for (String invalid : new String[]{"", "0", "-1", "1.5", "1e2", "1001", "2147483648"}) {
            check(!ExchangeOrder.ticket(false, "long", invalid, 1, false, "", "", "", 100, 1000).valid(),
                    "invalid quantity " + invalid);
        }
        check("balance".equals(ExchangeOrder.ticket(false, "long", "11", 1, false, "", "", "", 100, 1000).error()),
                "insufficient fake credits");
        testLayout();
        testChart();
        testSim();
        System.out.println("ExchangeTest: OK");
    }

    private static final int N = PaperSim.INSTRUMENTS.size();

    private static void testLayout() {
        // Common scaled GUI sizes: 1920x1080 @3 / @2, 1366x768 @2, 1280x720 @1.5-ish, 1708x960 @2.
        int[][] common = {{640, 360}, {683, 384}, {854, 480}, {960, 540}, {1280, 720}};
        for (int[] size : common) {
            for (boolean full : new boolean[]{false, true}) {
                var l = ExchangeLayout.fit(size[0], size[1], full, N);
                String at = (full ? "terminal" : "simple") + " at " + size[0] + "x" + size[1];
                check(!l.stacked() && l.maxScroll() == 0, "fits without scrolling: " + at);
                check(l.pickerList() == full, "list picker in terminal, chips in simple: " + at);
                for (var r : List.of(l.picker(), l.quote(), l.chart(), l.ticket(), l.account())) {
                    check(l.fullyVisible(l.screen(r, 0)), "region fully visible: " + at);
                }
                check(l.ticket().height() >= ExchangeLayout.TicketForm.needed(full, false), "ticket fits: " + at);
                check(l.account().height() >= (full ? 96 : 80), "account card usable: " + at);
                check(l.chart().height() >= 146 || full && l.chart().height() >= 120, "chart has room: " + at);
            }
        }
        // Simple mode is roomier than the terminal at the same size.
        var s = ExchangeLayout.fit(960, 540, false, N);
        var t = ExchangeLayout.fit(960, 540, true, N);
        check(s.form().big() && s.form().submit().height() > t.form().submit().height()
                        && s.form().longSide().height() > t.form().longSide().height(),
                "simple mode uses larger buttons");
        check(t.pickerRow() == ExchangeLayout.ROW_TALL, "two-line instrument rows when there is room");
        check(ExchangeLayout.fit(640, 360, true, 4).pickerRow() == ExchangeLayout.ROW_TALL, "four company names fit at 640x360");
        check(ExchangeLayout.fit(640, 360, true, 7).pickerRow() == ExchangeLayout.ROW_SHORT, "compact rows for a larger market");

        int[] widths = {240, 320, 427, 480, 640, 683, 854, 960, 1280};
        for (int w : widths) {
            for (int h : new int[]{160, 180, 240, 270, 360, 384, 480, 540, 720, 854, 1280}) {
                for (boolean full : new boolean[]{false, true}) {
                    var l = ExchangeLayout.fit(w, h, full, N);
                    String at = (full ? " terminal" : " simple") + " at " + w + "x" + h;
                    var panel = l.panel();
                    var body = l.body();
                    check(panel.x() >= 0 && panel.y() >= 0 && panel.right() <= w && panel.bottom() <= h, "panel bounds" + at);
                    check(body.x() >= panel.x() && body.right() <= panel.right()
                            && body.y() >= panel.y() && body.bottom() <= panel.bottom(), "body bounds" + at);
                    check(l.chart().width() >= 180 && l.chart().height() >= 120, "chart minimum" + at);
                    check(inside(l.chart(), l.plot()) && l.chart().right() - l.plot().right() >= 55,
                            "price axis reserve" + at);
                    check(l.stacked() == (l.maxScroll() > 0 || l.contentHeight() != body.height()) || l.stacked(),
                            "only the stacked fallback scrolls" + at);
                    testBlocks(l, at);
                    testTicketForm(l, full, at);
                    testHeader(l, at);
                    testPicker(l, at);
                    var last = l.screen(l.account(), l.maxScroll());
                    check(last.bottom() <= body.bottom() && last.bottom() > body.y(), "account reachable" + at);
                    check(!l.fullyVisible(new ExchangeLayout.Rect(body.x(), body.y() - 1, 20, 20)),
                            "clipped control must not accept input");
                }
            }
        }
    }

    private static void testBlocks(ExchangeLayout l, String at) {
        var blocks = List.of(l.picker(), l.quote(), l.chart(), l.ticket(), l.account());
        for (int i = 0; i < blocks.size(); i++) {
            var b = blocks.get(i);
            check(b.width() > 0 && b.height() > 0 && b.x() >= 0 && b.right() <= l.body().width(), "block inside body" + at);
            for (int j = 0; j < i; j++) {
                check(!overlaps(b, blocks.get(j)), "content blocks overlap" + at);
            }
        }
        check(l.contentHeight() >= l.account().bottom(), "content height covers the account" + at);
        if (l.stacked()) {
            for (var b : blocks) check(!overlaps(l.sim(), b), "simulation row overlaps a block" + at);
        } else if (l.advanced()) {
            check(inside(l.picker(), l.sim()), "simulation block inside the instrument column" + at);
            var rows = l.instrumentRows();
            check(rows.getLast().bottom() <= l.sim().y() - 4, "instrument rows clear the simulation block" + at);
        } else {
            check(inside(l.quote(), l.sim()), "simulation buttons inside the quote card" + at);
        }
    }

    private static void testPicker(ExchangeLayout l, String at) {
        var rows = l.instrumentRows();
        check(rows.size() == N, "one picker entry per instrument" + at);
        for (int i = 0; i < rows.size(); i++) {
            check(inside(l.picker(), rows.get(i)), "picker entry inside picker" + at);
            if (i > 0) check(!overlaps(rows.get(i), rows.get(i - 1)), "picker entries overlap" + at);
        }
        if (!l.pickerList()) checkTouching(rows, "instrument chips" + at);
        if (l.maxScroll() == 0) {
            for (int i = 0; i < rows.size(); i++) {
                var r = l.screen(rows.get(i), 0);
                check(l.instrumentAt(r.x() + r.width() / 2.0, r.y() + r.height() / 2.0, 0) == i, "hit-test row " + i + at);
            }
            var q = l.screen(l.quote(), 0);
            check(l.instrumentAt(q.x() + 2, q.y() + 2, 0) == -1, "no instrument hit outside the picker" + at);
        }
        // Rows scrolled out of view never accept clicks.
        if (l.maxScroll() > l.picker().bottom()) {
            var r = l.screen(rows.getFirst(), l.maxScroll());
            check(l.instrumentAt(r.x() + 1, r.y() + 1, l.maxScroll()) == -1, "clipped picker row ignored" + at);
        }
    }

    private static void testHeader(ExchangeLayout layout, String at) {
        var p = layout.panel();
        var header = layout.header();
        check(header.bottom() > p.y() && header.bottom() <= p.bottom(), "header divider inside panel" + at);
        check(layout.body().y() >= header.bottom() || layout.body().height() == 0, "body below header" + at);
        check(layout.footer().y() >= layout.body().bottom(), "footer below body" + at);
        var controls = new ArrayList<ExchangeLayout.Rect>(List.of(header.close(), header.refresh(), header.reset()));
        controls.addAll(header.modes());
        if (header.title().width() > 0) controls.add(header.title());
        for (int i = 0; i < controls.size(); i++) {
            var c = controls.get(i);
            check(c.x() >= p.x() && c.right() <= p.right(), "header control inside panel" + at);
            for (int j = 0; j < i; j++) {
                check(!overlaps(c, controls.get(j)), "header controls overlap" + at);
            }
        }
        checkTouching(header.modes(), "mode switch segments" + at);
        if (!layout.stackedHeader()) {
            check(header.modes().getLast().right() <= header.refresh().x(), "mode switch before Refresh" + at);
        } else {
            check(header.modes().getFirst().y() >= header.close().bottom(), "mode switch on the second row" + at);
        }
    }

    private static void testTicketForm(ExchangeLayout layout, boolean advanced, String at) {
        var ticket = layout.ticket();
        var form = layout.form();
        var controls = new ArrayList<ExchangeLayout.Rect>();
        controls.add(form.longSide());
        controls.add(form.shortSide());
        controls.add(form.quantity());
        controls.addAll(form.leverage());
        controls.add(form.submit());
        if (advanced) {
            controls.add(form.market());
            controls.add(form.limit());
            controls.add(form.price());
            controls.add(form.stop());
            controls.add(form.target());
        }
        check(form.leverage().size() == 4, "four leverage controls");
        checkTouching(form.leverage(), "leverage segments" + at);
        if (advanced) checkTouching(List.of(form.market(), form.limit()), "order type segments" + at);
        check(inside(ticket, form.estimate()), "estimate inside ticket" + at);
        for (int i = 0; i < controls.size(); i++) {
            var control = controls.get(i);
            check(inside(ticket, control), "control inside ticket" + at);
            check(control.width() > 0 && control.height() >= 20, "usable control bounds" + at);
            check(control.y() >= ticket.y() + ExchangeLayout.CARD_HEAD, "control below the card heading" + at);
            check(reachable(layout, control), "ticket control reachability" + at);
            check(!overlaps(control, form.estimate()), "control overlaps estimates" + at);
            for (int j = 0; j < i; j++) {
                check(!overlaps(control, controls.get(j)), "ticket controls overlap" + at);
            }
        }
        // Labels left of quantity/leverage/price fit inside the card.
        check(form.quantity().x() - form.labelWidth() >= ticket.x() + 8, "label column inside ticket" + at);
    }

    private static void testSim() {
        var sim = new PaperSim();
        check(PaperSim.INSTRUMENTS.stream().map(PaperSim.Instrument::symbol).toList()
                .equals(List.of("YLW", "RED", "BLU", "GRN")), "website company order");
        check(PaperSim.INSTRUMENTS.stream().map(PaperSim.Instrument::symbol).distinct().count() == PaperSim.INSTRUMENTS.size(),
                "unique tickers");
        var quotes = sim.quotes();
        for (int i = 0; i < quotes.size(); i++) {
            var instrument = PaperSim.INSTRUMENTS.get(i);
            var snap = sim.get(instrument.symbol()).snapshot();
            check(snap.mark() == instrument.start() && snap.candles().size() == 96
                    && snap.candles().getLast().close() == snap.mark(), "history ends at start mark: " + instrument.symbol());
            for (var c : snap.candles()) {
                check(c.low() >= 1 && c.low() <= Math.min(c.open(), c.close()) && c.high() >= Math.max(c.open(), c.close()),
                        "coherent candle: " + instrument.symbol());
            }
            check(!snap.depth().bids().isEmpty() && !snap.depth().asks().isEmpty(), "depth per instrument");
        }
        check(sim.get("NOPE").status() == 404, "unknown instrument");

        // The available balance is shared, but positions are independent.
        var opened = sim.post("YLW", open("long", 10, 2, null));
        check(opened.status() == 200 && opened.snapshot().position() != null, "open YLW");
        long margin = PaperSim.marginAt(10, 500, 2);
        check(opened.snapshot().balance() == PaperSim.START_BALANCE - margin, "shared balance debited");
        var red = sim.get("RED").snapshot();
        check(red.position() == null && red.orders().isEmpty() && red.events().isEmpty(), "RED isolated");
        check(red.balance() == PaperSim.START_BALANCE - margin, "RED sees the shared balance");
        check(red.equity() == PaperSim.START_BALANCE, "equity counts the YLW margin");
        check(sim.post("YLW", open("short", 1, 1, null)).status() == 409, "one position per instrument");
        check(sim.post("RED", open("short", 1, 1, null)).status() == 200, "other instrument can trade at once");

        check(sim.post("BLU", tick(300)).snapshot().mark() == 300, "tick BLU");
        check(sim.get("YLW").snapshot().mark() == 500 && sim.get("GRN").snapshot().mark() == 600, "tick isolated");
        var tq = sim.quotes().stream().filter(q -> q.symbol().equals("BLU")).findFirst().orElseThrow();
        check(tq.mark() == 300 && tq.changePercent() != 0, "quote reflects tick");
        check(sim.quotes().stream().filter(q -> q.symbol().equals("YLW")).findFirst().orElseThrow().position(),
                "quote marks the open position");

        // Cancel returns the locked margin.
        var limit = sim.post("BLU", open("long", 5, 1, 50L));
        check(limit.status() == 200 && limit.snapshot().orders().size() == 1, "pending limit");
        long before = limit.snapshot().balance();
        var body = new com.google.gson.JsonObject();
        body.addProperty("action", "cancel");
        body.addProperty("orderId", limit.snapshot().orders().getFirst().id());
        check(sim.post("BLU", body).snapshot().balance() == before + PaperSim.marginAt(5, 50, 1), "cancel refunds");

        // Profit on close: YLW 500 -> 508, long 10.
        sim.post("YLW", tick(508));
        var closeBody = new com.google.gson.JsonObject();
        closeBody.addProperty("action", "close");
        var closed = sim.post("YLW", closeBody);
        check(closed.snapshot().position() == null && closed.snapshot().events().getFirst().pnl() == 80, "close pnl");

        // Liquidation stays on its instrument.
        sim.post("GRN", open("long", 10, 5, null));
        var liq = sim.post("GRN", tick(440));
        check(liq.snapshot().position() == null && "liquidated".equals(liq.snapshot().events().getFirst().kind()),
                "liquidation");
        check(sim.get("RED").snapshot().position() != null, "liquidation isolated");

        // Bad bodies.
        var extra = open("long", 1, 1, null);
        extra.addProperty("symbol", "YLW");
        check(sim.post("YLW", extra).status() == 422, "unexpected field rejected");
        check(sim.post("YLW", open("long", 1, 4, null)).status() == 422, "unsupported leverage");

        // Auto steps keep every book valid; reset restores all instruments and the balance.
        var rng = new java.util.Random(7);
        for (int i = 0; i < 200; i++) sim.step(rng);
        for (var q : sim.quotes()) check(q.mark() >= 1 && q.mark() <= PaperSim.MAX_PRICE, "step bounds");
        check(sim.get("RED").snapshot().candles().size() == 96, "history stays bounded");
        var resetBody = new com.google.gson.JsonObject();
        resetBody.addProperty("action", "reset");
        var after = sim.post("BLU", resetBody).snapshot();
        check(after.balance() == PaperSim.START_BALANCE && after.mark() == 800, "reset balance and mark");
        for (var q : sim.quotes()) check(!q.position() && !q.order(), "reset clears every instrument");
    }

    private static com.google.gson.JsonObject open(String side, int qty, int lev, Long limit) {
        var body = new com.google.gson.JsonObject();
        body.addProperty("action", "open");
        body.addProperty("side", side);
        body.addProperty("quantity", qty);
        body.addProperty("leverage", lev);
        if (limit != null) body.addProperty("limitPrice", limit);
        return body;
    }

    private static com.google.gson.JsonObject tick(long price) {
        var body = new com.google.gson.JsonObject();
        body.addProperty("action", "tick");
        body.addProperty("price", price);
        return body;
    }

    private static void checkTouching(List<ExchangeLayout.Rect> segments, String message) {
        for (int i = 1; i < segments.size(); i++) {
            check(segments.get(i).x() == segments.get(i - 1).right()
                    && segments.get(i).y() == segments.get(i - 1).y(), message + " are not touching");
        }
    }

    private static boolean inside(ExchangeLayout.Rect parent, ExchangeLayout.Rect child) {
        return child.width() > 0 && child.height() > 0
                && child.x() >= parent.x() && child.y() >= parent.y()
                && child.right() <= parent.right() && child.bottom() <= parent.bottom();
    }

    private static boolean overlaps(ExchangeLayout.Rect a, ExchangeLayout.Rect b) {
        return a.x() < b.right() && b.x() < a.right() && a.y() < b.bottom() && b.y() < a.bottom();
    }

    private static boolean reachable(ExchangeLayout layout, ExchangeLayout.Rect content) {
        int scroll = Math.clamp(content.bottom() - layout.body().height(), 0, layout.maxScroll());
        return layout.fullyVisible(layout.screen(content, scroll));
    }

    private static void testChart() {
        List<PaperData.Candle> source = List.of(
                new PaperData.Candle(90, 95, 85, 91, 1),
                new PaperData.Candle(91, 99, 90, 94, 2),
                new PaperData.Candle(10, 15, 8, 12, 2),
                new PaperData.Candle(12, 18, 9, 16, 3),
                new PaperData.Candle(16, 20, 14, 15, 7),
                new PaperData.Candle(15, 17, 11, 12, 11),
                new PaperData.Candle(12, 14, 7, 9, 13),
                new PaperData.Candle(9, 13, 6, 8, 17));

        var buckets = ExchangeChart.window(source, 6, 15);
        check(buckets.firstTick() == 2 && buckets.sourceCount() == 6, "window source range");
        check(buckets.candles().equals(List.of(
                new PaperData.Candle(10, 18, 8, 16, 5),
                new PaperData.Candle(16, 20, 11, 12, 18),
                new PaperData.Candle(12, 14, 6, 8, 30))), "contiguous OHLCV aggregation");
        check(buckets.maxVolume() == 30, "bucket maximum volume");
        check(buckets.tick(0) == 4 && buckets.tick(1) == 6 && buckets.tick(2) == 8,
                "bucket ticks remain contiguous");
        check(buckets.low() <= 6 && buckets.high() >= 20, "window preserves recent price range");
        check(buckets.index(-100, 10, 30) == 0 && buckets.index(10, 10, 30) == 0
                        && buckets.index(39, 10, 30) == 2 && buckets.index(1000, 10, 30) == 2,
                "hover index clamped to bucket bounds");

        var recent = ExchangeChart.window(source, 3, 20);
        check(recent.firstTick() == 5 && recent.sourceCount() == 3
                        && recent.candles().equals(source.subList(5, 8)),
                "window selects most recent source candles");
        check(recent.low() <= 6 && recent.high() >= 17, "recent range bounds");

        var flat = ExchangeChart.window(List.of(new PaperData.Candle(100, 100, 100, 100, 0)), 1, 5);
        check(flat.candles().size() == 1 && flat.low() < 100 && flat.high() > 100,
                "flat series receives nonzero price bounds");
        var single = ExchangeChart.window(List.of(new PaperData.Candle(1, 1, 1, 1, 0)), 5, 0);
        check(single.candles().size() == 1 && single.low() >= 0 && single.low() < 1 && single.high() > 1,
                "single candle has valid padded bounds");
        var maximumVolume = ExchangeChart.window(java.util.Collections.nCopies(96,
                new PaperData.Candle(1_000_000, 1_000_000, 1_000_000, 1_000_000, 1_000_000_000L)), 96, 5);
        check(maximumVolume.maxVolume() == 96_000_000_000L && maximumVolume.candles().getFirst().volume() == 96_000_000_000L,
                "volume aggregation uses longs without overflow");
        check(maximumVolume.high() > 1_000_000, "maximum valid price remains inside the padded axis");
    }

    private static void check(boolean value, String message) {
        if (!value) {
            throw new AssertionError(message);
        }
    }
}
