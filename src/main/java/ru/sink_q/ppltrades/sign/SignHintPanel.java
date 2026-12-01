package ru.sink_q.ppltrades.sign;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.layouts.LayoutElement;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.state.properties.WoodType;
import ru.sink_q.ppltrades.PepeLand;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.mixin.AbstractSignEditScreenAccessor;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.price.PriceStats;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Подсказка на экране редактирования таблички торговой бочки: что за товар, график цены, ползунок
 * «быстрее продать ↔ дороже продать» с тремя рекомендованными точками и замечания по формату.
 * <p>
 * Панель — обычный виджет экрана, но место для себя она ищет каждый кадр: собирает прямоугольники всех
 * остальных кнопок (ванильных, Stendhal и любых других модов) и самой таблички и встаёт в свободную область —
 * снизу по центру, справа или слева. Если места мало, сворачивается до одной-двух строк; если нет совсем — прячется.
 */
final class SignHintPanel extends AbstractWidget {
    private static final int PAD = 5;
    private static final int GAP = 4;
    private static final int LINE = 10;
    private static final int MAX_WIDTH = 300;
    private static final int MIN_FULL_WIDTH = 190;
    private static final int MIN_COMPACT_WIDTH = 120;
    private static final int CHART_H = 30;
    private static final int SLIDER_H = 22;
    private static final long FETCH_DELAY_MS = 350;
    private static final long REFRESH_INTERVAL_MS = 5_000;
    private static final double MIN_CONFIDENCE = 0.55;

    private static final int C_BG = 0xE0101418;
    private static final int C_BORDER = 0xFF3C4650;
    private static final int C_TEXT = 0xFFFFFFFF;
    private static final int C_MUTED = 0xFFA0A8B0;
    private static final int C_ACCENT = 0xFF55DD77;
    private static final int C_OWN = 0xFFFFFFFF;
    private static final int C_ERROR = 0xFFFF6060;
    private static final int C_WARN = 0xFFFFC850;
    private static final int C_INFO = 0xFF80C8FF;
    private static final int C_TRACK = 0xFF505860;

    private enum Mode { FULL, NO_CHART, COMPACT }

    private record Rect(int x, int y, int w, int h) {
        int right() {
            return x + w;
        }

        int bottom() {
            return y + h;
        }
    }

    private record Row(int height, Consumer<int[]> draw) {
    }

    private final AbstractSignEditScreen screen;
    private final AbstractSignEditScreenAccessor sign;
    private final BlockPos barrelPos;
    private final Font font;

    // --- результат анализа таблички ---
    private String signature = "";
    private Map<PriceStats.Window, PriceStats.Trend> lastStats;
    private SignOfferParser.Offer offer;
    private SignLint.Parts parts;
    private List<ItemNameIndex.Match> matches = List.of();
    private String key;
    private boolean confident;
    private String shownKey;
    private long keyChangedAt;
    private BarrelMemory.Seen barrel;
    private int maxStack = 64;
    private PriceAdvisor.Anchors anchors;
    private Double weekMedian;
    private Double trend;
    private Integer weekLots;
    private List<SignMarket.Point> history = List.of();
    private boolean loading;
    private Double ownUnit;
    private Integer ownPack;
    private Integer packHint;
    private int maxPack;
    private List<SignLint.Issue> issues = List.of();

    // --- ползунок ---
    private double slider = PriceAdvisor.OPTIMAL_AT;
    private String sliderKey;
    private PriceAdvisor.Quote quote;
    private boolean dragging;
    private Rect track;
    private Rect fillButton;

    private Mode mode;
    private Component flash;
    private long flashUntil;

    SignHintPanel(AbstractSignEditScreen screen, BlockPos barrelPos) {
        super(0, 0, 0, 0, Component.empty());
        this.screen = screen;
        this.sign = (AbstractSignEditScreenAccessor) screen;
        this.barrelPos = barrelPos;
        this.font = Minecraft.getInstance().font;
        this.active = true;
    }

    // =============================================================================================
    // Анализ
    // =============================================================================================

