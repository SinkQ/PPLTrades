package ru.sink_q.ppltrades.compat.modmenu;

import com.google.gson.JsonParser;
import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.TradeEditBox;

import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static ru.sink_q.ppltrades.PpltradesConfig.validProxySetting;
import static ru.sink_q.ppltrades.compat.modmenu.ConfigDraft.*;

public final class ConfigScreenValuesTest {
    public static void main(String[] args) {
        var upgraded = new com.google.gson.Gson().fromJson("{\"showPrices\": true}", PpltradesConfig.class);
        if (!upgraded.exchangeEnabled || !upgraded.walletEnabled || !upgraded.shopSoldOutAlerts
                || upgraded.shopLowStock != 8 || upgraded.priceRefreshMinutes != 10 || upgraded.walletRefreshMinutes != 5
                || upgraded.searchCommandHandler != PpltradesConfig.SearchCommandHandler.AUTO) {
            throw new AssertionError("Old config fields should retain their defaults when missing");
        }
        for (String url : List.of("", "   ", " https://example.org:8443/api/ ", "https://localhost:8080",
                "https://example.org:65535")) {
            if (!validUrl(url)) {
                throw new AssertionError("Rejected valid URL: " + url);
            }
        }
        for (String url : List.of("/", "example.org", "https://", "https://example.org?mode=1",
                "https://example.org#prices", "ftp://example.org", "https://example.org:65536",
                "https://example.org:0", "https://example.org:", "https://name@example.org",
                "http://localhost:8080", "https://example.org/a b")) {
            if (validUrl(url)) {
                throw new AssertionError("Accepted invalid URL: " + url);
            }
        }
        if (PpltradesConfig.isSecureApiUrl("") || PpltradesConfig.isSecureApiUrl("  ")
                || !PpltradesConfig.isSecureApiUrl("https://example.org/api")
                || PpltradesConfig.isSecureApiUrl("http://example.org")) {
            throw new AssertionError("HTTPS base URL validation did not distinguish secure URLs from blank/HTTP");
        }

        for (String proxy : List.of("system", "none", " ", "127.0.0.1:10808", "http://127.0.0.1:7890",
                "https://proxy.example.org:443", "socks-gateway.example.org:3128", "http://[::1]:8080/")) {
            if (!validProxySetting(proxy) || "none".equals(PpltradesConfig.proxyWithoutCredentials(proxy))
                    && !"none".equals(proxy)) {
                throw new AssertionError("Rejected valid proxy: " + proxy);
            }
        }
        for (String proxy : List.of("socks5://127.0.0.1:1080", "127.0.0.1", "ftp://host:21", "http://host:0",
                "http://host:8080/path", "http://host:8080?key=value", "http://host:8080#x", "http://user@host:8080")) {
            if (validProxySetting(proxy)) {
                throw new AssertionError("Accepted invalid proxy: " + proxy);
            }
        }

        var aliases = Map.of(
                "minecraft:redstone_block", List.of("ред блок", "A=B"),
                "example:custom_item", List.of("другой предмет"));
        var rows = aliasRows(aliases);
        if (!aliases.equals(aliasesOf(rows))) {
            throw new AssertionError("Existing aliases did not survive a round trip");
        }
        var edited = aliasesOf(List.of(
                new AliasRow("redstone_block", "ред блок"), new AliasRow("minecraft:redstone_block", "ред блок"),
                new AliasRow("", ""), new AliasRow("", "no item"), new AliasRow("minecraft:", "no path"),
                new AliasRow("Bad Item", "no"), new AliasRow("minecraft:empty", " ")));
        if (!Map.of("minecraft:redstone_block", List.of("ред блок")).equals(edited)) {
            throw new AssertionError("Unexpected aliases after editing: " + edited);
        }

        var config = new PpltradesConfig();
        config.apiUrl = "https://previous.example.org";
        config.signSearchAliases = aliases;
        config.uploadMapPreviews = false;
        ConfigDraft draft = new ConfigDraft(config);
        if (SETTINGS.size() != 54 || !config.signSearchNavigationHud || !config.signSearchResultsHud
                || config.shopMapCompetition || config.signSearchSort != PpltradesConfig.TargetSort.PRICE
                || config.signSearchKeyHints || draft.dirty() || !draft.errors(0, 24).isEmpty()) {
            throw new AssertionError("Draft did not open with all settings and a clean baseline");
        }
        draft.defaults(ADDRESS);
        draft.set(MIRRORS, List.of("https://first.example.org", "http://invalid.example.org"));
        draft.set(ALIASES, List.of(new AliasRow("minecraft:redstone_block", "")));
        var errors = draft.errors(0, 24);
        if (!draft.changed(ADDRESS) || !draft.changed(MIRRORS) || !draft.changed(ALIASES)
                || errors.size() != 2 || !errors.getFirst().name()
                || errors.getLast().setting() != MIRRORS || errors.getLast().index() != 1
                || !"https://previous.example.org".equals(config.apiUrl)) {
            throw new AssertionError("Draft was not isolated or validation did not locate the invalid controls");
        }
        draft.set(MIRRORS, config.mirrorUrls);
        draft.set(ALIASES, rows);
        if (!draft.changed(ADDRESS) || draft.changed(MIRRORS) || draft.changed(ALIASES)
                || !draft.errors(0, 24).isEmpty()) {
            throw new AssertionError("Restoring a saved value did not update the draft");
        }
        draft.set(ADDRESS, config.apiUrl);
        if (draft.dirty()) {
            throw new AssertionError("Restoring the saved service address should leave a clean draft");
        }
        if (!draft.defaultValue(MAP_PREVIEWS)) {
            throw new AssertionError("Reset must restore the new-install map preview default");
        }
        draft.set(MAP_PREVIEWS, true);
        draft.set(SEND_REPORTS, false);
        if (draft.editable(REPORT_BUYOUT) || draft.editable(MAP_PREVIEWS)
                || !draft.value(REPORT_BUYOUT) || !draft.value(MAP_PREVIEWS)
                || draft.changed(REPORT_BUYOUT) || !draft.changed(MAP_PREVIEWS) || config.uploadMapPreviews) {
            throw new AssertionError("Uploads should gate the report control without altering its saved preference");
        }
        draft.set(SEND_REPORTS, true);
        if (!draft.editable(REPORT_BUYOUT) || !draft.editable(MAP_PREVIEWS)
                || !draft.value(REPORT_BUYOUT) || !draft.value(MAP_PREVIEWS)) {
            throw new AssertionError("Re-enabling uploads should restore the report control");
        }
        draft.set(MAP_PREVIEWS, false);
        if (draft.changed(MAP_PREVIEWS) || draft.value(MAP_PREVIEWS) || config.uploadMapPreviews) {
            throw new AssertionError("Map preview preference was not isolated in the collection draft");
        }
        verifyPreview(draft, config);
        verifyLegacyNetworkValues();
        verifyBarrelTabs();
        verifySearchCommandHandlerChoice();
        verifyViewport();
        verifyHeaderLayout();
        verifySettingAlignment();
        verifyInputGeometry();
        verifyDropdownWidth();
    }

