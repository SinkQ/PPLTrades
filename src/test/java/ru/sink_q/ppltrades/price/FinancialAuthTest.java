package ru.sink_q.ppltrades.price;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

final class FinancialAuthTest {
    private static final FinancialAuth.Binding FIRST = new FinancialAuth.Binding(
            "https://exchange.example", UUID.fromString("12345678-9abc-4def-8123-456789abcdef"));
    private static final FinancialAuth.Binding OTHER_ORIGIN = new FinancialAuth.Binding(
            "https://mirror.example", FIRST.profile());
    private static final FinancialAuth.Binding OTHER_ACCOUNT = new FinancialAuth.Binding(
            FIRST.origin(), UUID.fromString("01234567-89ab-4cde-8012-3456789abcde"));

    static void run() throws Exception {
        var responseStatus = new AtomicInteger(200);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(responseStatus.get(), -1);
            }
        });
        server.start();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort())).build();
            FinancialAuth.Request send = bearer -> client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString());
            testBindingAndExpiry(send);
            testInvalidProof(send);
            testRetries(send, responseStatus);
        } finally {
            server.stop(0);
        }
    }

    private static void testBindingAndExpiry(FinancialAuth.Request send) throws Exception {
        var clock = new AtomicLong();
        var auth = new FinancialAuth(clock::get);
        var issued = new AtomicInteger();
        var used = new ArrayList<String>();
        FinancialAuth.Request observe = bearer -> {
            used.add(bearer);
            return send.send(bearer);
        };
        FinancialAuth.Proof first = () -> proof(FIRST, "financial." + issued.incrementAndGet());
        auth.send(FIRST, () -> true, first, observe, true);
        clock.set(TimeUnit.MINUTES.toNanos(9) - 1);
        auth.send(FIRST, () -> true, first, observe, true);
        clock.incrementAndGet();
        auth.send(FIRST, () -> true, first, observe, true);
        auth.send(OTHER_ORIGIN, () -> true,
                () -> proof(OTHER_ORIGIN, "financial." + issued.incrementAndGet()), observe, true);
        auth.send(FIRST, () -> true, first, observe, true);
        auth.send(OTHER_ACCOUNT, () -> true,
                () -> proof(OTHER_ACCOUNT, "financial." + issued.incrementAndGet()), observe, true);
        if (!used.equals(List.of("financial.1", "financial.1", "financial.2", "financial.3",
                "financial.4", "financial.5"))) {
            throw new AssertionError("Unexpected token reuse, expiry, or target/account binding: " + used);
        }
        var current = new AtomicBoolean(true);
        expectFailure(409, () -> auth.send(FIRST, current::get, () -> {
            current.set(false);
            return proof(FIRST, "financial.stale");
        }, bearer -> { throw new AssertionError("Dispatched after binding changed"); }, false));
        current.set(true);
        auth.send(FIRST, current::get, first, observe, true);
        if (!used.getLast().equals("financial.6")) {
            throw new AssertionError("Cached a proof after the binding changed");
        }
        expectFailure(409, () -> auth.send(FIRST, () -> false,
                () -> { throw new AssertionError("Started proof for stale request"); },
                bearer -> { throw new AssertionError("Dispatched for stale request"); }, false));
        expectFailure(0, () -> auth.send(FIRST, current::get, first, bearer -> {
            current.set(false);
            return send.send(bearer);
        }, false));
        current.set(true);
        auth.send(FIRST, current::get, first, observe, true);
        if (!used.getLast().equals("financial.7")) {
            throw new AssertionError("Reused a bearer after losing the binding during dispatch");
        }
    }

    private static void testInvalidProof(FinancialAuth.Request send) throws Exception {
        var clock = new AtomicLong();
        var auth = new FinancialAuth(clock::get);
        var regular = proof(FIRST, "regular-token");
        regular.remove("scope");
        expectFailure(502, () -> auth.send(FIRST, () -> true, () -> regular,
                bearer -> { throw new AssertionError("Accepted a standard bearer"); }, false));
        expectFailure(502, () -> auth.send(FIRST, () -> true,
                () -> { throw new AssertionError("Ignored auth backoff"); }, send, true));

        clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
        expectFailure(401, () -> auth.send(FIRST, () -> true, () -> proof(OTHER_ACCOUNT, "financial.wrong"),
                bearer -> { throw new AssertionError("Accepted a bearer issued for another account"); }, true));
        clock.addAndGet(TimeUnit.SECONDS.toNanos(30));
        var tooLong = proof(FIRST, "financial.long");
        tooLong.addProperty("expiresIn", 86_400);
        expectFailure(502, () -> auth.send(FIRST, () -> true, () -> tooLong,
                bearer -> { throw new AssertionError("Accepted an overlong bearer"); }, false));
        if (auth.send(OTHER_ORIGIN, () -> true, () -> proof(OTHER_ORIGIN, "financial.other"), send, false)
                .statusCode() != 200) {
            throw new AssertionError("Backoff crossed origins");
        }
    }

    private static void testRetries(FinancialAuth.Request send, AtomicInteger responseStatus) throws Exception {
        var auth = new FinancialAuth(System::nanoTime);
        var issued = new AtomicInteger();
        var used = new ArrayList<String>();
        FinancialAuth.Proof mint = () -> proof(FIRST, "financial." + issued.incrementAndGet());
        FinancialAuth.Request observe = bearer -> {
            used.add(bearer);
            return send.send(bearer);
        };
        responseStatus.set(401);
        if (auth.send(FIRST, () -> true, mint, observe, true).statusCode() != 401
                || !used.equals(List.of("financial.1", "financial.2"))) {
            throw new AssertionError("An unauthorized read must refresh exactly once");
        }
        expectFailure(401, () -> auth.send(FIRST, () -> true, mint, observe, true));
        if (issued.get() != 2 || used.size() != 2) {
            throw new AssertionError("Repeated read denial must back off");
        }

        var writes = new FinancialAuth(System::nanoTime);
        if (writes.send(FIRST, () -> true, mint, observe, false).statusCode() != 401 || used.size() != 3) {
            throw new AssertionError("An unauthorized write must never replay");
        }
        responseStatus.set(200);
        writes.send(FIRST, () -> true, mint, observe, false);
        if (!used.getLast().equals("financial.4")) {
            throw new AssertionError("The next explicit write must get a fresh token");
        }
        try {
            writes.send(FIRST, () -> true, mint, bearer -> {
                used.add(bearer);
                throw new IOException("lost response");
            }, false);
            throw new AssertionError("Must surface an ambiguous write failure");
        } catch (IOException expected) {
            if (used.size() != 5) throw new AssertionError("Ambiguous write replayed");
        }
        responseStatus.set(403);
        var forbidden = new FinancialAuth(System::nanoTime);
        if (forbidden.send(FIRST, () -> true, mint, observe, true).statusCode() != 403 || used.size() != 6) {
            throw new AssertionError("A forbidden read must not refresh");
        }
        responseStatus.set(200);
    }

    private static JsonObject proof(FinancialAuth.Binding target, String token) {
        var json = new JsonObject();
        json.addProperty("uuid", target.account());
        json.addProperty("scope", "financial");
        json.addProperty("expiresIn", 600);
        json.addProperty("token", token);
        return json;
    }

    @FunctionalInterface
    private interface Operation {
        void run() throws Exception;
    }

    private static void expectFailure(int status, Operation operation) throws Exception {
        try {
            operation.run();
            throw new AssertionError("Expected financial auth failure " + status);
        } catch (AuthProof.Failure failure) {
            if (failure.status != status) throw failure;
        }
    }
}