    private void refresh() {
        String[] messages = sign.ppltrades$getMessages();
        Minecraft mc = Minecraft.getInstance();
        var stats = key == null ? null : PriceApi.getPrices(key);
        String sig = String.join("\n", messages) + "|" + sign.ppltrades$getLine() + "|" + SignMarket.version()
                + "|" + marketReady() + "|" + System.currentTimeMillis() / REFRESH_INTERVAL_MS;
        if (sig.equals(signature) && stats == lastStats) {
            return;
        }
        signature = sig;
        List<String> lines = Arrays.asList(messages.clone());
        String player = mc.getUser().getName();
        barrel = mc.level == null ? null : BarrelMemory.get(mc.level, barrelPos);

        offer = SignOfferParser.parse(lines);
        parts = SignLint.parts(lines, offer, player);

        // товар: по названию; если названия ещё нет — по содержимому бочки
        String barrelKey = barrel == null ? null : barrel.key();
        if (!parts.name().isEmpty()) {
            boolean typing = sign.ppltrades$getLine() < parts.nameLines() + 1;
            matches = SignNames.index().search(parts.name(), typing,
                    k -> SignNames.popularity(k) + (k.equals(barrelKey) ? 0.25 : 0), 3);
        } else {
            matches = List.of();
        }
        String newKey;
        if (!matches.isEmpty()) {
            newKey = matches.getFirst().key();
            confident = matches.getFirst().score() >= MIN_CONFIDENCE;
        } else if (barrelKey != null) {
            newKey = barrelKey;
            confident = true;
        } else {
            newKey = null;
            confident = false;
        }
        if (newKey != null && !confident && barrelKey != null) {
            newKey = barrelKey; // неуверенно узнали название — доверяем содержимому бочки
            confident = true;
        }
        if (!java.util.Objects.equals(newKey, key)) {
            key = newKey;
            keyChangedAt = System.currentTimeMillis();
        }
        maxStack = key == null ? 64 : SignNames.maxStack(key);
        lastStats = key == null ? null : PriceApi.getPrices(key);
        Integer slotSize = barrel != null && barrel.key().equals(key) ? barrel.slotSize() : null;

        // рынок: запросы только после того, как товар перестал меняться при наборе
        anchors = null;
        weekMedian = null;
        trend = null;
        weekLots = null;
        history = List.of();
        loading = false;
        if (key != null && confident) {
            if (lastStats != null && lastStats.get(PriceStats.Window.WEEK) != null) {
                PriceStats.Trend week = lastStats.get(PriceStats.Window.WEEK);
                if (week.current() != null) {
                    weekMedian = week.current().median();
                    weekLots = week.current().n();
                    if (week.previous() != null && week.previous().median() > 0) {
                        trend = week.current().median() / week.previous().median() - 1;
                    }
                }
            }
            if (marketReady()) {
                SignMarket.Data entry = SignMarket.get(key);
                loading = entry.listings == null && !entry.listingsFailed;
                if (entry.history != null) {
                    history = entry.history;
                }
                String dimension = mc.level == null ? "" : mc.level.dimension().identifier().toString();
                anchors = PriceAdvisor.anchors(new PriceAdvisor.Market(
                        SignMarket.lots(entry, barrelPos, PepeLand.worldId(), dimension), weekMedian, trend), player);
            } else {
                loading = true;
            }
        }
        if (!java.util.Objects.equals(sliderKey, key)) {
            sliderKey = key;
            slider = PriceAdvisor.OPTIMAL_AT;
        }

        // текущая цена игрока
        ownUnit = null;
        ownPack = null;
        if (offer != null) {
            int pack = offer.packSize(maxStack, slotSize);
            if (pack > 0) {
                ownPack = pack;
                if (offer.wholePrice()) {
                    ownUnit = offer.priceDiamonds() / pack;
                }
            }
        }
        Double reference = anchors != null && anchors.fromListings() && anchors.active().size() >= 3
                ? Double.valueOf(PriceAdvisor.quantile(anchors.active(), 0.5)) : weekMedian;
        boolean plausible = ownUnit == null || reference == null
                || (ownUnit / reference < 2.5 && ownUnit / reference > 0.4);
        packHint = ownPack != null && plausible ? ownPack
                : slotSize != null && slotSize > 1 && slotSize < maxStack ? slotSize : null;
        maxPack = barrel != null && barrel.key().equals(key) ? barrel.count() : 0;
        updateQuote();

        // замечания
        SignText text = sign.ppltrades$getSign().getText(sign.ppltrades$getSlot());
        boolean codes = false;
        for (String m : messages) {
            codes |= m.indexOf('§') >= 0;
        }
        String example = quote != null ? PriceAdvisor.signLine(quote, maxStack) : null;
        issues = SignLint.check(new SignLint.Input(lines, offer, parts, key, confident,
                key == null ? "" : SignNames.displayName(key),
                barrelKey, barrelKey == null ? null : SignNames.displayName(barrelKey), slotSize, maxStack,
                reference, codes, text.getColor() != DyeColor.BLACK, text.hasGlowingText(),
                sign.ppltrades$getWoodType() != WoodType.OAK, example));
    }

