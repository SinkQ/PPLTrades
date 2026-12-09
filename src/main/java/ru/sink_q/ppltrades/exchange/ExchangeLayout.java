package ru.sink_q.ppltrades.exchange;

import java.util.ArrayList;
import java.util.List;

/**
 * Terminal geometry in GUI pixels. Content rects are relative to the body origin and move with
 * {@link #screen(Rect, int)}; only the stacked fallback for very small windows ever scrolls.
 *
 * <ul>
 *   <li><b>Terminal</b> (advanced): instrument list + simulation controls on the left, quote strip and
 *       chart (with Depth/Trades tabs) in the middle, the order ticket full height on the right and the
 *       account tabs under the list and chart.</li>
 *   <li><b>Simple</b>: instrument chips across the top, a large quote card and the chart on the left,
 *       a roomy order card and the position card on the right.</li>
 *   <li><b>Stacked</b> fallback: chips, quote, chart, simulation row, ticket, account in one scrolling column.</li>
 * </ul>
 */
public record ExchangeLayout(Rect panel, Header header, Rect body, Rect footer, boolean advanced, boolean stacked,
                             Rect picker, boolean pickerList, int pickerRow, int instruments,
                             Rect sim, Rect quote, Rect chart, Rect ticket, Rect account, int contentHeight) {
    /** Horizontal margin of header controls. */
    static final int MARGIN = 12;
    static final int GAP = 6;
    static final int CONTROL = 20;
    /** Card heading height (title or tabs) above its divider. */
    public static final int CARD_HEAD = 24;
    /** Heading above the instrument rows in the list. */
    public static final int LIST_HEAD = 18;
    /** Instrument list row heights: two lines (ticker/price, name/change) or one compact line. */
    public static final int ROW_TALL = 24, ROW_SHORT = 14;
    public static final int QUOTE_TERMINAL = 30;
    /** Terminal simulation block in the list column: −1/+1/Run, then the set-mark field. */
    static final int SIM_TERMINAL = 44;
    private static final int DEFAULT_REFRESH = 64, DEFAULT_RESET = 58, DEFAULT_MODE = 64;
    /** The title keeps at least this much room before the mode switch drops to a second row. */
    private static final int TITLE_MIN = 96;

    public record Rect(int x, int y, int width, int height) {
        public int right() { return x + width; }
        public int bottom() { return y + height; }
        public boolean contains(double px, double py) {
            return px >= x && px < right() && py >= y && py < bottom();
        }
        public Rect move(int dx, int dy) { return new Rect(x + dx, y + dy, width, height); }
    }

    /**
     * @param title  icon + title/subtitle area of the first row
     * @param modes  two touching segments of the Simple/Advanced switch (a tab track)
     * @param badge  free strip for the simulation pill on the second row, zero width in the one-row header
     * @param bottom y of the header divider line
     */
    public record Header(Rect close, Rect title, Rect refresh, Rect reset, List<Rect> modes, Rect badge,
                         int rowHeight, int bottom) {
    }

    public static ExchangeLayout fit(int width, int height, boolean advanced, int instruments) {
        return fit(width, height, advanced, instruments, DEFAULT_REFRESH, DEFAULT_RESET, DEFAULT_MODE);
    }

    /**
     * @param instruments  number of instruments in the picker
     * @param refreshWidth desired Refresh button width (label + padding)
     * @param resetWidth   desired Reset button width (widest of its labels + padding)
     * @param modeWidth    desired width of one Simple/Advanced segment
     */
    public static ExchangeLayout fit(int width, int height, boolean advanced, int instruments,
                                     int refreshWidth, int resetWidth, int modeWidth) {
        int count = Math.max(1, instruments);
        int inset = width >= 340 && height >= 200 ? 6 : 2;
        int w = Math.max(1, Math.min(1180, width - inset * 2));
        int h = Math.max(1, Math.min(760, height - inset * 2));
        Rect panel = new Rect((width - w) / 2, (height - h) / 2, w, h);
        Header header = header(panel, refreshWidth, resetWidth, modeWidth);
        int footerH = h < 400 ? 16 : 18;
        int bodyTop = Math.min(header.bottom() + 4, panel.bottom());
        int footerTop = Math.max(bodyTop, panel.bottom() - footerH);
        Rect footer = new Rect(panel.x() + 1, footerTop, Math.max(0, w - 2), panel.bottom() - footerTop);
        // Left margin 8; right: 6px scrollbar gutter + 8.
        Rect body = new Rect(panel.x() + 8, bodyTop, Math.max(1, w - 22), Math.max(0, footerTop - 4 - bodyTop));
        int cw = body.width(), bh = body.height();

        if (advanced) {
            int left = Math.clamp(cw * 19 / 100, 116, 160);
            int right = Math.clamp(cw * 28 / 100, 168, 236);
            int center = cw - left - right - 2 * GAP;
            int account = Math.clamp(bh * 32 / 100, 96, 176);
            int top = bh - account - GAP;
            int rows = top - LIST_HEAD - SIM_TERMINAL - 2 * GAP - 4;
            int row = rows >= count * ROW_TALL ? ROW_TALL : ROW_SHORT;
            if (center >= 240 && bh >= TicketForm.needed(true, false) && rows >= count * ROW_SHORT
                    && top >= QUOTE_TERMINAL + 4 + 130) {
                Rect picker = new Rect(0, 0, left, top);
                Rect sim = new Rect(GAP, top - GAP - SIM_TERMINAL, left - 2 * GAP, SIM_TERMINAL);
                Rect quote = new Rect(left + GAP, 0, center, QUOTE_TERMINAL);
                Rect chart = new Rect(left + GAP, QUOTE_TERMINAL + 4, center, top - QUOTE_TERMINAL - 4);
                // A tall window lets the ticket end with the chart and the account span the full width;
                // otherwise the ticket keeps the full height and the account sits under list + chart.
                boolean fullWidthAccount = top >= TicketForm.needed(true, false);
                Rect ticket = new Rect(cw - right, 0, right, fullWidthAccount ? top : bh);
                Rect acc = new Rect(0, top + GAP, fullWidthAccount ? cw : left + GAP + center, account);
                return new ExchangeLayout(panel, header, body, footer, true, false, picker, true, row, count,
                        sim, quote, chart, ticket, acc, bh);
            }
        } else {
            boolean roomy = bh >= 380;
            int chips = roomy ? 24 : 22;
            int top = chips + GAP;
            int rest = bh - top;
            int right = Math.clamp(cw * 34 / 100, 210, 300);
            int leftW = cw - right - GAP;
            int ticketH = Math.clamp(rest * 62 / 100, TicketForm.needed(false, false), 250);
            int accountH = rest - ticketH - GAP;
            int quoteH = roomy ? 60 : 48;
            if (leftW >= 220 && accountH >= 80 && rest - quoteH - GAP >= 146) {
                Rect picker = new Rect(0, 0, cw, chips);
                Rect quote = new Rect(0, top, leftW, quoteH);
                Rect sim = new Rect(quote.right() - 8 - 128, top + (quoteH - CONTROL) / 2, 128, CONTROL);
                Rect chart = new Rect(0, quote.bottom() + GAP, leftW, rest - quoteH - GAP);
                Rect ticket = new Rect(cw - right, top, right, ticketH);
                Rect acc = new Rect(cw - right, ticket.bottom() + GAP, right, accountH);
                return new ExchangeLayout(panel, header, body, footer, false, false, picker, false, 0, count,
                        sim, quote, chart, ticket, acc, bh);
            }
        }
        return stacked(panel, header, body, footer, advanced, count);
    }

    /** Fallback for very small windows: everything in one column; the body scrolls. */
    private static ExchangeLayout stacked(Rect panel, Header header, Rect body, Rect footer, boolean advanced, int count) {
        int cw = body.width();
        Rect picker = new Rect(0, 0, cw, 22);
        int quoteH = advanced ? QUOTE_TERMINAL : 48;
        Rect quote = new Rect(0, picker.bottom() + GAP, cw, quoteH);
        Rect chart = new Rect(0, quote.bottom() + GAP, cw, Math.clamp(body.height() * 60 / 100, 146, 260));
        boolean wrap = advanced && cw < 270;
        Rect sim = new Rect(0, chart.bottom() + GAP, cw, wrap ? 2 * CONTROL + 4 : CONTROL);
        Rect ticket = new Rect(0, sim.bottom() + GAP + 4, cw, TicketForm.needed(advanced, false));
        Rect account = new Rect(0, ticket.bottom() + GAP + 4, cw, advanced ? 128 : 96);
        return new ExchangeLayout(panel, header, body, footer, advanced, true, picker, false, 0, count,
                sim, quote, chart, ticket, account, account.bottom() + 2);
    }

    private static Header header(Rect panel, int refreshWidth, int resetWidth, int modeWidth) {
        int w = panel.width();
        int row = panel.height() < 400 ? 28 : 36;
        int left = panel.x() + MARGIN;
        int right = panel.right() - MARGIN;
        Rect close = new Rect(left, panel.y() + (row - CONTROL) / 2, CONTROL, CONTROL);
        // Refresh/Reset always stay on the first row; on tiny panels they shrink, the title keeps 40px.
        int refreshW = Math.max(CONTROL, refreshWidth);
        int resetW = Math.max(CONTROL, resetWidth);
        int buttons = Math.max(2 * CONTROL, w - 2 * MARGIN - CONTROL - 8 - 40 - 8 - 6);
        if (refreshW + resetW > buttons) {
            refreshW = Math.max(CONTROL, buttons / 2);
            resetW = Math.max(CONTROL, buttons - refreshW);
        }
        Rect reset = new Rect(right - resetW, close.y(), resetW, CONTROL);
        Rect refresh = new Rect(reset.x() - 6 - refreshW, close.y(), refreshW, CONTROL);
        int modesW = 2 * Math.max(CONTROL, modeWidth);
        int titleX = close.right() + 8;
        boolean oneRow = refresh.x() - 8 - modesW - 8 - titleX >= TITLE_MIN;
        List<Rect> modes;
        Rect title;
        Rect badge;
        int bottom;
        if (oneRow) {
            int mx = refresh.x() - 8 - modesW;
            modes = segments(mx, close.y(), modesW, 2);
            title = new Rect(titleX, panel.y() + (row - 20) / 2, Math.max(0, mx - 8 - titleX), 20);
            badge = new Rect(0, 0, 0, 0);
            bottom = panel.y() + row;
        } else {
            title = new Rect(titleX, panel.y() + (row - 20) / 2, Math.max(0, refresh.x() - 8 - titleX), 20);
            int y2 = panel.y() + row;
            int mw = Math.min(modesW, Math.max(2, right - left));
            modes = segments(left, y2, mw, 2);
            int bx = left + mw + 8;
            badge = new Rect(bx, y2 + 4, Math.max(0, right - bx), 12);
            bottom = y2 + CONTROL + 6;
        }
        bottom = Math.min(bottom, panel.bottom());
        return new Header(close, title, refresh, reset, modes, badge, row, bottom);
    }

    /** {@code count} touching segments filling {@code width}; the last one absorbs the remainder. */
    static List<Rect> segments(int x, int y, int width, int count) {
        return segments(x, y, width, count, CONTROL);
    }

    static List<Rect> segments(int x, int y, int width, int count, int height) {
        List<Rect> result = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int a = x + i * width / count;
            int b = x + (i + 1) * width / count;
            result.add(new Rect(a, y, b - a, height));
        }
        return List.copyOf(result);
    }

    public boolean stackedHeader() { return header.badge().height() > 0; }

    /** Picker entries in content coordinates: list rows (terminal) or touching chips. */
    public List<Rect> instrumentRows() {
        if (!pickerList) {
            return segments(picker.x(), picker.y(), picker.width(), instruments, picker.height());
        }
        List<Rect> rows = new ArrayList<>(instruments);
        for (int i = 0; i < instruments; i++) {
            rows.add(new Rect(picker.x() + 3, picker.y() + LIST_HEAD + 2 + i * pickerRow, picker.width() - 6, pickerRow));
        }
        return List.copyOf(rows);
    }

    /** Index of the instrument under a screen point, or -1 (also for rows clipped by the viewport). */
    public int instrumentAt(double x, double y, int scroll) {
        List<Rect> rows = instrumentRows();
        for (int i = 0; i < rows.size(); i++) {
            Rect r = screen(rows.get(i), scroll);
            if (r.contains(x, y) && fullyVisible(r)) return i;
        }
        return -1;
    }

    /** Market tabs (Chart/Depth/Trades) exist in the terminal only. */
    public boolean marketTabs() { return advanced; }
    /** Range control drops to a second toolbar row when the tabs and it don't share one. */
    public boolean splitChartToolbar() { return advanced && chart.width() < 300; }
    public int chartHeaderHeight() { return splitChartToolbar() ? 46 : CARD_HEAD; }

    /** The plot/volume/axis reserve does not change with the selected candle. */
    public Rect plot() {
        int top = chart.y() + chartHeaderHeight() + 15;
        return new Rect(chart.x() + 8, top, Math.max(1, chart.width() - 64), Math.max(30, chart.bottom() - top - 36));
    }

    public TicketForm form() { return TicketForm.fit(ticket, advanced); }

    /**
     * Ticket controls in one column: muted labels on the left of quantity/leverage/price, segmented
     * order type and leverage, estimates and the submit button anchored to the bottom of the card.
     * Simple mode uses larger buttons and gaps when the card has room ({@link #big()}).
     */
    public record TicketForm(Rect longSide, Rect shortSide, Rect market, Rect limit, Rect quantity,
                             List<Rect> leverage, Rect price, Rect stop, Rect target, Rect submit,
                             Rect estimate, int labelWidth, boolean big) {
        private static final Rect NONE = new Rect(0, 0, 0, 0);

        /** Minimum card height for the mode. */
        public static int needed(boolean advanced, boolean big) {
            if (advanced) return CARD_HEAD + 2 + 6 * 24 + 40 + CONTROL + 8;
            return big ? CARD_HEAD + 2 + 30 + 10 + 20 + 10 + 22 + 10 + 26 + 4 + 32 + 8
                    : CARD_HEAD + 2 + 26 + 6 + 20 + 6 + 22 + 6 + 26 + 4 + 28 + 8;
        }

        static TicketForm fit(Rect t, boolean advanced) {
            int x = t.x() + 8, inner = Math.max(1, t.width() - 16);
            int y = t.y() + CARD_HEAD + 2;
            int labelW = Math.clamp(inner * 36 / 100, 36, 72);
            int fx = x + labelW, fw = Math.max(1, inner - labelW);
            int half = (inner - 4) / 2;
            if (advanced) {
                Rect longSide = new Rect(x, y, half, CONTROL);
                Rect shortSide = new Rect(x + half + 4, y, inner - half - 4, CONTROL);
                y += 24;
                List<Rect> modes = segments(x, y, inner, 2);
                y += 24;
                Rect quantity = new Rect(fx, y, fw, CONTROL);
                y += 24;
                List<Rect> leverage = segments(fx, y, fw, 4);
                y += 24;
                Rect price = new Rect(fx, y, fw, CONTROL);
                y += 24;
                Rect stop = new Rect(x, y, half, CONTROL);
                Rect target = new Rect(x + half + 4, y, inner - half - 4, CONTROL);
                y += 24;
                int submitY = Math.max(y + 40, t.bottom() - 8 - CONTROL);
                Rect submit = new Rect(x, submitY, inner, CONTROL);
                Rect estimate = new Rect(x, submitY - 40, inner, 36);
                return new TicketForm(longSide, shortSide, modes.get(0), modes.get(1), quantity, leverage,
                        price, stop, target, submit, estimate, labelW, false);
            }
            boolean big = t.height() >= needed(false, true);
            int gap = big ? 10 : 6, sideH = big ? 30 : 26, submitH = big ? 32 : 28;
            Rect longSide = new Rect(x, y, half, sideH);
            Rect shortSide = new Rect(x + half + 4, y, inner - half - 4, sideH);
            y += sideH + gap;
            Rect quantity = new Rect(fx, y, fw, CONTROL);
            y += CONTROL + gap;
            List<Rect> leverage = segments(fx, y, fw, 4, 22);
            y += 22 + gap;
            int submitY = Math.max(y + 30, t.bottom() - 8 - submitH);
            Rect submit = new Rect(x, submitY, inner, submitH);
            Rect estimate = new Rect(x, y, inner, Math.max(24, submitY - 4 - y));
            return new TicketForm(longSide, shortSide, NONE, NONE, quantity, leverage, NONE, NONE, NONE,
                    submit, estimate, labelW, big);
        }
    }

    public int maxScroll() { return Math.max(0, contentHeight - body.height()); }
    public Rect screen(Rect content, int scroll) {
        return content.move(body.x(), body.y() - Math.clamp(scroll, 0, maxScroll()));
    }
    /** Widgets are hidden rather than clickable through a clipped edge of the viewport. */
    public boolean fullyVisible(Rect bounds) {
        return bounds.width() > 0 && bounds.height() > 0 && bounds.x() >= body.x() && bounds.right() <= body.right()
                && bounds.y() >= body.y() && bounds.bottom() <= body.bottom();
    }
}
