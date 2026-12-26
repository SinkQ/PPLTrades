package ru.sink_q.ppltrades;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.annotations.SerializedName;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.StringReader;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/** Конфиг config/ppltrades.json. Создаётся со значениями по умолчанию при первом запуске. */
public final class PpltradesConfig {
    /** Адрес бэкенда со статистикой цен. */
    public static final String DEFAULT_API_URL = "https://ppltrades.pages.dev";
    private static final String LEGACY_API_URL = "https://ppltrades.mooo.com";
    /**
     * Встроенные зеркала официального сервиса (тот же бэкенд без Cloudflare, поэтому токены и сессии
     * действуют и там). Пробуются после {@link #mirrorUrls} пользователя и только при стандартном
     * {@link #apiUrl}: токен своего бэкенда не должен уходить на наше зеркало. В конфиг не пишутся,
     * так что доходят и до уже установленных клиентов.
     */
    public static final List<String> BUILTIN_MIRROR_URLS = List.of("https://ppltrades.chickenkiller.com");

    /** Встроенные зеркала для данного основного адреса (пусто для своего бэкенда). */
    public static List<String> builtinMirrorsFor(String primary) {
        return primary != null && DEFAULT_API_URL.equalsIgnoreCase(normalizeApiUrl(primary))
                ? BUILTIN_MIRROR_URLS : List.of();
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    public static final int MAX_SIGN_ALIASES = 200;
    public static final int MAX_ALIASES_PER_ITEM = 32;
    private static final int MAX_ALIAS_LENGTH = 128;
    private static final int MAX_ALIAS_ITEM_ID_LENGTH = 256;
    private static final Pattern ALIAS_ITEM_ID = Pattern.compile("(?:[a-z0-9_.-]+:)?[a-z0-9/._-]+");
    public static final int MAX_FAVORITE_ITEMS = 512;
    private static final int MAX_FAVORITE_ITEM_ID_LENGTH = 256;
    private static final Pattern FAVORITE_ITEM_ID = Pattern.compile("(?:[a-z0-9_.-]+:)?[a-z0-9/._-]+");

    private static volatile PpltradesConfig instance = new PpltradesConfig();

    /** URL бэкенда цен (без завершающего /). */
    public String apiUrl = DEFAULT_API_URL;
    /**
     * Запасные адреса сервиса цен на случай, если основной недоступен (например, блокировка Cloudflare).
     * Пробуются по порядку после apiUrl.
     */
    public List<String> mirrorUrls = List.of();
    /**
     * Прокси для запросов к сервису цен: "system" — системный прокси (Windows / HTTPS_PROXY),
     * "none" — напрямую, или "http://127.0.0.1:10809". Если через прокси не вышло, мод пробует напрямую.
     */
    public String proxy = "system";
    /** Отправлять цены из открытых бочек на сервер статистики. */
    public volatile boolean collectPrices = true;
    /** Если товар выкупили, пока бочка была открыта, при закрытии сообщить, что она распродана. */
    public boolean reportSoldOutOnClose = true;
    /** В торговом мире читать таблички всех бочек вокруг и отправлять их цены (без остатка). */
    public volatile boolean scanSigns = true;
    /** Upload locked map images with filled-map shop reports. */
    @SerializedName("uploadPublicMapPreviews")
    public boolean uploadMapPreviews = true;
    /** Показывать цены в подсказке при зажатом Shift. */
    public boolean showPrices = true;
    /** Дополнительные названия на табличках: {"minecraft:redstone_block": ["ред блок"]}. */
    public Map<String, List<String>> signSearchAliases = Map.of();
    /** Локальное избранное каталога хранится как список ID предметов, без сетевой синхронизации. */
    public List<String> favoriteItems = List.of();

    // --- подсказка с ценами ---------------------------------------------------------------------
    /** По какой клавише показывать категорию и цены в подсказке. */
    public TooltipTrigger tooltipTrigger = TooltipTrigger.SHIFT;
    /** Подсказка "Зажмите Shift — цены", если у предмета есть цены, а клавиша не нажата. */
    public boolean showTriggerHint = true;
    public boolean showCategory = true;
    public PriceLayout priceLayout = PriceLayout.TABLE;
    public PriceUnit priceUnit = PriceUnit.AUTO;
    public PriceCurrency priceCurrency = PriceCurrency.DIAMONDS;
    public boolean litematicaPrices = true;
    public PriceCurrency litematicaCurrency = PriceCurrency.MIXED;
    public boolean litematicaPurchasePrices = false;
    public LitematicaHighlightMode litematicaHighlightMode = LitematicaHighlightMode.WHITE;
    public boolean showMedian = true;
    public boolean showAvg = true;
    public boolean showMin = true;
    public boolean showListings = true;
    public boolean showHour = true;
    public boolean showDay = true;
    public boolean showWeek = true;
    /** Склеивать периоды с одинаковыми данными в одну строку ("Час–неделя"). */
    public boolean mergeEqualWindows = true;
    /** Сравнение с прошлым периодом той же длины. */
    public TrendMode trend = TrendMode.FULL;

    // --- поиск по табличкам ----------------------------------------------------------------------
    /** Что писать в чат после запуска поиска по табличкам. */
    public SearchOverlay searchOverlay = SearchOverlay.ITEM_NAME;
    public SearchCommandHandler searchCommandHandler = SearchCommandHandler.AUTO;
    public boolean signSearchClassicMode = false;
    public TargetSort signSearchSort = TargetSort.PRICE;
    public boolean signSearchNavigationHud = true;
    public boolean signSearchResultsHud = true;
    public boolean signSearchKeyHints = false;
    public boolean signSearchThroughBlocks = true;
    public boolean signSearchHighlights = true;
    public boolean signSearchCategoryBeam = true;
    public boolean signSearchCategoryBeamSound = true;
    /** Подсказка с товаром, ценой и проверкой формата при редактировании таблички на торговой бочке. */
    public boolean signHints = true;
    /** Оценка сделки рядом с открытой торговой бочкой: выгодна ли цена и где дешевле. */
    public boolean dealHints = true;
    /** Насколько подробна подсказка при редактировании таблички. */
    public PanelStyle panelStyle = PanelStyle.MINIMAL;
    public PanelStyle dealPanelStyle = PanelStyle.MINIMAL;
    /** Сдвиг панели оценки сделки от места по умолчанию (перетаскивание мышью) и её масштаб (колесо). */
    public int dealPanelX = 0;
    public int dealPanelY = 0;
    public double dealPanelScale = 1.0;

    // --- мои бочки -------------------------------------------------------------------------------
    /** Уведомления о покупках и закончившемся товаре в своих бочках (и сводка пропущенного при входе). */
    public boolean shopNotifications = true;
    public boolean shopSoldOutAlerts = true;
    public int shopLowStock = 8;
    public int priceRefreshMinutes = 10;
    public int walletRefreshMinutes = 5;
    /** Сообщать, когда кто-то выставил тот же товар дешевле. */
    public boolean shopUndercutAlerts = true;
    public boolean shopMapCompetition = false;

    // --- биржа и кошелёк -------------------------------------------------------------------------
    /** Кнопка и клавиша биржи. */
    public boolean exchangeEnabled = true;
    /** Кнопка кошелька и уведомления о пополнениях и выводах. */
    public boolean walletEnabled = true;

    // --- сеть ------------------------------------------------------------------------------------
    /** Писать в чат, если сервер цен недоступен. */
    public boolean notifyUnreachable = true;
    /** Сообщать в чате о новой версии мода со ссылкой на GitHub Releases. */
    public boolean notifyUpdates = true;

    public enum TooltipTrigger { SHIFT, ALT, CONTROL, ALWAYS }

    public enum PriceLayout { TABLE, COMPACT }
    public enum TargetSort { PRICE, DISTANCE, STOCK, VALUE }

    public enum PriceUnit {
        AUTO, PIECE, STACK, SHULKER;

        /** Шалкер — 27 стаков. */
        public static final int SHULKER_STACKS = 27;

        /** Сколько предметов в единице цены; стак и шалкер есть только у стакающихся предметов. AUTO = штука. */
        public int size(int maxStack) {
            if (maxStack <= 1) {
                return 1;
            }
            return switch (this) {
                case STACK -> maxStack;
                case SHULKER -> SHULKER_STACKS * maxStack;
                case AUTO, PIECE -> 1;
            };
        }

        /** Следующая единица в переключателе окна предмета: штука → стак → шалкер → штука. */
        public PriceUnit next() {
            return switch (this) {
                case AUTO, PIECE -> STACK;
                case STACK -> SHULKER;
                case SHULKER -> PIECE;
            };
        }
    }

    /** EXACT: целые блоки, когда сумма делится на 9 без остатка, иначе алмазы. */
    public enum PriceCurrency { DIAMONDS, BLOCKS, MIXED, EXACT }

    public enum LitematicaHighlightMode { WHITE, RAINBOW }

    public enum TrendMode { OFF, ARROW, FULL }

    public enum SearchOverlay { OFF, ITEM_NAME, FILTER, BOTH }

    public enum SearchCommandHandler { PPLTRADES, POCHATOK, AUTO }

    public enum PanelStyle { MINIMAL, DETAILED }

    public static PpltradesConfig get() {
        return instance;
    }

    public static String activeApiUrl() {
        return instance.effectiveApiUrl();
    }

    public String effectiveApiUrl() {
        return isSecureApiUrl(apiUrl) ? normalizeApiUrl(apiUrl) : "";
    }

    /** Only these exact HTTPS origins may receive website pairing codes. */
    public static boolean isOfficialSiteOrigin(String origin) {
        if (origin == null) return false;
        return DEFAULT_API_URL.equalsIgnoreCase(origin)
                || BUILTIN_MIRROR_URLS.stream().anyMatch(origin::equalsIgnoreCase);
    }

    public static synchronized void load() {
        Path path = configPath();
        ConfigRead read = readForLoad(path);
        PpltradesConfig loaded = read.config();
        if (!read.saveOnLoad()) {
            // Invalid, oversized, unreadable and linked files must not opt the user into uploads.
            // Keep the original file for repair; only an explicit UI save may replace a regular file.
            Ppltrades.LOGGER.error("Не удалось прочитать конфиг PPLTrades; сбор цен отключён, файл оставлен без изменений");
        }
        // Переносим только прежний адрес по умолчанию и заглушки из ранних версий.
        String url = loaded.apiUrl == null ? DEFAULT_API_URL : normalizeApiUrl(loaded.apiUrl);
        if (LEGACY_API_URL.equalsIgnoreCase(url)
                || (LEGACY_API_URL + ":8443").equalsIgnoreCase(url)
                || url.contains("ppltrades.example.com")
                || url.contains("pplttrades.mooo.com")
                || url.contains("ppltrades.mooo.com")) { // старый адрес до переезда на Cloudflare Pages
            loaded.apiUrl = DEFAULT_API_URL;
        } else {
            // Keep invalid input unchanged so it remains available for repair in the config screen.
            if (url.isBlank() || isSecureApiUrl(url)) {
                loaded.apiUrl = url;
            }
        }
        if (loaded.signSearchAliases == null) {
            loaded.signSearchAliases = Map.of();
        }
        if (loaded.mirrorUrls == null) {
            loaded.mirrorUrls = List.of();
        }
        loaded.proxy = proxyWithoutCredentials(loaded.proxy);
        // неизвестные/старые значения перечислений Gson читает как null
        if (loaded.tooltipTrigger == null) {
            loaded.tooltipTrigger = TooltipTrigger.SHIFT;
        }
        if (loaded.priceLayout == null) {
            loaded.priceLayout = PriceLayout.TABLE;
        }
        if (loaded.priceUnit == null) {
            loaded.priceUnit = PriceUnit.AUTO;
        }
        if (loaded.trend == null) {
            loaded.trend = TrendMode.FULL;
        }
        if (loaded.searchOverlay == null) {
            loaded.searchOverlay = SearchOverlay.ITEM_NAME;
        }
        if (loaded.searchCommandHandler == null) {
            loaded.searchCommandHandler = SearchCommandHandler.AUTO;
        }
        if (loaded.panelStyle == null) {
            loaded.panelStyle = PanelStyle.MINIMAL;
        }
        instance = loaded;
        if (read.saveOnLoad()) {
            save();
        }
    }

    record ConfigRead(PpltradesConfig config, boolean saveOnLoad) {}

    /** No Minecraft/Fabric state is needed to validate a local config. */
    static ConfigRead readForLoad(Path path) {
        try {
            String source = PrivateJsonFiles.readIfExists(path, PrivateJsonFiles.CONFIG_MAX_BYTES);
            if (source == null) {
                return new ConfigRead(new PpltradesConfig(), true);
            }
            JsonObject root;
            try (JsonReader reader = GSON.newJsonReader(new StringReader(source))) {
                reader.setNestingLimit(64);
                root = GSON.fromJson(reader, JsonObject.class);
                if (root == null || reader.peek() != JsonToken.END_DOCUMENT) {
                    throw new IOException();
                }
            }
            JsonElement collecting = root.get("collectPrices");
            if (collecting != null && (collecting.isJsonNull() || !collecting.isJsonPrimitive()
                    || (!collecting.getAsJsonPrimitive().isBoolean()
                    && !(collecting.getAsJsonPrimitive().isString()
                    && ("true".equalsIgnoreCase(collecting.getAsString())
                    || "false".equalsIgnoreCase(collecting.getAsString())))))) {
                throw new IOException();
            }
            normalizeEnumValue(root, "priceCurrency", PriceCurrency.values(), PriceCurrency.DIAMONDS);
            normalizeEnumValue(root, "signSearchSort", TargetSort.values(), TargetSort.PRICE);
            normalizeEnumValue(root, "litematicaCurrency", PriceCurrency.values(), PriceCurrency.MIXED);
            normalizeEnumValue(root, "litematicaHighlightMode",
                    LitematicaHighlightMode.values(), LitematicaHighlightMode.WHITE);
            normalizeEnumValue(root, "panelStyle", PanelStyle.values(), PanelStyle.MINIMAL);
            normalizeEnumValue(root, "dealPanelStyle", PanelStyle.values(), PanelStyle.MINIMAL);
            normalizeFavoriteItems(root);
            PpltradesConfig loaded = GSON.fromJson(root, PpltradesConfig.class);
            loaded.shopLowStock = Math.clamp(loaded.shopLowStock, 0, 1728);
            loaded.priceRefreshMinutes = Math.clamp(loaded.priceRefreshMinutes, 5, 60);
            loaded.walletRefreshMinutes = Math.clamp(loaded.walletRefreshMinutes, 5, 60);
            // New-install defaults must not expand data sharing on upgrade.
            if (!root.has("scanSigns") || root.get("scanSigns").isJsonNull()) loaded.scanSigns = false;
            if (!root.has("uploadPublicMapPreviews") || root.get("uploadPublicMapPreviews").isJsonNull()) {
                loaded.uploadMapPreviews = false;
            }
            loaded.signSearchAliases = limitedAliases(loaded.signSearchAliases);
            loaded.favoriteItems = limitedFavoriteItems(loaded.favoriteItems);
            normalizePriceCurrency(loaded);
            if (loaded.litematicaCurrency == null) {
                loaded.litematicaCurrency = PriceCurrency.MIXED;
            }
            if (loaded.litematicaHighlightMode == null) {
                loaded.litematicaHighlightMode = LitematicaHighlightMode.WHITE;
            }
            if (loaded.panelStyle == null) {
                loaded.panelStyle = PanelStyle.MINIMAL;
            }
            if (!root.has("dealPanelStyle")) {
                loaded.dealPanelStyle = loaded.panelStyle;
            } else if (loaded.dealPanelStyle == null) {
                loaded.dealPanelStyle = PanelStyle.MINIMAL;
            }
            return new ConfigRead(loaded, true);
        } catch (Exception failure) {
            PpltradesConfig disabled = new PpltradesConfig();
            disabled.collectPrices = false;
            return new ConfigRead(disabled, false);
        }
    }

    private static void normalizePriceCurrency(PpltradesConfig config) {
        if (config.priceCurrency == null) {
            config.priceCurrency = PriceCurrency.DIAMONDS;
        }
    }

    private static <E extends Enum<E>> void normalizeEnumValue(
            JsonObject root, String key, E[] values, E defaultValue) {
        JsonElement element = root.get(key);
        if (element == null || element.isJsonNull()) {
            return;
        }
        if (element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()) {
            String value = element.getAsString();
            for (E candidate : values) {
                if (candidate.name().equals(value)) {
                    return;
                }
            }
        }
        root.addProperty(key, defaultValue.name());
    }

    /** Returns whether a nonblank API base URL is a valid HTTPS URL. */
    public static boolean isSecureApiUrl(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            URI url = URI.create(value.trim());
            String authority = url.getRawAuthority();
            int port = url.getPort();
            return url.isAbsolute() && !url.isOpaque()
                    && "https".equalsIgnoreCase(url.getScheme())
                    && url.getHost() != null
                    && !url.getHost().isBlank()
                    && (port == -1 || (port > 0 && port <= 65535))
                    && authority != null && !authority.endsWith(":")
                    && url.getUserInfo() == null && url.getQuery() == null && url.getFragment() == null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static String normalizeApiUrl(String value) {
        return value.trim().replaceAll("/+$", "");
    }

    private static Path configPath() {
        return FabricLoader.getInstance().getConfigDir().resolve(Ppltrades.MOD_ID + ".json");
    }

    public static synchronized void save() {
        try {
            writeConfig(configPath(), instance);
        } catch (Exception e) {
            Ppltrades.LOGGER.error("Не удалось сохранить конфиг PPLTrades");
        }
    }

    /** Apply editor changes to the latest configuration and publish only after an atomic write. */
    public static synchronized PpltradesConfig applyChanges(Consumer<PpltradesConfig> edits) throws IOException {
        PpltradesConfig previous = instance;
        PpltradesConfig next = writeChanges(configPath(), previous, edits);
        boolean transportChanged = !previous.effectiveApiUrl().equals(next.effectiveApiUrl())
                || !java.util.Objects.equals(previous.mirrorUrls, next.mirrorUrls)
                || !java.util.Objects.equals(previous.proxy, next.proxy);
        if (previous.collectPrices != next.collectPrices || previous.scanSigns != next.scanSigns
                || previous.uploadMapPreviews != next.uploadMapPreviews || transportChanged) {
            ru.sink_q.ppltrades.price.PriceApi.invalidateCollection();
        }
        if (previous.collectPrices != next.collectPrices) {
            ru.sink_q.ppltrades.price.BarrelCollector.reset();
        }
        instance = next;
        if (transportChanged) ru.sink_q.ppltrades.price.PriceApi.onTransportChanged();
        return instance;
    }

    static PpltradesConfig writeChanges(Path path, PpltradesConfig current, Consumer<PpltradesConfig> edits)
            throws IOException {
        PpltradesConfig candidate = GSON.fromJson(GSON.toJsonTree(current), PpltradesConfig.class);
        edits.accept(candidate);
        writeConfig(path, candidate);
        return candidate;
    }

    public static boolean validAliasItemId(String id) {
        return id.length() <= MAX_ALIAS_ITEM_ID_LENGTH
                && id.length() + (id.indexOf(':') < 0 ? "minecraft:".length() : 0) <= MAX_ALIAS_ITEM_ID_LENGTH
                && ALIAS_ITEM_ID.matcher(id).matches();
    }

    public static boolean validAliasName(String name) {
        return !name.isBlank() && name.length() <= MAX_ALIAS_LENGTH;
    }

    static void writeConfig(Path path, PpltradesConfig config) throws IOException {
        if (config.apiUrl != null && (config.apiUrl.isBlank() || isSecureApiUrl(config.apiUrl))) {
            config.apiUrl = normalizeApiUrl(config.apiUrl);
        }
        config.proxy = proxyWithoutCredentials(config.proxy);
        config.signSearchAliases = limitedAliases(config.signSearchAliases);
        config.favoriteItems = limitedFavoriteItems(config.favoriteItems);
        PrivateJsonFiles.write(path, PrivateJsonFiles.CONFIG_MAX_BYTES, writer -> GSON.toJson(config, writer));
    }

    static Map<String, List<String>> limitedAliases(Map<String, List<String>> aliases) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        int count = 0;
        if (aliases == null) {
            return result;
        }
        outer:
        for (var entry : aliases.entrySet()) {
            String item = entry.getKey();
            if (item == null || !validAliasItemId(item) || entry.getValue() == null) {
                continue;
            }
            String id = item.indexOf(':') < 0 ? "minecraft:" + item : item;
            int checked = 0;
            for (String name : entry.getValue()) {
                // Match the bounded input inspected by SignSearchMask, including invalid rows.
                if (++checked > MAX_ALIASES_PER_ITEM) {
                    break;
                }
                if (name == null || !validAliasName(name)) {
                    continue;
                }
                var names = result.computeIfAbsent(id, ignored -> new ArrayList<>());
                String stripped = name.strip();
                if (names.size() < MAX_ALIASES_PER_ITEM && !names.contains(stripped)) {
                    names.add(stripped);
                    if (++count == MAX_SIGN_ALIASES) {
                        break outer;
                    }
                }
            }
        }
        return result;
    }

    /** Keeps old configs compatible and bounds untrusted IDs loaded from the local JSON file. */
    static List<String> limitedFavoriteItems(List<String> favorites) {
        Map<String, Boolean> result = new LinkedHashMap<>();
        if (favorites == null) {
            return List.of();
        }
        for (String value : favorites) {
            if (value == null) {
                continue;
            }
            String id = value.strip();
            if (id.isEmpty() || id.length() > MAX_FAVORITE_ITEM_ID_LENGTH
                    || !FAVORITE_ITEM_ID.matcher(id).matches()) {
                continue;
            }
            if (id.indexOf(':') < 0) {
                id = "minecraft:" + id;
            }
            if (id.length() <= MAX_FAVORITE_ITEM_ID_LENGTH && !result.containsKey(id)
                    && result.size() < MAX_FAVORITE_ITEMS) {
                result.put(id, Boolean.TRUE);
            }
        }
        return List.copyOf(result.keySet());
    }

    /** A malformed optional favorites field must not make an otherwise readable legacy config fail to load. */
    private static void normalizeFavoriteItems(JsonObject root) {
        JsonElement element = root.get("favoriteItems");
        if (element == null || element.isJsonNull()) {
            root.remove("favoriteItems");
            return;
        }
        List<String> values = new ArrayList<>();
        if (element.isJsonArray()) {
            for (JsonElement value : element.getAsJsonArray()) {
                if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                    values.add(value.getAsString());
                }
            }
        }
        root.add("favoriteItems", GSON.toJsonTree(limitedFavoriteItems(values)));
    }