    /** Рынок запрашиваем, когда товар перестал меняться при наборе; товар из бочки — сразу. */
    private boolean marketReady() {
        return key != null && (barrel != null && key.equals(barrel.key())
                || System.currentTimeMillis() - keyChangedAt >= FETCH_DELAY_MS);
    }

    private void updateQuote() {
        quote = PriceSlider.quote(anchors, slider, maxStack, packHint, maxPack);
    }

    // =============================================================================================
    // Tab: вписать рекомендацию
    // =============================================================================================

    /** @return true, если что-то вписали (тогда Tab не передаётся дальше) */
    boolean applySuggestion() {
        refresh();
        if (place() == null) {
            return false;
        }
        if (blankSign(sign.ppltrades$getMessages())) {
            return fillAll(); // пустая табличка — заполняем целиком
        }
        String[] messages = sign.ppltrades$getMessages();
        int maxWidth = sign.ppltrades$getSign().getMaxTextLineWidth();
        String player = Minecraft.getInstance().getUser().getName();
        boolean changed = false;
        int priceLine = -1;

        // название из бочки, если строк с названием ещё нет
        if (parts != null && parts.name().isEmpty() && key != null && messages[0].isBlank()) {
            String name = SignNames.displayName(key);
            if (font.width(name) <= maxWidth) {
                changed |= write(0, name);
            } else {
                int space = name.lastIndexOf(' ', name.length() / 2 + 4);
                if (space > 0 && messages[1].isBlank() && font.width(name.substring(0, space)) <= maxWidth
                        && font.width(name.substring(space + 1)) <= maxWidth) {
                    changed |= write(0, name.substring(0, space));
                    changed |= write(1, name.substring(space + 1));
                }
            }
            messages = sign.ppltrades$getMessages();
        }

        if (quote != null && (barrel == null || barrel.key().equals(key))) {
            String priceText = PriceAdvisor.signLine(quote, maxStack);
            if (offer != null) {
                String line = messages[offer.line()];
                String replaced = replaceOffer(line, offer, priceText);
                priceLine = offer.line();
                changed |= write(offer.line(), replaced);
            } else {
                int nick = parts == null ? -1 : parts.nickLine();
                for (int i : new int[]{2, 1, 3}) {
                    if (messages[i].isBlank() && i != nick && write(i, priceText)) {
                        changed = true;
                        priceLine = i;
                        break;
                    }
                }
            }
        }

        messages = sign.ppltrades$getMessages();
        refresh();
        if (parts != null && parts.nickLine() < 0 && font.width(player) <= maxWidth) {
            int after = offer != null ? offer.line() : priceLine;
            for (int i = 3; i > after && i >= 0; i--) {
                if (messages[i].isBlank()) {
                    changed |= write(i, player);
                    break;
                }
            }
        }
        if (changed) {
            signature = "";
            refresh();
            flash(Component.translatable("ppltrades.sign.applied"));
        } else if (quote == null) {
            flash(Component.translatable("ppltrades.sign.nothing_to_apply"));
        }
        return changed;
    }

    /**
     * Одна кнопка: табличка целиком по содержимому бочки (или по распознанному названию).
     * Название — по-русски, чтобы помещалось в 1–2 строки; цена — в позиции ползунка, с партией под то,
     * как товар разложен в бочке и сколько его там; последняя строка — ник.
     */
    boolean fillAll() {
        if (!blankSign(sign.ppltrades$getMessages())) {
            return false;
        }
        refresh();
        String target = barrel != null ? barrel.key() : confident ? key : null;
        if (target == null) {
            flash(Component.translatable("ppltrades.sign.fill_unknown"));
            return false;
        }
        int maxWidth = sign.ppltrades$getSign().getMaxTextLineWidth();
        List<String> name = SignNames.signName(target, font, maxWidth);
        if (name.isEmpty()) {
            flash(Component.translatable("ppltrades.sign.fill_unknown"));
            return false;
        }
        double keepSlider = slider;
        write(0, name.get(0));
        if (name.size() > 1) {
            write(1, name.get(1));
        }
        signature = "";
        refresh(); // товар теперь известен по названию и бочке: считаем рекомендацию
        if (java.util.Objects.equals(sliderKey, target)) {
            slider = keepSlider;
            updateQuote();
        }
        String player = Minecraft.getInstance().getUser().getName();
        if (font.width(player) <= maxWidth) {
            write(3, player);
        }
        if (target.equals(key) && quote != null && write(2, PriceAdvisor.signLine(quote, maxStack))) {
            flash(Component.translatable("ppltrades.sign.filled"));
        } else {
            flash(Component.translatable(loading ? "ppltrades.sign.filled_no_price.loading"
                    : "ppltrades.sign.filled_no_price"));
        }
        signature = "";
        refresh();
        return true;
    }