    private static void verifyBarrelTabs() {
        var expected = Map.of(
                Tab.SIGNS, List.of("search_overlay", "search_command_handler", "classic_search", "target_sort",
                        "search_navigation_hud", "search_results_hud", "search_key_hints",
                        "category_beam", "category_beam_sound", "aliases"),
                Tab.BARRELS, List.of("barrel_highlights", "through_blocks", "sign_hints", "panel_style",
                        "shop_notifications", "shop_sold_out", "shop_low_stock", "shop_undercut_alerts",
                        "shop_map_competition", "exchange_enabled", "wallet_enabled", "wallet_refresh"),
                Tab.DEALS, List.of("deal_hints", "deal_panel_style"));
        expected.forEach((tab, keys) -> {
            var actual = SETTINGS.stream().filter(setting -> setting.tab() == tab).map(Setting::key).toList();
            if (!actual.equals(keys)) {
                throw new AssertionError("Unexpected settings on " + tab + " tab: " + actual);
            }
        });
        if (!PpltradesConfigScreen.Layout.forScreen(854, 240, 110, false).narrow()) {
            throw new AssertionError("A short, wide window must use the tab dropdown to fit all categories");
        }
    }

    private static void verifySearchCommandHandlerChoice() {
        var setting = SETTINGS.stream().filter(candidate -> candidate.key().equals("search_command_handler"))
                .findFirst().orElseThrow();
        if (!setting.choices().equals(List.of(PpltradesConfig.SearchCommandHandler.values()))
                || !defaultLabelKey(setting).equals("ppltrades.config.search_command_handler.auto")) {
            throw new AssertionError("AUTO is not exposed as a localized F7 handler choice");
        }
        checkTranslation("ru_ru.json", "Авто");
        checkTranslation("en_us.json", "Auto");
    }

