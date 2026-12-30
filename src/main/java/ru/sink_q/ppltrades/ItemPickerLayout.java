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
    /** Сетка 3 × 3 и под ней «Галерея» на всю ширину. */
    static final int CATEGORY_COUNT = ItemPickerCatalog.Category.values().length;
    static final int TILE_MIN = 92;
    static final int TILE_GAP = 4;
    private static final int TILE_IMAGE_MAX = 96;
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
        int rows = categoryRows();
        int gridHeight = rows * categoryHeight + (rows - 1) * GAP;
        int controlsHeight = 2 * INSET + 2 * FIELD + 2 * GAP + gridHeight;
        boolean stacked = w < 430 || bodyHeight < controlsHeight;
        // Two shortcut sections (Recent and Favorites), a heading and one clickable row.
        int minResults = 3 * INSET + 4 * lineHeight + 3 * GAP + 3 * PITCH;
        boolean compact = stacked && bodyHeight < controlsHeight + minResults;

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
            categoryHeight = Math.min(categoryHeight,
                    Math.max(3, (bodyHeight - 2 * INSET - (rows - 1) * GAP) / rows));
        }
        int categoryWidth = (controlsWidth - 2 * GAP) / 3;
        List<Rect> categories = new ArrayList<>();
        for (int i = 0; i < CATEGORY_COUNT - 1; i++) {
            categories.add(new Rect(controlsX + (i % 3) * (categoryWidth + GAP),
                    gridY + (i / 3) * (categoryHeight + GAP), categoryWidth, categoryHeight));
        }
        // Галерея показывает арты на картах, а не предметы каталога.
        categories.add(new Rect(controlsX, gridY + 3 * (categoryHeight + GAP),
                3 * categoryWidth + 2 * GAP, categoryHeight));

        int left = stacked ? panel.x() + 1 : panel.x() + SIDEBAR + 1;
        int top = !stacked ? bodyTop : (compact ? toggle.bottom() : categories.getLast().bottom()) + INSET + 1;
        Rect results = new Rect(left, top, panel.right() - 1 - left, Math.max(0, panel.bottom() - 1 - top));
        Rect close = new Rect(panel.x() + 12, panel.y() + (header - CONTROL_HEIGHT) / 2,
                CONTROL_HEIGHT, CONTROL_HEIGHT);
        return new ItemPickerLayout(panel, close, search, clear, price, toggle, List.copyOf(categories),
                results, stacked, compact, bodyTop);
    }

    private static int categoryRows() {
        return (CATEGORY_COUNT + 2) / 3;
    }

    record HeaderActions(Rect settings, Rect wallet, Rect exchange, Rect barrels) {}

    /** Labels give way to icons on narrow screens. */
    HeaderActions headerActions(int balanceWidth, int exchangeWidth, int barrelsWidth, int titleEnd) {
        return headerActions(balanceWidth, exchangeWidth, barrelsWidth, titleEnd, true, true);
    }

    /** A hidden wallet or exchange button gets a zero-width rectangle and gives its slot to the others. */
    HeaderActions headerActions(int balanceWidth, int exchangeWidth, int barrelsWidth, int titleEnd,
                                boolean showWallet, boolean showExchange) {
        int right = panel.right() - 12;
        int shown = 2 + (showWallet ? 1 : 0) + (showExchange ? 1 : 0);
        int extra = right - titleEnd - shown * CONTROL_HEIGHT - (shown + 1) * GAP;
        int wallet = 0;
        if (showWallet) {
            wallet = balanceWidth > 0 && extra >= balanceWidth + 8 ? CONTROL_HEIGHT + balanceWidth + 8 : CONTROL_HEIGHT;
            extra -= wallet - CONTROL_HEIGHT;
        }
        int exchange = 0;
        if (showExchange) {
            exchange = extra >= exchangeWidth - CONTROL_HEIGHT ? exchangeWidth : CONTROL_HEIGHT;
            extra -= exchange - CONTROL_HEIGHT;
        }
        int barrels = extra >= barrelsWidth - CONTROL_HEIGHT ? barrelsWidth : CONTROL_HEIGHT;
        Rect b = new Rect(right - barrels, close.y(), barrels, CONTROL_HEIGHT);
        Rect e = new Rect(showExchange ? b.x() - GAP - exchange : b.x(), close.y(), exchange, CONTROL_HEIGHT);
        Rect w = new Rect(showWallet ? e.x() - GAP - wallet : e.x(), close.y(), wallet, CONTROL_HEIGHT);
        Rect s = new Rect(w.x() - GAP - CONTROL_HEIGHT, close.y(), CONTROL_HEIGHT, CONTROL_HEIGHT);
        return new HeaderActions(s, w, e, b);
    }

    int contentWidth() {
        return Math.max(1, results.width() - SCROLLBAR - 2 * INSET);
    }

    Results positionResults(int historySize, int favoriteCount, int itemCount, int fontHeight, int headingHeight,
                            int requestedScroll) {
        int contentWidth = contentWidth();
        int columns = Math.max(1, (contentWidth + CELL_GAP) / PITCH);
        int historyColumns = columns >= ItemPickerHistory.LIMIT ? ItemPickerHistory.LIMIT : Math.min(5, columns);
        int historyHeight = historySize == 0 ? fontHeight : rows(historySize, historyColumns) * PITCH;
        int favoriteHeight = favoriteCount == 0 ? fontHeight : rows(favoriteCount, columns) * PITCH;
        int resultsHeight = itemCount == 0 ? fontHeight : rows(itemCount, columns) * PITCH;
        int historyY = INSET + fontHeight + GAP;
        int favoritesTitleY = historyY + historyHeight + INSET;
        int favoritesY = favoritesTitleY + fontHeight + GAP;
        int headingY = favoritesY + favoriteHeight + INSET;
        int itemsY = headingY + headingHeight + GAP;
        int contentHeight = itemsY + resultsHeight + INSET;
        Scroll scroll = scroll(contentHeight, requestedScroll);
        int x = results.x() + INSET;
        int y = results.y() - scroll.offset();
        Grid history = new Grid(x, y + historyY, historyColumns * PITCH - CELL_GAP, historyColumns, historySize);
        Grid favorites = new Grid(x, y + favoritesY, contentWidth, columns, favoriteCount);
        Grid items = new Grid(x, y + itemsY, contentWidth, columns, itemCount);
        return new Results(scroll.clip(), scroll.track(), scroll.thumb(), history, favorites, items, x, y + INSET,
                y + favoritesTitleY, y + headingY, scroll.offset(), scroll.max());
    }

    /**
     * Раскладка «Галереи»: заголовок, плитки артов и подвал (состояние загрузки и кнопка).
     *
     * @param footerHeight высота подвала; 0 — подвала нет
     */
    Gallery positionGallery(int artCount, int fontHeight, int headingHeight, int footerHeight, int requestedScroll) {
        int contentWidth = contentWidth();
        int columns = Math.max(1, (contentWidth + TILE_GAP) / (TILE_MIN + TILE_GAP));
        int baseWidth = (contentWidth - (columns - 1) * TILE_GAP) / columns;
        int firstRowSpace = results.height() - INSET - headingHeight - GAP - 10 - 3 * (fontHeight + 1);
        int image = Math.max(16, Math.min(Math.min(TILE_IMAGE_MAX, baseWidth - 8), Math.max(58, firstRowSpace - 2)));
        int tileHeight = 4 + image + 4 + 3 * (fontHeight + 1) + 2;
        int headingY = INSET;
        int tilesY = headingY + headingHeight + GAP;
        int tilesHeight = artCount == 0 ? 0 : rows(artCount, columns) * (tileHeight + TILE_GAP) - TILE_GAP;
        int footerY = tilesY + tilesHeight + (artCount > 0 && footerHeight > 0 ? INSET : 0);
        int contentHeight = footerY + footerHeight + INSET;
        Scroll scroll = scroll(contentHeight, requestedScroll);
        int x = results.x() + INSET;
        int y = results.y() - scroll.offset();
        TileGrid tiles = new TileGrid(x, y + tilesY, contentWidth, columns, artCount, tileHeight, image);
        Rect footer = new Rect(x, y + footerY, contentWidth, footerHeight);
        return new Gallery(scroll.clip(), scroll.track(), scroll.thumb(), tiles, footer, x, y + headingY,
                scroll.offset(), scroll.max());
    }

    private Scroll scroll(int contentHeight, int requested) {
        int max = Math.max(0, contentHeight - results.height());
        int offset = Math.clamp(requested, 0, max);
        Rect clip = new Rect(results.x(), results.y(), Math.max(0, results.width() - SCROLLBAR), results.height());
        Rect track = new Rect(results.right() - SCROLLBAR, results.y(), SCROLLBAR, results.height());
        int thumbHeight = Math.min(track.height(),
                Math.max(12, track.height() * track.height() / Math.max(1, contentHeight)));
        int thumbY = max == 0 ? track.y() : track.y() + (track.height() - thumbHeight) * offset / max;
        return new Scroll(clip, track, new Rect(track.x() + 1, thumbY, 2, thumbHeight), offset, max);
    }

    private static int rows(int count, int columns) {
        return (count + columns - 1) / columns;
    }

    private record Scroll(Rect clip, Rect track, Rect thumb, int offset, int max) {
    }

    /** Общее у прокручиваемых областей: окно, полоса прокрутки и смещение. */
    interface Viewport {
        Rect clip();

        Rect track();

        Rect thumb();

        int scroll();

        int maxScroll();
    }

    record Results(Rect clip, Rect track, Rect thumb, Grid history, Grid favorites, Grid items, int textX,
                   int historyTitleY, int favoritesTitleY, int categoryTitleY, int scroll,
                   int maxScroll) implements Viewport {
    }

    record Gallery(Rect clip, Rect track, Rect thumb, TileGrid tiles, Rect footer, int textX, int headingY,
                   int scroll, int maxScroll) implements Viewport {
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

    /** Плитки артов: ширина делится поровну между колонками, картинка квадратная. */
    record TileGrid(int x, int y, int width, int columns, int size, int tileHeight, int image) {
        int pitch() {
            return tileHeight + TILE_GAP;
        }

        Rect cell(int index) {
            int col = index % columns;
            int left = columnOffset(col);
            return new Rect(x + left, y + index / columns * pitch(),
                    columnOffset(col + 1) - left - TILE_GAP, tileHeight);
        }

        private int columnOffset(int column) {
            return column * (width + TILE_GAP) / columns;
        }

        int hit(Rect clip, double mouseX, double mouseY) {
            if (!clip.contains(mouseX, mouseY) || mouseX < x || mouseX >= x + width || mouseY < y) {
                return -1;
            }
            int pixelX = (int) (mouseX - x);
            int col = ((pixelX + 1) * columns - 1) / (width + TILE_GAP);
            int row = (int) ((mouseY - y) / pitch());
            int index = row * columns + col;
            return index < size && cell(index).contains(mouseX, mouseY) ? index : -1;
        }

        int firstVisible(Rect clip) {
            return Math.min(size, Math.max(0, Math.floorDiv(clip.y() - y, pitch())) * columns);
        }

        int endVisible(Rect clip) {
            return Math.min(size, rows(Math.max(0, clip.bottom() - y), pitch()) * columns);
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
