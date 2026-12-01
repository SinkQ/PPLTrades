package ru.sink_q.ppltrades.shop;

import ru.sink_q.ppltrades.TradeScreenTheme;
import ru.sink_q.ppltrades.shop.ShopLayout.Rect;

import java.util.List;

/** Разметка «Моих бочек»: шапка как в меню поиска, ничего не наезжает друг на друга на малых окнах. */
public final class ShopLayoutTest {
    public static void main(String[] args) {
        for (int[] size : new int[][]{{1920, 1080}, {760, 430}, {427, 240}, {320, 240}, {240, 180}, {200, 140}}) {
            for (boolean footer : new boolean[]{false, true}) {
                check(ShopLayout.fit(size[0], size[1], 70, footer), size[0] + "x" + size[1] + " footer=" + footer);
            }
        }
        ShopLayout wide = ShopLayout.fit(1920, 1080, 70, true);
        check(wide.panel().width() == 600 && wide.panel().height() == 440, "Panel maximum drifted");
        check(wide.bodyTop() - wide.panel().y() == TradeScreenTheme.HEADER_HEIGHT, "Header height differs from picker");
        check(wide.close().x() == wide.panel().x() + 12 && wide.close().width() == TradeScreenTheme.CONTROL_HEIGHT,
                "Back button must sit where the item search menu has Close");
        List<Rect> sideBySide = wide.barrels();
        check(sideBySide.get(0).y() == sideBySide.get(1).y()
                && sideBySide.get(0).right() < sideBySide.get(1).x(), "Wide barrels tab must be side by side");
        List<Rect> stacked = ShopLayout.fit(240, 300, 70, true).barrels();
        check(stacked.get(0).x() == stacked.get(1).x() && stacked.get(0).bottom() < stacked.get(1).y(),
                "Narrow barrels tab must stack list over details");

        List<Rect> buttons = wide.footerButtons(80, 120);
        check(buttons.get(1).right() == wide.footer().right() && buttons.get(0).width() == 80
                && buttons.get(0).right() + ShopLayout.GAP == buttons.get(1).x(), "Footer buttons must hug the right edge");
        ShopLayout tiny = ShopLayout.fit(200, 140, 70, true);
        List<Rect> squeezed = tiny.footerButtons(300, 300);
        check(squeezed.getFirst().x() >= tiny.footer().x() && squeezed.getLast().right() <= tiny.footer().right(),
                "Footer buttons must shrink to fit");

        Rect track = new Rect(100, 50, 5, 100);
        check(ShopLayout.maxScroll(80, 100) == 0 && ShopLayout.thumb(track, 80, 30).y() == 50,
                "Short content must not scroll");
        Rect top = ShopLayout.thumb(track, 400, 0);
        Rect bottom = ShopLayout.thumb(track, 400, 300);
        check(top.y() == 50 && bottom.bottom() == 150 && top.height() == 25, "Thumb must span the track");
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
        Rect previous = null;
        for (Rect tab : layout.tabs()) {
            check(within(panel, tab) && tab.y() >= layout.bodyTop(), name + ": tab clipped");
            check(previous == null || previous.right() <= tab.x(), name + ": tabs overlap");
            previous = tab;
        }
        Rect content = layout.content();
        check(content.y() >= layout.tabs().getFirst().bottom(), name + ": content under tabs");
        check(content.bottom() <= panel.bottom() && content.right() <= panel.right(), name + ": content leaves panel");
        if (layout.footer().height() > 0) {
            check(content.bottom() <= layout.footer().y() && within(panel, layout.footer()),
                    name + ": footer overlaps content or is clipped");
        }
        for (Rect part : layout.barrels()) {
            check(part.x() >= content.x() && part.right() <= content.right()
                    && part.y() >= content.y() && part.bottom() <= content.bottom(), name + ": barrels part leaves content");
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
