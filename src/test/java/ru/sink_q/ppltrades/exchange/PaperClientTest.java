package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Run with the repository's Java test-task conventions. */
public final class PaperClientTest {
    private static final String ORIGIN = "http://127.0.0.1:8788";
    private static final String COOKIE = "fixture_session_123";
    private static final String SNAPSHOT = """
            {"mark":100,"balance":10000,"equity":10000,"prices":[100],
             "position":null,"orders":[],"events":[
               {"kind":"cancelled","side":"long","quantity":1,"price":90,"pnl":0}]}
            """;

    private PaperClientTest() {
    }

    public static void main(String[] args) throws Exception {
        cookieContinuityAndNoSystemProxy();
        requestsAreSerializedAcrossScreenReopen();
        redirectsAreNotFollowed();
        malformedSnapshotIsRejected();
        failedRefreshPreservesSession();
        oversizedResponseIsRejected();
        snapshotValidation();
        marketSnapshotSchema();
        optionalMarketSchemaValidation();
        System.out.println("PaperClientTest: OK");
    }

    private static void cookieContinuityAndNoSystemProxy() throws Exception {
        AtomicInteger redirectHits = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/v1/site-paper", exchange -> {
            try (exchange) {
                String origin = exchange.getRequestHeaders().getFirst("Origin");
                if (!ORIGIN.equals(origin)) {
                    respond(exchange, 400, "");
                    return;
                }
                if ("GET".equals(exchange.getRequestMethod())) {
                    exchange.getResponseHeaders().add("Set-Cookie",
                            "other_cookie=ignored; Path=/");
                    exchange.getResponseHeaders().add("Set-Cookie",
                            "ppltrades_paper=" + COOKIE + "; HttpOnly; SameSite=Strict; Path=/v1/site-paper");
                    respond(exchange, 200, SNAPSHOT);
                    return;
                }
                if (!"POST".equals(exchange.getRequestMethod())
                        || !("ppltrades_paper=" + COOKIE).equals(
                        exchange.getRequestHeaders().getFirst("Cookie"))
                        || !"application/json".equals(exchange.getRequestHeaders().getFirst("Content-Type"))) {
                    respond(exchange, 400, "");
                    return;
                }
                String body = new String(readBody(exchange.getRequestBody()), StandardCharsets.UTF_8);
                if (!"{\"action\":\"tick\",\"price\":101}".equals(body)) {
                    respond(exchange, 400, "");
                    return;
                }
                respond(exchange, 200, SNAPSHOT);
            }
        });
        server.createContext("/redirect-target", exchange -> {
            redirectHits.incrementAndGet();
            try (exchange) {
                respond(exchange, 200, SNAPSHOT);
            }
        });
        server.start();

        ProxySelector oldSelector = ProxySelector.getDefault();
        ProxySelector.setDefault(new ProxySelector() {
            @Override
            public List<Proxy> select(URI uri) {
                throw new AssertionError("PaperClient consulted the system proxy selector");
            }

            @Override
            public void connectFailed(URI uri, SocketAddress address, IOException failure) {
                throw new AssertionError("PaperClient attempted a proxy connection");
            }
        });
        try {
            PaperClient paper = new PaperClient(endpoint(server));
            PaperClient.Result get = paper.get().get(6, TimeUnit.SECONDS);
            if (get.status() != 200 || get.snapshot() == null
                    || get.snapshot().events().size() != 1
                    || !"cancelled".equals(get.snapshot().events().getFirst().kind())) {
                throw new AssertionError("GET did not return the validated snapshot and cookie");
            }

            JsonObject body = new JsonObject();
            body.addProperty("action", "tick");
            body.addProperty("price", 101);
            PaperClient.Result post = paper.post(body).get(6, TimeUnit.SECONDS);
            if (post.status() != 200 || post.snapshot() == null) {
                throw new AssertionError("POST did not reuse the GET cookie");
            }
            if (redirectHits.get() != 0) {
                throw new AssertionError("A local request followed a redirect");
            }
        } finally {
            ProxySelector.setDefault(oldSelector);
            server.stop(0);
        }
    }

    private static void requestsAreSerializedAcrossScreenReopen() throws Exception {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger gets = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/v1/site-paper", exchange -> {
            try (exchange) {
                if (!ORIGIN.equals(exchange.getRequestHeaders().getFirst("Origin"))) {
                    respond(exchange, 400, "");
                    return;
                }
                if ("GET".equals(exchange.getRequestMethod())) {
                    int getNumber = gets.incrementAndGet();
                    String cookie = exchange.getRequestHeaders().getFirst("Cookie");
                    if ((getNumber == 1 && cookie != null)
                            || (getNumber > 1 && !("ppltrades_paper=" + COOKIE).equals(cookie))) {
                        order.add("GET-without-session");
                        respond(exchange, 409, "");
                        return;
                    }
                    order.add("GET");
                    if (getNumber == 1) {
                        try {
                            Thread.sleep(100);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            respond(exchange, 500, "");
                            return;
                        }
                    }
                    exchange.getResponseHeaders().add("Set-Cookie", "ppltrades_paper=" + COOKIE + "; Path=/");
                    respond(exchange, 200, SNAPSHOT);
                    return;
                }
                if (!"POST".equals(exchange.getRequestMethod())
                        || !("ppltrades_paper=" + COOKIE).equals(
                        exchange.getRequestHeaders().getFirst("Cookie"))) {
                    order.add("POST-without-session");
                    respond(exchange, 409, "");
                    return;
                }
                order.add("POST");
                respond(exchange, 200, SNAPSHOT);
            }
        });
        server.start();
        try {
            PaperClient paper = new PaperClient(endpoint(server));
            JsonObject body = new JsonObject();
            body.addProperty("action", "close");

            // Model closing the screen during POST and immediately reopening it.
            var firstGet = paper.get();
            var post = paper.post(body);
            var reopenedGet = paper.get();
            CompletableFuture.allOf(firstGet, post, reopenedGet).get(6, TimeUnit.SECONDS);
            if (firstGet.get().status() != 200 || post.get().status() != 200 || reopenedGet.get().status() != 200
                    || !List.of("GET", "POST", "GET").equals(order)) {
                throw new AssertionError("Requests were not serialized with session continuity: " + order);
            }
        } finally {
            server.stop(0);
        }
    }

    private static void redirectsAreNotFollowed() throws Exception {
        AtomicInteger targetHits = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/v1/site-paper", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Location", "/redirect-target");
                exchange.sendResponseHeaders(302, -1);
            }
        });
        server.createContext("/redirect-target", exchange -> {
            targetHits.incrementAndGet();
            try (exchange) {
                respond(exchange, 200, SNAPSHOT);
            }
        });
        server.start();
        try {
            PaperClient.Result result = new PaperClient(endpoint(server)).get().get(6, TimeUnit.SECONDS);
            if (result.status() != 302 || result.snapshot() != null || targetHits.get() != 0) {
                throw new AssertionError("Redirect was followed or hidden");
            }
        } finally {
            server.stop(0);
        }
    }

    private static void malformedSnapshotIsRejected() throws Exception {
        HttpServer server = server();
        server.createContext("/v1/site-paper", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Set-Cookie", "ppltrades_paper=" + COOKIE + "; Path=/");
                respond(exchange, 200, "{\"mark\":100}");
            }
        });
        server.start();
        try {
            PaperClient.Result result = new PaperClient(endpoint(server)).get().get(6, TimeUnit.SECONDS);
            if (result.status() != 0 || result.snapshot() != null) {
                throw new AssertionError("Malformed snapshot was accepted");
            }
        } finally {
            server.stop(0);
        }
    }

    private static void failedRefreshPreservesSession() throws Exception {
        AtomicInteger gets = new AtomicInteger();
        HttpServer server = server();
        server.createContext("/v1/site-paper", exchange -> {
            try (exchange) {
                int count = gets.incrementAndGet();
                if (!"GET".equals(exchange.getRequestMethod())
                        || count > 1 && !("ppltrades_paper=" + COOKIE).equals(
                        exchange.getRequestHeaders().getFirst("Cookie"))) {
                    respond(exchange, 409, "");
                    return;
                }
                exchange.getResponseHeaders().add("Set-Cookie", "ppltrades_paper=" + COOKIE + "; Path=/");
                respond(exchange, 200, count == 2 ? "{\"mark\":100}" : SNAPSHOT);
            }
        });
        server.start();
        try {
            PaperClient paper = new PaperClient(endpoint(server));
            JsonObject action = new JsonObject();
            action.addProperty("action", "close");
            if (paper.post(action).get(6, TimeUnit.SECONDS).status() != 0 || gets.get() != 0) {
                throw new AssertionError("POST without an established cookie reached the server");
            }
            if (paper.get().get(6, TimeUnit.SECONDS).status() != 200
                    || paper.get().get(6, TimeUnit.SECONDS).status() != 0
                    || paper.get().get(6, TimeUnit.SECONDS).status() != 200) {
                throw new AssertionError("A bad refresh silently discarded the existing paper session");
            }
        } finally {
            server.stop(0);
        }
    }

    private static void oversizedResponseIsRejected() throws Exception {
        HttpServer server = server();
        server.createContext("/v1/site-paper", exchange -> {
            try (exchange) {
                exchange.getResponseHeaders().add("Set-Cookie", "ppltrades_paper=" + COOKIE + "; Path=/");
                respond(exchange, 200, " ".repeat(65_537) + SNAPSHOT);
            }
        });
        server.start();
        try {
            var result = new PaperClient(endpoint(server)).get().get(6, TimeUnit.SECONDS);
            if (result.status() != 0 || result.snapshot() != null) {
                throw new AssertionError("An oversized response was accepted");
            }
        } finally {
            server.stop(0);
        }
    }

    private static void snapshotValidation() {
        for (String invalid : List.of(
                SNAPSHOT.replace("\"mark\":100", "\"mark\":\"100\""),
                SNAPSHOT.replace("\"mark\":100", "\"mark\":100.5"),
                SNAPSHOT.replace("\"mark\":100", "\"mark\":101"),
                SNAPSHOT.replace("\"mark\":100", "\"mark\":100,\"mark\":100"),
                SNAPSHOT.replace("[100]", "[]"),
                SNAPSHOT + "{}")) {
            try {
                PaperData.parse(invalid);
                throw new AssertionError("Invalid snapshot accepted");
            } catch (IllegalArgumentException expected) {
                // Reject the whole response rather than displaying partially trustworthy state.
            }
        }
        var snapshot = PaperData.parse(SNAPSHOT);
        try {
            snapshot.prices().add(200L);
            throw new AssertionError("Parsed history is mutable");
        } catch (UnsupportedOperationException expected) {
            // Screen rendering cannot mutate backend snapshots.
        }
    }

    private static void marketSnapshotSchema() {
        String full = SNAPSHOT.replace("\"position\"",
                "\"candles\":[{\"open\":98,\"high\":105,\"low\":97,\"close\":100,\"volume\":123}],"
                        + "\"depth\":{\"bids\":[{\"price\":99,\"quantity\":12}],"
                        + "\"asks\":[{\"price\":101,\"quantity\":13}]},"
                        + "\"tape\":[{\"price\":100,\"quantity\":2,\"side\":\"buy\"}],\"position\"");
        var snapshot = PaperData.parse(full);
        if (!List.of(new PaperData.Candle(98, 105, 97, 100, 123)).equals(snapshot.candles())
                || !List.of(new PaperData.Level(99, 12)).equals(snapshot.depth().bids())
                || !List.of(new PaperData.Level(101, 13)).equals(snapshot.depth().asks())
                || !List.of(new PaperData.Trade(100, 2, "buy")).equals(snapshot.tape())
                || !snapshot.orders().isEmpty()) {
            throw new AssertionError("Optional market data did not parse without altering orders");
        }
        assertImmutable(snapshot.candles()::clear, "Parsed candles are mutable");
        assertImmutable(snapshot.depth().bids()::clear, "Parsed bids are mutable");
        assertImmutable(snapshot.depth().asks()::clear, "Parsed asks are mutable");
        assertImmutable(snapshot.tape()::clear, "Parsed tape is mutable");

        var legacy = PaperData.parse(SNAPSHOT);
        if (!List.of(new PaperData.Candle(100, 100, 100, 100, 0)).equals(legacy.candles())
                || !legacy.depth().bids().isEmpty() || !legacy.depth().asks().isEmpty()
                || !legacy.tape().isEmpty() || !legacy.orders().isEmpty()) {
            throw new AssertionError("Legacy snapshots did not get honest candles and empty optional data");
        }
        var oldConstructor = new PaperData.Snapshot(100, 10, 10, List.of(100L), null, List.of(), List.of());
        if (!legacy.candles().equals(oldConstructor.candles())
                || !oldConstructor.depth().bids().isEmpty() || !oldConstructor.tape().isEmpty()) {
            throw new AssertionError("The original Snapshot constructor is not backward compatible");
        }

        // Exercise all declared cardinality limits together to cover the existing JSON size/node budgets.
        String candles = String.join(",", Collections.nCopies(96,
                "{\"open\":100,\"high\":100,\"low\":100,\"close\":100,\"volume\":1000000000}"));
        String levels = String.join(",", Collections.nCopies(32, "{\"price\":1000000,\"quantity\":1}"));
        String tape = String.join(",", Collections.nCopies(32,
                "{\"price\":1,\"quantity\":1000000000,\"side\":\"sell\"}"));
        String maximum = SNAPSHOT.replace("\"position\"",
                "\"candles\":[" + candles + "],\"depth\":{\"bids\":[" + levels + "],\"asks\":[" + levels
                        + "]},\"tape\":[" + tape + "],\"position\"");
        var bounded = PaperData.parse(maximum);
        if (bounded.candles().size() != 96 || bounded.depth().bids().size() != 32
                || bounded.depth().asks().size() != 32 || bounded.tape().size() != 32) {
            throw new AssertionError("Maximum supported market snapshot was rejected or truncated");
        }
    }

    private static void optionalMarketSchemaValidation() {
        String candle = "{\"open\":99,\"high\":101,\"low\":98,\"close\":100,\"volume\":0}";
        String withCandles = SNAPSHOT.replace("\"position\"", "\"candles\":[" + candle + "],\"position\"");
        for (String invalid : List.of(
                SNAPSHOT.replace("\"position\"", "\"candles\":[],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"candles\":[{\"open\":99,\"high\":98,\"low\":97,"
                        + "\"close\":100,\"volume\":0}],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"candles\":[{\"open\":99,\"high\":101,\"low\":98,"
                        + "\"close\":99,\"volume\":0}],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"candles\":[{\"open\":99,\"high\":101,\"low\":98,"
                        + "\"close\":100,\"volume\":1000000001}],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"candles\":[{\"open\":99,\"high\":101,\"low\":98,"
                        + "\"close\":100,\"volume\":-1}],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"candles\":[{\"open\":1000001,\"high\":1000001,"
                        + "\"low\":1000001,\"close\":100,\"volume\":0}],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"candles\":[{\"open\":\"99\",\"high\":101,\"low\":98,"
                        + "\"close\":100,\"volume\":0}],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"candles\":{},\"position\""),
                withCandles.replace("\"candles\":[", "\"candles\":[{\"open\":99,\"open\":99},"),
                SNAPSHOT.replace("\"position\"", "\"depth\":{\"bids\":[]},\"position\""),
                SNAPSHOT.replace("\"position\"", "\"depth\":[],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"depth\":{\"bids\":[{\"price\":0,\"quantity\":1}],"
                        + "\"asks\":[]},\"position\""),
                SNAPSHOT.replace("\"position\"", "\"depth\":{\"bids\":[{\"price\":1,\"quantity\":0}],"
                        + "\"asks\":[]},\"position\""),
                SNAPSHOT.replace("\"position\"", "\"depth\":{\"bids\":[{\"price\":1,\"quantity\":1000000001}],"
                        + "\"asks\":[]},\"position\""),
                SNAPSHOT.replace("\"position\"", "\"tape\":[{\"price\":1,\"quantity\":1,\"side\":\"long\"}],"
                        + "\"position\""),
                SNAPSHOT.replace("\"position\"", "\"tape\":[{\"price\":1000001,\"quantity\":1,"
                        + "\"side\":\"buy\"}],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"tape\":[{\"price\":1,\"quantity\":0,"
                        + "\"side\":\"buy\"}],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"tape\":[{\"price\":1,\"quantity\":1000000001,"
                        + "\"side\":\"sell\"}],\"position\""),
                SNAPSHOT.replace("\"position\"", "\"tape\":{},\"position\""))) {
            assertRejected(invalid);
        }

        assertRejected(SNAPSHOT.replace("\"position\"", "\"candles\":[" + String.join(",",
                Collections.nCopies(97, candle)) + "],\"position\""));
        assertRejected(SNAPSHOT.replace("\"position\"", "\"depth\":{\"bids\":[],\"bids\":[],\"asks\":[]},"
                + "\"position\""));
        assertRejected(SNAPSHOT.replace("\"position\"", "\"tape\":[" + String.join(",",
                Collections.nCopies(33, "{\"price\":1,\"quantity\":1,\"side\":\"buy\"}")) + "],\"position\""));
        assertRejected(SNAPSHOT.replace("\"position\"", "\"depth\":{\"bids\":[" + String.join(",",
                Collections.nCopies(33, "{\"price\":1,\"quantity\":1}")) + "],\"asks\":[]},\"position\""));
    }

    private static void assertRejected(String invalid) {
        try {
            PaperData.parse(invalid);
            throw new AssertionError("Invalid snapshot accepted");
        } catch (IllegalArgumentException expected) {
            // Invalid optional schema rejects the entire snapshot.
        }
    }

    private static void assertImmutable(Runnable mutation, String message) {
        try {
            mutation.run();
            throw new AssertionError(message);
        } catch (UnsupportedOperationException expected) {
            // Snapshot collections are immutable through every accessor.
        }
    }

    private static HttpServer server() throws IOException {
        return HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    }

    private static URI endpoint(HttpServer server) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/site-paper");
    }

    private static byte[] readBody(java.io.InputStream input) throws IOException {
        try (input; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            input.transferTo(output);
            return output.toByteArray();
        }
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
