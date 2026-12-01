package ru.sink_q.ppltrades;

import java.util.ArrayList;
import java.util.List;

import static ru.sink_q.ppltrades.TradeScreenTheme.CONTROL_HEIGHT;
import static ru.sink_q.ppltrades.TradeScreenTheme.HEADER_HEIGHT;

record ItemPickerLayout(Rect panel, Rect close, Rect search, Rect clear, Rect price, Rect categoryToggle,
                        List<Rect> categories, Rect results, boolean stacked, boolean compact, int bodyTop) {
    static final int CELL = 18;
    private static final int CELL_GAP = 2;
    static final int PITCH = CELL + CELL_GAP;
    private static final int INSET = 8;
    private static final int GAP = 4;
    private static final int FIELD = CONTROL_HEIGHT;
    private static final int SIDEBAR = 204;
    private static final int SCROLLBAR = 5;

    static ItemPickerLayout forScreen(int width, int height, int lineHeight) {
        int marginX = Math.clamp((width - 180) / 2, 0, 12);
        int marginY = Math.clamp((height - 120) / 2, 0, 12);
        int w = Math.min(560, width - 2 * marginX);
        int h = Math.min(286, height - 2 * marginY);
        Rect panel = new Rect((width - w) / 2, (height - h) / 2, w, h);
        int header = h < 160 ? 29 : HEADER_HEIGHT;
        int bodyTop = panel.y() + header;
        int bodyHeight = Math.max(0, panel.bottom() - bodyTop - 1);
        int categoryHeight = Math.max(25, 2 * lineHeight + 5);
        int gridHeight = 3 * categoryHeight + 2 * GAP;
        int controlsHeight = 2 * INSET + 2 * FIELD + 2 * GAP + gridHeight;
        boolean stacked = w < 430 || bodyHeight < controlsHeight;
        boolean compact = stacked && bodyHeight < controlsHeight + 68;

        int controlsX = panel.x() + INSET;
        int controlsWidth = (stacked ? w : SIDEBAR) - 2 * INSET;
        Rect search = new Rect(controlsX, bodyTop + INSET, controlsWidth - FIELD - GAP, FIELD);
        Rect clear = new Rect(search.right() + GAP, search.y(), FIELD, FIELD);
        int priceWidth = compact ? (controlsWidth - GAP) * 3 / 5 : controlsWidth;
        Rect price = new Rect(controlsX, search.bottom() + GAP, priceWidth, FIELD);
        Rect toggle = compact
                ? new Rect(price.right() + GAP, price.y(), controlsWidth - priceWidth - GAP, FIELD)
                : new Rect(controlsX, price.bottom() + GAP, controlsWidth, FIELD);

        int gridY = compact ? bodyTop + INSET : toggle.y();
        if (compact) {
            categoryHeight = Math.min(categoryHeight, Math.max(3, (bodyHeight - 2 * INSET - 2 * GAP) / 3));
        }
        int categoryWidth = (controlsWidth - 2 * GAP) / 3;
        List<Rect> categories = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            categories.add(new Rect(controlsX + (i % 3) * (categoryWidth + GAP),
                    gridY + (i / 3) * (categoryHeight + GAP), categoryWidth, categoryHeight));
        }

        int left = stacked ? panel.x() + 1 : panel.x() + SIDEBAR + 1;
        int top = !stacked ? bodyTop : (compact ? toggle.bottom() : categories.getLast().bottom()) + INSET + 1;
        Rect results = new Rect(left, top, panel.right() - 1 - left, Math.max(0, panel.bottom() - 1 - top));
        Rect close = new Rect(panel.x() + 12, panel.y() + (header - CONTROL_HEIGHT) / 2,
                CONTROL_HEIGHT, CONTROL_HEIGHT);
        return new ItemPickerLayout(panel, close, search, clear, price, toggle, List.copyOf(categories),
                results, stacked, compact, bodyTop);
    }

    /**
     * «Мои бочки» в правой части шапки. Если подпись не помещается правее заголовка, остаётся только иконка.
     *
     * @param fullWidth ширина кнопки с подписью
     * @param titleEnd  правый край заголовка
     */
    Rect myBarrels(int fullWidth, int titleEnd) {
        int right = panel.right() - 12;
        int width = right - fullWidth >= titleEnd + GAP * 2 ? fullWidth : CONTROL_HEIGHT;
        return new Rect(Math.max(close.right() + GAP, right - width), close.y(), width, CONTROL_HEIGHT);
    }

    int contentWidth() {
        return Math.max(1, results.width() - SCROLLBAR - 2 * INSET);
    }

    Results positionResults(int historySize, int itemCount, int fontHeight, int headingHeight, int requestedScroll) {
        int contentWidth = contentWidth();
        int columns = Math.max(1, (contentWidth + CELL_GAP) / PITCH);
        int historyColumns = columns >= ItemPickerHistory.LIMIT ? ItemPickerHistory.LIMIT : Math.min(5, columns);
        int historyHeight = historySize == 0 ? fontHeight : rows(historySize, historyColumns) * PITCH;
        int resultsHeight = itemCount == 0 ? fontHeight : rows(itemCount, columns) * PITCH;
        int historyY = INSET + fontHeight + GAP;
        int headingY = historyY + historyHeight + INSET;
        int itemsY = headingY + headingHeight + GAP;
        int contentHeight = itemsY + resultsHeight + INSET;
        int maxScroll = Math.max(0, contentHeight - results.height());
        int scroll = Math.clamp(requestedScroll, 0, maxScroll);
        int x = results.x() + INSET;
        int y = results.y() - scroll;
        Rect clip = new Rect(results.x(), results.y(), Math.max(0, results.width() - SCROLLBAR), results.height());
        Rect track = new Rect(results.right() - SCROLLBAR, results.y(), SCROLLBAR, results.height());
        Grid history = new Grid(x, y + historyY, historyColumns * PITCH - CELL_GAP, historyColumns, historySize);
        Grid items = new Grid(x, y + itemsY, contentWidth, columns, itemCount);
        int thumbHeight = Math.min(track.height(), Math.max(12, track.height() * track.height() / contentHeight));
        int thumbY = maxScroll == 0 ? track.y() : track.y() + (track.height() - thumbHeight) * scroll / maxScroll;
        Rect thumb = new Rect(track.x() + 1, thumbY, 2, thumbHeight);
        return new Results(clip, track, thumb, history, items, x, y + INSET, y + headingY, scroll, maxScroll);
    }

    private static int rows(int count, int columns) {
        return (count + columns - 1) / columns;
    }

    record Results(Rect clip, Rect track, Rect thumb, Grid history, Grid items, int textX, int historyTitleY,
                   int categoryTitleY, int scroll, int maxScroll) {
    }

    record Grid(int x, int y, int width, int columns, int size) {
        Rect cell(int index) {
            int col = index % columns;
            int left = columnOffset(col);
            return new Rect(x + left, y + index / columns * PITCH, columnOffset(col + 1) - left - CELL_GAP, CELL);
        }

        private int columnOffset(int column) {
            return column * (width + CELL_GAP) / columns;
        }

        int hit(Rect clip, double mouseX, double mouseY) {
            if (!clip.contains(mouseX, mouseY) || mouseX < x || mouseX >= x + width || mouseY < y) {
                return -1;
            }
            int pixelX = (int) (mouseX - x);
            // Invert the rounded-down column offsets so the first pixel belongs to its new column.
            int col = ((pixelX + 1) * columns - 1) / (width + CELL_GAP);
            int row = (int) ((mouseY - y) / PITCH);
            int index = row * columns + col;
            return index < size && cell(index).contains(mouseX, mouseY) ? index : -1;
        }

        int firstVisible(Rect clip) {
            return Math.min(size, Math.max(0, Math.floorDiv(clip.y() - y, PITCH)) * columns);
        }

        int endVisible(Rect clip) {
            return Math.min(size, rows(Math.max(0, clip.bottom() - y), PITCH) * columns);
        }
    }

    record Rect(int x, int y, int width, int height) {
        int right() {
            return x + width;
        }

        int bottom() {
            return y + height;
        }

        boolean contains(double px, double py) {
            return px >= x && py >= y && px < right() && py < bottom();
        }
    }
}
