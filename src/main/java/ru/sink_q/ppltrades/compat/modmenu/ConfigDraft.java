package ru.sink_q.ppltrades.compat.modmenu;

import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.PpltradesConfig;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Function;

import static ru.sink_q.ppltrades.PpltradesConfig.*;

final class ConfigDraft {
    enum Tab {
        PRICES("tooltip"), SIGNS("sign_search"), BARRELS("barrels"), DEALS("deals"), LITEMATICA("litematica"),
        COLLECTION("collection"), CONNECTION("connection");

        final String key;

        Tab(String key) {
            this.key = key;
        }
    }

    record Setting<T>(Tab tab, String group, String key, Function<PpltradesConfig, T> read,
                      BiConsumer<PpltradesConfig, T> write, List<T> choices, Function<T, Component> label) {
        Setting(Tab tab, String group, String key, Function<PpltradesConfig, T> read,
                BiConsumer<PpltradesConfig, T> write) {
            this(tab, group, key, read, write, List.of(), null);
        }

        Component title() {
            return text(key);
        }
    }

    record AliasRow(String id, String name) {}

    record FieldError(Setting<?> setting, int index, boolean name, Component message) {}

    private static final PpltradesConfig DEFAULTS = new PpltradesConfig();

    static final Setting<Boolean> SHOW_PRICES = toggle(Tab.PRICES, "visibility", "show_prices",
            c -> c.showPrices, (c, v) -> c.showPrices = v);
    static final Setting<TooltipTrigger> TRIGGER = choice(Tab.PRICES, "visibility", "trigger", "trigger",
            TooltipTrigger.values(), c -> c.tooltipTrigger, (c, v) -> c.tooltipTrigger = v);
    static final Setting<PriceLayout> LAYOUT = choice(Tab.PRICES, "format", "layout", "layout",
            PriceLayout.values(), c -> c.priceLayout, (c, v) -> c.priceLayout = v);
    static final Setting<Boolean> SEND_REPORTS = toggle(Tab.COLLECTION, "", "collect_prices",
            c -> c.collectPrices, (c, v) -> c.collectPrices = v);
    static final Setting<Boolean> REPORT_BUYOUT = toggle(Tab.COLLECTION, "", "report_sold_out_on_close",
            c -> c.reportSoldOutOnClose, (c, v) -> c.reportSoldOutOnClose = v);
    static final Setting<Boolean> MAP_PREVIEWS = toggle(Tab.COLLECTION, "", "map_previews",
            c -> c.uploadMapPreviews, (c, v) -> c.uploadMapPreviews = v);
    static final Setting<String> ADDRESS = new Setting<>(Tab.CONNECTION, "addresses", "api_url",
            c -> c.apiUrl, (c, v) -> c.apiUrl = normalizeApiUrl(v));
    static final Setting<String> PROXY = new Setting<>(Tab.CONNECTION, "route", "proxy",
            c -> c.proxy, (c, v) -> c.proxy = proxyWithoutCredentials(v));
    static final Setting<List<String>> MIRRORS = new Setting<>(Tab.CONNECTION, "addresses", "mirrors",
            c -> c.mirrorUrls.stream().map(v -> Objects.toString(v, "")).toList(),
            (c, v) -> c.mirrorUrls = v.stream().filter(PpltradesConfig::isSecureApiUrl)
                    .map(PpltradesConfig::normalizeApiUrl).distinct().toList());
    static final Setting<List<AliasRow>> ALIASES = new Setting<>(Tab.SIGNS, "", "aliases",
            c -> aliasRows(c.signSearchAliases), (c, v) -> c.signSearchAliases = aliasesOf(v));

