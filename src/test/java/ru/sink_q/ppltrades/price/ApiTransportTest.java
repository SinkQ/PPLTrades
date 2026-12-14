package ru.sink_q.ppltrades.price;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import ru.sink_q.ppltrades.PpltradesConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** Проверка разбора адресов прокси (запуск: gradlew testApiTransport, входит в gradlew test). */
public final class ApiTransportTest {
    private static int failures;

    public static void main(String[] args) throws Exception {
        MapPreviewTest.run();
        AvatarCacheTest.run();
        String challenge = "0123456789abcdef0123456789abcdef01234567";
        String nonce = "000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f";
        if (!"9adc201261739e42e1bee1e8eb5d91ec5d7de7c3".equals(AuthProof.derive(challenge, nonce))
                || !AuthProof.newNonce().matches("[0-9a-f]{64}")
                || AuthProof.derive(challenge, AuthProof.newNonce()).equals(AuthProof.derive(challenge, nonce))) {
            throw new AssertionError("Unexpected Mojang proof or nonce");
        }
        try {
            AuthProof.derive("invalid", nonce);
            throw new AssertionError("Invalid challenge accepted");
        } catch (IllegalArgumentException expected) {
            // Required before Mojang is contacted.
        }
        JsonObject rejectedPair = new JsonObject();
        rejectedPair.addProperty("error", "pairing not found");
        if (PriceApi.siteLoginStatus(404, null) != 501
                || PriceApi.siteLoginStatus(404, rejectedPair) != 404
                || PriceApi.siteLoginStatus(403, null) != 403
                || PriceApi.siteLoginStatus(200, null) != 200) {
            throw new AssertionError("A missing site-login route must not look like an expired code");
        }
        expect("127.0.0.1:10809", InetSocketAddress.createUnresolved("127.0.0.1", 10809));
        expect("http://127.0.0.1:7890/", InetSocketAddress.createUnresolved("127.0.0.1", 7890));
        expect(" http://user@proxy.local:3128 ", InetSocketAddress.createUnresolved("proxy.local", 3128));
        expect("socks-gateway.example.org:3128",
                InetSocketAddress.createUnresolved("socks-gateway.example.org", 3128));
        expect("socks5://127.0.0.1:1080", null); // java.net.http не умеет SOCKS
        expect("http://proxy.local:3128/path", null);
        expect("127.0.0.1", null);
        expect("http://:80", null);
        testMojangUsesConfiguredHttpProxy();
        testBuiltinMirror();
        testOfficialLoginOrigins();
        testReorderedMirrors();
        testHttpGatewayFallback();
        testSendBytesLimit();
        testSpotPilotPinning();
        FinancialAuthTest.run();

        InetSocketAddress system = ApiTransport.detectSystemProxy();
        System.out.println("system proxy on this machine: " + (system == null ? "none" : system));

        if (failures > 0) {
            throw new AssertionError(failures + " proxy parsing check(s) failed");
        }
        System.out.println("ApiTransportTest: OK");
    }