    private boolean write(int lineIndex, String text) {
        String[] messages = sign.ppltrades$getMessages();
        if (text.equals(messages[lineIndex]) || font.width(text) > sign.ppltrades$getSign().getMaxTextLineWidth()) {
            return false;
        }
        int current = sign.ppltrades$getLine();
        sign.ppltrades$setLine(lineIndex);
        sign.ppltrades$setMessage(text);
        sign.ppltrades$setLine(current);
        if (lineIndex == current) {
            sign.ppltrades$getSignField().setCursorToEnd();
        }
        return true;
    }

    static boolean blankSign(String[] messages) {
        return Arrays.stream(messages).allMatch(String::isBlank);
    }

    static String replaceOffer(String line, SignOfferParser.Offer offer, String price) {
        return line.substring(0, offer.start()) + price + line.substring(offer.end());
    }

    private void flash(Component message) {
        flash = message;
        flashUntil = System.currentTimeMillis() + 1500;
    }

    // =============================================================================================
    // Раскладка: панель не перекрывает ни табличку, ни чужие кнопки
    // =============================================================================================

    private List<Rect> occupied() {
        List<Rect> out = new ArrayList<>();
        for (GuiEventListener child : screen.children()) {
            if (child == this || !(child instanceof LayoutElement el)) {
                continue;
            }
            if (child instanceof AbstractWidget w && !w.visible) {
                continue;
            }
            if (el.getWidth() > 0 && el.getHeight() > 0) {
                out.add(new Rect(el.getX(), el.getY(), el.getWidth(), el.getHeight()));
            }
        }
        int cx = screen.width / 2;
        // табличка (SignEditScreen рисует её вокруг (width/2, 90+27) с масштабом 3.9) и заголовок над ней
        out.add(new Rect(cx - 52, 62, 104, 108));
        int title = Math.max(font.width(screen.getTitle()), 120) / 2 + 6;
        out.add(new Rect(cx - title, 10, title * 2, 40));
        return out;
    }

    private Rect place() {
        List<Rect> busy = occupied();
        int sw = screen.width;
        int sh = screen.height;
        int maxBottom = 0;
        int maxRight = 0;
        int minLeft = sw;
        for (Rect r : busy) {
            maxBottom = Math.max(maxBottom, r.bottom());
            maxRight = Math.max(maxRight, r.right());
            minLeft = Math.min(minLeft, r.x());
        }
        Rect bottom = new Rect(4, maxBottom + 4, sw - 8, sh - maxBottom - 8);
        Rect right = new Rect(maxRight + 6, 4, sw - maxRight - 10, sh - 8);
        Rect left = new Rect(4, 4, minLeft - 10, sh - 8);
        // Область снизу может быть шире, если кнопки по краям выше: ищем самый нижний занятый край в полосе
        // будущей панели, а не по всему экрану.
        int bw = Math.min(MAX_WIDTH, sw - 8);
        int bx = (sw - bw) / 2;
        int bandBottom = 0;
        for (Rect r : busy) {
            if (r.right() > bx && r.x() < bx + bw) {
                bandBottom = Math.max(bandBottom, r.bottom());
            }
        }
        Rect band = new Rect(bx, bandBottom + 4, bw, sh - bandBottom - 8);

        for (Mode m : Mode.values()) {
            for (Rect region : List.of(band, bottom, right, left)) {
                int minWidth = m == Mode.COMPACT ? MIN_COMPACT_WIDTH : MIN_FULL_WIDTH;
                if (region.w() < minWidth || region.h() <= 0) {
                    continue;
                }
                int w = Math.min(region == right || region == left ? 260 : MAX_WIDTH, region.w());
                int h = measure(m, w);
                if (h <= region.h()) {
                    mode = m;
                    int x = region == right ? region.x() : region == left ? region.right() - w
                            : region.x() + (region.w() - w) / 2;
                    int y = region == band || region == bottom ? region.y()
                            : Math.max(region.y(), Math.min(region.bottom() - h, (sh - h) / 2));
                    return new Rect(x, y, w, h);
                }
            }
        }
        mode = null;
        return null;
    }

    private int measure(Mode m, int w) {
        int h = 0;
        for (Row row : rows(m, w)) {
            h += row.height();
        }
        return h + PAD * 2;
    }

    // =============================================================================================
    // Содержимое
    // =============================================================================================