    private static <T> String defaultLabelKey(ConfigDraft.Setting<T> setting) {
        T value = setting.read().apply(new PpltradesConfig());
        return ((TranslatableContents) setting.label().apply(value).getContents()).getKey();
    }

    private static void checkTranslation(String locale, String expected) {
        String key = "ppltrades.config.search_command_handler.auto";
        try (var resource = ConfigScreenValuesTest.class.getResourceAsStream("/assets/ppltrades/lang/" + locale)) {
            if (resource == null) {
                throw new AssertionError("Missing locale resource " + locale);
            }
            String actual = JsonParser.parseReader(new InputStreamReader(resource, StandardCharsets.UTF_8))
                    .getAsJsonObject().get(key).getAsString();
            if (!expected.equals(actual)) {
                throw new AssertionError("Wrong " + locale + " label for AUTO: " + actual);
            }
        } catch (IOException failure) {
            throw new AssertionError("Could not read " + locale, failure);
        }
    }

    private static void verifyLegacyNetworkValues() {
        var config = new PpltradesConfig();
        config.apiUrl = "http://old-local-address.example";
        config.mirrorUrls = List.of("http://old-mirror.example");
        var draft = new ConfigDraft(config);
        draft.set(SEND_REPORTS, false);
        if (draft.errors(0, 24).size() != 2 || draft.firstBlockingError() != null) {
            throw new AssertionError("Unchanged legacy addresses prevented opting out of uploads");
        }

        var mirrors = new java.util.ArrayList<>(java.util.Collections.nCopies(24, "https://mirror.example"));
        mirrors.add("http://invalid.example");
        draft.set(MIRRORS, List.copyOf(mirrors));
        var error = draft.firstBlockingError();
        if (error == null || error.setting() != MIRRORS || error.index() != 24
                || draft.errors(0, 24).stream().anyMatch(e -> e.setting() == MIRRORS)
                || !draft.errors(24, 48).contains(error)) {
            throw new AssertionError("A newly edited mirror on the next page should block Apply with its original row number");
        }
    }

    private static void verifyPreview(ConfigDraft draft, PpltradesConfig saved) {
        draft.set(SHOW_PRICES, false);
        draft.set(LAYOUT, PpltradesConfig.PriceLayout.COMPACT);
        var preview = draft.previewConfig();
        if (preview.showPrices || preview.priceLayout != PpltradesConfig.PriceLayout.COMPACT
                || !saved.showPrices || saved.priceLayout != PpltradesConfig.PriceLayout.TABLE) {
            throw new AssertionError("Preview did not use draft settings independently of the saved configuration");
        }
        for (var trigger : PpltradesConfig.TooltipTrigger.values()) {
            draft.set(TRIGGER, trigger);
            var note = (TranslatableContents) PpltradesConfigScreen.previewNote(draft.previewConfig().tooltipTrigger)
                    .getContents();
            boolean always = trigger == PpltradesConfig.TooltipTrigger.ALWAYS;
            String expectedKey = always ? "ppltrades.config.preview.always" : "ppltrades.config.preview.held";
            Object[] args = note.getArgs();
            if (!expectedKey.equals(note.getKey()) || args.length != (always ? 0 : 1)
                    || (!always && !TRIGGER.label().apply(trigger).equals(args[0]))) {
                throw new AssertionError("Preview caption did not reflect " + trigger);
            }
        }
    }

