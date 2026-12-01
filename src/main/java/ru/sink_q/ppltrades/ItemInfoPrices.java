package ru.sink_q.ppltrades;

import net.minecraft.ChatFormatting;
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

    record Table(List<Rect> columns, List<Row> rows, int headerHeight, int height) {
    }

    record Row(List<List<Component>> values, int height) {
    }

    static Table table(Map<PriceStats.Window, PriceStats.Trend> prices, int unit, PriceCurrency currency,
                       int width, int line, ToIntFunction<Component> measure) {
        if (prices == null || prices.values().stream().noneMatch(trend -> trend.current() != null)) {
            return new Table(List.of(), List.of(), 0, line);
        }
        List<Rect> columns = row(new Rect(3, 0, Math.max(1, width - 6), line), GAP, columnWidths(measure));
        List<Row> rows = new ArrayList<>();
        int height = line + 5;
        List<Component> dash = List.of(Component.literal("—"));
        for (PriceStats.Window window : PriceStats.Window.values()) {
            var trend = prices.get(window);
            List<Component> period = List.of(Component.translatable("ppltrades.tooltip.price.window." + window.key));
            List<List<Component>> values;
            if (trend == null || trend.current() == null) {
                values = List.of(period, dash, dash, dash, dash);
            } else {
                var current = trend.current();
                int medianWidth = columns.get(1).width();
                var med = new ArrayList<>(PriceDisplay.tableLines(current.median() * unit, currency, medianWidth, measure));
                Component change = change(current, trend.previous());
                if (change != null) {
                    Component joined = med.getLast().copy().append(" ").append(change);
                    if (measure.applyAsInt(joined) <= medianWidth) {
                        med.set(med.size() - 1, joined);
                    } else {
                        med.add(change);
                    }
                }
                values = List.of(period, List.copyOf(med),
                        PriceDisplay.tableLines(current.min() * unit, currency, columns.get(2).width(), measure),
                        PriceDisplay.tableLines(current.avg() * unit, currency, columns.get(3).width(), measure),
                        List.of(Component.literal(Integer.toString(current.n()))));
            }
            int rowHeight = values.stream().mapToInt(List::size).max().orElse(1) * line + 5;
            rows.add(new Row(values, rowHeight));
            height += rowHeight;
        }
        return new Table(columns, List.copyOf(rows), line + 5, height);
    }

    private static Component change(PriceStats current, PriceStats previous) {
        if (previous == null || previous.median() <= 0 || current.median() == previous.median()) {
            return null;
        }
        double pct = (current.median() / previous.median() - 1) * 100;
        if (!Double.isFinite(pct)) {
            return null;
        }
        boolean up = pct > 0;
        return Component.literal((up ? "▲ +" : "▼ ") + Math.round(pct) + "%")
                .withStyle(up ? ChatFormatting.RED : ChatFormatting.GREEN);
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
