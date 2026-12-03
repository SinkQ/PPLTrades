package ru.sink_q.ppltrades;

import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.ItemInfoLayout.Rect;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.price.PriceStats;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

import static ru.sink_q.ppltrades.ItemInfoLayout.*;

final class ItemInfoPrices {
    static final List<Component> HEADERS = List.of(label("period"), label("median"), label("min"), label("avg"), label("lots"));
    private static final int[] COLUMN_PADDING = {5, 16, 10, 10, 3};

    private ItemInfoPrices() {
    }

    static int[] columnWidths(ToIntFunction<Component> measure) {
        int[] widths = new int[HEADERS.size()];
        for (int i = 0; i < widths.length; i++) {
            widths[i] = measure.applyAsInt(HEADERS.get(i)) + COLUMN_PADDING[i];
        }
        return widths;
    }

    static int preferredWidth(ToIntFunction<Component> measure) {
        return Arrays.stream(columnWidths(measure)).sum() + (HEADERS.size() - 1) * GAP;
    }

    enum Data {
        UNSUPPORTED, LOADING, FAILED, EMPTY, SINGLE_POINT, READY;

        static Data history(boolean supported, boolean failed, int count) {
            if (!supported) {
                return UNSUPPORTED;
            }
            if (failed) {
                return FAILED;
            }
            return switch (count) {
                case -1 -> LOADING;
                case 0 -> EMPTY;
                case 1 -> SINGLE_POINT;
                default -> READY;
            };
        }

        boolean plot() {
            return this == SINGLE_POINT || this == READY;
        }

        int height(int line, int plotHeight) {
            return plot() ? plotHeight + (this == SINGLE_POINT ? line + GAP : 0) : line;
        }
    }

    /** Visible space between the median and its change when both share one line. */
    static final int CHANGE_GAP = 3;
    /** Minimum space between adjacent summary columns; numeric columns are right-aligned against it. */
    static final int COLUMN_GAP = 6;
    /** Padding above and below the text block of every period row. */
    static final int ROW_PADDING = 3;
    private static final int RISE = TradeScreenTheme.rgb(TradeScreenTheme.BAD);
    private static final int FALL = TradeScreenTheme.rgb(TradeScreenTheme.GOOD);

    /**
     * @param changeWidth width reserved at the right of the median column for the change when it is drawn on the
     *                    same line as the median; {@code 0} means the change goes on the line below the median
     */
    record Table(List<Rect> columns, List<Row> rows, int headerHeight, int height, int changeWidth) {
        boolean inlineChange() {
            return changeWidth > 0;
        }
    }

    /**
     * @param change median change against the previous window, or {@code null}
     * @param block  height of the row's text block (all cells start at its top, so the first lines share a baseline)
     */
    record Row(List<List<Component>> values, Component change, int block, int height) {
    }

    /** Period names are text; every other summary column holds numbers and is right-aligned. */
    static boolean numeric(int column) {
        return column > 0;
    }