    private static void testSpotPilotPinning() throws Exception {
        String pilot = "https://trade-beta.example";
        if (!pilot.equals(SpotPilotTarget.normalize(" HTTPS://TRADE-BETA.EXAMPLE:443/ "))) {
            throw new AssertionError("Wrong pilot origin normalization");
        }
        for (String invalid : List.of(
                "", PpltradesConfig.DEFAULT_API_URL, PpltradesConfig.BUILTIN_MIRROR_URLS.getFirst(),
                "http://trade-beta.example", "https://trade-beta.example:0", "https://trade-beta.example:65536",
                "https://user@trade-beta.example", pilot + "/v1/exchange", pilot + "?x=y", pilot + "#x")) {
            if (!SpotPilotTarget.normalize(invalid).isEmpty()) {
                throw new AssertionError("Invalid pilot origin accepted: " + invalid);
            }
        }
        var configDir = Files.createTempDirectory("ppltrades-pilot-config-");
        var file = configDir.resolve(SpotPilotTarget.FILE);
        try {
            if (!PpltradesConfig.DEFAULT_API_URL.equals(SpotPilotTarget.configured(configDir, null))) {
                throw new AssertionError("A fresh installation must use the pinned official exchange");
            }
            Files.writeString(file, pilot + System.lineSeparator());
            if (!pilot.equals(SpotPilotTarget.configured(configDir, null))
                    || !SpotPilotTarget.configured(configDir, "http://wrong.example").isEmpty()) {
                throw new AssertionError("Unexpected pilot config precedence or fallback");
            }
            Files.writeString(file, pilot + " ".repeat(512));
            if (!SpotPilotTarget.configured(configDir, null).isEmpty()) {
                throw new AssertionError("Oversized pilot configuration was accepted");
            }
        } finally {
            Files.deleteIfExists(file);
            Files.delete(configDir);
        }
        if (!SpotPilotTarget.allows("/v1/exchange/preview", true)
                || !SpotPilotTarget.allows("/v1/config", false)
                || !SpotPilotTarget.allows("/v1/exchange/wallet", false)
                || !SpotPilotTarget.allows("/v1/exchange/wallet/withdrawals", true)
                || !SpotPilotTarget.allows("/v1/exchange/wallet/deposit-notices", true)
                || SpotPilotTarget.allows("/v1/exchange/wallet/deposit-notices", false)
                || SpotPilotTarget.publicRead("/v1/exchange/wallet/deposit-notices")
                || !SpotPilotTarget.allows("/v1/exchange/offerings/1/preview", true)
                || !SpotPilotTarget.allows("/v1/exchange/offerings/2/buy", true)
                || SpotPilotTarget.allows("/v1/exchange/offerings/0/buy", true)
                || SpotPilotTarget.allows("/v1/exchange/offerings/2/buy", false)
                || SpotPilotTarget.allows("/v1/exchange/wallet/deposits", true)
                || SpotPilotTarget.allows("/v1/admin/exchange/custody", true)
                || !SpotPilotTarget.allows("/v1/exchange/account", false)
                || SpotPilotTarget.allows("/v1/exchange/account", true)
                || !SpotPilotTarget.allows("/v1/exchange/orders", true)
                || !SpotPilotTarget.allows("/v1/exchange/orders/1/cancel", true)
                || !SpotPilotTarget.allows("/v1/exchange/market?symbol=YLW&depth=10", false)
                || !SpotPilotTarget.allows("/v1/exchange/candles?symbol=YLW&interval=1h&limit=200", false)
                || !SpotPilotTarget.allows("/v1/exchange/orders?limit=20", false)
                || !SpotPilotTarget.publicRead("/v1/exchange/candles?symbol=YLW&interval=1h")
                || !SpotPilotTarget.publicRead("/v1/exchange/instruments")
                || SpotPilotTarget.publicRead("/v1/exchange/market?symbol=YLW&depth=10")
                || SpotPilotTarget.publicRead("/v1/exchange/wallet")
                || SpotPilotTarget.allows("/v1/admin/exchange/orders/1/cancel", true)
                || SpotPilotTarget.allows("/v1/exchange/candles?symbol=YLW&interval=1h", true)
                || SpotPilotTarget.allows("/v1/exchange/orders/1/cancel?target=other", true)) {
            throw new AssertionError("Invalid pilot request scope");
        }
        try {
            ApiTransport.sendSpotPilot(pilot, ignored -> HttpRequest.newBuilder(
                    URI.create("https://another.example/v1/exchange/orders")).GET().build());
            throw new AssertionError("A request changing origin was accepted");
        } catch (IOException expected) {
            if (!expected.getMessage().contains("changed origin")) {
                throw expected;
            }
        }
    }

    private static void testBuiltinMirror() {
        var config = PpltradesConfig.get();
        String builtin = "https://ppltrades.chickenkiller.com";
        String user = "https://user-mirror.example.org";
        List<String> oldMirrors = config.mirrorUrls;
        String oldApi = config.apiUrl;
        try {
            if (!PpltradesConfig.DEFAULT_API_URL.equals(PpltradesConfig.activeApiUrl())) {
                throw new AssertionError("Test expects the default apiUrl");
            }
            if (!PpltradesConfig.BUILTIN_MIRROR_URLS.equals(List.of(builtin))
                    || !PpltradesConfig.isSecureApiUrl(builtin)) {
                throw new AssertionError("Unexpected built-in mirror list");
            }
            config.mirrorUrls = List.of();
            if (!ApiTransport.baseUrls().equals(List.of(PpltradesConfig.DEFAULT_API_URL, builtin))) {
                throw new AssertionError("Built-in mirror missing with an empty mirror list: " + ApiTransport.baseUrls());
            }
            // User mirrors stay first; a user copy of the built-in mirror is not duplicated.
            config.mirrorUrls = List.of(user + "/", builtin + "/", "http://insecure.example.org");
            if (!ApiTransport.baseUrls().equals(List.of(PpltradesConfig.DEFAULT_API_URL, user, builtin))) {
                throw new AssertionError("Unexpected order with user mirrors: " + ApiTransport.baseUrls());
            }
            // A custom backend never sends its token to the official mirror.
            if (!PpltradesConfig.builtinMirrorsFor("https://my-backend.example.org").isEmpty()
                    || !PpltradesConfig.builtinMirrorsFor("https://PPLTrades.pages.dev/").equals(List.of(builtin))
                    || !PpltradesConfig.builtinMirrorsFor(null).isEmpty()) {
                throw new AssertionError("Built-in mirror must follow only the official apiUrl");
            }
            config.apiUrl = builtin + "/";
            config.mirrorUrls = List.of();
            if (!ApiTransport.baseUrls().equals(List.of(builtin)) || !builtin.equals(PpltradesConfig.activeApiUrl())) {
                throw new AssertionError("An in-game primary URL change should work without reloading");
            }
        } finally {
            config.mirrorUrls = oldMirrors;
            config.apiUrl = oldApi;
        }
    }

