package ru.sink_q.ppltrades.price;

import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.PpltradesConfig;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Сетевой слой для бэкенда цен, рассчитанный на нестабильный доступ к Cloudflare.
 * <ul>
 *     <li>Перебирает адреса: основной {@code apiUrl}, затем зеркала {@code mirrorUrls} из конфига, затем
 *     встроенное зеркало {@link PpltradesConfig#BUILTIN_MIRROR_URLS} (только при стандартном {@code apiUrl}).</li>
 *     <li>Для каждого адреса пробует маршруты: через прокси (системный или из конфига), затем напрямую.</li>
 *     <li>Запоминает последнюю рабочую пару «адрес + маршрут», пока не изменятся адреса или маршруты.</li>
 * </ul>
 * Прокси: {@code "system"} (по умолчанию: системный прокси Windows или переменные HTTPS_PROXY/HTTP_PROXY),
 * {@code "none"}, либо явный {@code "http://host:port"}. Встроенный HTTP-клиент Java работает только с HTTP-прокси
 * (у большинства VPN-клиентов это «mixed»/HTTP-порт, например 127.0.0.1:10809 или :7890).
 * Вызывается из сетевого потока PriceApi и из потоков загрузки аватаров, поэтому общее состояние
 * (клиенты, найденный прокси, последний рабочий маршрут) потокобезопасно.
 */
final class ApiTransport {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8);
    // через VPN/прокси (особенно XHTTP/Reality) новый туннель иногда открывается 10+ секунд
    private static final Duration PROXY_CONNECT_TIMEOUT = Duration.ofSeconds(20);
    private static final long PROXY_REDETECT_MS = 60_000;
    private static final long QUOTA_COOLDOWN_NS = TimeUnit.MINUTES.toNanos(5);
    private static final int QUOTA_HEADING_SCAN_CHARS = 32 * 1024;
    // Cloudflare's own 1xxx error heading (not an arbitrary occurrence of "1027" in a page).
    private static final Pattern QUOTA_HEADING = Pattern.compile(
            "(?i)<(?:h1|title)\\b[^<>]*>\\s*(?:<span\\b[^<>]*>\\s*)?error"
                    + "(?:\\s*</span>\\s*|\\s+)(?:<span\\b[^<>]*>\\s*)?1027(?=\\s|<|:|\\|)");
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final URI MOJANG_JOIN = URI.create("https://sessionserver.mojang.com/session/minecraft/join");

    record Response(String base, HttpResponse<String> http) {}

    private record Answer<T>(String base, HttpResponse<T> http) {}

    /** Маршрут: null = напрямую, иначе адрес HTTP-прокси. */
    private record Route(InetSocketAddress proxy) {
        String label() {
            return proxy == null ? "напрямую" : "через прокси " + proxy.getHostString() + ":" + proxy.getPort();
        }
    }

    private record PreferredRoute(List<String> bases, List<Route> routes, String base, Route route) {}
    private record QuotaCooldown(List<String> bases, long retryAtNs) {}

    /** Последний ответивший адрес и маршрут вместе с порядком маршрутов, при котором он был выбран. */
    private record LastRoute(String base, Route route, List<Route> order) {}

    private static final Map<Route, HttpClient> CLIENTS = new ConcurrentHashMap<>();
    // detectedProxy под монитором класса (configuredProxy synchronized)
    private static InetSocketAddress detectedProxy;
    private static volatile long proxyDetectedAt;
    private static volatile PreferredRoute preferredRoute;
    private static final AtomicReference<QuotaCooldown> quotaCooldown = new AtomicReference<>();
    private static volatile LastRoute lastRoute = new LastRoute(null, null, List.of());

    private ApiTransport() {
    }

    /**
     * Локальный бэкенд для разработки (JVM-флаг {@code -Dppltrades.localBackend=true}, {@code gradlew runClient
     * -PlocalBackend}): все запросы мода, кроме самого Mojang, идут только на {@link #PREVIEW_BASE}.
     */
    private static final boolean LOCAL_BACKEND = Boolean.getBoolean("ppltrades.localBackend");

    public static boolean localBackend() {
        return LOCAL_BACKEND;
    }

    /** Основной адрес, затем зеркала (без повторов). */
    static List<String> baseUrls() {
        if (LOCAL_BACKEND) {
            return List.of(PREVIEW_BASE);
        }
        var urls = new LinkedHashSet<String>();
        PpltradesConfig config = PpltradesConfig.get();
        String primary = config.effectiveApiUrl();
        if (!PpltradesConfig.isSecureApiUrl(primary)) {
            return List.of();
        }
        urls.add(primary);
        List<String> mirrors = config.mirrorUrls;
        if (mirrors != null) {
            for (String m : mirrors) {
                if (m != null && !m.isBlank()) {
                    String url = PpltradesConfig.normalizeApiUrl(m);
                    if (PpltradesConfig.isSecureApiUrl(url)) {
                        urls.add(url);
                    }
                }
            }
        }
        // Встроенное зеркало без Cloudflare: последним, после зеркал пользователя.
        for (String builtin : PpltradesConfig.builtinMirrorsFor(primary)) {
            if (PpltradesConfig.isSecureApiUrl(builtin)) {
                urls.add(builtin);
            }
        }
        return List.copyOf(urls);
    }

    static List<String> siteLoginBases() {
        List<String> bases = baseUrls();
        var official = new ArrayList<>(bases.stream().filter(PpltradesConfig::isOfficialSiteOrigin).toList());
        PreferredRoute preferred = preferredRoute;
        if (preferred != null && bases.equals(preferred.bases()) && official.remove(preferred.base())) {
            official.addFirst(preferred.base());
        }
        return official;
    }

    static void resetRoutes() {
        preferredRoute = null;
        quotaCooldown.set(null);
        lastRoute = new LastRoute(null, null, List.of());
        proxyDetectedAt = 0;
    }

    /**
     * Перебрать адреса и маршруты до ответа; публичное чтение может пережить ошибку шлюза.
     * @throws IOException если ни один вариант не ответил
     */
    static Response send(String pinnedBase, Function<String, HttpRequest> request) throws IOException, InterruptedException {
        return send(pinnedBase, request, false, System::nanoTime, HttpClient::send);
    }

    /** Opt in only for independent public market reads, not auth handshakes or backend-bound state. */
    static Response sendPublicRead(Function<String, HttpRequest> request) throws IOException, InterruptedException {
        return send(null, request, true, System::nanoTime, HttpClient::send);
    }

    @FunctionalInterface
    interface Exchange<T> {
        HttpResponse<T> send(HttpClient client, HttpRequest request, HttpResponse.BodyHandler<T> handler)
                throws IOException, InterruptedException;
    }

    static Response send(String pinnedBase, Function<String, HttpRequest> request, boolean publicRead,
            LongSupplier clock, Exchange<String> exchange) throws IOException, InterruptedException {
        Answer<String> answer = send(pinnedBase, request, limitedHandler(), false, publicRead, clock, exchange);
        return new Response(answer.base(), answer.http());
    }

    /**
     * Как {@link #send}, но тело ответа — байты не длиннее {@code maxBytes} (иначе ошибка этого варианта).
     * Тихий режим для мелких фоновых загрузок (аватары): не пишет в лог о смене/недоступности сервера,
     * не сбрасывает определение прокси и не меняет запомненный рабочий маршрут, только пользуется им.
     */
    static HttpResponse<byte[]> sendBytes(String pinnedBase, Function<String, HttpRequest> request, int maxBytes)
            throws IOException, InterruptedException {
        return send(pinnedBase, request, bytesHandler(maxBytes), true, false, System::nanoTime, HttpClient::send).http();
    }

    private static <T> Answer<T> send(String pinnedBase, Function<String, HttpRequest> request,
            HttpResponse.BodyHandler<T> handler, boolean quiet, boolean publicRead, LongSupplier clock,
            Exchange<T> exchange) throws IOException, InterruptedException {
        List<Map.Entry<String, Route>> attempts = new ArrayList<>();
        List<String> bases = baseUrls();
        List<Route> routes = bases.isEmpty() ? List.of() : routes();
        for (String base : bases) {
            if (pinnedBase != null && !pinnedBase.equals(base)) {
                continue;
            }
            for (Route route : routes) {
                attempts.add(Map.entry(base, route));
            }
        }
        PreferredRoute preferred = preferredRoute;
        if (preferred != null && bases.equals(preferred.bases()) && routes.equals(preferred.routes())) {
            var preferredAttempt = Map.entry(preferred.base(), preferred.route());
            if (attempts.remove(preferredAttempt)) {
                attempts.addFirst(preferredAttempt);
            }
        }
        String primary = bases.isEmpty() ? "" : bases.getFirst();
        List<String> builtins = PpltradesConfig.builtinMirrorsFor(primary);
        boolean quotaEligible = publicRead && pinnedBase == null && !builtins.isEmpty();
        String mirror = quotaEligible ? builtins.getFirst() : null;
        QuotaCooldown cooldown = quotaEligible ? quotaCooldown.get() : null;
        boolean cooling = cooldown != null && bases.equals(cooldown.bases()) && clock.getAsLong() - cooldown.retryAtNs() < 0;
        if (cooling) {
            // Same-origin proxy preference survives the stable sort. Primary is a last resort if mirrors fail.
            attempts.sort(Comparator.comparingInt(a -> mirror.equals(a.getKey()) ? 0 : primary.equals(a.getKey()) ? 2 : 1));
        } else if (cooldown != null && bases.equals(cooldown.bases())) {
            preferBase(attempts, primary);
            if (quotaCooldown.compareAndSet(cooldown, null)) cooldown = null;
        }
        IOException last = null;
        Answer<T> gatewayError = null;
        Answer<T> quotaError = null;
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < attempts.size();) {
            var attempt = attempts.get(i++);
            String base = attempt.getKey();
            Route route = attempt.getValue();
            try {
                HttpRequest built = request.apply(base);
                if (quotaEligible && !isAnonymousRead(base, built)) {
                    throw new IllegalArgumentException("Public quota failover requires an anonymous, same-origin GET or HEAD");
                }
                HttpResponse<T> response;
                try {
                    response = exchange.send(client(route), built, handler);
                } catch (java.net.http.HttpTimeoutException slow) {
                    if (route.proxy() == null) {
                        throw slow;
                    }
                    // медленный туннель через прокси: один повтор на новом соединении, прежде чем сдаться
                    response = exchange.send(client(route), quotaEligible ? built : request.apply(base), handler);
                }
                if (response.statusCode() >= 300 && response.statusCode() < 400) {
                    throw new IOException("Перенаправление сервиса цен не разрешено");
                }
                if (!quiet && !builtins.isEmpty() && primary.equals(base) && sameOrigin(base, built.uri())
                        && isCloudflareQuota(response)) {
                    var error = new Answer<>(base, response);
                    // This is a response, not an ambiguous network failure; never retry a private request on it.
                    if (!quotaEligible) return error;
                    quotaError = error;
                    if (!cooling && quotaCooldown.compareAndSet(cooldown,
                            new QuotaCooldown(bases, clock.getAsLong() + QUOTA_COOLDOWN_NS))) {
                        Ppltrades.LOGGER.info("Cloudflare 1027 at {}; public reads prefer {} for 5 minutes", primary, mirror);
                    }
                    var remaining = attempts.subList(i, attempts.size());
                    remaining.removeIf(next -> primary.equals(next.getKey()));
                    preferBase(remaining, mirror);
                    continue;
                }
                if (!quiet && pinnedBase == null && canRetryGateway(built, response)) {
                    if (gatewayError == null) gatewayError = new Answer<>(base, response);
                    continue;
                }
                if (quiet || quotaError != null || cooling && !primary.equals(base)) {
                    // A quota-routed result must not influence the route used by auth or other operations.
                    return new Answer<>(base, response);
                }
                if (cooling && response.statusCode() >= 200 && response.statusCode() < 300) {
                    quotaCooldown.compareAndSet(cooldown, null);
                }
                LastRoute previous = lastRoute;
                if (!base.equals(previous.base()) || !route.equals(previous.route())) {
                    Ppltrades.LOGGER.info("Сервер цен доступен: {} ({})", base, route.label());
                }
                lastRoute = new LastRoute(base, route, routes);
                if (pinnedBase == null) {
                    preferredRoute = new PreferredRoute(bases, routes, base, route);
                }
                return new Answer<>(base, response);
            } catch (IOException e) {
                last = e;
                errors.add(base + " " + route.label() + ": " + e);
            }
        }
        if (quiet) {
            throw last != null ? last : new IOException("нет адресов сервера цен");
        }
        if (quotaError != null) return quotaError;
        if (gatewayError != null) return gatewayError;
        // все варианты в лог: иначе видна только последняя ошибка (обычно "напрямую"), а причина
        // отказа прокси теряется
        Ppltrades.LOGGER.warn("Сервер цен недоступен ни одним способом:\n  {}", String.join("\n  ", errors));
        proxyDetectedAt = 0; // при следующей попытке заново определим системный прокси (VPN могли включить)
        throw last != null ? last : new IOException("нет адресов сервера цен");
    }

    private static void preferBase(List<Map.Entry<String, Route>> attempts, String base) {
        attempts.sort(Comparator.comparing(a -> !base.equals(a.getKey())));
    }

    private static boolean sameOrigin(String base, URI uri) {
        URI origin = URI.create(base);
        return origin.getScheme().equalsIgnoreCase(uri.getScheme())
                && origin.getHost().equalsIgnoreCase(uri.getHost())
                && origin.getPort() == uri.getPort() && uri.getRawUserInfo() == null;
    }

    private static boolean isAnonymousRead(String base, HttpRequest request) {
        return (request.method().equals("GET") || request.method().equals("HEAD")) && request.bodyPublisher().isEmpty()
                && sameOrigin(base, request.uri())
                && List.of("Authorization", "Proxy-Authorization", "Cookie", "Cookie2").stream()
                        .noneMatch(header -> request.headers().firstValue(header).isPresent());
    }

    private static boolean isCloudflareQuota(HttpResponse<?> response) {
        int status = response.statusCode();
        var headers = response.headers();
        if (status < 400 || status >= 600 || !(response.body() instanceof String body)
                || headers.firstValue("CF-Ray").filter(ray -> !ray.isBlank()).isEmpty()
                || headers.firstValue("Server").filter("cloudflare"::equalsIgnoreCase).isEmpty()
                || headers.firstValue("CF-Mitigated").filter("challenge"::equalsIgnoreCase).isPresent()) return false;
        return switch (headers.firstValue("Content-Type").orElse("").split(";", 2)[0].strip().toLowerCase(Locale.ROOT)) {
            case "text/html" -> QUOTA_HEADING.matcher(body)
                    .region(0, Math.min(body.length(), QUOTA_HEADING_SCAN_CHARS)).find();
            case "text/plain" -> body.strip().equalsIgnoreCase("error code: 1027");
            default -> false;
        };
    }

    /**
     * Ровно одна попытка на уже выбранный (закреплённый) адрес: без перебора зеркал и маршрутов и без повтора
     * по таймауту. Для изменяющих запросов (комментарии), где сервер мог уже сохранить запись до обрыва связи:
     * повтор через другой маршрут создал бы дубликат.
     * @throws IOException при ошибке связи или перенаправлении; повторять решает только пользователь
     */
    static Response sendOnce(String pinnedBase, Function<String, HttpRequest> request) throws IOException, InterruptedException {
        if (pinnedBase == null || !baseUrls().contains(pinnedBase)) {
            throw new IOException("Адрес сервиса цен не разрешён");
        }
        List<Route> routes = routes();
        LastRoute last = lastRoute;
        Route route = pinnedBase.equals(last.base()) && routes.equals(last.order()) ? last.route() : routes.getFirst();
        HttpResponse<String> response = client(route).send(request.apply(pinnedBase), limitedHandler());
        if (response.statusCode() >= 300 && response.statusCode() < 400) {
            throw new IOException("Перенаправление сервиса цен не разрешено");
        }
        return new Response(pinnedBase, response);
    }

    /** One pinned exchange request, without price-server fallback or redirects. */
    static Response sendSpotPilot(String origin, Function<String, HttpRequest> request) throws IOException, InterruptedException {
        if (origin == null || origin.isEmpty() || !(PpltradesConfig.DEFAULT_API_URL.equals(origin)
                || origin.equals(SpotPilotTarget.normalize(origin)))) {
            throw new IOException("Invalid spot pilot origin");
        }
        HttpRequest built = request.apply(origin);
        URI target = built.uri();
        URI pinned = URI.create(origin);
        if (!pinned.getScheme().equals(target.getScheme()) || !pinned.getRawAuthority().equals(target.getRawAuthority())) {
            throw new IOException("Spot pilot request changed origin");
        }
        HttpResponse<String> response = client(routes().getFirst()).send(built, limitedHandler());
        if (response.statusCode() >= 300 && response.statusCode() < 400) {
            throw new IOException("Spot pilot redirects are not allowed");
        }
        return new Response(origin, response);
    }

    private static boolean canRetryGateway(HttpRequest request, HttpResponse<?> response) {
        if (!(request.method().equals("GET") || request.method().equals("HEAD"))
                || request.headers().firstValue("Authorization").isPresent()
                || request.headers().firstValue("Cookie").isPresent()) return false;
        int status = response.statusCode();
        return status == 502 || status == 503 || status == 504 || (status >= 520 && status <= 527)
                || (status == 403 && (response.headers().firstValue("CF-Mitigated")
                        .filter("challenge"::equalsIgnoreCase).isPresent()
                        || response.headers().firstValue("Content-Type").orElse("")
                                .toLowerCase(java.util.Locale.ROOT).startsWith("text/html")));
    }

    /**
     * Фиксированный локальный адрес предпросмотра комментариев (только при -Dppltrades.commentsPreview=true).
     * Обычный HTTP допускается исключительно для этого loopback-адреса; общая проверка HTTPS не ослабляется.
     */
    static final String PREVIEW_BASE = "http://127.0.0.1:8788";
    private static HttpClient previewClient;

    /** Одна попытка к локальному серверу предпросмотра: напрямую (без прокси), без перенаправлений и повторов. */
    static Response sendPreview(Function<String, HttpRequest> request) throws IOException, InterruptedException {
        return new Response(PREVIEW_BASE, sendPreview(request, limitedHandler()));
    }

    /** {@link #sendPreview} с телом-байтами не длиннее {@code maxBytes}. */
    static HttpResponse<byte[]> sendPreviewBytes(Function<String, HttpRequest> request, int maxBytes)
            throws IOException, InterruptedException {
        return sendPreview(request, bytesHandler(maxBytes));
    }

    private static <T> HttpResponse<T> sendPreview(Function<String, HttpRequest> request,
            HttpResponse.BodyHandler<T> handler) throws IOException, InterruptedException {
        HttpRequest built = request.apply(PREVIEW_BASE);
        URI uri = built.uri();
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() != 8788
                || uri.getRawUserInfo() != null) {
            throw new IOException("Предпросмотр комментариев допускает только " + PREVIEW_BASE);
        }
        HttpResponse<T> response = previewClient().send(built, handler);
        if (response.statusCode() >= 300 && response.statusCode() < 400) {
            throw new IOException("Перенаправление сервера предпросмотра не разрешено");
        }
        return response;
    }

    private static synchronized HttpClient previewClient() {
        if (previewClient == null) {
            previewClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .build();
        }
        return previewClient;
    }

    static HttpRequest mojangJoinRequest(String json) {
        return HttpRequest.newBuilder(MOJANG_JOIN)
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8))
                .build();
    }

    /** Send the game credential only to Mojang, via the configured PPLTrades route, without redirect or proxy bypass. */
    static int joinMojang(String json) throws IOException, InterruptedException {
        return client(routes().getFirst()).send(mojangJoinRequest(json), HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }

    private static HttpResponse.BodyHandler<String> limitedHandler() {
        return HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8),
                MAX_RESPONSE_BYTES);
    }

    private static HttpResponse.BodyHandler<byte[]> bytesHandler(int maxBytes) {
        if (maxBytes <= 0 || maxBytes > MAX_RESPONSE_BYTES) {
            throw new IllegalArgumentException("maxBytes");
        }
        return HttpResponse.BodyHandlers.limiting(HttpResponse.BodyHandlers.ofByteArray(), maxBytes);
    }

    /** Есть ли вообще прокси для попытки (для текста подсказки игроку). */
    static boolean hasProxy() {
        return routes().stream().anyMatch(r -> r.proxy() != null);
    }

    private static List<Route> routes() {
        List<Route> routes = new ArrayList<>();
        InetSocketAddress proxy = configuredProxy();
        if (proxy != null) {
            routes.add(new Route(proxy));
        }
        routes.add(new Route(null));
        return routes;
    }

    private static HttpClient client(Route route) {
        return CLIENTS.computeIfAbsent(route, r -> {
            HttpClient.Builder b = HttpClient.newBuilder()
                    .connectTimeout(r.proxy() == null ? CONNECT_TIMEOUT : PROXY_CONNECT_TIMEOUT)
                    .followRedirects(HttpClient.Redirect.NEVER);
            b.proxy(r.proxy() == null ? HttpClient.Builder.NO_PROXY : ProxySelector.of(r.proxy()));
            return b.build();
        });
    }

    private static synchronized InetSocketAddress configuredProxy() {
        String mode = PpltradesConfig.get().proxy;
        mode = mode == null ? "system" : mode.trim();
        if (mode.isEmpty() || mode.equalsIgnoreCase("none") || mode.equalsIgnoreCase("off")) {
            return null;
        }
        if (!mode.equalsIgnoreCase("system")) {
            InetSocketAddress explicit = parseProxy(mode);
            if (explicit == null) {
                Ppltrades.LOGGER.warn("Неверный proxy в конфиге PPLTrades (нужно http://host:port)");
            }
            return explicit;
        }
        long now = System.currentTimeMillis();
        if (now - proxyDetectedAt > PROXY_REDETECT_MS) {
            InetSocketAddress found = detectSystemProxy();
            if (found == null ? detectedProxy != null : !found.equals(detectedProxy)) {
                Ppltrades.LOGGER.info("Системный прокси: {}",
                        found == null ? "нет" : found.getHostString() + ":" + found.getPort());
            }
            detectedProxy = found;
            proxyDetectedAt = now;
        }
        return detectedProxy;
    }

    /** Системный прокси: настройки Windows («Параметры → Сеть → Прокси»), иначе переменные окружения. */
    static InetSocketAddress detectSystemProxy() {
        if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            InetSocketAddress win = windowsProxy();
            if (win != null) {
                return win;
            }
        }
        for (String var : new String[]{"HTTPS_PROXY", "https_proxy", "HTTP_PROXY", "http_proxy", "ALL_PROXY", "all_proxy"}) {
            String value = System.getenv(var);
            if (value != null && !value.isBlank()) {
                InetSocketAddress p = parseProxy(value);
                if (p != null) {
                    return p;
                }
            }
        }
        return null;
    }

    private static InetSocketAddress windowsProxy() {
        String key = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Internet Settings";
        Map<String, String> values = new LinkedHashMap<>();
        String windows = System.getenv("SystemRoot");
        if (windows == null || windows.isBlank()) {
            return null;
        }
        Process process = null;
        try {
            Path reg = Path.of(windows, "System32", "reg.exe");
            if (!reg.isAbsolute()) {
                return null;
            }
            process = new ProcessBuilder(reg.toString(), "query", key)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            // Ждём до чтения, иначе readLine() может обойти таймаут. Если ключ
            // необычно большой и заполнит pipe, перейдём к проверке переменных окружения.
            if (!process.waitFor(2, TimeUnit.SECONDS) || process.exitValue() != 0) {
                return null;
            }
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream(),
                    StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String[] parts = line.trim().split("\\s+", 3);
                    if (parts.length == 3 && parts[1].startsWith("REG_")) {
                        values.put(parts[0], parts[2].trim());
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        } finally {
            if (process != null && process.isAlive()) {
                process.destroyForcibly();
            }
        }
        String enabled = values.getOrDefault("ProxyEnable", "0x0");
        String server = values.get("ProxyServer");
        if (!"0x1".equalsIgnoreCase(enabled) || server == null || server.isBlank()) {
            return null;
        }
        // "host:port" или "http=host:port;https=host:port;socks=host:port"
        if (server.contains("=")) {
            String http = null;
            for (String part : server.split(";")) {
                String[] kv = part.split("=", 2);
                if (kv.length == 2) {
                    String scheme = kv[0].trim().toLowerCase(Locale.ROOT);
                    if (scheme.equals("https")) {
                        return parseProxy(kv[1]);
                    }
                    if (scheme.equals("http")) {
                        http = kv[1];
                    }
                }
            }
            return http == null ? null : parseProxy(http);
        }
        return parseProxy(server);
    }

    /** "host:port", "http://host:port", "http://user@host:port/" -> адрес; SOCKS не поддерживается. */
    static InetSocketAddress parseProxy(String value) {
        URI uri = PpltradesConfig.parseHttpProxy(value);
        return uri == null ? null : InetSocketAddress.createUnresolved(uri.getHost(), uri.getPort());
    }
}
