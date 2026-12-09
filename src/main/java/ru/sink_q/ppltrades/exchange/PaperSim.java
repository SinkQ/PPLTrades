package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/**
 * In-process paper exchange with several fake instruments. It ports the rules of the loopback simulator
 * ({@code server/app/paper.py}: isolated margin, one position or pending limit order per instrument,
 * stop/target/liquidation on each tick) and adds one shared fake-credit balance across instruments.
 * Nothing here touches the network, the real spot market, inventories or any file; state lives only in
 * this object and disappears with the game process.
 */
public final class PaperSim {
    public static final long START_BALANCE = 25_000;
    public static final long MAX_PRICE = 1_000_000;
    static final int HISTORY = 96;
    private static final int MAX_EVENTS = 32;

    /** A fake instrument: ticker (also the lang-key suffix), starting mark, per-tick volatility and history seed. */
    public record Instrument(String symbol, long start, double volatility, long seed) {
    }

    /** Demo goods quoted in fake credits; names live in {@code ppltrades.exchange.asset.<symbol>}. */
    public static final List<Instrument> INSTRUMENTS = List.of(
            new Instrument("NETH", 412, 0.012, 11),
            new Instrument("ELYT", 1280, 0.020, 23),
            new Instrument("TRID", 236, 0.025, 37),
            new Instrument("TOTM", 96, 0.030, 41),
            new Instrument("SHLK", 58, 0.018, 53),
            new Instrument("BEAC", 2150, 0.010, 67),
            new Instrument("DEMO", 100, 0.020, 144));

    /** List row data: last mark, window open (for the change), and whether something is open there. */
    public record Quote(String symbol, long mark, long open, boolean position, boolean order) {
        public double changePercent() {
            return open == 0 ? 0 : (mark - open) * 100.0 / open;
        }
    }

    private static final class Position {
        final String side;
        final int quantity, leverage;
        final long entry, margin;
        final Long stop, target;

        Position(String side, int quantity, int leverage, long entry, long margin, Long stop, Long target) {
            this.side = side;
            this.quantity = quantity;
            this.leverage = leverage;
            this.entry = entry;
            this.margin = margin;
            this.stop = stop;
            this.target = target;
        }

        long pnl(long mark) {
            return (mark - entry) * quantity * ("long".equals(side) ? 1 : -1);
        }

        Long liquidation() {
            long distance = (margin + quantity - 1) / quantity;
            long price = "long".equals(side) ? entry - distance : entry + distance;
            return price >= 1 && price <= MAX_PRICE ? price : null;
        }
    }

    private static final class Book {
        final Instrument instrument;
        long mark;
        long ticks;
        final ArrayDeque<PaperData.Candle> candles;
        final ArrayDeque<PaperData.Event> events = new ArrayDeque<>();
        Position position;
        PaperData.Order pending;

        Book(Instrument instrument) {
            this.instrument = instrument;
            this.candles = history(instrument);
            this.mark = instrument.start();
        }

        void event(String kind, String side, int quantity, long price, long pnl) {
            events.addFirst(new PaperData.Event(kind, side, quantity, price, pnl));
            while (events.size() > MAX_EVENTS) events.removeLast();
        }
    }

    private final Map<String, Book> books = new LinkedHashMap<>();
    private long balance;
    private long nextId = 1;

    public PaperSim() {
        reset();
    }

    public synchronized void reset() {
        books.clear();
        for (Instrument instrument : INSTRUMENTS) {
            books.put(instrument.symbol(), new Book(instrument));
        }
        balance = START_BALANCE;
        // Order IDs keep increasing across resets, as on the server.
    }

    public static boolean known(String symbol) {
        return INSTRUMENTS.stream().anyMatch(i -> i.symbol().equals(symbol));
    }

    public synchronized List<Quote> quotes() {
        List<Quote> result = new ArrayList<>(books.size());
        for (Book b : books.values()) {
            result.add(new Quote(b.instrument.symbol(), b.mark, b.candles.getFirst().open(),
                    b.position != null, b.pending != null));
        }
        return List.copyOf(result);
    }

    public synchronized long balance() {
        return balance;
    }

    public synchronized PaperClient.Result get(String symbol) {
        Book book = books.get(symbol);
        return book == null ? new PaperClient.Result(404, null) : new PaperClient.Result(200, snapshot(book));
    }

    /**
     * Applies one action with the server's body schema ({@code open/close/cancel/tick/reset}). Status codes
     * follow the server: 409 for state conflicts, 404 for an unknown order/instrument, 422 for bad fields.
     */
    public synchronized PaperClient.Result post(String symbol, JsonObject body) {
        Book book = books.get(symbol);
        if (book == null) return new PaperClient.Result(404, null);
        int status;
        try {
            status = apply(book, body);
        } catch (IllegalArgumentException e) {
            status = 422;
        }
        if (status != 200) return new PaperClient.Result(status, null);
        return new PaperClient.Result(200, snapshot(books.get(symbol)));
    }