    static final List<Setting<?>> SETTINGS = List.of(
            SHOW_PRICES,
            new Setting<>(Tab.PRICES, "visibility", "price_refresh", c -> c.priceRefreshMinutes,
                    (c, v) -> c.priceRefreshMinutes = v, List.of(5, 10, 15, 30, 60), n -> text("minutes", n)),
            TRIGGER,
            toggle(Tab.PRICES, "visibility", "trigger_hint", c -> c.showTriggerHint, (c, v) -> c.showTriggerHint = v),
            toggle(Tab.PRICES, "visibility", "show_category", c -> c.showCategory, (c, v) -> c.showCategory = v),
            LAYOUT,
            choice(Tab.PRICES, "format", "unit", "unit", PriceUnit.values(),
                    c -> c.priceUnit, (c, v) -> c.priceUnit = v),
            choice(Tab.PRICES, "format", "currency", "currency", PriceCurrency.values(),
                    c -> c.priceCurrency, (c, v) -> c.priceCurrency = v),
            toggle(Tab.PRICES, "columns", "col.median", c -> c.showMedian, (c, v) -> c.showMedian = v),
            toggle(Tab.PRICES, "columns", "col.avg", c -> c.showAvg, (c, v) -> c.showAvg = v),
            toggle(Tab.PRICES, "columns", "col.min", c -> c.showMin, (c, v) -> c.showMin = v),
            toggle(Tab.PRICES, "columns", "col.listings", c -> c.showListings, (c, v) -> c.showListings = v),
            toggle(Tab.PRICES, "windows", "window.hour", c -> c.showHour, (c, v) -> c.showHour = v),
            toggle(Tab.PRICES, "windows", "window.day", c -> c.showDay, (c, v) -> c.showDay = v),
            toggle(Tab.PRICES, "windows", "window.week", c -> c.showWeek, (c, v) -> c.showWeek = v),
            toggle(Tab.PRICES, "windows", "merge_windows", c -> c.mergeEqualWindows, (c, v) -> c.mergeEqualWindows = v),
            choice(Tab.PRICES, "comparison", "trend", "trend", TrendMode.values(), c -> c.trend, (c, v) -> c.trend = v),
            choice(Tab.SIGNS, "", "search_overlay", "search_overlay", SearchOverlay.values(),
                    c -> c.searchOverlay, (c, v) -> c.searchOverlay = v),
            choice(Tab.SIGNS, "", "search_command_handler", "search_command_handler", SearchCommandHandler.values(),
                    c -> c.searchCommandHandler, (c, v) -> c.searchCommandHandler = v),
            toggle(Tab.SIGNS, "", "classic_search", c -> c.signSearchClassicMode, (c, v) -> c.signSearchClassicMode = v),
            choice(Tab.SIGNS, "", "target_sort", "target_sort", TargetSort.values(),
                    c -> c.signSearchSort, (c, v) -> c.signSearchSort = v),
            toggle(Tab.SIGNS, "", "search_navigation_hud", c -> c.signSearchNavigationHud, (c, v) -> c.signSearchNavigationHud = v),
            toggle(Tab.SIGNS, "", "search_results_hud", c -> c.signSearchResultsHud, (c, v) -> c.signSearchResultsHud = v),
            toggle(Tab.SIGNS, "", "search_key_hints", c -> c.signSearchKeyHints, (c, v) -> c.signSearchKeyHints = v),
            toggle(Tab.SIGNS, "", "category_beam", c -> c.signSearchCategoryBeam, (c, v) -> c.signSearchCategoryBeam = v),
            toggle(Tab.SIGNS, "", "category_beam_sound", c -> c.signSearchCategoryBeamSound,
                    (c, v) -> c.signSearchCategoryBeamSound = v),
            ALIASES,
            toggle(Tab.BARRELS, "", "barrel_highlights", c -> c.signSearchHighlights, (c, v) -> c.signSearchHighlights = v),
            toggle(Tab.BARRELS, "", "through_blocks", c -> c.signSearchThroughBlocks, (c, v) -> c.signSearchThroughBlocks = v),
            toggle(Tab.BARRELS, "", "sign_hints", c -> c.signHints, (c, v) -> c.signHints = v),
            choice(Tab.BARRELS, "", "panel_style", "panel_style", PanelStyle.values(),
                    c -> c.panelStyle, (c, v) -> c.panelStyle = v),
            toggle(Tab.BARRELS, "", "shop_notifications", c -> c.shopNotifications, (c, v) -> c.shopNotifications = v),
            toggle(Tab.BARRELS, "", "shop_sold_out", c -> c.shopSoldOutAlerts, (c, v) -> c.shopSoldOutAlerts = v),
            new Setting<>(Tab.BARRELS, "", "shop_low_stock", c -> c.shopLowStock, (c, v) -> c.shopLowStock = v,
                    List.of(0, 1, 4, 8, 16, 32, 64, 128, 256), n -> n == 0 ? text("off") : text("stock_count", n)),
            toggle(Tab.BARRELS, "", "shop_undercut_alerts", c -> c.shopUndercutAlerts, (c, v) -> c.shopUndercutAlerts = v),
            toggle(Tab.BARRELS, "", "shop_map_competition", c -> c.shopMapCompetition, (c, v) -> c.shopMapCompetition = v),
            toggle(Tab.BARRELS, "exchange", "exchange_enabled", c -> c.exchangeEnabled, (c, v) -> c.exchangeEnabled = v),
            toggle(Tab.BARRELS, "exchange", "wallet_enabled", c -> c.walletEnabled, (c, v) -> c.walletEnabled = v),
            new Setting<>(Tab.BARRELS, "exchange", "wallet_refresh", c -> c.walletRefreshMinutes,
                    (c, v) -> c.walletRefreshMinutes = v, List.of(5, 10, 15, 30, 60), n -> text("minutes", n)),
            toggle(Tab.DEALS, "", "deal_hints", c -> c.dealHints, (c, v) -> c.dealHints = v),
            choice(Tab.DEALS, "", "deal_panel_style", "panel_style", PanelStyle.values(),
                    c -> c.dealPanelStyle, (c, v) -> c.dealPanelStyle = v),
            toggle(Tab.LITEMATICA, "", "litematica_prices", c -> c.litematicaPrices, (c, v) -> c.litematicaPrices = v),
            toggle(Tab.LITEMATICA, "", "litematica_purchase_prices",
                    c -> c.litematicaPurchasePrices, (c, v) -> c.litematicaPurchasePrices = v),
            choice(Tab.LITEMATICA, "", "litematica_currency", "currency", PriceCurrency.values(),
                    c -> c.litematicaCurrency, (c, v) -> c.litematicaCurrency = v),
            choice(Tab.LITEMATICA, "", "litematica_highlight_style", "litematica_highlight_style",
                    LitematicaHighlightMode.values(), c -> c.litematicaHighlightMode, (c, v) -> c.litematicaHighlightMode = v),
            SEND_REPORTS,
            REPORT_BUYOUT,
            toggle(Tab.COLLECTION, "", "scan_signs", c -> c.scanSigns, (c, v) -> c.scanSigns = v),
            MAP_PREVIEWS,
            ADDRESS, MIRRORS, PROXY,
            toggle(Tab.CONNECTION, "chat", "notify_unreachable", c -> c.notifyUnreachable, (c, v) -> c.notifyUnreachable = v),
            toggle(Tab.CONNECTION, "chat", "notify_updates", c -> c.notifyUpdates, (c, v) -> c.notifyUpdates = v));

