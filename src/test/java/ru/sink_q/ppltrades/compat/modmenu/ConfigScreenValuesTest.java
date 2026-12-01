package ru.sink_q.ppltrades.compat.modmenu;

import net.minecraft.client.gui.components.Button;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import ru.sink_q.ppltrades.PpltradesConfig;

import java.util.List;
import java.util.Map;

import static ru.sink_q.ppltrades.PpltradesConfig.validProxySetting;
import static ru.sink_q.ppltrades.compat.modmenu.ConfigDraft.*;

public final class ConfigScreenValuesTest {
    public static void main(String[] args) {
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
        ConfigDraft draft = new ConfigDraft(config);
        if (SETTINGS.size() != 30 || draft.dirty() || !draft.errors(0, 24).isEmpty()) {
            throw new AssertionError("Draft did not open with all 29 settings and a clean baseline");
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
        draft.set(SEND_REPORTS, false);
        if (draft.editable(REPORT_BUYOUT) || !draft.value(REPORT_BUYOUT) || draft.changed(REPORT_BUYOUT)) {
            throw new AssertionError("Uploads should gate the report control without altering its saved preference");
        }
        draft.set(SEND_REPORTS, true);
        if (!draft.editable(REPORT_BUYOUT) || !draft.value(REPORT_BUYOUT)) {
            throw new AssertionError("Re-enabling uploads should restore the report control");
        }
        verifyPreview(draft, config);
        verifyLegacyNetworkValues();
        verifyViewport();
        verifyDropdownWidth();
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
        var shortWindow = PpltradesConfigScreen.Layout.forScreen(320, 120, 105, true);
        int dropdownHeight = shortWindow.popupHeight(82);
        int dropdownY = shortWindow.dropdownY(shortWindow.bodyTop() - 24, shortWindow.bodyTop() - 4, dropdownHeight);
        if (shortWindow.bodyBottom() - shortWindow.bodyTop() < 25
                || shortWindow.popupHeight(180) >= 180 || dropdownY < shortWindow.top()
                || dropdownY + dropdownHeight > shortWindow.bodyBottom()) {
            throw new AssertionError("A short window must retain room for controls and keep overlays in its viewport");
        }

        if (wide.right() - wide.left() != 656 || wide.bottom() - wide.top() != 340
                || wide.bodyTop() - wide.top() != 30 || wide.listRight() != wide.right() - 1
                || wide.sidebarButtonX() - wide.left() - 1
                    != wide.listLeft() - 1 - wide.sidebarButtonX() - wide.sidebarButtonWidth()) {
            throw new AssertionError("Desktop layout should fill the panel beside a tightly padded sidebar");
        }
        if (!prices.sidePreview() || prices.listRight() >= prices.right() - 1
                || !narrow.narrow() || narrow.sidePreview()
                || narrow.listLeft() != narrow.left() + 1 || narrow.listRight() != narrow.right() - 1) {
            throw new AssertionError("Only the desktop price tab should reserve a column for its preview");
        }
        for (var layout : List.of(wide, prices, narrow)) {
            var list = new SettingsList(null, layout.listLeft(), layout.bodyTop(),
                    layout.listRight() - layout.listLeft(), layout.bodyBottom() - layout.bodyTop(), Component.empty());
            list.space(list.getHeight() + 32);
            var lastButton = Button.builder(Component.empty(), button -> {})
                    .bounds(list.left(), 0, 44, 20).build();
            list.controls(20, lastButton);
            list.relayout();
            list.setScrollAmount(list.maxScrollAmount());
            if (list.getBottom() != layout.bottom() - 1
                    || lastButton.getBottom() > list.getBottom() || list.getBottom() - lastButton.getBottom() > 8) {
                throw new AssertionError("Scrolling should reveal the final control beside the bottom border");
            }
        }
    }

    private static void verifyDropdownWidth() {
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
