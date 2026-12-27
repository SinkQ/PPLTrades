package ru.sink_q.ppltrades.price;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.User;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.PrivateJsonFiles;
import ru.sink_q.ppltrades.util.Json;

import java.io.IOException;
import java.nio.file.Path;
import java.net.URI;
import java.net.URLEncoder;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * Клиент бэкенда цен: авторизация через сессию Mojang, отправка наблюдений из бочек, загрузка статистики.
 * Вся сеть выполняется в отдельном потоке; методы для игрового потока не блокируют.
 */
public final class PriceApi {
    private static final Gson GSON = new Gson();
    private static final int MAX_LEGACY_QUEUE = 2000;
    private static final int MAX_BATCH = 50;
    private static final long AUTH_RETRY_DELAY_MS = 3 * 60 * 1000L;
    private static final Pattern SITE_LOGIN_CODE = Pattern.compile("[A-HJ-NP-Z2-9]{12}");

    private static final class LocalFiles {
        /** Токен переживает перезапуск игры, чтобы не дёргать сессионный сервер Mojang. */
        private static final Path TOKEN = FabricLoader.getInstance().getConfigDir().resolve("ppltrades-token.json");
        /** Неотправленные наблюдения сохраняются при выходе и отправляются при следующем запуске. */
        private static final ReportOutbox REPORTS = new ReportOutbox(
                FabricLoader.getInstance().getConfigDir().resolve("ppltrades-queue.json"), "ppltrades-outbox");
        private static final ReportOutbox SCANS = new ReportOutbox(
                FabricLoader.getInstance().getConfigDir().resolve("ppltrades-scans-legacy.json"), "ppltrades-sign-outbox");
        /** Последняя успешно загруженная база цен: показывается, пока сервис недоступен. */
        private static final Path PRICES = FabricLoader.getInstance().getConfigDir().resolve("ppltrades-prices.json");
    }