    private final Map<Setting<?>, Object> saved = new LinkedHashMap<>();
    private final Map<Setting<?>, Object> edits = new LinkedHashMap<>();

    ConfigDraft(PpltradesConfig config) {
        resetBaseline(config);
    }

    private void resetBaseline(PpltradesConfig config) {
        SETTINGS.forEach(setting -> saved.put(setting, setting.read().apply(config)));
        edits.clear();
    }

    @SuppressWarnings("unchecked") // Each key is written only by its own typed accessor.
    <T> T value(Setting<T> setting) {
        return (T) edits.getOrDefault(setting, saved.get(setting));
    }

    <T> void set(Setting<T> setting, T value) {
        if (Objects.equals(saved.get(setting), value)) {
            edits.remove(setting);
        } else {
            edits.put(setting, value);
        }
    }

    <T> void defaults(Setting<T> setting) {
        set(setting, defaultValue(setting));
    }

    <T> T defaultValue(Setting<T> setting) {
        return setting.read().apply(DEFAULTS);
    }

    boolean changed(Setting<?> setting) {
        return edits.containsKey(setting);
    }

    boolean editable(Setting<?> setting) {
        return (setting != REPORT_BUYOUT && setting != MAP_PREVIEWS) || value(SEND_REPORTS);
    }

    boolean dirty() {
        return !edits.isEmpty();
    }

    PpltradesConfig previewConfig() {
        PpltradesConfig sample = new PpltradesConfig();
        for (Setting<?> setting : SETTINGS) {
            if (setting.tab() == Tab.PRICES) {
                copy(setting, sample);
            }
        }
        return sample;
    }

    boolean save() throws IOException {
        PpltradesConfig previous = PpltradesConfig.get();
        PpltradesConfig committed = PpltradesConfig.applyChanges(candidate -> edits.keySet().forEach(s -> copy(s, candidate)));
        resetBaseline(committed);
        return (!previous.showPrices && committed.showPrices)
                || (!previous.litematicaPrices && committed.litematicaPrices);
    }

