package ru.sink_q.ppltrades.shop;

import ru.sink_q.ppltrades.TradeScreenTheme;
import ru.sink_q.ppltrades.shop.ShopLayout.Rect;

import java.util.List;

/**
 * Разметка «Моих бочек»: шапка как в меню поиска, колонка разделов как в настройках, ничего не наезжает друг
 * на друга на малых окнах, а без места под колонку разделы становятся вкладками сверху.
 */
public final class ShopLayoutTest {
    /** Ширина «Статистика» шрифтом Minecraft (самая длинная подпись раздела). */
    private static final int LABEL = 60;
    private static final int LINE = 10;

    public static void main(String[] args) {
        for (int[] size : new int[][]{{1920, 1080}, {960, 540}, {760, 430}, {640, 360}, {480, 270}, {427, 240},
                {320, 240}, {240, 180}, {200, 140}, {900, 130}}) {
            for (int label : new int[]{LABEL, 140}) {
                for (boolean footer : new boolean[]{false, true}) {
                    check(ShopLayout.fit(size[0], size[1], 70, label, footer),
                            size[0] + "x" + size[1] + " label=" + label + " footer=" + footer);
                }
            }
        }
        ShopLayout wide = ShopLayout.fit(1920, 1080, 70, LABEL, true);
        check(wide.panel().width() == 656 && wide.panel().height() == 440, "Panel maximum drifted from settings");
        check(wide.bodyTop() - wide.panel().y() == TradeScreenTheme.HEADER_HEIGHT, "Header height differs from picker");
        check(wide.close().x() == wide.panel().x() + 12 && wide.close().width() == TradeScreenTheme.CONTROL_HEIGHT,
                "Back button must sit where the item search menu has Close");

        // Колонка разделов — те же размеры, что и в окне настроек.
        check(wide.sidebar(), "Wide window must use the sidebar");
        int buttonWidth = TradeScreenTheme.sidebarButtonWidth(LABEL, wide.panel().width());
        for (int i = 0; i < ShopLayout.TAB_COUNT; i++) {
            Rect tab = wide.tabs().get(i);
            check(tab.x() == wide.panel().x() + 1 + TradeScreenTheme.SIDEBAR_INSET && tab.width() == buttonWidth
                            && tab.height() == TradeScreenTheme.CONTROL_HEIGHT
                            && tab.y() == wide.bodyTop() + TradeScreenTheme.SIDEBAR_TOP + i * TradeScreenTheme.SIDEBAR_STEP,
                    "Sidebar buttons must match the settings sidebar metrics");
        }
        check(wide.divider() == TradeScreenTheme.sidebarDivider(wide.panel().x(), buttonWidth)
                && wide.content().x() > wide.divider() && wide.content().y() == wide.tabs().getFirst().y(),
                "Content must start right of the divider, level with the first section");
        check(wide.content().width() >= ShopLayout.MIN_SIDEBAR_CONTENT && wide.content().width() >= 360,
                "Wide content must keep four statistics cards per row");
        check(ShopLayout.fit(480, 270, 70, LABEL, false).sidebar(), "GUI scale 4 on 1080p must still use the sidebar");

        // Узкие окна: вкладки сверху во всю ширину.
        ShopLayout narrow = ShopLayout.fit(320, 240, 70, LABEL, false);
        check(!narrow.sidebar() && narrow.divider() < 0, "Narrow window must fall back to tabs");
        check(narrow.tabs().getFirst().y() == narrow.tabs().getLast().y()
                && narrow.content().y() >= narrow.tabs().getFirst().bottom(), "Fallback tabs must be a row above content");
        check(!ShopLayout.fit(900, 130, 70, LABEL, false).sidebar(), "Short window must fall back to tabs");

        List<Rect> sideBySide = wide.barrels();
        check(sideBySide.get(0).y() == sideBySide.get(1).y()
                && sideBySide.get(0).right() < sideBySide.get(1).x(), "Wide barrels section must be side by side");
        List<Rect> stacked = ShopLayout.fit(240, 300, 70, LABEL, true).barrels();
        check(stacked.get(0).x() == stacked.get(1).x() && stacked.get(0).bottom() < stacked.get(1).y(),
                "Narrow barrels section must stack list over details");

        List<Rect> buttons = wide.footerButtons(80, 120);
        check(buttons.get(1).right() == wide.footer().right() && buttons.get(0).width() == 80
                && buttons.get(0).right() + ShopLayout.GAP == buttons.get(1).x(), "Footer buttons must hug the right edge");
        check(wide.footer().x() == wide.content().x(), "Footer must stay in the content column");
        ShopLayout tiny = ShopLayout.fit(200, 140, 70, LABEL, true);
        List<Rect> squeezed = tiny.footerButtons(300, 300);
        check(squeezed.getFirst().x() >= tiny.footer().x() && squeezed.getLast().right() <= tiny.footer().right(),
                "Footer buttons must shrink to fit");

        // Пустое состояние по центру.
        Rect content = wide.content();
        int top = ShopLayout.emptyTop(content, 1, 1, LINE);
        int block = ShopLayout.emptyHeight(1, 1, LINE);
        check(top >= content.y() && top + block <= content.bottom()
                && Math.abs((top - content.y()) - (content.bottom() - top - block)) <= 1, "Empty state must be centred");
        Rect cramped = new Rect(0, 50, 100, 15);
        check(ShopLayout.emptyTop(cramped, 2, 3, LINE) == 50, "Oversized empty state must stick to the top");
        check(ShopLayout.emptyHeight(1, 0, LINE) == LINE, "Title-only message must not add the hint gap");

        Rect track = new Rect(100, 50, 5, 100);
        check(ShopLayout.maxScroll(80, 100) == 0 && ShopLayout.thumb(track, 80, 30).y() == 50,
                "Short content must not scroll");
        Rect topThumb = ShopLayout.thumb(track, 400, 0);
        Rect bottomThumb = ShopLayout.thumb(track, 400, 300);
        check(topThumb.y() == 50 && bottomThumb.bottom() == 150 && topThumb.height() == 25, "Thumb must span the track");
        check(ShopLayout.dragScroll(track, 400, 50, 0) == 0 && ShopLayout.dragScroll(track, 400, 1000, 0) == 300,
                "Dragging must clamp to the scroll range");
        System.out.println("ShopLayoutTest: OK");
    }