    private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PPLTrades-Network");
        t.setDaemon(true);
        return t;
    });

    private static final ExecutorService OUTBOX_IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "PPLTrades-Outbox");
        t.setDaemon(true);
        return t;
    });
    private static final CollectionGate COLLECTION = new CollectionGate();
    private static final AtomicBoolean SIGN_FLUSHING = new AtomicBoolean();
    private static final FlushBackoff SIGN_BACKOFF = new FlushBackoff();
    private static volatile long nextSignAtMs;
    private static volatile java.util.concurrent.Future<?> outboxRecovery;
    private static final AtomicBoolean FLUSHING = new AtomicBoolean();
    private static final AtomicBoolean FETCHING = new AtomicBoolean();
    private static final FlushBackoff FLUSH_BACKOFF = new FlushBackoff();

    private static final int PRICES_CACHE_MAX_BYTES = 8 * 1024 * 1024;
    private static volatile Map<String, Map<PriceStats.Window, PriceStats.Trend>> prices = Map.of();
    /** Момент загрузки текущих цен; для данных из кэша — момент их сохранения. 0 — цен нет. */
    private static volatile long pricesFetchedAtMs;
    private static volatile boolean pricesFromCache;
    private static volatile boolean deliveryProtocolUnavailable;

    public static boolean deliveryProtocolUnavailable() { return deliveryProtocolUnavailable; }
    public static int pendingReports() { return LocalFiles.REPORTS.size(); }
    public static int pendingScans() { return LocalFiles.SCANS.size(); }

    public static long priceAgeMinutes() {
        long fetched = pricesFetchedAtMs;
        return fetched <= 0 ? -1 : Math.max(0, (System.currentTimeMillis() - fetched) / 60_000L);
    }

    // доступ только из сетевого потока
    private record Session(String base, String token, long expiresAtMs) {
        Session {
            // HttpRequest includes an invalid header value in its diagnostic; reject it first.
            if (!AuthProof.validBearer(token)) {
                throw new IllegalArgumentException("Некорректный токен сервиса цен");
            }
        }
    }
    private static Session session;
    private static long authBlockedUntilMs;
    private static final FinancialAuth FINANCIAL_AUTH = new FinancialAuth(System::nanoTime);
    private static boolean unreachableNotified;

    private PriceApi() {
    }

    /** В режиме предпросмотра кнопка сайта открывает ту же локальную ленту. */
    public static String commentsSiteUrl() {
        return commentsPreview() ? ApiTransport.PREVIEW_BASE : PpltradesConfig.activeApiUrl();
    }

    /** Статистика по предмету (id без "minecraft:") или null, если данных нет. */
    public static Map<PriceStats.Window, PriceStats.Trend> getPrices(String itemPath) {
        return prices.get(itemPath);
    }

    /** Все ключи, по которым есть статистика (включая варианты: {@code enchanted_book@mending=1}). */
    public static java.util.Set<String> priceKeys() {
        return prices.keySet();
    }

    public static void clearPrices() {
        prices = Map.of();
        pricesFetchedAtMs = 0;
        pricesFromCache = false;
    }

    /** Секунды с загрузки цен, если показываются данные из кэша (сервис недоступен), иначе -1. */
    public static long cachedPricesAgeSeconds() {
        if (!pricesFromCache || pricesFetchedAtMs <= 0) {
            return -1;
        }
        return Math.max(0, (System.currentTimeMillis() - pricesFetchedAtMs) / 1000);
    }

    private static void savePricesCache(String body, long fetchedAtMs) {
        try {
            PrivateJsonFiles.write(LocalFiles.PRICES, PRICES_CACHE_MAX_BYTES, writer -> {
                JsonObject wrapper = new JsonObject();
                wrapper.addProperty("savedAt", fetchedAtMs);
                wrapper.add("data", JsonParser.parseString(body));
                GSON.toJson(wrapper, writer);
            });
        } catch (Exception e) {
            Ppltrades.LOGGER.warn("Не удалось сохранить кэш цен");
        }
    }

    /** Подставить сохранённые цены, если свежих нет. Вызывается только из сетевого потока. */
    private static void loadPricesCache() {
        if (!prices.isEmpty()) {
            return;
        }
        try {
            String source = PrivateJsonFiles.readIfExists(LocalFiles.PRICES, PRICES_CACHE_MAX_BYTES);
            if (source == null) {
                return;
            }
            JsonObject wrapper = JsonParser.parseString(source).getAsJsonObject();
            long savedAt = wrapper.get("savedAt").getAsLong();
            Map<String, Map<PriceStats.Window, PriceStats.Trend>> cached =
                    parsePrices(wrapper.getAsJsonObject("data"));
            if (prices.isEmpty() && !cached.isEmpty()) {
                prices = cached;
                pricesFetchedAtMs = savedAt;
                pricesFromCache = true;
                Ppltrades.LOGGER.info("Показаны сохранённые цены ({} предметов)", cached.size());
            }
        } catch (Exception e) {
            Ppltrades.LOGGER.warn("Не удалось прочитать кэш цен");
        }
    }

    /** Scheduled work from a previous play connection or consent epoch cannot dispatch. */
    public static void collectionContext(Object connection, String world) {
        COLLECTION.update(connection, world);
    }

    public static void invalidateCollection() {
        COLLECTION.invalidate();
    }

    private static final java.util.concurrent.atomic.AtomicLong TRANSPORT_GENERATION =
            new java.util.concurrent.atomic.AtomicLong();

    /** Called after the new connection settings are saved and published. */
    public static void onTransportChanged() {
        deliveryProtocolUnavailable = false;
        long generation = TRANSPORT_GENERATION.incrementAndGet();
        ApiTransport.resetRoutes();
        EXECUTOR.execute(() -> {
            if (generation != TRANSPORT_GENERATION.get()) return;
            ApiTransport.resetRoutes(); // an older in-flight request may have finished meanwhile
            authBlockedUntilMs = 0;
            if (session != null && !ApiTransport.baseUrls().contains(session.base())) {
                session = null;
                deliveryWindow = null;
            }
            if (!ApiTransport.baseUrls().isEmpty()) {
                refreshConfig();
                refreshPrices();
            }
        });
    }

    public static void saveQueue() {
        scheduleSync(LocalFiles.REPORTS);
        scheduleSync(LocalFiles.SCANS);
    }

    /** Shutdown waits for early captures staged during asynchronous recovery. */
    public static void finishQueue() {
        var recovery = outboxRecovery;
        if (recovery != null) {
            try {
                recovery.get();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException failure) {
                Ppltrades.LOGGER.warn("Не удалось восстановить очередь наблюдений PPLTrades");
            }
        }
        syncOutbox(LocalFiles.REPORTS);
        syncOutbox(LocalFiles.SCANS);
    }

    private static void syncOutbox(ReportOutbox outbox) {
        try {
            outbox.sync();
        } catch (IOException e) {
            Ppltrades.LOGGER.warn("Не удалось сохранить очередь наблюдений PPLTrades");
        }
    }

    private static void scheduleSync(ReportOutbox outbox) {
        if (outbox.syncScheduled.compareAndSet(false, true)) {
            OUTBOX_IO.execute(() -> {
                boolean synced = false;
                try {
                    outbox.sync();
                    synced = true;
                } catch (IOException e) {
                    Ppltrades.LOGGER.warn("Не удалось сохранить очередь наблюдений PPLTrades");
                } finally {
                    warnOverflow(outbox);
                    outbox.syncScheduled.set(false);
                    if (synced && !outbox.recovering() && outbox.needsSync()) {
                        scheduleSync(outbox);
                    }
                }
            });
        }
    }

    public static void loadQueue() {
        var boxes = List.of(LocalFiles.REPORTS, LocalFiles.SCANS);
        boxes.forEach(ReportOutbox::beginRecovery);
        outboxRecovery = OUTBOX_IO.submit(() -> {
            for (ReportOutbox outbox : boxes) {
                try {
                    outbox.load(MAX_LEGACY_QUEUE);
                } catch (IOException | RuntimeException e) {
                    Ppltrades.LOGGER.warn("Не удалось полностью загрузить очередь наблюдений PPLTrades");
                } finally {
                    warnOverflow(outbox);
                    if (outbox.needsSync()) scheduleSync(outbox);
                }
            }
        });
    }

    private static void warnOverflow(ReportOutbox outbox) {
        long refused = outbox.drainOverflowWarning(System.nanoTime());
        if (refused > 0) {
            String queue = outbox == LocalFiles.SCANS ? "таблички" : "бочки";
            Ppltrades.LOGGER.warn("Очередь наблюдений PPLTrades ({}): не принято записей: {}. "
                    + "Ранее принятые записи имеют приоритет; повторные предупреждения объединяются.", queue, refused);
        }
    }

    public static void enqueue(JsonObject report) {
        enqueueWithStatus(report);
    }

    static ReportOutbox.Admission enqueueWithStatus(JsonObject report) {
        return enqueue(LocalFiles.REPORTS, report);
    }

    static ReportOutbox.Admission enqueueSignScan(JsonObject scan) {
        return enqueue(LocalFiles.SCANS, scan);
    }

    private static ReportOutbox.Admission enqueue(ReportOutbox outbox, JsonObject report) {
        String server = ru.sink_q.ppltrades.PepeLand.currentAddress();
        if (server == null) return ReportOutbox.Admission.FULL;
        var result = outbox.add(server, Minecraft.getInstance().getUser().getProfileId().toString(), report);
        scheduleSync(outbox);
        return result;
    }

    public static boolean hasQueued() {
        return LocalFiles.REPORTS.size() != 0;
    }

    public static boolean hasFullBatch() {
        return LocalFiles.REPORTS.size() >= MAX_BATCH;
    }

    private static boolean allowed(CollectionGate.Ticket ticket, boolean scans) {
        var config = PpltradesConfig.get();
        return COLLECTION.allows(ticket, config.collectPrices && (!scans || config.scanSigns)
                && !PpltradesConfig.activeApiUrl().isEmpty());
    }

    static CollectionGate.Ticket collectionTicket() {
        return COLLECTION.ticket();
    }

    static boolean collectionStillAllowed(CollectionGate.Ticket ticket) {
        return allowed(ticket, false);
    }

    public static void flush(String serverAddress) {
        flush(serverAddress, false);
    }

    static void flushSignScans(String serverAddress) {
        if (System.currentTimeMillis() >= nextSignAtMs) {
            flush(serverAddress, true);
        }
    }

    static boolean signQueueFull() {
        return LocalFiles.SCANS.atCapacity();
    }

    // Used only on the network worker; refresh using elapsed time, not the client wall clock.
    private record DeliveryWindow(String base, String token, String value, long refreshAtNs) {}
    private static DeliveryWindow deliveryWindow;

    private static String obtainWindow(CollectionGate.Ticket ticket, boolean scans) throws Exception {
        Session current = session;
        if (deliveryWindow != null && deliveryWindow.base().equals(current.base())
                && deliveryWindow.token().equals(current.token()) && System.nanoTime() - deliveryWindow.refreshAtNs() < 0) {
            return deliveryWindow.value();
        }
        var response = send(current.base(), base -> {
            if (!allowed(ticket, scans)) throw new CollectionCancelled();
            return request(base, "/v2/observation-window").header("Authorization", "Bearer " + current.token()).GET().build();
        }).http();
        if (response.statusCode() == 401) forgetToken();
        var json = response.statusCode() == 200 ? parseObject(response.body()) : null;
        String value = Json.stringOrEmpty(json, "window");
        if (json == null || !(json.get("ackVersion") instanceof com.google.gson.JsonPrimitive v)
                || !v.isNumber() || !"1".equals(v.getAsString()) || !ObservationId.validWindow(value)) {
            deliveryProtocolUnavailable = response.statusCode() == 404 || response.statusCode() == 200;
            throw new IOException("observation delivery protocol unavailable (HTTP " + response.statusCode() + ")");
        }
        deliveryProtocolUnavailable = false;
        deliveryWindow = new DeliveryWindow(current.base(), current.token(), value,
                System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(15));
        return value;
    }

    private static String observationId(ReportOutbox.Entry entry) {
        return entry.report().get("observationId").getAsString();
    }

    private static void flush(String serverAddress, boolean scans) {
        var outbox = scans ? LocalFiles.SCANS : LocalFiles.REPORTS;
        var backoff = scans ? SIGN_BACKOFF : FLUSH_BACKOFF;
        var flushing = scans ? SIGN_FLUSHING : FLUSHING;
        var ticket = COLLECTION.ticket();
        if (outbox.recovering() || serverAddress == null || !allowed(ticket, scans) || outbox.size() == 0
                || !backoff.ready(System.currentTimeMillis()) || !flushing.compareAndSet(false, true)) {
            return;
        }
        String account = Minecraft.getInstance().getUser().getProfileId().toString();
        EXECUTOR.execute(() -> {
            try {
                if (!allowed(ticket, scans)) {
                    return;
                }
                var batch = outbox.prefix(serverAddress, account, PriceApi::isTradingWorld, MAX_BATCH);
                if (batch.isEmpty()) {
                    // A persisted backlog can include other server/account/world combinations.
                    // Do not repeatedly scan it on every tick while none are eligible.
                    backoff.onFailure(System.currentTimeMillis(), 15_000L);
                    return;
                }
                // A sign batch has one world/dimension; stop at the first other prefix member.
                if (scans) {
                    JsonObject first = batch.getFirst().report();
                    for (int i = 1; i < batch.size(); i++) {
                        JsonObject next = batch.get(i).report();
                        if (!first.get("world").equals(next.get("world"))
                                || !first.get("dimension").equals(next.get("dimension"))) {
                            batch = batch.subList(0, i);
                            break;
                        }
                    }
                }
                if (!allowed(ticket, scans) || !ensureToken()) {
                    return;
                }
                if (batch.stream().anyMatch(entry -> ObservationId.draft(observationId(entry)))) {
                    batch = outbox.bind(batch, obtainWindow(ticket, scans));
                }
                outbox.sync(); // do not send until every wire ID is durable
                boolean sent = ReportBatch.sendVersioned(batch, PriceApi::observationId, scans ? "scans" : "reports",
                        entries -> encodeBatch(serverAddress, scans, entries, false),
                        scans ? null : entries -> encodeBatch(serverAddress, false, entries, true),
                        body -> sendBatch(ticket, scans, body, backoff),
                        entries -> {
                            outbox.acknowledge(entries);
                            scheduleSync(outbox);
                        }, (entry, rejection) -> {
                            outbox.reject(entry, rejection);
                            scheduleSync(outbox);
                            Ppltrades.LOGGER.warn("Наблюдение PPLTrades изолировано: {}", rejection);
                        });
                if (sent) {
                    backoff.onSuccess();
                } else if (allowed(ticket, scans) && backoff.ready(System.currentTimeMillis())) {
                    Ppltrades.LOGGER.warn("Не все наблюдения подтверждены сервером цен; очередь сохранена");
                    backoff.onFailure(System.currentTimeMillis(), null);
                }
                if (scans) {
                    // 50 scans per 40 seconds stays below the default 5,000/hour quota.
                    boolean backlog = sent && outbox.size() >= MAX_BATCH;
                    nextSignAtMs = System.currentTimeMillis() + (backlog ? 40_000L : 60_000L);
                }
            } catch (CollectionCancelled ignored) {
                // Keep the prefix intact for a new, authorized dispatch.
            } catch (Exception e) {
                backoff.onFailure(System.currentTimeMillis(), null);
                Ppltrades.LOGGER.warn("Не удалось отправить наблюдения: {}", e.toString());
            } finally {
                flushing.set(false);
            }
        });
    }

    private static String encodeBatch(String server, boolean scans, List<ReportOutbox.Entry> entries, boolean compact) {
        var records = entries.stream().map(ReportOutbox.Entry::report).toList();
        if (!scans) {
            return serializeBatchBody(modVersion(), server, records, compact);
        }
        JsonObject first = records.getFirst();
        JsonObject body = new JsonObject();
        body.addProperty("modVersion", modVersion());
        body.addProperty("server", server);
        body.add("world", first.get("world"));
        body.add("dimension", first.get("dimension"));
        JsonArray array = new JsonArray();
        for (JsonObject record : records) {
            JsonObject copy = record.deepCopy();
            copy.remove("world");
            copy.remove("dimension");
            ObservationId.encodeAge(copy, System.currentTimeMillis());
            array.add(copy);
        }
        body.add("scans", array);
        return GSON.toJson(body);
    }

    /** Пока список не получен (или если он пуст), никакие миры не разрешены. */
    private static volatile Set<String> tradingWorlds;
    private static final AtomicBoolean CONFIG_FETCHING = new AtomicBoolean();

    /** Настройки сбора уже получены (список миров известен). */
    public static boolean hasConfig() {
        return tradingWorlds != null;
    }

    /** Можно ли собирать бочки в этом мире. */
    public static boolean isTradingWorld(String worldId) {
        Set<String> worlds = tradingWorlds;
        return worlds != null && worldId != null && worlds.contains(worldId);
    }

    /** Лоты предмета: {@code /v1/listings?key=...}. */
    public static String listingsPath(String key) {
        return "/v1/listings?key=" + query(key);
    }

    /** Запас и оборот предмета: {@code /v1/analysis?key=...}. */
    public static String analysisPath(String key) {
        return "/v1/analysis?key=" + query(key);
    }

    /** История цены предмета; range — {@code day}, {@code week}, {@code month} и т. п. */
    public static String historyPath(String range, String key) {
        return "/v1/history?range=" + query(range) + "&key=" + query(key);
    }

    /** Значение параметра запроса. */
    public static String query(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * GET запрос к серверу цен (например "/v1/history?key=..."), ответ разбирается в сетевом потоке,
     * колбэк вызывается в игровом потоке; при ошибке — с null.
     */
    public static void fetchJson(String pathAndQuery, java.util.function.Consumer<JsonObject> onDone) {
        if (PpltradesConfig.activeApiUrl().isEmpty()) {
            Minecraft.getInstance().execute(() -> onDone.accept(null));
            return;
        }
        EXECUTOR.execute(() -> {
            JsonObject result = null;
            try {
                HttpResponse<String> response = get(pathAndQuery);
                if (response.statusCode() == 200) {
                    result = JsonParser.parseString(response.body()).getAsJsonObject();
                }
            } catch (Exception e) {
                Ppltrades.LOGGER.warn("Не удалось загрузить {}: {}", pathAndQuery, e.toString());
            }
            JsonObject done = result;
            Minecraft.getInstance().execute(() -> onDone.accept(done));
        });
    }

    /** Follow a bounded number of pages, pinning their opaque cursors to the answering backend. */
    public static void fetchListings(String key, int maxLots, java.util.function.Consumer<JsonObject> onDone) {
        if (PpltradesConfig.activeApiUrl().isEmpty()) {
            Minecraft.getInstance().execute(() -> onDone.accept(null));
            return;
        }
        EXECUTOR.execute(() -> {
            String basePath = listingsPath(key);
            String[] pinned = {null};
            JsonObject result = ListingPages.load(key, 3, maxLots, cursor -> {
                String path = cursor == null ? basePath : basePath + "&cursor=" + query(cursor);
                Function<String, HttpRequest> req = base -> request(base, path).GET().build();
                var response = pinned[0] == null ? send(null, req, true) : send(pinned[0], req);
                if (response.http().statusCode() != 200) {
                    return null;
                }
                pinned[0] = response.base();
                return parseObject(response.http().body());
            });
            Minecraft.getInstance().execute(() -> onDone.accept(result));
        });
    }

    public static boolean listingsComplete(JsonObject response) {
        if (response == null) {
            return false;
        }
        JsonElement complete = response.get("complete");
        if (complete != null) {
            return complete.isJsonPrimitive() && complete.getAsJsonPrimitive().isBoolean() && complete.getAsBoolean();
        }
        return !response.has("nextCursor") || response.get("nextCursor").isJsonNull();
    }

    /** Загрузить настройки сбора с сервера (список торговых миров), асинхронно. */
    public static void refreshConfig() {
        if (!CONFIG_FETCHING.compareAndSet(false, true)) {
            return;
        }
        long generation = TRANSPORT_GENERATION.get();
        EXECUTOR.execute(() -> {
            try {
                HttpResponse<String> response = get("/v1/config");
                if (generation != TRANSPORT_GENERATION.get()) return;
                if (response.statusCode() == 200) {
                    Set<String> worlds = new HashSet<>();
                    JsonObject config = JsonParser.parseString(response.body()).getAsJsonObject();
                    JsonElement latest = config.get("latestVersion");
                    if (latest != null && latest.isJsonPrimitive() && latest.getAsJsonPrimitive().isString()) {
                        ru.sink_q.ppltrades.UpdateNotice.onConfig(latest.getAsString());
                    }
                    JsonElement list = config.get("tradingWorlds");
                    if (list == null || !list.isJsonArray()) {
                        return;
                    }
                    for (JsonElement w : list.getAsJsonArray()) {
                        if (!w.isJsonPrimitive() || !w.getAsString().matches("[0-9a-fA-F]{1,16}")) {
                            return;
                        }
                        worlds.add(w.getAsString().toLowerCase(java.util.Locale.ROOT));
                    }
                    tradingWorlds = Set.copyOf(worlds);
                }
            } catch (Exception e) {
                Ppltrades.LOGGER.warn("Не удалось загрузить настройки сервера цен: {}", e.toString());
            } finally {
                CONFIG_FETCHING.set(false);
            }
        });
    }

    /** Загрузить актуальную статистику цен (асинхронно). */
    public static void refreshPrices() {
        if (!FETCHING.compareAndSet(false, true)) {
            return;
        }
        long generation = TRANSPORT_GENERATION.get();
        EXECUTOR.execute(() -> {
            try {
                HttpResponse<String> response = get("/v1/prices");
                if (generation != TRANSPORT_GENERATION.get()) return;
                if (response.statusCode() != 200) {
                    Ppltrades.LOGGER.warn("Сервер цен ответил {}", response.statusCode());
                    loadPricesCache();
                    return;
                }
                Map<String, Map<PriceStats.Window, PriceStats.Trend>> fresh =
                        parsePrices(JsonParser.parseString(response.body()).getAsJsonObject());
                long now = System.currentTimeMillis();
                prices = fresh;
                pricesFetchedAtMs = now;
                pricesFromCache = false;
                savePricesCache(response.body(), now);
            } catch (Exception e) {
                Ppltrades.LOGGER.warn("Не удалось загрузить цены: {}", e.toString());
                loadPricesCache();
            } finally {
                FETCHING.set(false);
            }
        });
    }

    static Map<String, Map<PriceStats.Window, PriceStats.Trend>> parsePrices(JsonObject root) {
        Map<String, Map<PriceStats.Window, PriceStats.Trend>> result = new HashMap<>();
        JsonElement itemsElement = root.get("items");
        if (itemsElement == null || !itemsElement.isJsonObject()) {
            throw new IllegalArgumentException("Missing or invalid prices items object");
        }
        JsonObject items = itemsElement.getAsJsonObject();
        for (Map.Entry<String, JsonElement> itemEntry : items.entrySet()) {
            if (!itemEntry.getValue().isJsonObject()) {
                continue;
            }
            JsonObject windows = itemEntry.getValue().getAsJsonObject();
            Map<PriceStats.Window, PriceStats.Trend> stats = new EnumMap<>(PriceStats.Window.class);
            for (PriceStats.Window window : PriceStats.Window.values()) {
                PriceStats current = parseStats(windows.get(window.key));
                PriceStats previous = parseStats(windows.get(window.key + "_prev"));
                if (current != null || previous != null) {
                    stats.put(window, new PriceStats.Trend(current, previous));
                }
            }
            if (!stats.isEmpty()) {
                result.put(itemEntry.getKey(), stats);
            }
        }
        return result;
    }

    private static final double MAX_STAT_PRICE = 900_000.0;

    static PriceStats parseStats(JsonElement el) {
        if (el == null || !el.isJsonObject()) {
            return null;
        }
        JsonObject s = el.getAsJsonObject();
        try {
            double min = statPrice(s.get("min"));
            double avg = statPrice(s.get("avg"));
            double median = statPrice(s.get("median"));
            int n = statCount(s.get("n"));
            // The backend parses at most 100,000 payment units, with diamond blocks worth 9;
            // min is no greater than either summary.
            if (min > avg || min > median) {
                return null;
            }
            return new PriceStats(min, avg, median, n);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static double statPrice(JsonElement element) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Missing or nonnumeric price statistic");
        }
        double value = element.getAsDouble();
        if (!Double.isFinite(value) || value <= 0 || value > MAX_STAT_PRICE) {
            throw new IllegalArgumentException("Price statistic outside accepted range");
        }
        return value;
    }

    private static int statCount(JsonElement element) {
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isNumber()) {
            throw new IllegalArgumentException("Missing or nonnumeric listing count");
        }
        double value = element.getAsDouble();
        if (!Double.isFinite(value) || value < 1 || value > Integer.MAX_VALUE || value != Math.rint(value)) {
            throw new IllegalArgumentException("Listing count outside accepted range");
        }
        return (int) value;
    }

    /** @return false, если отправку стоит прекратить до следующей попытки */
    private static final class CollectionCancelled extends RuntimeException {}

    private static ReportBatch.Response sendBatch(CollectionGate.Ticket ticket, boolean scans, String body,
                                                 FlushBackoff backoff) throws Exception {
        Session current = session;
        var request = jsonPost(scans ? "/v2/sign-scans" : "/v2/reports", body, current.token());
        HttpResponse<String> response;
        try {
            response = send(current.base(), base -> {
                // The transport can try another route; check before every actual attempt.
                if (!allowed(ticket, scans)) {
                    throw new CollectionCancelled();
                }
                return request.apply(base);
            }).http();
        } catch (IOException e) {
            forgetToken();
            throw e;
        }
        int status = response.statusCode();
        if (status == 200) {
            if (!scans && allowed(ticket, false)) {
                deliverShopState(ticket, response.body());
            }
            return new ReportBatch.Response(status, response.body());
        }
        var outcome = ReportBatch.classify(status, response.body(), scans ? "scans" : "reports");
        if (outcome != ReportBatch.Outcome.STOP) {
            return new ReportBatch.Response(status, response.body());
        }
        if (status == 401) {
            forgetToken();
        }
        Long retryAfter = FlushBackoff.parseRetryAfter(response.headers().firstValue("Retry-After").orElse(null),
                System.currentTimeMillis());
        backoff.onFailure(System.currentTimeMillis(), retryAfter);
        Ppltrades.LOGGER.warn("Сервер цен ответил HTTP {} на наблюдения; очередь сохранена", status);
        return new ReportBatch.Response(status, response.body());
    }

    /** Новые серверы добавляют к ответу на отчёты {@code shop: {tracked, unread}} — сколько бочек и событий у игрока. */
    private static void deliverShopState(CollectionGate.Ticket ticket, String body) {
        int[] state = shopState(parseObject(body));
        if (state != null) {
            Minecraft.getInstance().execute(() -> {
                if (allowed(ticket, false)) {
                    ru.sink_q.ppltrades.shop.ShopNotifier.onReportState(state[0], state[1]);
                }
            });
        }
    }

    /** {@code {tracked, unread}} из ответа на отчёты или null (старый сервер, некорректное поле). */
    static int[] shopState(JsonObject response) {
        JsonElement shop = response == null ? null : response.get("shop");
        if (shop == null || !shop.isJsonObject()) {
            return null;
        }
        Integer tracked = ru.sink_q.ppltrades.shop.ShopData.optionalCount(shop.getAsJsonObject(), "tracked");
        Integer unread = ru.sink_q.ppltrades.shop.ShopData.optionalCount(shop.getAsJsonObject(), "unread");
        return tracked == null || unread == null ? null : new int[]{tracked, unread};
    }

    /**
     * Serializes copies so a preview omitted to fit the HTTP body limit remains on the queued report
     * for a later attempt. Older servers can continue to ignore the optional field.
     */
    static String serializeBatchBody(String version, String serverAddress, List<JsonObject> batch) {
        return serializeBatchBody(version, serverAddress, batch, false);
    }

    private static String serializeBatchBody(String version, String serverAddress, List<JsonObject> batch,
                                             boolean compact) {
        PpltradesConfig config = PpltradesConfig.get();
        boolean includeMapPreviews = config.collectPrices && config.uploadMapPreviews;
        List<JsonObject> reports = new ArrayList<>(batch.size());
        long now = System.currentTimeMillis();
        for (JsonObject report : batch) {
            JsonObject copy = report.deepCopy();
            if (!includeMapPreviews) {
                copy.remove("mapPreview");
            }
            if (compact && !copy.has("mapSet")) {
                copy.remove("slots");
            }
            // Время наблюдения уходит как «сколько секунд назад»: часы клиента и сервера не сравниваются.
            ObservationId.encodeAge(copy, now);
            reports.add(copy);
        }
        String body = reportsBody(version, serverAddress, reports);
        // The server verifies each set against its slots and shulker contents. Split
        // large batches instead of silently turning their covers into loose maps.
        if (reports.stream().anyMatch(report -> report.has("mapSet"))) return body;
        while (body.getBytes(StandardCharsets.UTF_8).length > ReportBatch.MAX_BYTES) {
            // A too-large batch is split by ReportBatch. Keep images on their reports rather than
            // acknowledging a compacted request that silently discarded the only copy.
            if (stripShulkerContents(reports)) {
                body = reportsBody(version, serverAddress, reports);
                continue;
            }
            boolean removed = false;
            for (JsonObject report : reports) {
                removed |= report.remove("slots") != null;
            }
            if (!removed) {
                break;
            }
            body = reportsBody(version, serverAddress, reports);
        }
        return body;
    }

    /** Убирает содержимое шалкеров из раскладок (поле необязательно: без него оно «неизвестно»). */
    private static boolean stripShulkerContents(List<JsonObject> reports) {
        boolean removed = false;
        for (JsonObject report : reports) {
            JsonElement slots = report.get("slots");
            if (slots == null || !slots.isJsonArray()) {
                continue;
            }
            for (JsonElement slot : slots.getAsJsonArray()) {
                if (slot.isJsonObject()) {
                    removed |= slot.getAsJsonObject().remove("contents") != null;
                    removed |= slot.getAsJsonObject().remove("contentsMore") != null;
                }
            }
        }
        return removed;
    }

    private static String reportsBody(String version, String serverAddress, List<JsonObject> reports) {
        JsonObject body = new JsonObject();
        body.addProperty("modVersion", version);
        body.addProperty("server", serverAddress);
        JsonArray reportArray = new JsonArray();
        reports.forEach(reportArray::add);
        body.add("reports", reportArray);
        return GSON.toJson(body);
    }

    /**
     * Клиент сам вычисляет подтверждение для Mojang из запроса бэкенда и собственного случайного числа.
     * Один адрес обслуживает подтверждение, выдачу токена и дальнейшую отправку отчётов.
     * Так подтверждается, что отчёты шлёт владелец лицензионного аккаунта.
     */
    private static boolean ensureToken() throws Exception {
        long now = System.currentTimeMillis();
        if (session == null) {
            loadSavedToken();
        }
        if (session != null && ApiTransport.baseUrls().contains(session.base())
                && now < session.expiresAtMs() - 5 * 60 * 1000L) {
            return true;
        }
        if (now < authBlockedUntilMs) {
            return false;
        }

        try {
            session = authenticate(false);
            saveToken();
            return true;
        } catch (Exception e) {
            authBlockedUntilMs = now + AUTH_RETRY_DELAY_MS;
            Ppltrades.LOGGER.warn("Авторизация на сервере цен не удалась (повтор через {} мин): {}",
                    AUTH_RETRY_DELAY_MS / 60000, e.toString());
            return false;
        }
    }

    /**
     * Подтверждение лицензии: запрос бэкенда, joinServer у Mojang с производным proof, обмен на токен.
     * В режиме предпросмотра всё (кроме самого Mojang) идёт только на локальный {@link ApiTransport#PREVIEW_BASE}.
     */
    private static Session authenticate(boolean preview) throws Exception {
        return authenticate(Minecraft.getInstance().getUser(), preview ? AuthRoute.PREVIEW : AuthRoute.PRICE, null);
    }

    private enum AuthRoute {
        PRICE, PREVIEW, SPOT_PILOT
    }

    private record VerifiedProof(String base, JsonObject result) {}

    private static Session authenticate(User user, AuthRoute route, String pinnedBase) throws Exception {
        VerifiedProof verified = verifyMojang(user, route, pinnedBase, false, () -> {});
        JsonObject result = verified.result();
        if ("financial".equals(Json.stringOrEmpty(result, "scope"))) {
            throw new AuthProof.Failure(502, "unexpected financial session");
        }
        long expiresAt = Math.multiplyExact(result.get("expiresAt").getAsLong(), 1000L);
        if (result.get("expiresIn") instanceof com.google.gson.JsonPrimitive ttl && ttl.isNumber()) {
            expiresAt = Math.addExact(System.currentTimeMillis(), Math.multiplyExact(ttl.getAsLong(), 1000L));
        }
        return new Session(verified.base(), result.get("token").getAsString(), expiresAt);
    }

    @FunctionalInterface
    private interface ProofGuard {
        void check() throws AuthProof.Failure;
    }

    private static VerifiedProof verifyMojang(User user, AuthRoute route, String pinnedBase,
                                              boolean financial, ProofGuard guard) throws Exception {
        String authPath = financial ? "/v1/auth/financial" : "/v1/auth";
        Function<String, HttpRequest> challengeRequest = base -> request(base, authPath + "/challenge").GET().build();
        ApiTransport.Response answered;
        guard.check();
        try {
            answered = switch (route) {
                case SPOT_PILOT -> ApiTransport.sendSpotPilot(pinnedBase, challengeRequest);
                case PREVIEW -> ApiTransport.sendPreview(challengeRequest);
                case PRICE -> pinnedBase != null ? ApiTransport.send(pinnedBase, challengeRequest)
                        : send(null, challengeRequest);
            };
        } catch (IOException e) {
            throw new AuthProof.Failure(502, "challenge connection");
        }
        HttpResponse<String> challenge = answered.http();
        if (challenge.statusCode() != 200) {
            throw new AuthProof.Failure(challenge.statusCode() == 429 ? 429 : 502,
                    "challenge HTTP " + challenge.statusCode());
        }
        JsonObject auth = JsonParser.parseString(challenge.body()).getAsJsonObject();
        if (financial ? Json.integer(auth, "authVersion", AuthProof.VERSION, AuthProof.VERSION) == null
                : !auth.has("authVersion") || auth.get("authVersion").getAsInt() != AuthProof.VERSION) {
            throw new IllegalStateException("Сервис цен не поддерживает безопасное подтверждение PPLTrades");
        }
        String serverId = auth.get("serverId").getAsString();
        String nonce = AuthProof.newNonce();
        String proof = AuthProof.derive(serverId, nonce);

        guard.check();
        JsonObject mojangBody = new JsonObject();
        mojangBody.addProperty("accessToken", user.getAccessToken());
        mojangBody.addProperty("selectedProfile", user.getProfileId().toString().replace("-", ""));
        mojangBody.addProperty("serverId", proof);
        int mojangStatus;
        try {
            mojangStatus = ApiTransport.joinMojang(GSON.toJson(mojangBody));
        } catch (IOException e) {
            throw new AuthProof.Failure(504, "Mojang connection");
        }
        if (mojangStatus < 200 || mojangStatus >= 300) {
            int status = switch (mojangStatus) {
                case 400, 401, 403 -> 401;
                case 429 -> 429;
                default -> 504;
            };
            throw new AuthProof.Failure(status, "Mojang HTTP " + mojangStatus);
        }

        JsonObject body = new JsonObject();
        body.addProperty("username", user.getName());
        body.addProperty("serverId", serverId);
        body.addProperty("clientNonce", nonce);
        var verifyRequest = jsonPost(authPath + "/verify", GSON.toJson(body), null);
        HttpResponse<String> verify;
        guard.check();
        try {
            verify = switch (route) {
                case SPOT_PILOT -> ApiTransport.sendSpotPilot(pinnedBase, verifyRequest).http();
                case PREVIEW -> ApiTransport.sendPreview(verifyRequest).http();
                case PRICE -> pinnedBase != null ? ApiTransport.sendOnce(pinnedBase, verifyRequest).http()
                        : send(answered.base(), verifyRequest).http();
            };
        } catch (IOException e) {
            throw new AuthProof.Failure(502, "verify connection");
        }
        if (verify.statusCode() != 200) {
            throw new AuthProof.Failure(verify.statusCode(), "verify HTTP " + verify.statusCode());
        }
        return new VerifiedProof(answered.base(), JsonParser.parseString(verify.body()).getAsJsonObject());
    }

    private static HttpResponse<String> sendFinancial(User user, FinancialAuth.Binding target, AuthRoute route,
                                                      BooleanSupplier current, FinancialAuth.Request request,
                                                      boolean retryRead) throws Exception {
        return FINANCIAL_AUTH.send(target, current,
                () -> verifyMojang(user, route, target.origin(), true,
                        () -> FinancialAuth.requireCurrent(current)).result(),
                request, retryRead);
    }

    public static boolean isSiteLoginCode(String code) {
        return code != null && SITE_LOGIN_CODE.matcher(code).matches();
    }

    /** One in-memory confirmation, pinned to the verified account and the selected website. */
    public static final class SiteLoginApproval {
        private final FinancialAuth.Binding target;
        private final AuthRoute route;
        private final String code;
        private final String websiteOrigin;
        private final String nickname;
        private final AtomicBoolean used = new AtomicBoolean();

        private SiteLoginApproval(FinancialAuth.Binding target, AuthRoute route, String code,
                                  String websiteOrigin, String nickname) {
            this.target = target;
            this.route = route;
            this.code = code;
            this.websiteOrigin = websiteOrigin;
            this.nickname = nickname;
        }

        public String origin() {
            return websiteOrigin;
        }

        public String nickname() {
            return nickname;
        }

        public String codeSuffix() {
            return code.substring(code.length() - 4);
        }

        /** Only call on the explicit approval button, never just from parsing the chat command. */
        public void approve(IntConsumer onDone) {
            if (!used.compareAndSet(false, true)) {
                return;
            }
            EXECUTOR.execute(() -> {
                int result = 0;
                try {
                    User user = Minecraft.getInstance().getUser();
                    BooleanSupplier current = () -> siteLoginOriginAllowed(route, target.origin())
                            && validSiteLoginTarget(target.origin(), websiteOrigin, route != AuthRoute.PRICE)
                            && target.profile().equals(Minecraft.getInstance().getUser().getProfileId());
                    HttpResponse<String> response = sendFinancial(user, target, route, current,
                            bearer -> siteLoginRequest(target.origin(), route, "approve", code, bearer), false);
                    JsonObject json = parseObject(response.body());
                    result = siteLoginStatus(response.statusCode(), json);
                    if (result == 200 && !Json.bool(json, "ok")) {
                        result = 0;
                    }
                } catch (AuthProof.Failure e) {
                    result = e.status;
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    // Never log the one-time code, credentials or response body.
                    Ppltrades.LOGGER.debug("PPLTrades site login approval failed: {}", e.getClass().getSimpleName());
                }
                int status = result;
                Minecraft.getInstance().execute(() -> onDone.accept(status));
            });
        }
    }

    /** Look up the pending browser request only after proving the current account itself to Mojang. */
    public static void inspectSiteLogin(String code, BiConsumer<Integer, SiteLoginApproval> onDone) {
        inspectSiteLogin(code, false, onDone);
    }

    public static void inspectSpotPilotLogin(String code, BiConsumer<Integer, SiteLoginApproval> onDone) {
        inspectSiteLogin(code, true, onDone);
    }

    private static void inspectSiteLogin(String code, boolean spotPilot, BiConsumer<Integer, SiteLoginApproval> onDone) {
        User user = Minecraft.getInstance().getUser();
        EXECUTOR.execute(() -> {
            int status = 0;
            SiteLoginApproval result = null;
            // The comments preview build may use only the fixed loopback backend.
            boolean preview = !spotPilot && COMMENTS_PREVIEW;
            AuthRoute route = spotPilot ? AuthRoute.SPOT_PILOT : preview ? AuthRoute.PREVIEW : AuthRoute.PRICE;
            String pilotOrigin = spotPilot ? spotPilotOrigin() : "";
            List<String> origins = spotPilot ? (pilotOrigin.isEmpty() ? List.of() : List.of(pilotOrigin))
                    : preview ? List.of(ApiTransport.PREVIEW_BASE) : ApiTransport.siteLoginBases();
            if (!isSiteLoginCode(code)) {
                status = 400;
            } else if (origins.isEmpty() || !user.getProfileId().equals(Minecraft.getInstance().getUser().getProfileId())) {
                status = 409;
            } else {
                boolean codeNotFound = false;
                for (String origin : origins) {
                    Session verified;
                    try {
                        verified = authenticate(user, route, origin);
                    } catch (AuthProof.Failure e) {
                        status = e.status;
                        Ppltrades.LOGGER.debug("PPLTrades site login proof failed: {}", e.getMessage());
                        if (!retrySiteLoginOnMirror(status)) break;
                        continue;
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Exception e) {
                        status = 502;
                        Ppltrades.LOGGER.debug("PPLTrades site login proof failed: {}", e.getClass().getSimpleName());
                        continue;
                    }
                    try {
                        if (!user.getProfileId().equals(Minecraft.getInstance().getUser().getProfileId())
                                || !siteLoginOriginAllowed(route, origin)) {
                            status = 409;
                            break;
                        }
                        HttpResponse<String> response = siteLoginRequest(verified.base(), route, "inspect", code,
                                verified.token());
                        JsonObject json = parseObject(response.body());
                        status = siteLoginStatus(response.statusCode(), json);
                        if (status == 200) {
                            String target = Json.stringOrEmpty(json, "origin");
                            String nickname = Json.stringOrEmpty(json, "nickname");
                            if (validSiteLoginTarget(origin, target, route != AuthRoute.PRICE)
                                    && user.getName().equalsIgnoreCase(nickname)
                                    && user.getProfileId().equals(Minecraft.getInstance().getUser().getProfileId())) {
                                result = new SiteLoginApproval(new FinancialAuth.Binding(origin, user.getProfileId()),
                                        route, code, target, nickname);
                                break;
                            } else {
                                status = 0;
                            }
                        }
                    } catch (InterruptedException stopped) {
                        Thread.currentThread().interrupt();
                        break;
                    } catch (Exception e) {
                        status = 0;
                        Ppltrades.LOGGER.debug("PPLTrades site login lookup failed: {}", e.getClass().getSimpleName());
                    }
                    codeNotFound |= status == 404;
                    if (!retrySiteLoginOnMirror(status)) break;
                }
                if (result == null && codeNotFound && retrySiteLoginOnMirror(status)) status = 404;
            }
            int doneStatus = status;
            SiteLoginApproval done = result;
            Minecraft.getInstance().execute(() -> onDone.accept(doneStatus, done));
        });
    }

    private static boolean retrySiteLoginOnMirror(int status) {
        return status == 0 || status == 404 || status == 501 || status == 502 || status == 503;
    }

    static boolean validSiteLoginTarget(String transport, String website, boolean exact) {
        return exact ? transport.equals(website)
                : PpltradesConfig.isOfficialSiteOrigin(transport) && PpltradesConfig.isOfficialSiteOrigin(website);
    }

    static int siteLoginStatus(int status, JsonObject json) {
        // A gateway's generic 404 is different from the login API rejecting a pairing code.
        return status == 404 && !"pairing not found".equals(Json.stringOrEmpty(json, "error")) ? 501 : status;
    }

    private static boolean siteLoginOriginAllowed(AuthRoute route, String origin) {
        return switch (route) {
            case SPOT_PILOT -> origin.equals(spotPilotOrigin());
            case PREVIEW -> COMMENTS_PREVIEW && ApiTransport.PREVIEW_BASE.equals(origin);
            case PRICE -> ApiTransport.siteLoginBases().contains(origin);
        };
    }

    private static HttpResponse<String> siteLoginRequest(String origin, AuthRoute route, String step, String code,
                                                         String bearer) throws Exception {
        JsonObject body = new JsonObject();
        body.addProperty("code", code);
        var req = jsonPost("/v1/site-login/" + step, GSON.toJson(body), bearer);
        return switch (route) {
            case SPOT_PILOT -> ApiTransport.sendSpotPilot(origin, req).http();
            case PREVIEW -> ApiTransport.sendPreview(req).http();
            case PRICE -> ApiTransport.sendOnce(origin, req).http();
        };
    }

    // ---- Комментарии ----

    private static final boolean COMMENTS_PREVIEW = Boolean.getBoolean("ppltrades.commentsPreview");
    private static final long PREVIEW_AUTH_RETRY_DELAY_MS = 15_000L;
    // доступ только из сетевого потока; токен предпросмотра только в памяти и только для loopback
    private static Session previewSession;
    private static long previewAuthBlockedUntilMs;

    static {
        if (COMMENTS_PREVIEW) {
            Ppltrades.LOGGER.warn("PPLTrades: предпросмотр комментариев включён, комментарии идут на {}",
                    ApiTransport.PREVIEW_BASE);
        }
    }

    /**
     * Включён ли локальный предпросмотр комментариев (JVM-флаг {@code -Dppltrades.commentsPreview=true}).
     * Тогда чтение и отправка комментариев идут только на {@code http://127.0.0.1:8788}, без отката на основной сервер.
     */
    /** Все запросы идут на локальный бэкенд разработки ({@code -Dppltrades.localBackend=true}). */
    public static boolean localBackend() {
        return ApiTransport.localBackend();
    }

    public static boolean commentsPreview() {
        return COMMENTS_PREVIEW;
    }

    /**
     * GET {@code /v1/comments?key=...[&before=...]}. Для следующей страницы передаётся адрес первой.
     * Колбэк в игровом потоке:
     * адрес ответившего бэкенда и JSON (HTTP 200) либо {@code (null, null)} при ошибке.
     */
    public static void fetchComments(String key, Long before, String pinnedBase, BiConsumer<String, JsonObject> onDone) {
        java.util.Objects.requireNonNull(onDone, "onDone");
        if (key == null || key.isEmpty() || before != null && pinnedBase == null
                || !COMMENTS_PREVIEW && PpltradesConfig.activeApiUrl().isEmpty()) {
            Minecraft.getInstance().execute(() -> onDone.accept(null, null));
            return;
        }
        String path = "/v1/comments?key=" + query(key)
                + (before != null ? "&before=" + before.longValue() : "");
        EXECUTOR.execute(() -> {
            String source = null;
            JsonObject result = null;
            try {
                java.util.function.Function<String, HttpRequest> req = base -> request(base, path).GET().build();
                ApiTransport.Response received = COMMENTS_PREVIEW ? ApiTransport.sendPreview(req) : send(pinnedBase, req);
                HttpResponse<String> response = received.http();
                if (response.statusCode() == 200) {
                    result = parseObject(response.body());
                    if (result != null) {
                        source = received.base();
                    }
                }
            } catch (Exception e) {
                Ppltrades.LOGGER.warn("Не удалось загрузить комментарии: {}", e.toString());
            }
            String doneSource = source;
            JsonObject done = result;
            Minecraft.getInstance().execute(() -> onDone.accept(doneSource, done));
        });
    }

    // ---- Аватары авторов комментариев ----

    /** PNG лица 8x8 (с наложенным слоем шляпы) весит сотни байт; запас на большие картинки до 64x64. */
    static final int MAX_AVATAR_BYTES = 16 * 1024;

    /**
     * Свои потоки для аватаров: десятки мелких запросов не должны стоять в очереди за ценами и комментариями
     * в однопоточном {@link #EXECUTOR}, а друг друга ждать по одному.
     */
    private static final ExecutorService AVATAR_EXECUTOR = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "PPLTrades-Avatars");
        t.setDaemon(true);
        return t;
    });

    /** Ответ на запрос аватара: HTTP-статус (0 — сервер недоступен/ошибка связи) и тело при 200. */
    public record Avatar(int status, byte[] png) {}

    /** {@code /v1/comments/avatar/{uuid}}: 32 строчные hex-цифры без дефисов. */
    static String avatarPath(UUID id) {
        return "/v1/comments/avatar/" + id.toString().replace("-", "").toLowerCase(java.util.Locale.ROOT);
    }

    /**
     * GET {@code /v1/comments/avatar/{uuid}} — лицо автора 8x8 PNG, собранное и закешированное бэкендом.
     * 404 — своего скина нет (рисовать стандартный), 503 — бэкенд занят. Предпочитается адрес, с которого
     * пришли комментарии ({@code pinnedBase}), если он всё ещё разрешён. Будущее завершается в потоке загрузки.
     */
    public static CompletableFuture<Avatar> fetchAvatar(UUID id, String pinnedBase) {
        java.util.Objects.requireNonNull(id, "id");
        String path = avatarPath(id);
        return CompletableFuture.supplyAsync(() -> {
            try {
                java.util.function.Function<String, HttpRequest> req = base -> HttpRequest.newBuilder(URI.create(base + path))
                        .timeout(Duration.ofSeconds(15))
                        .header("User-Agent", "PPLTrades/" + modVersion())
                        .header("Accept", "image/png")
                        .GET().build();
                HttpResponse<byte[]> response;
                if (COMMENTS_PREVIEW) {
                    response = ApiTransport.sendPreviewBytes(req, MAX_AVATAR_BYTES);
                } else {
                    String base = pinnedBase != null && ApiTransport.baseUrls().contains(pinnedBase) ? pinnedBase : null;
                    response = ApiTransport.sendBytes(base, req, MAX_AVATAR_BYTES);
                }
                int status = response.statusCode();
                return new Avatar(status, status == 200 ? response.body() : null);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Avatar(0, null);
            } catch (Exception e) {
                Ppltrades.LOGGER.debug("Не удалось загрузить аватар {}: {}", id, e.toString());
                return new Avatar(0, null);
            }
        }, AVATAR_EXECUTOR);
    }

    /**
     * POST {@code /v1/comments} с телом {@code {key, text}} от имени подтверждённого лицензионного аккаунта.
     * Ровно одна попытка на закреплённый адрес токена (без перебора маршрутов/зеркал), чтобы не создать дубликат.
     * Колбэк в игровом потоке, {@code (status, json)}:
     * <ul>
     *     <li>201 — успех, json = {@code {comment:{...}}} (гарантированно содержит объект comment);</li>
     *     <li>401 — подтверждение аккаунта не удалось (офлайн-аккаунт, Mojang недоступен, токен отклонён;
     *     токен сброшен, следующая явная попытка авторизуется заново), json = тело ответа или null;</li>
     *     <li>прочие HTTP-статусы (400/403/413/429/5xx...) — как есть, json = тело ответа, если это JSON-объект, иначе null;</li>
     *     <li>0 — ошибка сети/таймаут (результат неизвестен: сервер мог сохранить комментарий) или 201 с некорректным JSON.</li>
     * </ul>
     */
    public static void postComment(String key, String text, BiConsumer<Integer, JsonObject> onDone) {
        java.util.Objects.requireNonNull(onDone, "onDone");
        JsonObject body = new JsonObject();
        body.addProperty("key", key == null ? "" : key);
        body.addProperty("text", text == null ? "" : text);
        String json = GSON.toJson(body);
        EXECUTOR.execute(() -> {
            int status = 0;
            JsonObject result = null;
            try {
                boolean preview = COMMENTS_PREVIEW;
                if (preview ? !ensurePreviewToken() : !ensureToken()) {
                    status = 401;
                } else {
                    Session s = preview ? previewSession : session;
                    var req = jsonPost("/v1/comments", json, s.token());
                    HttpResponse<String> response = preview
                            ? ApiTransport.sendPreview(req).http()
                            : ApiTransport.sendOnce(s.base(), req).http();
                    status = response.statusCode();
                    result = parseObject(response.body());
                    if (status == 401) {
                        if (preview) {
                            previewSession = null;
                        } else {
                            forgetToken();
                        }
                    } else if (status == 201) {
                        JsonElement comment = result == null ? null : result.get("comment");
                        if (comment == null || !comment.isJsonObject()) {
                            status = 0;
                            result = null;
                        }
                    }
                }
            } catch (Exception e) {
                status = 0;
                result = null;
                Ppltrades.LOGGER.warn("Не удалось отправить комментарий: {}", e.toString());
            }
            int doneStatus = status;
            JsonObject done = result;
            Minecraft.getInstance().execute(() -> onDone.accept(doneStatus, done));
        });
    }

    /**
     * POST {@code /v1/comments/{id}/reports} with a public report reason. The request is pinned to
     * the exact backend that returned the comment and is attempted once; the callback runs on the game thread.
     */
    public static void reportComment(String source, long commentId, String reason, IntConsumer onDone) {
        java.util.Objects.requireNonNull(onDone, "onDone");
        EXECUTOR.execute(() -> {
            int status = 0;
            try {
                if (commentId > 0 && isCommentReportReason(reason)
                        && (COMMENTS_PREVIEW ? ApiTransport.PREVIEW_BASE.equals(source) : source != null)) {
                    JsonObject body = new JsonObject();
                    body.addProperty("reason", reason);
                    String path = "/v1/comments/" + commentId + "/reports";
                    java.util.function.Function<String, HttpRequest> req =
                            jsonPost(path, GSON.toJson(body), null);
                    ApiTransport.Response sent = COMMENTS_PREVIEW
                            ? ApiTransport.sendPreview(req)
                            : ApiTransport.sendOnce(source, req);
                    HttpResponse<String> response = sent.http();
                    status = response.statusCode();
                    if (status == 200) {
                        JsonObject result = parseObject(response.body());
                        JsonElement reported = result == null ? null : result.get("reported");
                        if (reported == null || !reported.isJsonPrimitive()
                                || !reported.getAsJsonPrimitive().isBoolean() || !reported.getAsBoolean()) {
                            status = 0;
                        }
                    }
                }
            } catch (Exception e) {
                status = 0;
                Ppltrades.LOGGER.warn("Не удалось отправить жалобу на комментарий: {}", e.toString());
            }
            int doneStatus = status;
            Minecraft.getInstance().execute(() -> onDone.accept(doneStatus));
        });
    }

    /**
     * Запрос панели продавца ({@code /v1/shop...}) от имени подтверждённого аккаунта: GET, если {@code body}
     * равен null, иначе POST с JSON. Одна попытка на адрес, выдавший токен. Колбэк в игровом потоке:
     * {@code (status, json)}, где status 0 — ошибка сети, 401 — аккаунт не подтверждён.
     */
    public static void shopRequest(String path, JsonObject body, BiConsumer<Integer, JsonObject> onDone) {
        java.util.Objects.requireNonNull(onDone, "onDone");
        String json = body == null ? null : GSON.toJson(body);
        EXECUTOR.execute(() -> {
            int status = 0;
            JsonObject result = null;
            try {
                if (!ensureToken()) {
                    status = 401;
                } else {
                    Session s = session;
                    java.util.function.Function<String, HttpRequest> req = json != null
                            ? jsonPost(path, json, s.token())
                            : base -> request(base, path).header("Authorization", "Bearer " + s.token()).GET().build();
                    HttpResponse<String> response = ApiTransport.sendOnce(s.base(), req).http();
                    status = response.statusCode();
                    result = parseObject(response.body());
                    if (status == 401) {
                        forgetToken();
                    }
                }
            } catch (Exception e) {
                status = 0;
                result = null;
                Ppltrades.LOGGER.warn("Не удалось загрузить данные бочек: {}", e.toString());
            }
            int doneStatus = status;
            JsonObject done = result;
            Minecraft.getInstance().execute(() -> onDone.accept(doneStatus, done));
        });
    }

    public static String spotPilotOrigin() {
        return SpotPilotTarget.configured(FabricLoader.getInstance().getConfigDir(),
                System.getProperty(SpotPilotTarget.PROPERTY));
    }

    /** Authenticated exchange calls are bound to the selected pilot and Minecraft account. */
    public static void exchangeRequest(String origin, String path, JsonObject body, String expectedAccount,
                                       BiConsumer<Integer, JsonObject> onDone) {
        java.util.Objects.requireNonNull(onDone, "onDone");
        String json = body == null ? null : GSON.toJson(body);
        boolean write = json != null;
        boolean publicRead = !write && SpotPilotTarget.publicRead(path);
        User user = Minecraft.getInstance().getUser();
        FinancialAuth.Binding target = new FinancialAuth.Binding(origin, user.getProfileId());
        BooleanSupplier current = () -> origin != null && !origin.isEmpty() && origin.equals(spotPilotOrigin())
                && (publicRead || target.profile().equals(Minecraft.getInstance().getUser().getProfileId()));
        EXECUTOR.execute(() -> {
            int status = 0;
            JsonObject result = null;
            try {
                if (!current.getAsBoolean() || !SpotPilotTarget.allows(path, write)
                        || (write && expectedAccount == null)
                        || (expectedAccount != null && !target.account().equals(expectedAccount))) {
                    status = 409;
                } else {
                    FinancialAuth.Request send = bearer -> ApiTransport.sendSpotPilot(origin, base -> {
                        var builder = request(base, path);
                        if (bearer != null) {
                            builder.header("Authorization", "Bearer " + bearer)
                                    .header("X-Exchange-Account", target.account());
                        }
                        if (!write) return builder.GET().build();
                        if (!path.startsWith("/v1/exchange/wallet/")) builder.header("X-Exchange-Mode", "spot-pilot");
                        return builder.header("Content-Type", "application/json")
                                .POST(HttpRequest.BodyPublishers.ofString(json)).build();
                    }).http();
                    HttpResponse<String> response = publicRead ? send.send(null)
                            : sendFinancial(user, target, AuthRoute.SPOT_PILOT, current, send, !write);
                    status = response.statusCode();
                    result = parseObject(response.body());
                }
            } catch (AuthProof.Failure ex) {
                status = ex.status;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                status = 0;
                result = null;
                Ppltrades.LOGGER.warn("Не удалось выполнить запрос биржи: {}", e.getClass().getSimpleName());
            }
            int doneStatus = status;
            JsonObject done = result;
            Minecraft.getInstance().execute(() -> {
                if (done == null || current.getAsBoolean()) {
                    onDone.accept(doneStatus, done);
                } else {
                    onDone.accept(write ? 0 : 409, null);
                }
            });
        });
    }

    private static boolean isCommentReportReason(String reason) {
        return "prohibited_words".equals(reason) || "harassment".equals(reason)
                || "spam".equals(reason) || "other".equals(reason);
    }

    private static boolean ensurePreviewToken() {
        long now = System.currentTimeMillis();
        if (previewSession != null && now < previewSession.expiresAtMs() - 5 * 60 * 1000L) {
            return true;
        }
        if (now < previewAuthBlockedUntilMs) {
            return false;
        }
        try {
            previewSession = authenticate(true);
            return true;
        } catch (Exception e) {
            previewSession = null;
            previewAuthBlockedUntilMs = now + PREVIEW_AUTH_RETRY_DELAY_MS;
            Ppltrades.LOGGER.warn("Авторизация на сервере предпросмотра комментариев не удалась: {}", e.toString());
            return false;
        }
    }

    private static JsonObject parseObject(String body) {
        try {
            JsonElement element = JsonParser.parseString(body);
            return element.isJsonObject() ? element.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static java.util.function.Function<String, HttpRequest> jsonPost(String path, String json, String bearer) {
        return base -> {
            HttpRequest.Builder builder = request(base, path)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
            if (bearer != null) {
                builder.header("Authorization", "Bearer " + bearer);
            }
            return builder.build();
        };
    }

    /** Токен с диска, если он выдан этому же аккаунту для этого же бэкенда. */
    private static void loadSavedToken() {
        try {
            String source = PrivateJsonFiles.readIfExists(LocalFiles.TOKEN, PrivateJsonFiles.TOKEN_MAX_BYTES);
            if (source == null) {
                return;
            }
            JsonObject saved = JsonParser.parseString(source).getAsJsonObject();
            if (!saved.has("authVersion") || saved.get("authVersion").getAsInt() != AuthProof.VERSION) {
                return;
            }
            String base = saved.get("apiUrl").getAsString();
            if (saved.get("uuid").getAsString().equals(Minecraft.getInstance().getUser().getProfileId().toString())
                    && ApiTransport.baseUrls().contains(base)) {
                session = new Session(base, saved.get("token").getAsString(), saved.get("expiresAtMs").getAsLong());
            }
        } catch (Exception e) {
            Ppltrades.LOGGER.warn("Не удалось прочитать сохранённый токен");
        }
    }

    private static void saveToken() {
        try {
            JsonObject saved = new JsonObject();
            saved.addProperty("uuid", Minecraft.getInstance().getUser().getProfileId().toString());
            saved.addProperty("authVersion", AuthProof.VERSION);
            saved.addProperty("apiUrl", session.base());
            saved.addProperty("token", session.token());
            saved.addProperty("expiresAtMs", session.expiresAtMs());
            PrivateJsonFiles.write(LocalFiles.TOKEN, PrivateJsonFiles.TOKEN_MAX_BYTES, writer -> GSON.toJson(saved, writer));
        } catch (Exception e) {
            Ppltrades.LOGGER.warn("Не удалось сохранить токен");
        }
    }

    private static void forgetToken() {
        session = null;
        try {
            PrivateJsonFiles.delete(LocalFiles.TOKEN);
        } catch (Exception ignored) {
        }
    }

    private static HttpResponse<String> post(String pinnedBase, String path, String json, String bearer) throws Exception {
        return send(pinnedBase, jsonPost(path, json, bearer)).http();
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return send(null, base -> request(base, path).GET().build(), true).http();
    }

    /** Запрос через ApiTransport (зеркала, прокси); при полной недоступности — подсказка игроку. */
    private static ApiTransport.Response send(String pinnedBase,
            java.util.function.Function<String, HttpRequest> request) throws java.io.IOException, InterruptedException {
        return send(pinnedBase, request, false);
    }

    private static ApiTransport.Response send(String pinnedBase, Function<String, HttpRequest> request, boolean publicRead)
            throws IOException, InterruptedException {
        try {
            ApiTransport.Response response = publicRead && pinnedBase == null
                    ? ApiTransport.sendPublicRead(request) : ApiTransport.send(pinnedBase, request);
            if (unreachableNotified) {
                notifyRestored();
            }
            unreachableNotified = false;
            failures = 0;
            retryAtMs = 0;
            return response;
        } catch (java.io.IOException e) {
            // VPN часто «моргает» при переключении: пробуем снова через 30 с, 1, 2, затем каждые 5 мин
            long delay = RETRY_DELAYS_MS[Math.min(failures, RETRY_DELAYS_MS.length - 1)];
            failures++;
            retryAtMs = System.currentTimeMillis() + delay;
            // одно медленное подключение — не повод писать в чат; сообщаем после нескольких неудач подряд
            if (failures >= NOTIFY_AFTER_FAILURES) {
                notifyUnreachable();
            }
            throw e;
        }
    }

    /** Сколько неудачных попыток подряд (~2–3 мин с учётом повторов) до сообщения в чат. */
    private static final int NOTIFY_AFTER_FAILURES = 3;

    private static void notifyRestored() {
        if (!PpltradesConfig.get().notifyUnreachable) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendSystemMessage(net.minecraft.network.chat.Component.translatable(
                        "ppltrades.message.api_restored").withStyle(net.minecraft.ChatFormatting.GREEN));
            }
        });
    }

    private static final long[] RETRY_DELAYS_MS = {30_000, 60_000, 120_000, 300_000};
    private static volatile int failures;
    private static volatile long retryAtMs;

    /** Пора повторить запросы после сбоя связи (вызывается из игрового тика). */
    public static boolean retryDue() {
        long at = retryAtMs;
        if (at == 0 || System.currentTimeMillis() < at) {
            return false;
        }
        retryAtMs = 0;
        return true;
    }

    /** Один раз за «отключение» пишем в чат, что сервер цен недоступен и что можно сделать. */
    private static void notifyUnreachable() {
        if (unreachableNotified || !PpltradesConfig.get().notifyUnreachable) {
            return;
        }
        unreachableNotified = true;
        boolean proxy = ApiTransport.hasProxy();
        Minecraft mc = Minecraft.getInstance();
        mc.execute(() -> {
            if (mc.player != null) {
                mc.player.sendSystemMessage(net.minecraft.network.chat.Component.translatable(proxy
                                ? "ppltrades.message.api_unreachable.proxy" : "ppltrades.message.api_unreachable")
                        .withStyle(net.minecraft.ChatFormatting.GOLD));
            }
        });
    }

    private static HttpRequest.Builder request(String base, String path) {
        return HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(30)) // запрос целиком; через медленный VPN 15 с иногда не хватало
                .header("User-Agent", "PPLTrades/" + modVersion());
    }

    private static String modVersion() {
        return FabricLoader.getInstance().getModContainer(Ppltrades.MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString())
                .orElse("unknown");
    }
}