    private <T> void copy(Setting<T> setting, PpltradesConfig target) {
        setting.write().accept(target, value(setting));
    }

    List<FieldError> errors(int firstMirror, int endMirror) {
        return errors(firstMirror, endMirror, false);
    }

    private List<FieldError> errors(int firstMirror, int endMirror, boolean editedOnly) {
        List<FieldError> errors = new ArrayList<>();
        if (changed(ALIASES)) {
            Map<String, List<String>> seen = new LinkedHashMap<>();
            int count = 0;
            List<AliasRow> rows = value(ALIASES);
            for (int i = 0; i < rows.size(); i++) {
                AliasRow row = rows.get(i);
                String id = row.id().strip();
                String name = row.name().strip();
                if (id.isEmpty() && name.isEmpty()) {
                    continue;
                }
                boolean validId = validAliasItemId(id);
                boolean validName = validAliasName(name);
                if (!validId) {
                    errors.add(new FieldError(ALIASES, i, false, text("aliases.id_invalid")));
                }
                if (!validName) {
                    errors.add(new FieldError(ALIASES, i, true, text("aliases.name_invalid")));
                }
                if (validId && validName) {
                    List<String> names = seen.computeIfAbsent(fullId(id), ignored -> new ArrayList<>());
                    if (!names.contains(name)) {
                        names.add(name);
                        if (++count > MAX_SIGN_ALIASES || names.size() > MAX_ALIASES_PER_ITEM) {
                            errors.add(new FieldError(ALIASES, i, true, text("aliases.limit",
                                    MAX_SIGN_ALIASES, MAX_ALIASES_PER_ITEM)));
                        }
                    }
                }
            }
        }
        if ((!editedOnly || changed(ADDRESS)) && !validUrl(value(ADDRESS))) {
            errors.add(new FieldError(ADDRESS, -1, false, text("api_url.invalid")));
        }
        List<String> mirrors = value(MIRRORS);
        if (!editedOnly || changed(MIRRORS)) {
            for (int i = firstMirror; i < Math.min(endMirror, mirrors.size()); i++) {
                if (!validUrl(mirrors.get(i))) {
                    errors.add(new FieldError(MIRRORS, i, false, text("mirrors.invalid")));
                    if (editedOnly) {
                        return errors;
                    }
                }
            }
        }
        if ((!editedOnly || changed(PROXY)) && !validProxySetting(value(PROXY))) {
            errors.add(new FieldError(PROXY, -1, false, text("proxy.invalid")));
        }
        return errors;
    }

    FieldError firstBlockingError() {
        return errors(0, Integer.MAX_VALUE, true).stream().findFirst().orElse(null);
    }

    static boolean validUrl(String value) {
        return value != null && (value.isBlank() || isSecureApiUrl(value));
    }

    static List<AliasRow> aliasRows(Map<String, List<String>> aliases) {
        return aliases.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .flatMap(entry -> entry.getValue().stream().map(name -> new AliasRow(entry.getKey(), name)))
                .toList();
    }

    static Map<String, List<String>> aliasesOf(List<AliasRow> rows) {
        Map<String, List<String>> aliases = new LinkedHashMap<>();
        for (AliasRow row : rows) {
            String id = row.id().strip();
            String name = row.name().strip();
            if (validAliasItemId(id) && validAliasName(name)) {
                var names = aliases.computeIfAbsent(fullId(id), ignored -> new ArrayList<>());
                if (!names.contains(name)) {
                    names.add(name);
                }
            }
        }
        return aliases;
    }

    private static String fullId(String id) {
        return id.indexOf(':') < 0 ? "minecraft:" + id : id;
    }

    private static Setting<Boolean> toggle(Tab tab, String group, String key, Function<PpltradesConfig, Boolean> read,
                                           BiConsumer<PpltradesConfig, Boolean> write) {
        return new Setting<>(tab, group, key, read, write, List.of(false, true), value -> text(value ? "on" : "off"));
    }

    private static <E extends Enum<E>> Setting<E> choice(Tab tab, String group, String key, String labels, E[] choices,
                                                        Function<PpltradesConfig, E> read, BiConsumer<PpltradesConfig, E> write) {
        return new Setting<>(tab, group, key, read, write, List.of(choices),
                value -> text(labels + "." + value.name().toLowerCase(Locale.ROOT)));
    }

    static Component text(String key, Object... args) {
        return Component.translatable("ppltrades.config." + key, args);
    }
}
