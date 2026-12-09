package ru.sink_q.ppltrades.exchange;

import com.google.gson.JsonObject;

import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Direct, loopback-only transport for the isolated local paper exchange. */
public final class PaperClient {
    private static final URI ENDPOINT = URI.create("http://127.0.0.1:8788/v1/site-paper");
    private static final String ORIGIN = "http://127.0.0.1:8788";
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
    private static final Pattern COOKIE_TOKEN = Pattern.compile("[A-Za-z0-9_-]{1,128}");
    private static final ProxySelector NO_PROXY = new ProxySelector() {
        @Override
        public List<Proxy> select(URI uri) {
            return List.of(Proxy.NO_PROXY);
        }

        @Override
        public void connectFailed(URI uri, SocketAddress address, java.io.IOException failure) {
            // Direct loopback requests have no proxy connection to report.
        }
    };

    private final URI endpoint;
    private final HttpClient client;
    /** The opaque simulator token exists only in this PaperClient instance. */
    private volatile String cookieToken;
    /** Serializes this instance's full request/response cycle without creating worker threads. */
    private CompletableFuture<Void> requestTail = CompletableFuture.completedFuture(null);

    public PaperClient() {
        this(ENDPOINT);
    }

    /** Package-private endpoint override for loopback-only transport tests. */
    PaperClient(URI endpoint) {
        this.endpoint = requireTestEndpoint(endpoint);
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(3))
                .version(HttpClient.Version.HTTP_1_1)
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(NO_PROXY)
                .build();
    }

    public record Result(int status, PaperData.Snapshot snapshot) {
    }

    /** Fetch and validate a simulator snapshot, establishing its process-local session cookie. */
    public CompletableFuture<Result> get() {
        return enqueue(this::getNow);
    }

    private CompletableFuture<Result> getNow() {
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint)
                .timeout(REQUEST_TIMEOUT)
                .header("Origin", ORIGIN)
                .header("Accept", "application/json")
                .GET();
        String cookie = cookieToken;
        if (cookie != null) {
            request.header("Cookie", "ppltrades_paper=" + cookie);
        }
        return send(request.build()).handle((response, failure) -> {
            if (failure != null) {
                return invalid();
            }
            if (!successful(response.statusCode())) {
                return new Result(response.statusCode(), null);
            }
            String issuedCookie = responseCookie(response);
            if (issuedCookie == null) {
                return invalid();
            }
            PaperData.Snapshot snapshot = parseSnapshot(response.body());
            if (snapshot == null) {
                return invalid();
            }
            cookieToken = issuedCookie;
            return new Result(response.statusCode(), snapshot);
        });
    }

    /** Submit one action exactly once; a successful GET on this instance must establish the session first. */
    public CompletableFuture<Result> post(JsonObject body) {
        return enqueue(() -> postNow(body));
    }

    private CompletableFuture<Result> postNow(JsonObject body) {
        String cookie = cookieToken;
        if (cookie == null || body == null) {
            return CompletableFuture.completedFuture(invalid());
        }
        final byte[] bytes;
        try {
            bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(invalid());
        }
        if (bytes.length == 0 || bytes.length > MAX_BODY_BYTES) {
            return CompletableFuture.completedFuture(invalid());
        }
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(REQUEST_TIMEOUT)
                .header("Origin", ORIGIN)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("Cookie", "ppltrades_paper=" + cookie)
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build();
        return send(request).handle((response, failure) -> {
            if (failure != null) {
                return invalid();
            }
            if (!successful(response.statusCode())) {
                return new Result(response.statusCode(), null);
            }
            PaperData.Snapshot snapshot = parseSnapshot(response.body());
            return snapshot == null ? invalid() : new Result(response.statusCode(), snapshot);
        });
    }

    private synchronized CompletableFuture<Result> enqueue(Supplier<CompletableFuture<Result>> operation) {
        CompletableFuture<Result> queued = requestTail.handle((ignored, failure) -> null)
                .thenCompose(ignored -> {
                    try {
                        return operation.get();
                    } catch (RuntimeException e) {
                        return CompletableFuture.completedFuture(invalid());
                    }
                });
        requestTail = queued.handle((ignored, failure) -> null);
        // Callers may cancel their view; that must not cancel an in-flight POST or let the next request overtake it.
        return queued.handle((result, failure) -> failure == null ? result : invalid());
    }

    private CompletableFuture<HttpResponse<byte[]>> send(HttpRequest request) {
        try {
            return client.sendAsync(request,
                    HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), MAX_BODY_BYTES));
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private static boolean successful(int status) {
        return status >= 200 && status < 300;
    }

    private static PaperData.Snapshot parseSnapshot(byte[] bytes) {
        try {
            String json = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
            return PaperData.parse(json);
        } catch (CharacterCodingException | RuntimeException e) {
            return null;
        }
    }

    /** Return only the opaque value of the exact cookie name; ignore every other cookie. */
    private static String responseCookie(HttpResponse<?> response) {
        String found = null;
        for (String header : response.headers().allValues("Set-Cookie")) {
            String firstPart = header.split(";", 2)[0].trim();
            String prefix = "ppltrades_paper=";
            if (!firstPart.startsWith(prefix)) {
                continue;
            }
            String token = firstPart.substring(prefix.length());
            if (!COOKIE_TOKEN.matcher(token).matches() || found != null) {
                return null;
            }
            found = token;
        }
        return found;
    }

    private static URI requireTestEndpoint(URI endpoint) {
        if (endpoint == null || !"http".equals(endpoint.getScheme())
                || !"/v1/site-paper".equals(endpoint.getRawPath())
                || endpoint.getRawQuery() != null || endpoint.getRawFragment() != null
                || endpoint.getRawUserInfo() != null || endpoint.getPort() < 1 || endpoint.getPort() > 65535
                || !("127.0.0.1".equals(endpoint.getHost()) || "::1".equals(endpoint.getHost()))) {
            throw new IllegalArgumentException("Paper endpoint must be a loopback /v1/site-paper URI");
        }
        return endpoint;
    }

    private static Result invalid() {
        return new Result(0, null);
    }
}