    private static void check(ShopLayout layout, String name) {
        Rect panel = layout.panel();
        check(panel.x() >= 0 && panel.y() >= 0, name + ": panel off screen");
        check(within(panel, layout.close()) && within(panel, layout.refresh()), name + ": header button clipped");
        check(layout.close().right() <= layout.refresh().x(), name + ": Back overlaps Refresh");
        check(layout.close().bottom() <= layout.bodyTop() && layout.refresh().bottom() <= layout.bodyTop(),
                name + ": header buttons leave the header");
        Rect title = layout.title();
        check(title.x() >= layout.close().right() && title.right() <= layout.refresh().x(), name + ": title overlap");
        Rect content = layout.content();
        Rect previous = null;
        for (int i = 0; i < layout.tabs().size(); i++) {
            Rect tab = layout.tabs().get(i);
            check(within(panel, tab) && tab.y() >= layout.bodyTop(), name + ": tab clipped");
            if (layout.sidebar()) {
                check(previous == null || previous.bottom() <= tab.y(), name + ": sidebar buttons overlap");
                check(tab.right() <= layout.divider() && layout.divider() < content.x()
                        && tab.bottom() <= panel.bottom() - 1, name + ": sidebar overlaps content");
            } else {
                check(previous == null || previous.right() <= tab.x(), name + ": tabs overlap");
                check(content.y() >= tab.bottom(), name + ": content under tabs");
            }
            // Каждый раздел попадается под курсор ровно в своей кнопке.
            if (tab.width() > 0) {
                check(layout.tabAt(tab.x() + tab.width() / 2.0, tab.y() + tab.height() / 2.0) == i,
                        name + ": section " + i + " not hit-testable");
                check(layout.tabAt(content.x() + content.width() / 2.0, content.y() + content.height() / 2.0) < 0,
                        name + ": content hits a section");
            }
            previous = tab;
        }
        check(content.bottom() <= panel.bottom() && content.right() <= panel.right(), name + ": content leaves panel");
        if (layout.sidebar()) {
            check(content.width() >= ShopLayout.MIN_SIDEBAR_CONTENT, name + ": sidebar squeezes the content");
        }
        if (layout.footer().height() > 0) {
            check(content.bottom() <= layout.footer().y() && within(panel, layout.footer()),
                    name + ": footer overlaps content or is clipped");
            check(!layout.sidebar() || layout.footer().x() > layout.divider(), name + ": footer under the sidebar");
        }
        for (Rect part : layout.barrels()) {
            check(part.x() >= content.x() && part.right() <= content.right()
                    && part.y() >= content.y() && part.bottom() <= content.bottom(), name + ": barrels part leaves content");
        }
        // Заголовок и одна строка подсказки помещаются в содержимое, если оно хоть сколько-нибудь высокое.
        int top = ShopLayout.emptyTop(content, 1, 1, LINE);
        check(top >= content.y(), name + ": empty state above content");
        if (content.height() >= ShopLayout.emptyHeight(1, 1, LINE)) {
            check(top + ShopLayout.emptyHeight(1, 1, LINE) <= content.bottom(), name + ": empty state overflows");
        }
    }

    private static boolean within(Rect outer, Rect inner) {
        return inner.x() >= outer.x() && inner.y() >= outer.y()
                && inner.right() <= outer.right() && inner.bottom() <= outer.bottom();
    }

    private static void check(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
