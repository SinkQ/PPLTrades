package ru.sink_q.ppltrades;

import com.mojang.blaze3d.font.GlyphInfo;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GlyphSource;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.font.TextRenderable;
import net.minecraft.client.gui.font.glyphs.BakedGlyph;
import net.minecraft.client.gui.font.glyphs.EffectGlyph;
import net.minecraft.client.gui.navigation.FocusNavigationEvent;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.RandomSource;
import ru.sink_q.ppltrades.ItemInfoLayout.CommentLayout;
import ru.sink_q.ppltrades.ItemInfoLayout.LotTable;
import ru.sink_q.ppltrades.ItemInfoLayout.Metrics;
import ru.sink_q.ppltrades.ItemInfoLayout.Rect;
import ru.sink_q.ppltrades.ItemInfoLayout.Scroll;
import ru.sink_q.ppltrades.ItemInfoLayout.Section;
import ru.sink_q.ppltrades.ItemInfoPrices.Data;
import ru.sink_q.ppltrades.ItemInfoScreen.Range;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.TradeScreenTheme.ButtonStyle;
import ru.sink_q.ppltrades.price.PriceStats;
import ru.sink_q.ppltrades.price.PriceStats.Window;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class ItemInfoTest {
    private static final int[] LOT_WIDTHS = {43, 44, 64, 45, 65, 32};

    public static void main(String[] args) throws Exception {
        Font font = layoutFont();
        for (String locale : List.of("en_us", "ru_ru")) {
            useTranslations(locale);
            layout(font);
            prices(font);
        }
        market();
        sellFilters();
        listingViewport();
        listingSign();
        commentsAndFocus(font);
        themeStates();
        System.out.println("ItemInfoTest: OK");
    }

    private static void sellFilters() {
        var lot = new ru.sink_q.ppltrades.sign.PriceAdvisor.Lot(0.125, 64, 3600, "Alex", false, 64);
        var pos = net.minecraft.core.BlockPos.ZERO;
        var nearby = SellFilterScreen.Filter.parse("7,5", "8", 64, "64", 1, "alex")
                .search(java.util.Map.of(pos, lot), true);
        if (!nearby.matches(pos, .125, "Alex", null) || nearby.matches(pos, .125, "Alex", 63)
                || nearby.matches(pos, .125, "Bob", 64) || nearby.matches(pos, .12, "Alex", null)
                || nearby.matches(pos.above(), .125, "Alex", null)) throw new AssertionError("stock provenance");
        var local = SellFilterScreen.Filter.parse("", "8", 64, "", 0, "");
        if (!local.search(java.util.Map.of(), false).matches(pos, .125, null, null)
                || local.search(java.util.Map.of(), true).matches(pos, .125, null, null)
                || !local.search(java.util.Map.of(), true).matches(pos, .125, null, 1))
            throw new AssertionError("optional stock");
        if (!SellFilterScreen.Filter.parse("7,5", "8", 64, "64", 1, "alex").matches(lot)
                || SellFilterScreen.Filter.parse("", "7", 64, "", 72, "").matches(lot)
                || SellFilterScreen.Filter.parse("", "", 1, "65", 72, "").matches(lot)
                || SellFilterScreen.Filter.parse("", "", 1, "", 1, "Other").matches(lot)) {
            throw new AssertionError("Sell filters: stack price, stock or seller");
        }
        try {
            SellFilterScreen.Filter.parse("5", "2", 1, "", 72, "");
            throw new AssertionError("Inverted price range accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static Metrics metrics(Font font, int identity, int action, int[] tabs) {
        return new Metrics(font.lineHeight, identity, action, action,
                ItemInfoPrices.preferredWidth(font::width), 325, tabs);
    }

    private static void layout(Font font) {
        Metrics metrics = metrics(font, 205, 60, new int[]{37, 90, 68});
        ItemInfoLayout wide = ItemInfoLayout.fit(830, 480, metrics);
        ItemInfoLayout narrow = ItemInfoLayout.fit(300, 400, metrics);
        ItemInfoLayout low = ItemInfoLayout.fit(830, 160, metrics);
        check(!wide.compact() && wide.sections().equals(List.of(Section.LOTS, Section.COMMENTS, Section.SELL)),
                "Wide layout must have three work tabs alongside prices");
        check(wide.panel().width() >= 560 && wide.panel().width() <= 600 && wide.panel().height() == 286,
                "Wide panel must match the catalogue envelope");
        check(wide.bodyTop() - wide.panel().y() == TradeScreenTheme.HEADER_HEIGHT
                && wide.close().height() == TradeScreenTheme.CONTROL_HEIGHT, "Settings header dimensions drifted");
        check(wide.prices().right() < wide.divider() && wide.work().x() > wide.divider()
                && wide.prices().width() < wide.work().width(), "Work area must be wider and separate from prices");
        check(wide.search().y() < wide.bodyTop() && wide.search().y() < wide.identity().bottom()
                && wide.identity().right() < wide.search().x(), "Wide header actions should fit inline");
        check(narrow.compact() && narrow.prices().bottom() < narrow.tabs().getFirst().y()
                && narrow.work().height() >= 18, "Stacked prices must leave room for the work pane");
        check(!low.compact() && low.prices().right() < low.work().x(), "Short windows can still fit two columns");
        ItemInfoLayout cramped = ItemInfoLayout.fit(182, 122, metrics(font, 1200, 101, new int[]{60, 124, 74}));
        check(cramped.search().y() >= cramped.identity().bottom() && cramped.search().bottom() < cramped.bodyTop(),
                "Long header labels and actions must use separate rows");
        for (ItemInfoLayout layout : List.of(wide, narrow, low, cramped)) {
            check(layout.panel().contains(layout.close()) && layout.panel().contains(layout.identity())
                    && layout.panel().contains(layout.search()) && layout.panel().contains(layout.site())
                    && layout.panel().contains(layout.work()) && layout.panel().contains(layout.prices()),
                    "A pane or header action crossed the frame");
            check(layout.sections().equals(wide.sections()) && layout.tabs().size() == 3, "Unexpected price tab");
            int edge = layout.work().x();
            for (Rect tab : layout.tabs()) {
                check(layout.panel().contains(tab) && tab.x() >= edge && tab.bottom() <= layout.work().y(),
                        "A tab overlaps another control or the scroll view");
                edge = tab.right();
            }
            var tabs = layout.tabs();
            for (int i = 1; i < tabs.size(); i++) {
                check(tabs.get(i).x() == tabs.get(i - 1).right(), "Tab segments must touch inside one track");
            }
        }
        for (ItemInfoLayout layout : List.of(wide, narrow)) {
            var tabs = layout.tabs();
            int widest = tabs.stream().mapToInt(Rect::width).max().getAsInt();
            boolean equal = widest - tabs.stream().mapToInt(Rect::width).min().getAsInt() <= 1;
            check(tabs.getLast().right() == layout.work().right() && (equal || layout == narrow),
                    "Tabs that fit must be equal segments spanning the work area");
        }
        var longTitle = Component.literal("Очень длинное имя предмета из сборки ".repeat(8));
        check(font.width(TextFit.plain(font, longTitle, cramped.identity().width()))
                <= cramped.identity().width(), "Long title exceeds its reserved width");
        var toolbar = ItemInfoPrices.Toolbar.fit(0, 152, font.lineHeight, 126, 40, 48);
        check(toolbar.buttons().getFirst().y() > toolbar.title().bottom(), "Long toolbar caption overlaps the controls");
        var axes = ItemInfoPrices.Chart.fit(new Rect(12, 50, 150, 72), 500);
        check(axes.labels().right() < axes.plot().x() && axes.plot().width() > axes.labels().width(),
                "Long mixed-currency axis labels crossed the plot");
        var tip = ItemInfoLayout.tooltip(cramped.panel(), cramped.panel().right() - 1,
                cramped.panel().y() + 1, 500, 42);
        check(cramped.panel().contains(tip), "Chart tooltip escaped the panel");

        var openedWide = new ItemInfoScreen.ViewState(PpltradesConfig.PriceUnit.PIECE, PriceCurrency.DIAMONDS);
        var openedNarrow = new ItemInfoScreen.ViewState(PpltradesConfig.PriceUnit.AUTO, PriceCurrency.DIAMONDS);
        check(openedNarrow.unit == PpltradesConfig.PriceUnit.PIECE, "The item window has no automatic unit");
        check(openedWide.active() == Section.LOTS && openedNarrow.active() == Section.LOTS,
                "Wrong initial tab on wide or compact layout");
        openedWide.select(Section.COMMENTS);
        openedWide.range = Range.MONTH;
        openedWide.unit = PpltradesConfig.PriceUnit.SHULKER;
        openedWide.currency = PriceCurrency.MIXED;
        check(openedWide.active() == Section.COMMENTS && openedWide.range == Range.MONTH
                && openedWide.unit == PpltradesConfig.PriceUnit.SHULKER && openedWide.currency == PriceCurrency.MIXED, "Resize lost the user's choices");
    }

    private static void prices(Font font) {
        int line = font.lineHeight;
        var old = new PriceStats(7, 10, 9, 10);
        var current = new PriceStats(12.25, 16.5, 14.5, 13);
        var trends = Map.of(Window.HOUR, new PriceStats.Trend(current, old), Window.WEEK, new PriceStats.Trend(old, null));
        var empty = ItemInfoPrices.table(Map.of(Window.HOUR, new PriceStats.Trend(null, old)),
                1, PriceCurrency.DIAMONDS, 205, line, font::width);
        check(empty.rows().isEmpty() && empty.height() == line, "No current prices should use one short line");
        var table = ItemInfoPrices.table(trends, 64, PriceCurrency.MIXED, 206, line, font::width);
        check(table.rows().size() == 3 && table.rows().get(1).values().get(1).getFirst().getString().equals("—"),
                "One row per window is required, including a dash where that window is missing");
        var hourly = table.rows().getFirst();
        check(hourly.values().get(1).size() >= 2
                && hourly.values().get(1).stream().anyMatch(value -> value.getString().startsWith("+ "))
                && hourly.change() != null && hourly.change().getString().contains("%") && !table.inlineChange()
                && hourly.block() == (hourly.values().get(1).size() + 1) * line
                && hourly.height() >= hourly.block() + 2 * ItemInfoPrices.ROW_PADDING,
                "Mixed price denominations and median change must fit inside the same period row");
        check(table.columns().getLast().right() <= 206 && table.height() > table.headerHeight(),
                "Summary columns did not fit their width");
        check(table.rows().stream().allMatch(row -> row.height() == hourly.height() && row.block() <= row.height()),
                "Period rows must share one height, even when a window has no trend line");

        // the screenshot case: diamonds, "Час" without data, day/week with a median change
        var daily = Map.of(Window.HOUR, new PriceStats.Trend(null, null),
                Window.DAY, new PriceStats.Trend(new PriceStats(44, 51.83, 47.5, 6), new PriceStats(40, 50, 52.2, 5)),
                Window.WEEK, new PriceStats.Trend(new PriceStats(44, 54.93, 55, 14), new PriceStats(30, 40, 39.9, 9)));
        for (int width : new int[]{196, 206, 214}) {
            var summary = ItemInfoPrices.table(daily, 1, PriceCurrency.DIAMONDS, width, line, font::width);
            check(summary.inlineChange() && summary.rows().get(1).change().getString().equals("▼9%")
                            && summary.rows().get(2).change().getString().equals("▲38%"),
                    "A short median change must sit on the median's line: " + width);
            check(summary.rows().stream().allMatch(row -> row.height() == line + 2 * ItemInfoPrices.ROW_PADDING
                            && row.block() == line),
                    "Single-line period rows must not keep an empty second line: " + width);
            var cols = summary.columns();
            check(cols.getFirst().x() >= 3 && cols.getLast().right() <= width - 3, "Summary overflowed: " + width);
            for (int i = 1; i < cols.size(); i++) {
                check(cols.get(i).x() - cols.get(i - 1).right() >= ItemInfoPrices.COLUMN_GAP,
                        "Adjacent summary columns touch: " + width);
            }
            for (var row : summary.rows()) {
                for (int i = 0; i < cols.size(); i++) {
                    int room = cols.get(i).width() - (i == 1 ? ItemInfoPrices.CHANGE_GAP + summary.changeWidth() : 0);
                    for (Component value : row.values().get(i)) {
                        check(font.width(value) <= room, "A summary value is squeezed: " + value.getString());
                    }
                }
                if (row.change() != null) {
                    check(font.width(row.change()) <= summary.changeWidth(), "The median change is squeezed");
                }
            }
            check(summary.height() == summary.headerHeight() + 3 * summary.rows().getFirst().height() + 1,
                    "Summary height must cover the header, rows and the closing separator");
        }
        var one = Data.history(true, false, 1);
        check(one == Data.SINGLE_POINT && one.height(line, 72) > 72, "Single point must include its separate status");
        check(Data.history(false, false, -1) == Data.UNSUPPORTED && Data.history(true, true, -1) == Data.FAILED
                && Data.history(true, false, -1) == Data.LOADING && Data.history(true, false, 0) == Data.EMPTY,
                "Missing key, error, loading and empty history must be distinct");
        for (Data state : List.of(Data.EMPTY, Data.FAILED, Data.LOADING, Data.UNSUPPORTED)) {
            check(state.height(line, 72) == line, "A chart placeholder consumed plot height");
        }
    }

    private static void market() {
        long now = 2_000_000_000L;
        long day = ItemInfoMarket.DAY;
        check(ItemInfoMarket.parse(null) == null, "no analysis without a response");
        check(ItemInfoMarket.parse(JsonParser.parseString("{\"stock\":-1}").getAsJsonObject()) == null,
                "negative stock is rejected");

        // older backend: no raw lists, revenue estimated from the median
        var old = ItemInfoMarket.parse(JsonParser.parseString(
                "{\"stock\":12345,\"soldPerDay\":3.25,\"sellers\":4}").getAsJsonObject());
        check(old != null && !old.raw() && old.stock() == 12345, "older analysis is parsed");
        var estimate = ItemInfoMarket.figures(old, now, 2.0);
        check(!estimate.exact() && estimate.turnoverPerDay() == 6.5 && estimate.turnoverPerSellerDay() == 1.625,
                "estimate: sales per day times the median, split between current sellers");
        check(ItemInfoMarket.figures(old, now, null).turnoverPerDay() == null, "no estimate without a median");

        // raw lists: four days of data, one sale outside the 14-day window, a seller that sold nothing
        String json = "{\"stock\":10,\"soldPerDay\":99,\"sellers\":1,\"observedSince\":" + (now - 4 * day) + ","
                + "\"sales\":[{\"t\":" + (now - 20 * day) + ",\"seller\":\"Old\",\"items\":100,\"price\":9},"
                + "{\"t\":" + (now - 3 * day) + ",\"seller\":\"A\",\"items\":10,\"price\":2},"
                + "{\"t\":" + (now - day) + ",\"seller\":null,\"items\":10,\"price\":3},"
                + "{\"t\":\"bad\"}],"
                + "\"sellerActivity\":[{\"seller\":\"A\",\"first\":" + (now - 4 * day) + ",\"last\":" + (now - day) + "},"
                + "{\"seller\":\"B\",\"first\":" + (now - 2 * day) + ",\"last\":" + now + "},"
                + "{\"seller\":\"Old\",\"first\":" + (now - 30 * day) + ",\"last\":" + (now - 20 * day) + "}]}";
        var raw = ItemInfoMarket.parse(JsonParser.parseString(json).getAsJsonObject());
        check(raw.raw() && raw.sales().size() == 3 && raw.activity().size() == 3, "raw lists are parsed, bad sale skipped");
        var f = ItemInfoMarket.figures(raw, now, 1000.0);
        check(f.exact() && f.soldPerDay() == 5.0, "20 items over 4 days: " + f.soldPerDay());
        check(f.turnoverPerDay() == 12.5 && f.sellers() == 2 && f.turnoverPerSellerDay() == 6.25,
                "50 diamonds over 4 days split between A and B: " + f);

        var rows = ItemInfoMarket.rows(estimate, PriceCurrency.DIAMONDS);
        check(rows.size() == 4, "four market figures");
        check(rows.get(0).value().getString().startsWith("12 345"), "stock is grouped: " + rows.get(0).value().getString());
        check(ItemInfoMarket.rows(ItemInfoMarket.figures(old, now, null), PriceCurrency.DIAMONDS)
                .get(3).value().getString().equals("—"), "unknown revenue is a dash");
        check(ItemInfoMarket.count(0.4).equals("0.4") && ItemInfoMarket.count(5).equals("5")
                && ItemInfoMarket.count(1250.4).equals("1 250"), "counts drop needless fractions");
    }

    private static void listingViewport() {
        Rect pane = new Rect(233, 80, 337, 162);
        LotTable empty = LotTable.fit(pane, 9, 320, LOT_WIDTHS, 0, 5000);
        check(empty.headings().height() == 0 && empty.scroll().limit() == 0
                && empty.scroll().rowAt(empty.scroll().clip().x(), empty.scroll().clip().y(), empty.rowHeight(), 0) == -1,
                "Empty listings must have no table header, scroll or clickable rows");
        LotTable one = LotTable.fit(pane, 9, 320, LOT_WIDTHS, 1, Integer.MAX_VALUE);
        Rect body = one.scroll().clip();
        check(one.scroll().offset() == 0 && one.scroll().rowAt(body.x(), body.y(), one.rowHeight(), 1) == 0
                && one.scroll().rowAt(body.x(), body.y() + one.rowHeight(), one.rowHeight(), 1) == -1,
                "Only the one actual listing should be clickable");
        LotTable longList = LotTable.fit(pane, 9, 320, LOT_WIDTHS, 500, Integer.MAX_VALUE);
        Scroll scroll = longList.scroll();
        check(longList.headings().equals(one.headings()) && scroll.offset() == scroll.limit()
                && scroll.rowAt(body.x(), body.bottom() - 0.5, longList.rowHeight(), 500) == 499
                && scroll.rowAt(body.x(), body.y() - 1, longList.rowHeight(), 500) == -1
                && scroll.rowAt(body.right(), body.y(), longList.rowHeight(), 500) == -1
                && scroll.rowAt(body.x(), body.bottom(), longList.rowHeight(), 500) == -1,
                "Fixed headings, last listing or clipped hit regions are wrong");
        LotTable compact = LotTable.fit(new Rect(10, 40, 155, 43), 9, 320, LOT_WIDTHS, 4, 0);
        check(compact.stacked() && compact.scroll().clip().height() > 0
                && compact.columns().get(4).right() <= compact.scroll().clip().right(),
                "Low compact listings must fit headers and have a scrollable body");
    }

    private static void commentsAndFocus(Font font) {
        var compactStatus = CommentLayout.fit(new Rect(10, 72, 155, 60), font.lineHeight, 58, 70, 54, 105);
        check(compactStatus.status().height() == font.lineHeight && compactStatus.feed().height() >= font.lineHeight,
                "Compact comments must fit a visible status message and the feed");
        Rect shortPane = new Rect(10, 72, 155, 43);
        Rect widePane = new Rect(250, 75, 318, 212);
        for (Rect pane : List.of(shortPane, widePane)) {
            var layout = CommentLayout.fit(pane, font.lineHeight, 58, 70, 54, 105);
            check(pane.contains(layout.input()) && pane.contains(layout.send()) && pane.contains(layout.refresh())
                    && pane.contains(layout.confirm()) && layout.feed().height() >= font.lineHeight,
                    "Comments need a reachable composer, refresh, confirmation and feed even when short");
            Scroll scroll = new Scroll(ItemInfoLayout.scrollContent(layout.feed()), 180 * 31, Integer.MAX_VALUE);
            check(scroll.y(180 * 31) == layout.feed().bottom() && scroll.clip().bottom() < layout.input().y(),
                    "Long feed must reach the last comment without moving the composer");
        }

        ItemCommentsPane discussion = new ItemCommentsPane(null);
        var widgets = new ArrayList<AbstractWidget>();
        discussion.init(font, widgets::add);
        discussion.layout(false, widePane);
        String draft = "Черновик, который должен пережить смену вкладки и размера";
        ((EditBox) widgets.getFirst()).setValue(draft);
        discussion.layout(true, widePane);
        discussion.layout(false, shortPane);
        widgets.clear();
        discussion.init(font, widgets::add);
        discussion.layout(true, shortPane);
        var edit = (EditBox) widgets.getFirst();
        check(draft.equals(discussion.draft()) && draft.equals(edit.getValue()),
                "Rebuilt composer did not restore the draft captured by its responder");

        var card = new ItemCommentsPane.Card(1, null, new UUID(0, 1), "Alex", 1, draft, List.of());
        var wideCard = card.wrap(font, 240);
        var narrowCard = wideCard.wrap(font, 68);
        check(narrowCard.text().equals(draft) && narrowCard.height(font.lineHeight + 1) > wideCard.height(font.lineHeight + 1)
                && narrowCard.wrap(font, 240).lines().size() == wideCard.lines().size(),
                "Comment reflow must wrap the original message at each width");

        var button = new TradeScreenButton(font, Component.literal("Action"), ButtonStyle.STANDARD,
                () -> { throw new AssertionError("Hidden button ran"); });
        var clip = new Rect(10, 12, 155, 40);
        Scroll controls = new Scroll(clip, 200, 0);
        check(controls.track().contains(controls.thumb().x(), controls.thumb().y())
                && !controls.track().contains(clip.right() - 1, clip.y()), "Scrollbar overlaps a clickable row");
        check(controls.offsetAt(clip.y() + 3, 3) == 0
                && controls.offsetAt(clip.bottom() + 50, 3) == controls.limit()
                && controls.offsetAt(clip.y() - 50, 3) == 0, "Drag must clamp to each end");
        check(controls.offsetAt(clip.y() + clip.height() / 2.0, controls.thumb().height() / 2.0)
                == controls.limit() / 2, "Track click should center the thumb");
        var click = new MouseButtonEvent(12, 16, new MouseButtonInfo(InputConstants.MOUSE_BUTTON_LEFT, 0));
        var focus = new FocusNavigationEvent.InitialFocus();
        Rect buttonBounds = new Rect(10, 13, 55, 18);
        button.place(buttonBounds, controls.accepts(buttonBounds, false));
        check(button.nextFocusPath(focus) == null && !button.mouseClicked(click, false),
                "An inactive tab's control accepted a focus or click");
        Rect clipped = new Rect(10, 10, 55, 18);
        button.place(clipped, controls.accepts(clipped, true));
        check(button.nextFocusPath(focus) == null && !button.mouseClicked(click, false),
                "A partially clipped control accepted a focus or click");
        button.place(buttonBounds, controls.accepts(buttonBounds, true));
        check(button.nextFocusPath(focus) != null && button.isMouseOver(12, 16), "Visible control cannot be reached");
    }

    private static void listingSign() {
        var listing = JsonParser.parseString("{\"signs\":[[\"Other shop\"],[\"Actual shop\"]]}").getAsJsonObject();
        check(ru.sink_q.ppltrades.price.ListingJson.sign(listing).get(0).equals("Other shop"),
                "Legacy listings without an index should keep their first sign");
        listing.addProperty("signIndex", 1);
        check(ru.sink_q.ppltrades.price.ListingJson.sign(listing).get(0).equals("Actual shop"),
                "The UI must display the sign that was used to parse the offer");
        listing.addProperty("signIndex", 1.5);
        check(ru.sink_q.ppltrades.price.ListingJson.sign(listing).isEmpty(), "An invalid index must not misattribute the listing");

        String fullRentalLine = "Губки " + "x".repeat(90) + " аренда";
        JsonObject longSign = signListing(List.of(List.of(fullRentalLine, "", "", "")));
        check(ru.sink_q.ppltrades.price.ListingJson.sign(longSign).getFirst().length()
                        == ru.sink_q.ppltrades.price.ListingJson.MAX_SIGN_LINE
                        && !ru.sink_q.ppltrades.price.ListingJson.sign(longSign).getFirst().contains("аренд")
                        && ru.sink_q.ppltrades.price.ListingJson.isRental(longSign),
                "Rental detection must inspect the full raw JSON line before display truncation");

        List<String> firstRealSign = List.of("Губки Аренда", "64.шт - 1.АБ/ч", "-=-=-=-=-=-=-=-", "Kr1sTaJl");
        List<String> secondRealSign = List.of("губки аренда", "1 губка", "1 час = 1 алм", "CyHDoochok");
        check(ru.sink_q.ppltrades.price.ListingJson.isRental(signListing(List.of(firstRealSign)))
                        && ru.sink_q.ppltrades.price.ListingJson.isRental(signListing(List.of(secondRealSign))),
                "The two observed rental-sign formats must be filtered");

        check(ru.sink_q.ppltrades.price.ListingJson.isRental(signListing("Губки Аренда / 1 час = 1 алм"))
                        && ru.sink_q.ppltrades.price.ListingJson.isRental(signListing("Прокат элитр 1 алм в час"))
                        && ru.sink_q.ppltrades.price.ListingJson.isRental(signListing("1 алм / сутки"))
                        && ru.sink_q.ppltrades.price.ListingJson.isRental(signListing("Губки aренда")),
                "Rental keywords and time-based prices must match parser rules");
        check(!ru.sink_q.ppltrades.price.ListingJson.isRental(signListing("Губки аре / 1 ст - 2 алм"))
                        && !ru.sink_q.ppltrades.price.ListingJson.isRental(signListing("Губки арена / 1 ст - 2 алм"))
                        && !ru.sink_q.ppltrades.price.ListingJson.isRental(signListing("Ночное зрение / 8 мин / 2 алм")),
                "Ordinary sales, the partial prefix «аре», and non-rental durations must remain");

        JsonObject oldServer = signListing(fullRentalLine);
        check(ru.sink_q.ppltrades.price.ListingJson.isRental(oldServer),
                "Listings from older servers without signIndex must remain supported");
        JsonObject reverseRental = signListing(List.of(
                List.of("Губки", "1 ст - 2 алм", "", "Seller"),
                secondRealSign));
        reverseRental.addProperty("signIndex", 0);
        check(ru.sink_q.ppltrades.price.ListingJson.isRental(reverseRental)
                        && ru.sink_q.ppltrades.price.ListingJson.sign(reverseRental).getFirst().equals("Губки"),
                "A rental on another side must be found regardless of signIndex or displayed sign");
        check(!ru.sink_q.ppltrades.price.ListingJson.isRental(signListing(List.of(
                        List.of("Губки", "1 ст - 2 алм", "", "Seller"),
                        List.of("Shop", "1 шт - 2 алм", "", "Seller"),
                        List.of("Shop", "1 шт - 2 алм", "", "Seller"),
                        List.of("Shop", "1 шт - 2 алм", "", "Seller"),
                        secondRealSign))),
                "Only the four physical signs should be inspected");

        JsonObject signOnly = new JsonObject();
        JsonArray signOnlyEntries = new JsonArray();
        for (String line : List.of(fullRentalLine, "Губки аре / 1 ст - 2 алм")) {
            JsonObject entry = signListing(line);
            entry.addProperty("x", signOnlyEntries.size());
            entry.addProperty("y", 64);
            entry.addProperty("z", 0);
            entry.addProperty("price", 2);
            entry.addProperty("lastSeen", 2_000_000_000L);
            signOnlyEntries.add(entry);
        }
        signOnly.add("signListings", signOnlyEntries);
        var parsedSignOnly = ru.sink_q.ppltrades.price.SignListings.parse(signOnly, 2_000_000_000L);
        check(parsedSignOnly.size() == 1 && parsedSignOnly.getFirst().sign().contains("аре"),
                "Sign-only rentals must be filtered while ordinary sales remain");
    }

    private static JsonObject signListing(String firstLine) {
        return signListing(List.of(List.of(firstLine, "", "", "")));
    }

    private static JsonObject signListing(List<List<String>> tables) {
        JsonObject listing = new JsonObject();
        JsonArray signs = new JsonArray();
        for (List<String> lines : tables) {
            JsonArray sign = new JsonArray();
            for (String line : lines) {
                sign.add(line);
            }
            signs.add(sign);
        }
        listing.add("signs", signs);
        return listing;
    }

    private static void themeStates() {
        var tab = TradeScreenTheme.buttonColors(ButtonStyle.NAV, true, false, true, false);
        var idle = TradeScreenTheme.buttonColors(ButtonStyle.NAV, false, false, true, false);
        var hover = TradeScreenTheme.buttonColors(ButtonStyle.NAV, false, true, true, false);
        var action = TradeScreenTheme.buttonColors(ButtonStyle.PRIMARY, false, false, true, false);
        var disabled = TradeScreenTheme.buttonColors(ButtonStyle.PRIMARY, false, false, false, false);
        var closeHover = TradeScreenTheme.buttonColors(ButtonStyle.CLOSE, false, true, true, false);
        check(tab.fill() == action.fill() && tab.fill() == TradeScreenTheme.ACCENT
                && tab.text() == TradeScreenTheme.ACCENT_INK && idle.fill() >>> 24 == 0 && hover.fill() >>> 24 == 255,
                "Navigation must use the shared settings states");
        check(TradeScreenTheme.buttonColors(ButtonStyle.TAB, true, false, true, false).equals(tab)
                        && TradeScreenTheme.buttonColors(ButtonStyle.TAB, false, false, true, false).fill() >>> 24 == 0,
                "Item window tabs must keep the navigation states inside their track");
        check(disabled.fill() != action.fill() && closeHover.border() == TradeScreenTheme.WARNING_BORDER,
                "Disabled actions and the close hover must be visually distinguishable");
        check(TradeScreenTheme.highlightFill(true, false) != TradeScreenTheme.SURFACE,
                "Priced slots need a tinted background");
    }

    private static void useTranslations(String locale) throws Exception {
        Map<String, String> strings = new HashMap<>();
        try (var stream = ItemInfoTest.class.getResourceAsStream("/assets/ppltrades/lang/" + locale + ".json")) {
            check(stream != null, "Missing translation " + locale);
            Language.loadFromJson(stream, strings::put);
        }
        Language.inject(new Language() {
            @Override
            public String getOrDefault(String key, String fallback) {
                return strings.getOrDefault(key, DEFAULT_INSTANCE.getOrDefault(key, fallback));
            }

            @Override
            public boolean has(String key) {
                return strings.containsKey(key) || DEFAULT_INSTANCE.has(key);
            }

            @Override
            public boolean isDefaultRightToLeft() {
                return false;
            }

            @Override
            public FormattedCharSequence getVisualOrder(FormattedText text) {
                return DEFAULT_INSTANCE.getVisualOrder(text);
            }
        });
    }

    // Deterministic glyph advances exercise the real wrapping and EditBox without graphics resources or a client.
    private static Font layoutFont() {
        BakedGlyph glyph = new BakedGlyph() {
            @Override
            public GlyphInfo info() {
                return GlyphInfo.simple(6);
            }

            @Override
            public TextRenderable.Styled createGlyph(float x, float y, int color, int shadow, Style style,
                                                     float bold, float shadowOffset) {
                throw new AssertionError("Layout test must not render glyphs");
            }
        };
        GlyphSource source = new GlyphSource() {
            @Override
            public BakedGlyph getGlyph(int codePoint) {
                return glyph;
            }

            @Override
            public BakedGlyph getRandomGlyph(RandomSource random, int codePoint) {
                return glyph;
            }
        };
        return new Font(new Font.Provider() {
            @Override
            public GlyphSource glyphs(FontDescription font) {
                return source;
            }

            @Override
            public EffectGlyph effect() {
                throw new AssertionError("Layout test must not render effects");
            }
        });
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
