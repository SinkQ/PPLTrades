package ru.sink_q.ppltrades;

import java.util.ArrayList;
import java.util.List;

import static ru.sink_q.ppltrades.TradeScreenTheme.CONTROL_HEIGHT;
import static ru.sink_q.ppltrades.TradeScreenTheme.HEADER_HEIGHT;

record ItemInfoLayout(Rect panel, Rect close, Rect identity, Rect search, Rect site, Rect prices,
                      Rect work, List<Rect> tabs, boolean compact, int divider, int bodyTop) {
    static final int GAP = 4;
    static final int INSET = 8;
    static final int CONTROL = 18;
    private static final int SCROLLBAR = 5;

    enum Section {
        LOTS, COMMENTS, SELL
    }

    record Metrics(int line, int identity, int search, int site, int priceColumns, int lotColumns, int[] tabs) {
    }

    static ItemInfoLayout fit(int width, int height, Metrics metrics) {
        int mx = Math.clamp((width - 180) / 2, 0, 12);
        int my = Math.clamp((height - 120) / 2, 0, 12);
        int leftWidth = Math.clamp(metrics.priceColumns() + 2 * INSET + SCROLLBAR, 220, 230);
        int minWide = leftWidth + Math.max(264, metrics.lotColumns() + 2 * INSET + SCROLLBAR);
        int w = Math.min(Math.clamp(minWide, 560, 600), width - 2 * mx);
        int h = Math.min(286, height - 2 * my);
        // The lots table already wraps into two lines. Keep prices beside it
        // until the two panes genuinely cannot fit, then stack them vertically.
        boolean compact = w < 420;
        if (!compact) leftWidth = Math.min(leftWidth, w * 46 / 100);
        boolean shortWindow = h < 160;
        int verticalInset = shortWindow ? 4 : INSET;
        Rect panel = new Rect((width - w) / 2, (height - h) / 2, w, h);
        int header = Math.max(shortWindow ? 26 : HEADER_HEIGHT, 2 * metrics.line() + (shortWindow ? 8 : 12));
        Rect close = new Rect(panel.x() + 12, panel.y() + (header - CONTROL_HEIGHT) / 2,
                CONTROL_HEIGHT, CONTROL_HEIGHT);
        int nameX = close.right() + 28;
        int rights = panel.right() - INSET;
        int actionWidth = metrics.search() + GAP + metrics.site();
        int identityWidth = rights - nameX;
        boolean wrap = identityWidth - actionWidth - INSET < Math.min(metrics.identity(), Math.max(88, w / 3));
        int actionHeight = shortWindow ? CONTROL : CONTROL_HEIGHT;
        int actionY = wrap ? panel.y() + header : panel.y() + (header - actionHeight) / 2;
        Rect actionRow = new Rect(Math.max(panel.x() + INSET, rights - actionWidth), actionY,
                Math.min(actionWidth, Math.max(1, w - 2 * INSET)), actionHeight);
        List<Rect> actions = row(actionRow, GAP, metrics.search(), metrics.site());
        Rect identity = new Rect(nameX, panel.y() + (header - 2 * metrics.line() - 2) / 2,
                Math.max(0, wrap ? identityWidth : actions.getFirst().x() - INSET - nameX), 2 * metrics.line() + 2);
        int bodyTop = panel.y() + header + (wrap ? actionHeight + (shortWindow ? 3 : 6) : 0);
        int divider = compact ? panel.x() : panel.x() + leftWidth;
        int workLeft = compact ? panel.x() + INSET : divider + INSET;
        int pricesTop = bodyTop + verticalInset;
        int bottom = panel.bottom() - verticalInset;
        int room = bottom - pricesTop - actionHeight - verticalInset;
        int tabY = compact ? pricesTop + Math.min(92, Math.max(0, room * 2 / 5)) + GAP : pricesTop;
        Rect tabRow = new Rect(workLeft, tabY, rights - workLeft, actionHeight);
        List<Rect> tabs = segments(tabRow, metrics.tabs());
        int workTop = tabRow.bottom() + verticalInset;
        Rect work = Rect.edges(workLeft, workTop, rights, bottom);
        Rect prices = compact ? Rect.edges(workLeft, pricesTop, rights, tabY - GAP)
                : Rect.edges(panel.x() + INSET, pricesTop, divider - INSET, bottom);
        return new ItemInfoLayout(panel, close, identity, actions.getFirst(), actions.getLast(), prices, work,
                tabs, compact, divider, bodyTop);
    }

    List<Section> sections() {
        return List.of(Section.LOTS, Section.COMMENTS, Section.SELL);
    }

    static List<Rect> row(Rect bounds, int gap, int... desired) {
        int available = Math.max(0, bounds.width() - (desired.length - 1) * gap);
        int total = 0;
        for (int width : desired) {
            total += width;
        }
        List<Rect> result = new ArrayList<>(desired.length);
        int previous = 0;
        int weight = 0;
        for (int i = 0; i < desired.length; i++) {
            weight += desired[i];
            int next = total > available ? weight * available / total
                    : weight + (i + 1) * (available - total) / desired.length;
            result.add(new Rect(bounds.x() + previous + i * gap, bounds.y(), next - previous, bounds.height()));
            previous = next;
        }
        return List.copyOf(result);
    }

    /**
     * Adjacent segments of one tab track: equal widths when every label fits that way, otherwise proportional to the
     * desired widths. Segments touch (no gap); the track draws the dividers.
     */
    static List<Rect> segments(Rect bounds, int... desired) {
        int widest = java.util.Arrays.stream(desired).max().orElse(0);
        if (widest * desired.length <= bounds.width()) {
            int[] equal = new int[desired.length];
            java.util.Arrays.fill(equal, widest);
            return row(bounds, 0, equal);
        }
        return row(bounds, 0, desired);
    }

    static Rect scrollContent(Rect pane) {
        return Rect.edges(pane.x(), pane.y(), pane.right() - SCROLLBAR, pane.bottom());
    }

    record Scroll(Rect clip, int contentHeight, int offset) {
        Scroll {
            offset = Math.clamp(offset, 0, Math.max(0, contentHeight - clip.height()));
        }

        int limit() {
            return Math.max(0, contentHeight - clip.height());
        }

        int y(int contentY) {
            return clip.y() + contentY - offset;
        }

        Rect place(Rect local) {
            return new Rect(clip.x() + local.x(), y(local.y()), local.width(), local.height());
        }

        boolean accepts(Rect control, boolean activeSection) {
            return activeSection && clip.contains(control);
        }

        int rowAt(double x, double y, int rowHeight, int count) {
            if (!clip.contains(x, y)) {
                return -1;
            }
            int index = (int) (y - clip.y() + offset) / rowHeight;
            return index < count ? index : -1;
        }

        Rect track() {
            return new Rect(clip.right(), clip.y(), SCROLLBAR, clip.height());
        }

        int offsetAt(double mouseY, double grabY) {
            int travel = clip.height() - thumb().height();
            if (travel <= 0) return offset;
            double fraction = Math.clamp((mouseY - clip.y() - grabY) / travel, 0.0, 1.0);
            return (int) Math.round(fraction * limit());
        }

        Rect thumb() {
            if (limit() == 0 || clip.height() == 0) {
                return new Rect(clip.right() + 2, clip.y(), 0, 0);
            }
            int h = Math.clamp(clip.height() * clip.height() / contentHeight, Math.min(9, clip.height()), clip.height());
            return new Rect(clip.right() + 2, clip.y() + (int) ((long) (clip.height() - h) * offset / limit()), 2, h);
        }
    }

    record CommentLayout(Rect feed, Rect status, Rect input, Rect send, Rect refresh, Rect older, Rect confirm) {
        static CommentLayout fit(Rect pane, int line, int sendWidth, int refreshWidth, int olderWidth, int confirmWidth) {
            int bottom = pane.bottom();
            int composerY = Math.max(pane.y(), bottom - CONTROL);
            int sendSize = Math.min(sendWidth, pane.width() / 2);
            Rect input = Rect.edges(pane.x(), composerY, pane.right() - sendSize - GAP, bottom);
            Rect send = Rect.edges(pane.right() - sendSize, composerY, pane.right(), bottom);
            int statusHeight = pane.height() >= CONTROL + line * 3 + GAP * 3 ? line : 0;
            int spaceAboveComposer = pane.height() - CONTROL - (statusHeight > 0 ? statusHeight + GAP : 0);
            int feedGap = spaceAboveComposer >= CONTROL + line + 2 * GAP ? GAP : 1;
            int toolHeight = Math.clamp(spaceAboveComposer - line - 2 * feedGap, 0, CONTROL);
            if (toolHeight < line + 2) {
                toolHeight = 0;
            }
            Rect toolbar = new Rect(pane.x(), pane.y(), Math.min(pane.width(), refreshWidth + olderWidth + GAP), toolHeight);
            List<Rect> tools = row(toolbar, GAP, refreshWidth, olderWidth);
            int statusY = composerY - statusHeight - (statusHeight > 0 ? GAP : 0);
            int feedTop = toolbar.bottom() + (toolHeight > 0 ? feedGap : 0);
            Rect feed = Rect.edges(pane.x(), feedTop, pane.right(), statusY - feedGap);
            Rect status = new Rect(pane.x(), statusY, pane.width(), statusHeight);
            Rect confirm = new Rect(pane.x(), composerY, Math.min(confirmWidth, pane.width()), pane.height() - (composerY - pane.y()));
            return new CommentLayout(feed, status, input, send, tools.getFirst(), tools.getLast(), confirm);
        }
    }

    record LotTable(Scroll scroll, Rect headings, List<Rect> columns, int rowHeight, boolean stacked, boolean title) {
        static LotTable fit(Rect pane, int line, int minimum, int[] widths, int count, int offset) {
            Rect inner = scrollContent(pane);
            boolean stacked = inner.width() < minimum;
            int height = (stacked ? 2 : 1) * (line + 2) + 6;
            boolean title = count == 0 || inner.height() >= height + line * 2 + 8;
            int headerY = title ? inner.y() + line + 7 : inner.y();
            Rect heading = new Rect(inner.x(), headerY, inner.width(), count == 0 ? 0 : height);
            Rect body = Rect.edges(inner.x(), heading.bottom() + 1, inner.right(), inner.bottom());
            List<Rect> cells;
            if (!stacked) {
                cells = row(heading, GAP, widths);
            } else {
                List<Rect> first = row(heading, GAP, widths[0], widths[1], widths[2], widths[5]);
                List<Rect> second = row(heading, GAP, widths[3], widths[4] * 2);
                cells = List.of(first.get(0), first.get(1), first.get(2), second.get(0), second.get(1), first.get(3));
            }
            return new LotTable(new Scroll(body, count * height, offset), heading, cells, height, stacked, title);
        }
    }

    static Rect tooltip(Rect panel, int mouseX, int mouseY, int width, int height) {
        int w = Math.min(width, panel.width() - 4);
        int h = Math.min(height, panel.height() - 4);
        int y = mouseY - h - 4 < panel.y() + 2 ? mouseY + 6 : mouseY - h - 4;
        return new Rect(Math.clamp(mouseX + 8, panel.x() + 2, panel.right() - w - 2),
                Math.clamp(y, panel.y() + 2, panel.bottom() - h - 2), w, h);
    }

    record Rect(int x, int y, int width, int height) {
        static Rect edges(int x, int y, int right, int bottom) {
            return new Rect(x, y, Math.max(0, right - x), Math.max(0, bottom - y));
        }

        int right() {
            return x + width;
        }

        int bottom() {
            return y + height;
        }

        boolean contains(double px, double py) {
            return px >= x && px < right() && py >= y && py < bottom();
        }

        boolean contains(Rect other) {
            return other.width() > 0 && other.height() > 0 && x <= other.x() && y <= other.y()
                    && right() >= other.right() && bottom() >= other.bottom();
        }
    }
}