    static Table table(Map<PriceStats.Window, PriceStats.Trend> prices, int unit, PriceCurrency currency,
                       int width, int line, ToIntFunction<Component> measure) {
        if (prices == null || prices.values().stream().noneMatch(trend -> trend.current() != null)) {
            return new Table(List.of(), List.of(), 0, line, 0);
        }
        int available = Math.max(1, width - 6);
        // The header-based budget only decides whether a mixed price breaks between its denominations.
        List<Rect> budget = row(new Rect(3, 0, available, line), GAP, columnWidths(measure));
        List<List<List<Component>>> cells = new ArrayList<>();
        List<Component> changes = new ArrayList<>();
        List<Component> dash = List.of(Component.literal("—"));
        for (PriceStats.Window window : PriceStats.Window.values()) {
            var trend = prices.get(window);
            List<Component> period = List.of(Component.translatable("ppltrades.tooltip.price.window." + window.key));
            if (trend == null || trend.current() == null) {
                cells.add(List.of(period, dash, dash, dash, dash));
                changes.add(null);
                continue;
            }
            var current = trend.current();
            cells.add(List.of(period,
                    PriceDisplay.tableLines(current.median() * unit, currency, budget.get(1).width(), measure),
                    PriceDisplay.tableLines(current.min() * unit, currency, budget.get(2).width(), measure),
                    PriceDisplay.tableLines(current.avg() * unit, currency, budget.get(3).width(), measure),
                    List.of(Component.literal(Integer.toString(current.n())))));
            changes.add(change(current, trend.previous()));
        }

        int columnCount = HEADERS.size();
        int[] natural = new int[columnCount];
        for (int i = 0; i < columnCount; i++) {
            natural[i] = measure.applyAsInt(HEADERS.get(i));
            for (List<List<Component>> values : cells) {
                for (Component value : values.get(i)) {
                    natural[i] = Math.max(natural[i], measure.applyAsInt(value));
                }
            }
        }
        int changeWidth = changes.stream().filter(java.util.Objects::nonNull)
                .mapToInt(measure).max().orElse(0);
        int gaps = (columnCount - 1) * COLUMN_GAP;
        int plain = Arrays.stream(natural).sum() + gaps;
        boolean inline = changeWidth > 0
                && cells.stream().allMatch(values -> values.get(1).size() == 1)
                && plain + CHANGE_GAP + changeWidth <= available;
        if (inline) {
            natural[1] += CHANGE_GAP + changeWidth;
        } else {
            natural[1] = Math.max(natural[1], changeWidth);
        }
        List<Rect> columns = row(new Rect(3, 0, available, line), COLUMN_GAP, natural);

        int[] blocks = new int[cells.size()];
        int tallest = 0;
        for (int r = 0; r < cells.size(); r++) {
            int lines = cells.get(r).stream().mapToInt(List::size).max().orElse(1);
            if (!inline && changes.get(r) != null) {
                lines = Math.max(lines, cells.get(r).get(1).size() + 1);
            }
            blocks[r] = lines * line;
            tallest = Math.max(tallest, blocks[r]);
        }
        // every period row gets the height of the tallest one, so "Час" without a trend line lines up
        int rowHeight = tallest + 2 * ROW_PADDING;
        int headerHeight = line + 5;
        List<Row> rows = new ArrayList<>();
        for (int r = 0; r < cells.size(); r++) {
            rows.add(new Row(cells.get(r), changes.get(r), blocks[r], rowHeight));
        }
        // one-pixel separator under the last row closes the table
        int height = headerHeight + rows.size() * rowHeight + 1;
        return new Table(columns, List.copyOf(rows), headerHeight, height, inline ? changeWidth : 0);
    }

    private static Component change(PriceStats current, PriceStats previous) {
        if (previous == null || previous.median() <= 0 || current.median() == previous.median()) {
            return null;
        }
        double pct = (current.median() / previous.median() - 1) * 100;
        if (!Double.isFinite(pct)) {
            return null;
        }
        long rounded = Math.round(Math.abs(pct));
        if (rounded == 0) {
            return null;
        }
        boolean up = pct > 0;
        // The arrow already carries the sign; "▲38%" keeps the change short enough to sit beside the median.
        return Component.literal((up ? "▲" : "▼") + rounded + "%").withColor(up ? RISE : FALL);
    }

    record Toolbar(Rect title, List<Rect> buttons, int bottom) {
        static Toolbar fit(int y, int width, int line, int titleWidth, int... controlWidths) {
            int controls = Arrays.stream(controlWidths).sum() + (controlWidths.length - 1) * GAP;
            boolean wrap = titleWidth + INSET + controls > width;
            int buttonsY = wrap ? y + line + GAP : y;
            Rect title = new Rect(0, wrap ? y : y + (CONTROL - line) / 2,
                    wrap ? width : width - controls - INSET, line);
            Rect buttons = new Rect(wrap ? 0 : width - controls, buttonsY, wrap ? width : controls, CONTROL);
            return new Toolbar(title, row(buttons, GAP, controlWidths), buttons.bottom());
        }
    }

    record Chart(Rect labels, Rect plot) {
        static Chart fit(Rect bounds, int axisLabelWidth) {
            int axis = Math.min(axisLabelWidth, bounds.width() * 2 / 5);
            return new Chart(new Rect(bounds.x() + 4, bounds.y() + 4, axis, bounds.height() - 8),
                    Rect.edges(bounds.x() + axis + 9, bounds.y() + 4, bounds.right() - 4, bounds.bottom() - 4));
        }
    }

    private static Component label(String key) {
        return Component.translatable("ppltrades.info.table." + key);
    }
}
