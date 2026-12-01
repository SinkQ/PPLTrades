package ru.sink_q.ppltrades.shop;

import java.util.ArrayList;
import java.util.List;

import static ru.sink_q.ppltrades.TradeScreenTheme.CONTROL_HEIGHT;
import static ru.sink_q.ppltrades.TradeScreenTheme.HEADER_HEIGHT;

/**
 * Разметка «Моих бочек» в общем стиле торговых окон (как меню поиска предметов): панель по центру, шапка с
 * кнопкой «Назад» слева и «Обновить» справа, ряд вкладок, прокручиваемое содержимое и необязательный ряд
 * действий снизу. Чистая арифметика, проверяется тестом.
 */
record ShopLayout(Rect panel, Rect close, Rect refresh, List<Rect> tabs, Rect content, Rect footer, int bodyTop) {
    static final int INSET = 8;
    static final int GAP = 4;
    static final int SCROLLBAR = 5;
    static final int TAB_COUNT = 3;
    private static final int MAX_WIDTH = 600;
    private static final int MAX_HEIGHT = 440;
    private static final int NARROW = 280;

    /**
     * @param refreshWidth желаемая ширина кнопки «Обновить»
     * @param footer       нужен ли ряд действий снизу
     */
    static ShopLayout fit(int width, int height, int refreshWidth, boolean footer) {
        int marginX = Math.clamp((width - 180) / 2, 0, 12);
        int marginY = Math.clamp((height - 120) / 2, 0, 12);
        int w = Math.max(0, Math.min(MAX_WIDTH, width - 2 * marginX));
        int h = Math.max(0, Math.min(MAX_HEIGHT, height - 2 * marginY));
        Rect panel = new Rect((width - w) / 2, (height - h) / 2, w, h);
        int header = h < 160 ? 29 : HEADER_HEIGHT;
        int bodyTop = panel.y() + header;
        Rect close = new Rect(panel.x() + 12, panel.y() + (header - CONTROL_HEIGHT) / 2, CONTROL_HEIGHT, CONTROL_HEIGHT);
        int refreshW = Math.max(CONTROL_HEIGHT, Math.min(refreshWidth, (w - 24) / 3));
        Rect refresh = new Rect(panel.right() - 12 - refreshW, close.y(), refreshW, CONTROL_HEIGHT);

        int x = panel.x() + INSET;
        int innerWidth = Math.max(0, w - 2 * INSET);
        int tabY = bodyTop + INSET;
        int tabWidth = Math.max(0, (innerWidth - (TAB_COUNT - 1) * GAP) / TAB_COUNT);
        List<Rect> tabs = new ArrayList<>(TAB_COUNT);
        for (int i = 0; i < TAB_COUNT; i++) {
            int left = x + i * (tabWidth + GAP);
            int right = i == TAB_COUNT - 1 ? x + innerWidth : left + tabWidth;
            tabs.add(new Rect(left, tabY, right - left, CONTROL_HEIGHT));
        }
        int bottom = panel.bottom() - 1 - INSET;
        int contentTop = tabY + CONTROL_HEIGHT + INSET;
        Rect footerRect = footer
                ? new Rect(x, Math.max(contentTop, bottom - CONTROL_HEIGHT), innerWidth, CONTROL_HEIGHT)
                : new Rect(x, bottom, innerWidth, 0);
        int contentBottom = footer ? footerRect.y() - GAP : bottom;
        Rect content = new Rect(x, contentTop, innerWidth, Math.max(0, contentBottom - contentTop));
        return new ShopLayout(panel, close, refresh, List.copyOf(tabs), content, footerRect, bodyTop);
    }

    /** Заголовок: от кнопки «Назад» до «Обновить». */
    Rect title() {
        int x = close.right() + 8;
        return new Rect(x, close.y(), Math.max(0, refresh.x() - 8 - x), close.height());
    }

    /** Список бочек и подробности: рядом, а в узком окне — друг под другом. */
    List<Rect> barrels() {
        if (content.width() < NARROW) {
            int listHeight = Math.max(0, Math.min(content.height() * 2 / 5, content.height() - INSET));
            return List.of(new Rect(content.x(), content.y(), content.width(), listHeight),
                    new Rect(content.x(), content.y() + listHeight + INSET, content.width(),
                            Math.max(0, content.height() - listHeight - INSET)));
        }
        int listWidth = Math.min(200, content.width() * 2 / 5);
        return List.of(new Rect(content.x(), content.y(), listWidth, content.height()),
                new Rect(content.x() + listWidth + INSET, content.y(), content.width() - listWidth - INSET,
                        content.height()));
    }

    /** Кнопки действий прижаты вправо; если не помещаются, ужимаются поровну. Слева остаётся место под заметку. */
    List<Rect> footerButtons(int... widths) {
        int total = (widths.length - 1) * GAP;
        for (int width : widths) {
            total += width;
        }
        double scale = total <= footer.width() || total == 0 ? 1
                : Math.max(0, footer.width() - (widths.length - 1) * GAP) / (double) (total - (widths.length - 1) * GAP);
        List<Rect> rects = new ArrayList<>(widths.length);
        int right = footer.right();
        for (int i = widths.length - 1; i >= 0; i--) {
            int width = (int) Math.floor(widths[i] * scale);
            rects.addFirst(new Rect(right - width, footer.y(), width, footer.height()));
            right -= width + GAP;
        }
        return rects;
    }

    /** Окно прокрутки без полосы справа. */
    static Rect clip(Rect area) {
        return new Rect(area.x(), area.y(), Math.max(0, area.width() - SCROLLBAR - 2), area.height());
    }

    static Rect track(Rect area) {
        return new Rect(area.right() - SCROLLBAR, area.y(), SCROLLBAR, area.height());
    }

    static int maxScroll(int contentHeight, int viewHeight) {
        return Math.max(0, contentHeight - viewHeight);
    }

    /** Ползунок полосы прокрутки — так же, как в меню поиска предметов. */
    static Rect thumb(Rect track, int contentHeight, int scroll) {
        int max = maxScroll(contentHeight, track.height());
        int height = Math.min(track.height(), Math.max(12, track.height() * track.height() / Math.max(1, contentHeight)));
        int offset = Math.clamp(scroll, 0, max);
        int y = max == 0 ? track.y() : track.y() + (track.height() - height) * offset / max;
        return new Rect(track.x() + 1, y, 2, height);
    }

    /** Смещение по позиции мыши при перетаскивании ползунка. */
    static int dragScroll(Rect track, int contentHeight, double mouseY, int grab) {
        Rect thumb = thumb(track, contentHeight, 0);
        int travel = track.height() - thumb.height();
        if (travel <= 0) {
            return 0;
        }
        double fraction = (mouseY - grab - track.y()) / travel;
        return (int) Math.round(Math.clamp(fraction, 0, 1) * maxScroll(contentHeight, track.height()));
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