    private static void testOfficialLoginOrigins() {
        var config = PpltradesConfig.get();
        String oldApi = config.apiUrl;
        List<String> oldMirrors = config.mirrorUrls;
        String official = PpltradesConfig.DEFAULT_API_URL;
        String mirror = PpltradesConfig.BUILTIN_MIRROR_URLS.getFirst();
        String arbitrary = "https://not-official.example";
        try {
            ApiTransport.resetRoutes();
            config.apiUrl = mirror + "/";
            config.mirrorUrls = List.of(arbitrary, official + "/");
            if (!ApiTransport.siteLoginBases().equals(List.of(mirror, official))
                    || !PriceApi.validSiteLoginTarget(official, mirror, false)
                    || !PriceApi.validSiteLoginTarget(mirror, official, false)
                    || PriceApi.validSiteLoginTarget(official, mirror + ".example", false)
                    || PriceApi.validSiteLoginTarget(arbitrary, mirror, false)
                    || PriceApi.validSiteLoginTarget(official, mirror, true)
                    || !PriceApi.validSiteLoginTarget(ApiTransport.PREVIEW_BASE, ApiTransport.PREVIEW_BASE, true)) {
                throw new AssertionError("Untrusted login origin or unavailable verified mirror");
            }
        } finally {
            config.apiUrl = oldApi;
            config.mirrorUrls = oldMirrors;
        }
    }