    private static void verifyViewport() {
        var wide = PpltradesConfigScreen.Layout.forScreen(854, 480, 105, false);
        var prices = PpltradesConfigScreen.Layout.forScreen(854, 480, 105, true);
        var narrow = PpltradesConfigScreen.Layout.forScreen(427, 240, 105, true);
        var intermediate = PpltradesConfigScreen.Layout.forScreen(620, 340, 105, true);
        var longTabs = PpltradesConfigScreen.Layout.forScreen(854, 480, 180, true);
        var shortWindow = PpltradesConfigScreen.Layout.forScreen(320, 120, 105, true);
        int dropdownHeight = shortWindow.popupHeight(82);
        int dropdownY = shortWindow.dropdownY(shortWindow.bodyTop() - 24, shortWindow.bodyTop() - 4, dropdownHeight);
        if (shortWindow.bodyBottom() - shortWindow.bodyTop() < 25
                || shortWindow.popupHeight(180) >= 180 || dropdownY < shortWindow.top()
                || dropdownY + dropdownHeight > shortWindow.bodyBottom()) {
            throw new AssertionError("A short window must retain room for controls and keep overlays in its viewport");
        }

        if (wide.right() - wide.left() != 656 || wide.bottom() - wide.top() != 340
                || wide.bodyTop() - wide.top() != 36 || wide.listRight() != wide.right() - 1
                || wide.sidebarButtonX() - wide.left() - 1
                    != wide.listLeft() - 1 - wide.sidebarButtonX() - wide.sidebarButtonWidth()) {
            throw new AssertionError("Desktop layout should fill the panel beside a tightly padded sidebar");
        }
        if (!prices.sidePreview() || prices.listRight() >= prices.right() - 1
                || !narrow.narrow() || narrow.sidePreview()
                || intermediate.narrow() || intermediate.sidePreview() || longTabs.sidePreview()
                || intermediate.listRight() != intermediate.right() - 1
                || narrow.listLeft() != narrow.left() + 1 || narrow.listRight() != narrow.right() - 1) {
            throw new AssertionError("A preview column must leave enough room for the settings, including long translations");
        }
        for (var layout : List.of(wide, prices, narrow, intermediate, shortWindow, longTabs)) {
            var list = new SettingsList(null, layout.listLeft(), layout.bodyTop(),
                    layout.listRight() - layout.listLeft(), layout.bodyBottom() - layout.bodyTop(), Component.empty());
            list.space(list.getHeight() + 32);
            var lastButton = Button.builder(Component.empty(), button -> {})
                    .bounds(list.left(), 0, 44, 20).build();
            list.controls(20, lastButton);
            list.relayout();
            double cx = list.getX() + list.getWidth() / 2.0, cy = list.getY() + list.getHeight() / 2.0;
            if (!list.mouseScrolled(cx, cy, 0, -1) || list.scrollAmount() <= 0) {
                throw new AssertionError("The mouse wheel should scroll a list taller than its viewport");
            }
            list.setScrollAmount(list.maxScrollAmount());
            if (list.getBottom() != layout.bottom() - 1
                    || lastButton.getBottom() > list.getBottom() || list.getBottom() - lastButton.getBottom() > 8) {
                throw new AssertionError("Scrolling should reveal the final control beside the bottom border");
            }
        }
    }

    private static void verifyHeaderLayout() {
        for (int screenWidth : List.of(320, 427, 609, 620, 854)) {
            for (int screenHeight : List.of(120, 240, 480)) {
                for (int labelWidth : List.of(55, 110, 180)) {
                    var layout = PpltradesConfigScreen.Layout.forScreen(screenWidth, screenHeight, labelWidth, true);
                    var header = PpltradesConfigScreen.HeaderLayout.forLayout(layout, labelWidth, labelWidth);
                    if (header.titleWidth() < 1 || header.apply().right() > layout.right() - 1
                            || header.close().x() < layout.left() + 1
                            || header.apply().y() != header.close().y()) {
                        throw new AssertionError("The title row must keep its close, heading and Apply within the panel");
                    }
                    int titleRight = header.close().right() + 8 + header.titleWidth();
                    if (layout.narrow()) {
                        if (header.tabs() == null || titleRight > header.apply().x() - 8
                                || header.tabs().y() <= header.close().y()
                                || header.tabs().right() > header.search().x() - 8
                                || header.search().width() < 90 || header.tabs().width() < 60
                                || header.tabs().y() != header.search().y()) {
                            throw new AssertionError("Narrow headers must reflow navigation and search below the title and Apply");
                        }
                    } else if (header.tabs() != null || titleRight > header.search().x() - 8
                            || header.search().right() > header.apply().x() - 8
                            || header.search().y() != header.apply().y()) {
                        throw new AssertionError("Wide headers must keep title, search and Apply separated");
                    }
                    if (header.search().right() > layout.right() - 12
                            || header.search().y() + 20 > layout.bodyTop() - 4
                            || layout.bodyBottom() - layout.bodyTop() < 25) {
                        throw new AssertionError("Header controls must not consume or overlap the scrollable settings viewport");
                    }
                }
            }
        }
    }