    private List<Row> rows(Mode m, int w) {
        int inner = w - PAD * 2;
        List<Row> rows = new ArrayList<>();
        if (m == Mode.COMPACT) {
            MutableComponent head = key == null ? Component.translatable("ppltrades.sign.unknown")
                    : Component.literal(SignNames.displayName(key));
            if (quote != null) {
                head = head.append(": ").append(Component.literal(PriceAdvisor.signLine(quote, maxStack))
                        .withColor(C_ACCENT)).append(Component.literal(" [Tab]").withColor(C_MUTED));
            }
            Component headFinal = head;
            rows.add(new Row(LINE + 4, p -> {
                int bw = drawFillButton(p[0] + inner, p[1] - 1);
                textAt(p[0], p[1] + 2, ellipsize(headFinal, inner - bw - 4), C_TEXT);
            }));
            SignLint.Issue first = issues.isEmpty() ? null : issues.getFirst();
            if (first != null) {
                rows.add(new Row(LINE, p -> text(p, ellipsize(issueText(first), inner), issueColor(first))));
            }
            return rows;
        }

        // заголовок: иконка, название, альтернативы
        rows.add(new Row(20, p -> {
            int bw = drawFillButton(p[0] + inner, p[1] + 2);
            drawHeader(p, inner - bw - 4);
        }));
        boolean minimal = minimal();
        if (key != null && confident && minimal) {
            // кратко: только рекомендованная («оптимальная») цена
            if (quote != null) {
                Component rec = Component.translatable("ppltrades.sign.recommended",
                                Component.literal(PriceAdvisor.signLine(quote, maxStack)).withColor(C_ACCENT))
                        .append(Component.literal("  [Tab]").withColor(C_MUTED));
                rows.add(new Row(LINE + 1, p -> text(p, ellipsize(rec, inner), C_TEXT)));
            } else {
                Component status = Component.translatable(loading ? "ppltrades.sign.loading" : "ppltrades.sign.no_data");
                rows.add(new Row(LINE + 1, p -> text(p, ellipsize(status, inner), C_MUTED)));
            }
        } else if (key != null && confident) {
            if (m == Mode.FULL && history.size() >= 2) {
                rows.add(new Row(CHART_H + 2, p -> drawChart(p, inner)));
            }
            Component stats = statsLine();
            if (stats != null) {
                rows.add(new Row(LINE + 1, p -> text(p, ellipsize(stats, inner), C_MUTED)));
            }
            if (anchors != null) {
                rows.add(new Row(SLIDER_H, p -> drawSlider(p, inner)));
                if (quote != null) {
                    rows.add(new Row(LINE, p -> drawQuote(p, inner)));
                    Component pos = positionLine(quote.unit());
                    rows.add(new Row(LINE, p -> text(p, ellipsize(pos, inner), C_MUTED)));
                    Component why = PriceSlider.why(anchors, maxStack);
                    if (!why.getString().isEmpty()) {
                        rows.add(new Row(LINE, p -> text(p, ellipsize(why, inner), C_MUTED)));
                    }
                    if (barrel != null && barrel.key().equals(key) && barrel.count() > 0) {
                        long total = Math.round(barrel.count() * quote.unit());
                        rows.add(new Row(LINE, p -> text(p, ellipsize(Component.translatable("ppltrades.sign.barrel_total",
                                barrel.count(), total), inner), C_MUTED)));
                    }
                }
                if (ownUnit != null) {
                    Component own = ownLine(ownUnit);
                    rows.add(new Row(LINE, p -> text(p, ellipsize(own, inner), speedColor(
                            PriceAdvisor.position(anchors, ownUnit, weekMedian).speed()))));
                }
            } else {
                Component status = Component.translatable(loading ? "ppltrades.sign.loading" : "ppltrades.sign.no_data");
                rows.add(new Row(LINE, p -> text(p, status, C_MUTED)));
            }
        }
        // замечания: ошибки и предупреждения целиком, справки — пока есть место
        int shown = 0;
        for (SignLint.Issue issue : issues) {
            if (shown >= (minimal ? 3 : 4)) {
                break;
            }
            if (minimal && issue.severity() == SignLint.Severity.INFO) {
                continue;
            }
            List<net.minecraft.util.FormattedCharSequence> lines = font.split(issueText(issue), inner - 8);
            int count = Math.min(lines.size(), 2);
            int color = issueColor(issue);
            String mark = switch (issue.severity()) {
                case ERROR -> "✖";
                case WARNING -> "⚠";
                case INFO -> "•";
            };
            rows.add(new Row(count * LINE, p -> {
                textAt(p[0], p[1], Component.literal(mark), color);
                for (int i = 0; i < count; i++) {
                    textAt(p[0] + 8, p[1] + i * LINE, lines.get(i), color);
                }
            }));
            shown++;
        }
        if (flash != null && System.currentTimeMillis() < flashUntil) {
            Component f = flash;
            rows.add(new Row(LINE, p -> text(p, ellipsize(f, inner), C_ACCENT)));
        }
        return rows;
    }