    /** Proxy authentication was never supported. Do not retain it, even in malformed input. */
    public static String proxyWithoutCredentials(String value) {
        if (value == null || value.isBlank()) {
            return "system";
        }
        String proxy = value.trim();
        if (proxy.equalsIgnoreCase("system") || proxy.equalsIgnoreCase("none") || proxy.equalsIgnoreCase("off")) {
            return proxy;
        }
        URI uri = parseHttpProxy(proxy);
        if (uri == null) {
            return "none";
        }
        if (uri.getRawUserInfo() == null) {
            return proxy;
        }
        String authority = uri.getRawAuthority();
        String address = authority.substring(authority.lastIndexOf('@') + 1) + uri.getRawPath();
        return proxy.contains("://") ? uri.getScheme() + "://" + address : address;
    }

    public static boolean validProxySetting(String value) {
        String proxy = value.trim();
        if (proxy.isEmpty() || proxy.equalsIgnoreCase("system") || proxy.equalsIgnoreCase("none")
                || proxy.equalsIgnoreCase("off")) {
            return true;
        }
        URI uri = parseHttpProxy(proxy);
        return uri != null && uri.getRawUserInfo() == null;
    }

    /** Parses an HTTP proxy endpoint. Callers must never use its user info for authentication. */
    public static URI parseHttpProxy(String value) {
        String proxy = value.trim();
        boolean hasScheme = proxy.contains("://");
        String source = hasScheme ? proxy : "http://" + proxy;
        try {
            URI uri = URI.create(source);
            String scheme = uri.getScheme();
            String path = uri.getRawPath();
            if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null || uri.getPort() < 1 || uri.getPort() > 65535
                    || (path != null && !path.isEmpty() && !path.equals("/"))
                    || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                return null;
            }
            return uri;
        } catch (IllegalArgumentException failure) {
            return null;
        }
    }
}