    private static void testHttpGatewayFallback() throws Exception {
        var config = PpltradesConfig.get();
        String oldProxy = config.proxy;
        List<String> oldMirrors = config.mirrorUrls;
        String primary = PpltradesConfig.DEFAULT_API_URL;
        String mirror = PpltradesConfig.BUILTIN_MIRROR_URLS.getFirst();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                if (path.equals("/blocked")) exchange.getResponseHeaders().set("Content-Type", "text/html");
                if (path.equals("/forbidden")) exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(path.equals("/ok") ? 200 : 403, -1);
            }
        });
        server.start();
        try {
            config.proxy = "none";
            config.mirrorUrls = List.of();
            String loopback = "http://127.0.0.1:" + server.getAddress().getPort();
            ApiTransport.resetRoutes();
            var read = ApiTransport.send(null, base -> HttpRequest.newBuilder(
                    URI.create(loopback + (base.equals(primary) ? "/blocked" : "/ok"))).GET().build());
            if (!mirror.equals(read.base()) || read.http().statusCode() != 200) {
                throw new AssertionError("Gateway challenge should move public reads to the mirror");
            }
            ApiTransport.resetRoutes();
            var denied = ApiTransport.send(null, base -> HttpRequest.newBuilder(
                    URI.create(loopback + (base.equals(primary) ? "/forbidden" : "/ok"))).GET().build());
            var authenticated = ApiTransport.send(null, base -> HttpRequest.newBuilder(
                    URI.create(loopback + (base.equals(primary) ? "/blocked" : "/ok")))
                    .header("Authorization", "Bearer test").GET().build());
            if (denied.http().statusCode() != 403 || authenticated.http().statusCode() != 403) {
                throw new AssertionError("A real denial or authenticated request must not fall through");
            }
        } finally {
            server.stop(0);
            config.proxy = oldProxy;
            config.mirrorUrls = oldMirrors;
            ApiTransport.resetRoutes();
        }
    }

    private static void testReorderedMirrors() throws Exception {
        var config = PpltradesConfig.get();
        String primary = PpltradesConfig.activeApiUrl();
        String first = "https://first.example.org";
        String second = "https://second.example.org";
        String oldProxy = config.proxy;
        List<String> oldMirrors = config.mirrorUrls;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            boolean unavailable = "/unavailable".equals(exchange.getRequestURI().getPath());
            try (exchange) {
                exchange.getResponseHeaders().set("X-Test-Route",
                        exchange.getRequestURI().isAbsolute() ? "proxy" : "direct");
                exchange.sendResponseHeaders(unavailable ? 302 : 200, -1);
            }
        });
        server.start();
        try {
            config.proxy = "none";
            config.mirrorUrls = List.of(second, first);
            List<String> attempted = new ArrayList<>();
            String loopback = "http://127.0.0.1:" + server.getAddress().getPort();
            Function<String, HttpRequest> request = base -> {
                attempted.add(base);
                return HttpRequest.newBuilder(URI.create(loopback + (base.equals(primary) ? "/unavailable" : "/ok")))
                        .build();
            };
            if (!second.equals(ApiTransport.send(null, request).base()) || !attempted.equals(List.of(primary, second))) {
                throw new AssertionError("First request did not follow the configured mirror order");
            }
            attempted.clear();
            ApiTransport.send(null, request);
            if (!attempted.equals(List.of(second))) {
                throw new AssertionError("The last working mirror should be reused while addresses are unchanged");
            }
            config.mirrorUrls = List.of(first, second);
            ApiTransport.send(second, request);
            attempted.clear();
            if (!first.equals(ApiTransport.send(null, request).base()) || !attempted.equals(List.of(primary, first))) {
                throw new AssertionError("A request pinned to the old mirror masked the new mirror order");
            }

            config.proxy = loopback;
            var pinned = ApiTransport.sendOnce(first, request).http();
            var unpinned = ApiTransport.send(null, request).http();
            if (!"proxy".equals(pinned.headers().firstValue("X-Test-Route").orElse(null))
                    || !"proxy".equals(unpinned.headers().firstValue("X-Test-Route").orElse(null))) {
                throw new AssertionError("A cached direct connection bypassed the newly configured proxy");
            }
        } finally {
            server.stop(0);
            config.proxy = oldProxy;
            config.mirrorUrls = oldMirrors;
        }
    }

    private static void testSendBytesLimit() throws Exception {
        var config = PpltradesConfig.get();
        String oldProxy = config.proxy;
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] body = new byte["/big".equals(exchange.getRequestURI().getPath())
                    ? PriceApi.MAX_AVATAR_BYTES + 1 : 300];
            body[0] = (byte) 0x89;
            try (exchange) {
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            config.proxy = "none";
            String loopback = "http://127.0.0.1:" + server.getAddress().getPort();
            var small = ApiTransport.sendBytes(null,
                    base -> HttpRequest.newBuilder(URI.create(loopback + "/small")).build(), PriceApi.MAX_AVATAR_BYTES);
            if (small.statusCode() != 200 || small.body().length != 300 || small.body()[0] != (byte) 0x89) {
                throw new AssertionError("Binary body was not returned intact");
            }
            try {
                ApiTransport.sendBytes(null, base -> HttpRequest.newBuilder(URI.create(loopback + "/big")).build(),
                        PriceApi.MAX_AVATAR_BYTES);
                throw new AssertionError("Oversized binary body accepted");
            } catch (IOException expected) {
                // The size limit protects the game thread from decoding large images.
            }
        } finally {
            server.stop(0);
            config.proxy = oldProxy;
        }
    }

    private static void testMojangUsesConfiguredHttpProxy() throws Exception {
        var config = PpltradesConfig.get();
        String oldProxy = config.proxy;
        try (var proxy = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            proxy.setSoTimeout(5000);
            config.proxy = "http://127.0.0.1:" + proxy.getLocalPort();
            var connect = CompletableFuture.supplyAsync(() -> {
                try (var socket = proxy.accept()) {
                    socket.setSoTimeout(5000);
                    var in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
                    String requestLine = in.readLine();
                    String header;
                    while ((header = in.readLine()) != null && !header.isEmpty()) {
                        if (header.contains("fixture-only")) {
                            throw new AssertionError("Join payload appeared outside the encrypted HTTPS tunnel");
                        }
                    }
                    socket.getOutputStream().write(
                            "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
                    return requestLine;
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            try {
                ApiTransport.joinMojang("{\"accessToken\":\"fixture-only\"}");
                throw new AssertionError("Mojang join bypassed the rejected proxy tunnel");
            } catch (IOException expected) {
                // Proxy refused CONNECT: a configured route must not silently switch to direct.
            }
            String request = connect.get(6, TimeUnit.SECONDS);
            if (!"CONNECT sessionserver.mojang.com:443 HTTP/1.1".equals(request)) {
                throw new AssertionError("Unexpected proxy tunnel target: " + request);
            }
        } finally {
            config.proxy = oldProxy;
        }
    }

    private static void expect(String input, InetSocketAddress expected) {
        InetSocketAddress actual = ApiTransport.parseProxy(input);
        if (!Objects.equals(actual, expected)) {
            failures++;
            System.out.println("FAIL parseProxy(\"" + input + "\") = " + actual + ", expected " + expected);
        }
    }
}