    /** Настройку читаем каждый кадр, чтобы панель переключалась сразу после сохранения. */
    private static boolean minimal() {
        return PpltradesConfig.get().panelStyle != PpltradesConfig.PanelStyle.DETAILED;
    }

    /** Кнопка «Заполнить» правым краем в {@code right}; возвращает ширину. */
    private int drawFillButton(int right, int y) {
        if (!blankSign(sign.ppltrades$getMessages())) {
            return 0;
        }
        boolean can = barrel != null || (key != null && confident);
        Component label = Component.translatable("ppltrades.sign.fill");
        int w = font.width(label) + 10;
        int h = 13;
        int x = right - w;
        fillButton = can ? new Rect(x, y, w, h) : null;
        boolean hover = can && hoverX >= x && hoverX < x + w && hoverY >= y && hoverY < y + h;
        int bg = !can ? 0xFF2A2F34 : hover ? 0xFF3E9C5A : 0xFF2E7D46;
        current.fill(x, y, x + w, y + h, bg);
        current.outline(x, y, w, h, can ? 0xFF6FD08C : 0xFF444B52);
        textAt(x + 5, y + 3, label, can ? C_TEXT : C_MUTED);
        return w;
    }

    private void drawHeader(int[] p, int inner) {
        int x = p[0];
        int y = p[1];
        if (key == null) {
            Component t = Component.translatable(parts != null && !parts.name().isEmpty()
                    ? "ppltrades.sign.unknown" : "ppltrades.sign.start");
            textAt(x, y + 5, ellipsize(t, inner), C_MUTED);
            return;
        }
        ItemStack icon = SignNames.icon(key);
        if (!icon.isEmpty()) {
            g().item(icon, x, y);
        }
        MutableComponent name = Component.literal(SignNames.displayName(key));
        if (!confident) {
            name = name.append(Component.literal(" ?").withColor(C_WARN));
        }
        textAt(x + 20, y, ellipsize(name, inner - 20), C_TEXT);
        // кто ещё подходит
        List<String> alts = new ArrayList<>();
        for (int i = 1; i < matches.size(); i++) {
            ItemNameIndex.Match m = matches.get(i);
            if (m.score() >= matches.getFirst().score() - 0.12 && !m.key().equals(key)) {
                alts.add(SignNames.displayName(m.key()));
            }
        }
        Component sub = !alts.isEmpty()
                ? Component.translatable("ppltrades.sign.alternatives", String.join(", ", alts))
                : barrel != null && barrel.key().equals(key)
                ? Component.translatable("ppltrades.sign.from_barrel", barrel.count())
                : Component.translatable("ppltrades.sign.recognized");
        textAt(x + 20, y + 10, ellipsize(sub, inner - 20), C_MUTED);
    }

    private void drawChart(int[] p, int inner) {
        int x0 = p[0];
        int y0 = p[1];
        int h = CHART_H;
        GuiGraphicsExtractor g = g();
        g.fill(x0, y0, x0 + inner, y0 + h, 0x40000000);
        double lo = Double.MAX_VALUE;
        double hi = 0;
        for (SignMarket.Point pt : history) {
            lo = Math.min(lo, pt.median());
            hi = Math.max(hi, pt.median());
        }
        if (quote != null) {
            lo = Math.min(lo, quote.unit());
            hi = Math.max(hi, quote.unit());
        }
        if (ownUnit != null && ownUnit < hi * 3 && ownUnit > lo / 3) {
            lo = Math.min(lo, ownUnit);
            hi = Math.max(hi, ownUnit);
        }
        if (hi - lo < hi * 0.02) {
            hi *= 1.05;
            lo *= 0.95;
        }
        long t0 = history.getFirst().t();
        long t1 = Math.max(t0 + 1, history.getLast().t());
        int labelW = Math.max(font.width(price(hi)), font.width(price(lo))) + 4;
        int px = x0 + labelW;
        int pw = inner - labelW - 2;
        int py = y0 + 2;
        int ph = h - 4;
        textAt(x0 + 1, y0 + 1, Component.literal(price(hi)), C_MUTED);
        textAt(x0 + 1, y0 + h - 9, Component.literal(price(lo)), C_MUTED);
        if (quote != null) {
            hline(g, px, pw, yOf(quote.unit(), lo, hi, py, ph), 0xA055DD77);
        }
        if (ownUnit != null && ownUnit >= lo && ownUnit <= hi) {
            hline(g, px, pw, yOf(ownUnit, lo, hi, py, ph), 0x90FFFFFF);
        }
        int prevX = -1;
        int prevY = 0;
        for (SignMarket.Point pt : history) {
            int x = px + (int) Math.round((double) (pt.t() - t0) / (t1 - t0) * pw);
            int y = yOf(pt.median(), lo, hi, py, ph);
            if (prevX >= 0) {
                line(g, prevX, prevY, x, y, 0xFF6FB7FF);
            }
            prevX = x;
            prevY = y;
        }
        textAt(px + pw - font.width(Component.translatable("ppltrades.sign.week")) , y0 + 1,
                Component.translatable("ppltrades.sign.week"), C_MUTED);
    }