    /** One synthetic tick on every instrument (the «Пуск» clock). */
    public synchronized void step(Random rng) {
        for (Book book : books.values()) {
            double move = book.mark * book.instrument.volatility() * rng.nextGaussian();
            long price = Math.clamp(Math.round(book.mark + move), 1, MAX_PRICE);
            long unit = Math.max(1, Math.round(book.mark * book.instrument.volatility() / 2));
            tick(book, price, rng.nextInt((int) Math.min(unit, 50) + 1), rng.nextInt((int) Math.min(unit, 50) + 1));
        }
    }

    private static final Map<String, Set<String>> FIELDS = Map.of(
            "open", Set.of("side", "quantity", "leverage", "limitPrice", "stopLoss", "takeProfit"),
            "close", Set.of(), "cancel", Set.of("orderId"), "tick", Set.of("price"), "reset", Set.of());

    private int apply(Book book, JsonObject body) {
        if (body == null) return 422;
        String action = string(body.get("action"));
        Set<String> allowed = action == null ? null : FIELDS.get(action);
        if (allowed == null) return 422;
        for (String key : body.keySet()) {
            if (!key.equals("action") && !allowed.contains(key)) return 422;
        }
        switch (action) {
            case "reset" -> reset();
            case "tick" -> {
                Long price = integer(body, "price", 1, MAX_PRICE);
                if (price == null) return 422;
                tick(book, price, 0, 0);
            }
            case "close" -> {
                if (book.position == null) return 409;
                finish(book, "closed");
            }
            case "cancel" -> {
                Long id = integer(body, "orderId", 1, Long.MAX_VALUE);
                if (id == null) return 422;
                if (book.pending == null || book.pending.id() != id) return 404;
                PaperData.Order order = book.pending;
                balance += order.margin();
                book.pending = null;
                book.event("cancelled", order.side(), order.quantity(), order.limitPrice(), 0);
            }
            default -> {
                return open(book, body);
            }
        }
        return 200;
    }

    private int open(Book book, JsonObject body) {
        String side = string(body.get("side"));
        Long quantity = integer(body, "quantity", 1, 1000);
        Long leverage = integer(body, "leverage", 1, 5);
        if (!"long".equals(side) && !"short".equals(side) || quantity == null || leverage == null
                || leverage != 1 && leverage != 2 && leverage != 3 && leverage != 5) {
            return 422;
        }
        Long limit = optional(body, "limitPrice"), stop = optional(body, "stopLoss"), target = optional(body, "takeProfit");
        if (book.position != null || book.pending != null) return 409;
        boolean isLong = "long".equals(side);
        boolean pending = limit != null && (isLong ? limit < book.mark : limit > book.mark);
        long entry = pending ? limit : book.mark;
        if (stop != null && !(isLong ? stop < entry : stop > entry)
                || target != null && !(isLong ? target > entry : target < entry)) {
            return 422;
        }
        long margin = marginAt(quantity, entry, leverage);
        if (margin > balance) return 409;
        long id = nextId++;
        PaperData.Order order = new PaperData.Order(id, side, quantity.intValue(), leverage.intValue(),
                limit == null ? entry : limit, pending ? margin : 0, stop, target);
        if (pending) {
            balance -= margin;
            book.pending = order;
        } else {
            fill(book, order);
        }
        return 200;
    }

    static long marginAt(long quantity, long price, long leverage) {
        return (quantity * price + leverage - 1) / leverage;
    }

    private void fill(Book book, PaperData.Order order) {
        long margin = marginAt(order.quantity(), book.mark, order.leverage());
        long available = balance + order.margin();
        if (margin > available) {
            balance = available;
            book.event("rejected", order.side(), order.quantity(), book.mark, 0);
            return;
        }
        balance = available - margin;
        book.position = new Position(order.side(), order.quantity(), order.leverage(), book.mark, margin,
                order.stopLoss(), order.takeProfit());
        book.event("opened", order.side(), order.quantity(), book.mark, 0);
    }

    private void finish(Book book, String kind) {
        Position p = book.position;
        long pnl = Math.max(-p.margin, p.pnl(book.mark)); // isolated margin: no negative wallet
        balance += p.margin + pnl;
        book.event(kind, p.side, p.quantity, book.mark, pnl);
        book.position = null;
    }

