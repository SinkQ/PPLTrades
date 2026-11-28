package ru.sink_q.ppltrades.price;

import com.google.gson.JsonObject;
import ru.sink_q.ppltrades.PpltradesConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Проверка разбора адресов прокси (запуск: gradlew testApiTransport, входит в gradlew test). */
public final class ApiTransportTest {
    private static int failures;

    public static void main(String[] args) throws Exception {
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
        expect("socks5://127.0.0.1:1080", null); // java.net.http не умеет SOCKS
        expect("127.0.0.1", null);
        expect("http://:80", null);
        testMojangUsesConfiguredHttpProxy();

        InetSocketAddress system = ApiTransport.detectSystemProxy();
        System.out.println("system proxy on this machine: " + (system == null ? "none" : system));

        if (failures > 0) {
            throw new AssertionError(failures + " proxy parsing check(s) failed");
        }
        System.out.println("ApiTransportTest: OK");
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