    private void drawSlider(int[] p, int inner) {
        int[] t = PriceSlider.draw(g(), font, p[0], p[1], inner, slider, anchors, ownUnit, dragging || isHovered());
        track = new Rect(t[0], t[1], t[2], t[3]);
    }

    private void drawQuote(int[] p, int inner) {
        PriceAdvisor.Position pos = PriceAdvisor.position(anchors, quote.unit(), weekMedian);
        MutableComponent c = Component.literal(PriceAdvisor.signLine(quote, maxStack)).withColor(C_ACCENT)
                .append(Component.literal("  "))
                .append(Component.translatable("ppltrades.sign.speed." + pos.speed().name().toLowerCase(Locale.ROOT))
                        .withColor(speedColor(pos.speed())))
                .append(Component.literal("  [Tab]").withColor(C_MUTED));
        textAt(p[0], p[1], ellipsize(c, inner), C_TEXT);
    }

    private Component statsLine() {
        List<Component> parts = new ArrayList<>();
        if (anchors != null && !anchors.active().isEmpty()) {
            parts.add(Component.translatable("ppltrades.sign.stat.lots", anchors.active().size(),
                    price(anchors.cheapest())));
        }
        if (weekMedian != null) {
            parts.add(Component.translatable("ppltrades.sign.stat.median", price(weekMedian)));
        }
        if (trend != null && Math.abs(trend) >= 0.01) {
            String arrow = trend > 0 ? "▲" : "▼";
            parts.add(Component.literal(arrow + Math.round(Math.abs(trend) * 100) + "%")
                    .withColor(trend > 0 ? C_ACCENT : C_ERROR));
        }
        if (parts.isEmpty()) {
            return null;
        }
        MutableComponent out = Component.empty();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                out.append(Component.literal(" · "));
            }
            out.append(parts.get(i));
        }
        return out;
    }

    private Component positionLine(double unit) {
        return PriceSlider.position(anchors, unit, weekMedian);
    }

    private Component ownLine(double unit) {
        PriceAdvisor.Position pos = PriceAdvisor.position(anchors, unit, weekMedian);
        return Component.translatable("ppltrades.sign.own", price(unit),
                Component.translatable("ppltrades.sign.speed." + pos.speed().name().toLowerCase(Locale.ROOT)));
    }

    private Component issueText(SignLint.Issue issue) {
        return Component.translatable(issue.key(), issue.args().toArray());
    }

    private static int issueColor(SignLint.Issue issue) {
        return switch (issue.severity()) {
            case ERROR -> C_ERROR;
            case WARNING -> C_WARN;
            case INFO -> C_INFO;
        };
    }

    private static int speedColor(PriceAdvisor.Speed speed) {
        return PriceSlider.speedColor(speed);
    }

    /** Цена за 1 шт.: «40», «2.5», «0.0078». */
    static String price(double unit) {
        if (unit >= 100) {
            return Long.toString(Math.round(unit));
        }
        if (unit >= 1) {
            String s = String.format(Locale.ROOT, "%.1f", unit);
            return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
        }
        return new java.math.BigDecimal(unit).round(new java.math.MathContext(2)).stripTrailingZeros().toPlainString();
    }

    // =============================================================================================
    // Отрисовка
    // =============================================================================================

    private GuiGraphicsExtractor current;
    private int hoverX;
    private int hoverY;

    private GuiGraphicsExtractor g() {
        return current;
    }

    @Override
    protected void extractWidgetRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float partialTick) {
        refresh();
        if (minimal() && slider != PriceAdvisor.OPTIMAL_AT) {
            // без ползунка всегда советуем оптимальную цену
            slider = PriceAdvisor.OPTIMAL_AT;
            dragging = false;
            updateQuote();
        }
        Rect r = place();
        if (r == null) {
            setSize(0, 0);
            track = null;
            fillButton = null;
            dragging = false;
            return;
        }
        setX(r.x());
        setY(r.y());
        setSize(r.w(), r.h());
        current = g;
        track = null;
        fillButton = null;
        hoverX = mouseX;
        hoverY = mouseY;
        g.fill(r.x(), r.y(), r.right(), r.bottom(), C_BG);
        g.outline(r.x(), r.y(), r.w(), r.h(), C_BORDER);
        int[] cursor = {r.x() + PAD, r.y() + PAD};
        for (Row row : rows(mode, r.w())) {
            int[] at = {cursor[0], cursor[1]};
            row.draw().accept(at);
            cursor[1] += row.height();
        }
        current = null;
    }

    private void text(int[] p, Component c, int color) {
        textAt(p[0], p[1], c, color);
    }

    private void textAt(int x, int y, Component c, int color) {
        current.text(font, c, x, y, color, false);
    }

    private void textAt(int x, int y, net.minecraft.util.FormattedCharSequence c, int color) {
        current.text(font, c, x, y, color, false);
    }

    private Component ellipsize(Component c, int width) {
        if (font.width(c) <= width) {
            return c;
        }
        String plain = c.getString();
        String cut = font.plainSubstrByWidth(plain, Math.max(0, width - font.width("…")));
        // теряем цвета частей, но строка остаётся читаемой
        return Component.literal(cut + "…").withStyle(c.getStyle());
    }

    private static int yOf(double v, double lo, double hi, int py, int ph) {
        double t = (v - lo) / (hi - lo);
        return py + ph - (int) Math.round(Math.max(0, Math.min(1, t)) * ph);
    }

    private static void hline(GuiGraphicsExtractor g, int x, int w, int y, int color) {
        for (int i = 0; i < w; i += 3) {
            g.fill(x + i, y, x + Math.min(w, i + 2), y + 1, color);
        }
    }

    private static void line(GuiGraphicsExtractor g, int x1, int y1, int x2, int y2, int color) {
        int steps = Math.max(Math.abs(x2 - x1), Math.abs(y2 - y1));
        if (steps > 2000) {
            return;
        }
        for (int s = 0; s <= steps; s++) {
            int x = x1 + (steps == 0 ? 0 : (x2 - x1) * s / steps);
            int y = y1 + (steps == 0 ? 0 : (y2 - y1) * s / steps);
            g.fill(x, y, x + 1, y + 1, color);
        }
    }


    // =============================================================================================
    // Мышь: только ползунок; остальная панель клики не перехватывает
    // =============================================================================================

    private boolean onTrack(double mx, double my) {
        return track != null && mx >= track.x() && mx < track.right() && my >= track.y() && my < track.bottom();
    }

    private void setSliderFromMouse(double mx) {
        if (track == null) {
            return;
        }
        slider = PriceSlider.valueAt(new int[]{track.x(), track.y(), track.w(), track.h()}, mx);
        updateQuote();
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        Rect b = fillButton;
        if (event.button() == com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT && b != null && event.x() >= b.x() && event.x() < b.right()
                && event.y() >= b.y() && event.y() < b.bottom()) {
            playDownSound(Minecraft.getInstance().getSoundManager());
            fillAll();
            return true;
        }
        if (event.button() == com.mojang.blaze3d.platform.InputConstants.MOUSE_BUTTON_LEFT && onTrack(event.x(), event.y())) {
            dragging = true;
            setSliderFromMouse(event.x());
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseDragged(MouseButtonEvent event, double dx, double dy) {
        if (dragging) {
            setSliderFromMouse(event.x());
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseReleased(MouseButtonEvent event) {
        if (dragging) {
            dragging = false;
            return true;
        }
        return false;
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double scrollX, double scrollY) {
        if (scrollY == 0 || !onTrack(mx, my)) {
            return false;
        }
        slider = PriceSlider.scroll(slider, scrollY);
        updateQuote();
        return true;
    }

    @Override
    public boolean isMouseOver(double mx, double my) {
        return visible && getWidth() > 0 && mx >= getX() && mx < getRight() && my >= getY() && my < getBottom();
    }

    @Override
    public void setFocused(boolean focused) {
        // фокус не забираем: ввод текста остаётся у таблички
    }

    @Override
    public boolean isFocused() {
        return false;
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
        // озвучивать нечего: панель дублирует подсказки текстом
    }
}