    private static void verifySettingAlignment() {
        for (int rowWidth : List.of(156, 220, 267, 450)) {
            for (int resetWidth : List.of(58, 92, 130)) {
                int left = 40;
                var shortTitle = PpltradesConfigScreen.SettingLayout.forRow(left, rowWidth, 45, 20, true, resetWidth);
                var longTitle = PpltradesConfigScreen.SettingLayout.forRow(left, rowWidth, 360, 83, false, resetWidth);
                for (var row : List.of(shortTitle, longTitle)) {
                    if (row.controlX() < left || row.controlWidth() < 20 || row.resetWidth() < 20
                            || row.resetX() + row.resetWidth() != left + rowWidth
                            || row.controlX() + row.controlWidth() + 8 != row.resetX()
                            || row.titleWidth() < 1
                            || row.inline() && left + row.titleWidth() + 8 > row.controlX()) {
                        throw new AssertionError("Setting controls must stay right-aligned, separated and inside their row");
                    }
                    if (!row.inline() && row.titleWidth() != rowWidth) {
                        throw new AssertionError("Stacked setting titles must retain the full width for wrapping");
                    }
                }
                if (shortTitle.resetX() != longTitle.resetX()) {
                    throw new AssertionError("Reset controls must not drift with the setting title or value width");
                }
            }
        }
        if (!PpltradesConfigScreen.SettingLayout.forRow(0, 450, 80, 83, false, 92).inline()
                || PpltradesConfigScreen.SettingLayout.forRow(0, 220, 180, 83, false, 92).inline()) {
            throw new AssertionError("Setting titles must stack only when they cannot fit beside the actions");
        }
    }

    private static void verifyInputGeometry() {
        var input = new TradeEditBox(null, 14, 30, 120, 20, Component.empty());
        if (input.isBordered() || input.getInnerWidth() != 112 || input.getHeight() != 20
                || !input.isMouseOver(15, 31) || !input.isMouseOver(133, 49)) {
            throw new AssertionError("Custom input chrome must retain native text padding and the full control hit area");
        }
        input.setWidth(160);
        if (input.getInnerWidth() != 152) {
            throw new AssertionError("Input text padding must survive resizing");
        }
    }

    private static void verifyDropdownWidth() {
        var shortChoices = PpltradesConfigScreen.SettingLayout.forRow(0, 220, 40, 35, false, 58);
        var longChoices = PpltradesConfigScreen.SettingLayout.forRow(0, 220, 40, 70, false, 58);
        var narrowRow = PpltradesConfigScreen.SettingLayout.forRow(0, 156, 40, 110, false, 58);
        if (shortChoices.controlWidth() != 64 || longChoices.controlWidth() != 99 || narrowRow.controlWidth() != 90) {
            throw new AssertionError("Dropdown controls should fit their longest label and cap their width to the row");
        }
        var dropdown = new SettingsList(null, 24, 40, 64, 62, Component.empty(), 1, 0, 2, false);
        for (int i = 0; i < 3; i++) {
            var option = Button.builder(Component.empty(), button -> {})
                    .bounds(dropdown.left(), 0, dropdown.innerWidth(), 20).build();
            dropdown.controls(20, option);
        }
        dropdown.relayout();
        if (dropdown.scrollbarWidth() != 0 || dropdown.maxScrollAmount() != 0) {
            throw new AssertionError("A dropdown should not reserve any viewport space for a scrollbar");
        }
        for (var child : dropdown.children()) {
            var option = (Button) child;
            if (option.getX() != dropdown.getX() + 1 || option.getRight() != dropdown.getRight() - 1
                    || !option.isMouseOver(dropdown.getRight() - 2, option.getY() + 1)) {
                throw new AssertionError("Every dropdown option should fill and respond across the interior width");
            }
        }
    }

}
