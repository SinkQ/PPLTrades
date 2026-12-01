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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Сетевой слой для бэкенда цен, рассчитанный на нестабильный доступ к Cloudflare.
 * <ul>
 *     <li>Перебирает адреса: основной {@code apiUrl}, затем зеркала {@code mirrorUrls} из конфига.</li>
 *     <li>Для каждого адреса пробует маршруты: через прокси (системный или из конфига), затем напрямую.</li>
 *     <li>Запоминает последнюю рабочую пару «адрес + маршрут», пока не изменятся адреса или маршруты.</li>
 * </ul>
 * Прокси: {@code "system"} (по умолчанию: системный прокси Windows или переменные HTTPS_PROXY/HTTP_PROXY),
 * {@code "none"}, либо явный {@code "http://host:port"}. Встроенный HTTP-клиент Java работает только с HTTP-прокси
 * (у большинства VPN-клиентов это «mixed»/HTTP-порт, например 127.0.0.1:10809 или :7890).
 * Вызывается только из сетевого потока PriceApi.
 */
final class ApiTransport {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8);
    // через VPN/прокси (особенно XHTTP/Reality) новый туннель иногда открывается 10+ секунд
    private static final Duration PROXY_CONNECT_TIMEOUT = Duration.ofSeconds(20);
    private static final long PROXY_REDETECT_MS = 60_000;
    private static final int MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final URI MOJANG_JOIN = URI.create("https://sessionserver.mojang.com/session/minecraft/join");

    record Response(String base, HttpResponse<String> http) {}

    /** Маршрут: null = напрямую, иначе адрес HTTP-прокси. */
    private record Route(InetSocketAddress proxy) {
        String label() {
            return proxy == null ? "напрямую" : "через прокси " + proxy.getHostString() + ":" + proxy.getPort();
        }
    }

    private record PreferredRoute(List<String> bases, List<Route> routes, String base, Route route) {}

    private static final Map<Route, HttpClient> CLIENTS = new LinkedHashMap<>();
    private static InetSocketAddress detectedProxy;
    private static long proxyDetectedAt;
    private static PreferredRoute preferredRoute;
    private static String lastBase;
    private static Route lastRoute;
    private static List<Route> lastRouteOrder = List.of();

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
        String primary = PpltradesConfig.activeApiUrl();
        if (!PpltradesConfig.isSecureApiUrl(primary)) {
            return List.of();
        }
        urls.add(primary);
        List<String> mirrors = PpltradesConfig.get().mirrorUrls;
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
        return List.copyOf(urls);
    }

    /**
     * Отправить запрос, перебирая адреса и маршруты до первого ответа сервера (любой HTTP-статус).
     * @throws IOException если ни один вариант не ответил
     */
    static Response send(String pinnedBase, Function<String, HttpRequest> request) throws IOException, InterruptedException {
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
        IOException last = null;
        List<String> errors = new ArrayList<>();
        for (Map.Entry<String, Route> attempt : attempts) {
            String base = attempt.getKey();
            Route route = attempt.getValue();
            try {
                var handler = HttpResponse.BodyHandlers.limiting(
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8), MAX_RESPONSE_BYTES);
                HttpResponse<String> response;
                try {
                    response = client(route).send(request.apply(base), handler);
                } catch (java.net.http.HttpTimeoutException slow) {
                    if (route.proxy() == null) {
                        throw slow;
                    }
                    // медленный туннель через прокси: один повтор на новом соединении, прежде чем сдаться
                    response = client(route).send(request.apply(base), handler);
                }
                if (response.statusCode() >= 300 && response.statusCode() < 400) {
                    throw new IOException("Перенаправление сервиса цен не разрешено");
                }
                if (!base.equals(lastBase) || !route.equals(lastRoute)) {
                    Ppltrades.LOGGER.info("Сервер цен доступен: {} ({})", base, route.label());
                }
                lastBase = base;
                lastRoute = route;
                lastRouteOrder = routes;
                if (pinnedBase == null) {
                    preferredRoute = new PreferredRoute(bases, routes, base, route);
                }
                return new Response(base, response);
            } catch (IOException e) {
                last = e;
                errors.add(base + " " + route.label() + ": " + e);
            }
        }
        // все варианты в лог: иначе видна только последняя ошибка (обычно "напрямую"), а причина
        // отказа прокси теряется
        Ppltrades.LOGGER.warn("Сервер цен недоступен ни одним способом:\n  {}", String.join("\n  ", errors));
        proxyDetectedAt = 0; // при следующей попытке заново определим системный прокси (VPN могли включить)
        throw last != null ? last : new IOException("нет адресов сервера цен");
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
        Route route = pinnedBase.equals(lastBase) && routes.equals(lastRouteOrder) ? lastRoute : routes.getFirst();
        HttpResponse<String> response = client(route).send(request.apply(pinnedBase), limitedHandler());
        if (response.statusCode() >= 300 && response.statusCode() < 400) {
            throw new IOException("Перенаправление сервиса цен не разрешено");
        }
        return new Response(pinnedBase, response);
    }

    /**
     * Фиксированный локальный адрес предпросмотра комментариев (только при -Dppltrades.commentsPreview=true).
     * Обычный HTTP допускается исключительно для этого loopback-адреса; общая проверка HTTPS не ослабляется.
     */
    static final String PREVIEW_BASE = "http://127.0.0.1:8788";
    private static HttpClient previewClient;

    /** Одна попытка к локальному серверу предпросмотра: напрямую (без прокси), без перенаправлений и повторов. */
    static Response sendPreview(Function<String, HttpRequest> request) throws IOException, InterruptedException {
        HttpRequest built = request.apply(PREVIEW_BASE);
        URI uri = built.uri();
        if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost()) || uri.getPort() != 8788
                || uri.getRawUserInfo() != null) {
            throw new IOException("Предпросмотр комментариев допускает только " + PREVIEW_BASE);
        }
        if (previewClient == null) {
            previewClient = HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3))
                    .version(HttpClient.Version.HTTP_1_1)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .proxy(HttpClient.Builder.NO_PROXY)
                    .build();
        }
        HttpResponse<String> response = previewClient.send(built, limitedHandler());
        if (response.statusCode() >= 300 && response.statusCode() < 400) {
            throw new IOException("Перенаправление сервера предпросмотра не разрешено");
        }
        return new Response(PREVIEW_BASE, response);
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

    private static InetSocketAddress configuredProxy() {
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