    /** New close for one instrument; wicks are cosmetic (orders execute on the close only). */
    private void tick(Book book, long price, long upperWick, long lowerWick) {
        long previous = book.mark;
        book.ticks++;
        Random rng = new Random((price << 32) + book.ticks ^ book.instrument.seed());
        long unit = Math.max(1, Math.round(previous * book.instrument.volatility() / 2));
        long volume = 40 + rng.nextInt(310) + Math.min(Math.abs(price - previous) / unit, 20) * 52;
        long high = Math.min(MAX_PRICE, Math.max(previous, price) + upperWick);
        long low = Math.max(1, Math.min(previous, price) - lowerWick);
        book.candles.addLast(new PaperData.Candle(previous, high, low, price, volume));
        while (book.candles.size() > HISTORY) book.candles.removeFirst();
        book.mark = price;
        if (book.pending != null) {
            PaperData.Order o = book.pending;
            boolean executable = "long".equals(o.side()) ? price <= o.limitPrice() : price >= o.limitPrice();
            if (executable) {
                book.pending = null;
                fill(book, o);
            }
        }
        Position p = book.position;
        if (p != null) {
            boolean isLong = "long".equals(p.side);
            if (p.pnl(price) <= -p.margin) finish(book, "liquidated");
            else if (p.stop != null && (isLong ? price <= p.stop : price >= p.stop)) finish(book, "stop_loss");
            else if (p.target != null && (isLong ? price >= p.target : price <= p.target)) finish(book, "take_profit");
        }
    }

    private long equity() {
        long equity = balance;
        for (Book b : books.values()) {
            if (b.pending != null) equity += b.pending.margin();
            if (b.position != null) equity += Math.max(0, b.position.margin + b.position.pnl(b.mark));
        }
        return equity;
    }

    private PaperData.Snapshot snapshot(Book b) {
        List<PaperData.Candle> candles = List.copyOf(b.candles);
        List<Long> prices = candles.stream().map(PaperData.Candle::close).toList();
        Position p = b.position;
        PaperData.Position position = p == null ? null : new PaperData.Position(p.side, p.quantity, p.leverage,
                p.entry, p.margin, p.pnl(b.mark), p.liquidation(), p.stop, p.target);
        // The book illustrates depth only: the simulator never routes orders into it.
        Random rng = new Random((b.mark << 32) + b.ticks ^ b.instrument.seed());
        long step = Math.max(1, b.mark / 250);
        List<PaperData.Level> bids = new ArrayList<>(), asks = new ArrayList<>();
        for (int i = 1; i <= 8; i++) {
            long bid = b.mark - i * step, ask = b.mark + i * step;
            if (bid >= 1) bids.add(new PaperData.Level(bid, 24 + rng.nextInt(296) + i * 19L));
            if (ask <= MAX_PRICE) asks.add(new PaperData.Level(ask, 24 + rng.nextInt(296) + i * 19L));
        }
        List<PaperData.Trade> tape = new ArrayList<>();
        for (int i = candles.size() - 1; i >= Math.max(0, candles.size() - 12); i--) {
            var c = candles.get(i);
            tape.add(new PaperData.Trade(c.close(), Math.max(1, c.volume()), c.close() >= c.open() ? "buy" : "sell"));
        }
        return new PaperData.Snapshot(b.mark, balance, equity(), prices, position,
                b.pending == null ? List.of() : List.of(b.pending), List.copyOf(b.events), candles,
                new PaperData.Depth(bids, asks), tape);
    }

    /** Reproducible, coherent OHLC history per instrument, ending at its starting mark. */
    static ArrayDeque<PaperData.Candle> history(Instrument instrument) {
        Random rng = new Random(instrument.seed());
        double s = Math.max(0.5, instrument.start() * instrument.volatility() / 2);
        double base = instrument.start() - 9 * s;
        long previous = Math.max(1, Math.round(base));
        long wick = Math.max(1, Math.round(s));
        double momentum = 0;
        ArrayDeque<PaperData.Candle> history = new ArrayDeque<>(HISTORY);
        for (int i = 0; i < HISTORY; i++) {
            momentum = momentum * 0.67 + (rng.nextDouble() * 5 - 2.5);
            long close = Math.max(1, Math.round(base + i * 0.10 * s + Math.sin(i / 5.4) * 7 * s
                    + Math.sin(i / 2.6) * 2 * s + momentum * s));
            if (i == HISTORY - 1) close = instrument.start();
            long high = Math.min(MAX_PRICE, Math.max(previous, close) + (1 + rng.nextInt(4)) * wick);
            long low = Math.max(1, Math.min(previous, close) - (1 + rng.nextInt(4)) * wick);
            long volume = 40 + rng.nextInt(310) + Math.round(Math.abs(close - previous) / s * 52);
            history.addLast(new PaperData.Candle(previous, high, low, close, volume));
            previous = close;
        }
        return history;
    }

    private static String string(JsonElement element) {
        return element instanceof JsonPrimitive p && p.isString() ? p.getAsString() : null;
    }

    private static Long optional(JsonObject body, String field) {
        if (!body.has(field) || body.get(field).isJsonNull()) return null;
        Long value = integer(body, field, 1, MAX_PRICE);
        if (value == null) throw new IllegalArgumentException(field);
        return value;
    }

    private static Long integer(JsonObject body, String field, long min, long max) {
        if (!(body.get(field) instanceof JsonPrimitive p) || !p.isNumber()) return null;
        try {
            long value = p.getAsBigDecimal().longValueExact();
            return value < min || value > max ? null : value;
        } catch (ArithmeticException | NumberFormatException e) {
            return null;
        }
    }
}
