package ru.sink_q.ppltrades.shop;

import java.util.ArrayList;
import java.util.List;

import static ru.sink_q.ppltrades.TradeScreenTheme.CONTROL_HEIGHT;
import static ru.sink_q.ppltrades.TradeScreenTheme.HEADER_HEIGHT;
import static ru.sink_q.ppltrades.TradeScreenTheme.SIDEBAR_INSET;
import static ru.sink_q.ppltrades.TradeScreenTheme.SIDEBAR_STEP;
import static ru.sink_q.ppltrades.TradeScreenTheme.SIDEBAR_TOP;
import static ru.sink_q.ppltrades.TradeScreenTheme.sidebarButtonWidth;
import static ru.sink_q.ppltrades.TradeScreenTheme.sidebarDivider;

/**
 * Разметка «Моих бочек» в общем стиле окна настроек: панель по центру, шапка с кнопкой «Назад» слева и
 * «Обновить» справа, слева колонка разделов (как в настройках), вертикальный разделитель, справа прокручиваемое
 * содержимое и необязательный ряд действий снизу. Если для колонки не хватает места (маленькое окно или крупный
 * масштаб интерфейса), разделы становятся рядом вкладок над содержимым. Чистая арифметика, проверяется тестом.
 *
 * @param divider x вертикального разделителя колонки разделов, или -1 в режиме вкладок
 */
record ShopLayout(Rect panel, Rect close, Rect refresh, List<Rect> tabs, Rect content, Rect footer, int bodyTop,
                  int divider) {
    static final int INSET = 8;
    static final int GAP = 4;
    static final int SCROLLBAR = 5;
    static final int TAB_COUNT = 3;
    /** Отступ содержимого от разделителя и шапки — как у первой кнопки колонки. */
    static final int CONTENT_PAD = SIDEBAR_TOP;
    /** Ширина как у окна настроек. */
    private static final int MAX_WIDTH = 656;
    private static final int MAX_HEIGHT = 440;
    private static final int NARROW = 280;
    /** Уже этого справа от колонки разделов содержимое не ужимаем: переходим на вкладки сверху. */
    static final int MIN_SIDEBAR_CONTENT = 260;

    /**
     * @param refreshWidth  желаемая ширина кнопки «Обновить»
     * @param tabLabelWidth ширина самой длинной подписи раздела
     * @param footer        нужен ли ряд действий снизу
     */
    static ShopLayout fit(int width, int height, int refreshWidth, int tabLabelWidth, boolean footer) {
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
        int bottom = panel.bottom() - 1 - INSET;

        int buttonWidth = sidebarButtonWidth(tabLabelWidth, w);
        int divider = sidebarDivider(panel.x(), buttonWidth);
        int sideContentX = divider + 1 + CONTENT_PAD;
        int sideContentRight = panel.right() - 1 - INSET;
        int sidebarHeight = SIDEBAR_TOP + (TAB_COUNT - 1) * SIDEBAR_STEP + CONTROL_HEIGHT + INSET;
        boolean sidebar = sideContentRight - sideContentX >= MIN_SIDEBAR_CONTENT
                && panel.bottom() - 1 - bodyTop >= sidebarHeight;

        List<Rect> tabs = new ArrayList<>(TAB_COUNT);
        int x;
        int right;
        int contentTop;
        if (sidebar) {
            int tabX = panel.x() + 1 + SIDEBAR_INSET;
            for (int i = 0; i < TAB_COUNT; i++) {
                tabs.add(new Rect(tabX, bodyTop + SIDEBAR_TOP + i * SIDEBAR_STEP, buttonWidth, CONTROL_HEIGHT));
            }
            x = sideContentX;
            right = sideContentRight;
            contentTop = bodyTop + CONTENT_PAD;
        } else {
            divider = -1;
            x = panel.x() + INSET;
            right = panel.right() - INSET;
            int innerWidth = Math.max(0, right - x);
            int tabY = bodyTop + INSET;
            int tabWidth = Math.max(0, (innerWidth - (TAB_COUNT - 1) * GAP) / TAB_COUNT);
            for (int i = 0; i < TAB_COUNT; i++) {
                int left = x + i * (tabWidth + GAP);
                int r = i == TAB_COUNT - 1 ? x + innerWidth : left + tabWidth;
                tabs.add(new Rect(left, tabY, r - left, CONTROL_HEIGHT));
            }
            contentTop = tabY + CONTROL_HEIGHT + INSET;
        }
        int innerWidth = Math.max(0, right - x);
        Rect footerRect = footer
                ? new Rect(x, Math.max(contentTop, bottom - CONTROL_HEIGHT), innerWidth, CONTROL_HEIGHT)
                : new Rect(x, bottom, innerWidth, 0);
        int contentBottom = footer ? footerRect.y() - GAP : bottom;
        Rect content = new Rect(x, contentTop, innerWidth, Math.max(0, contentBottom - contentTop));
        return new ShopLayout(panel, close, refresh, List.copyOf(tabs), content, footerRect, bodyTop, divider);
    }

    /** Разделы показаны колонкой слева (а не вкладками сверху). */
    boolean sidebar() {
        return divider >= 0;
    }

    /** Индекс раздела под курсором или -1. */
    int tabAt(double mx, double my) {
        for (int i = 0; i < tabs.size(); i++) {
            if (tabs.get(i).contains(mx, my)) {
                return i;
            }
        }
        return -1;
    }

    /** Высота блока пустого состояния: строки заголовка, зазор и строки подсказки. */
    static int emptyHeight(int titleLines, int hintLines, int lineHeight) {
        return (titleLines + hintLines) * lineHeight + (hintLines > 0 ? EMPTY_TITLE_GAP : 0);
    }

    /**
     * Пустое состояние (и загрузка/ошибка): заголовок и строки подсказки по центру содержимого.
     *
     * @return верх первой строки; если блок не помещается, прижимается к верху содержимого
     */
    static int emptyTop(Rect content, int titleLines, int hintLines, int lineHeight) {
        return content.y() + Math.max(0, (content.height() - emptyHeight(titleLines, hintLines, lineHeight)) / 2);
    }

    /** Зазор между заголовком пустого состояния и подсказкой. */
    static final int EMPTY_TITLE_GAP = 4;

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
