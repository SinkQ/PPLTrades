package ru.sink_q.ppltrades.sign;

import ru.sink_q.ppltrades.TextFit;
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
import ru.sink_q.ppltrades.TradeScreenTheme;
import ru.sink_q.ppltrades.mixin.AbstractSignEditScreenAccessor;
import ru.sink_q.ppltrades.price.ItemVariants;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.price.PriceStats;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Подсказка на экране редактирования таблички торговой бочки, в стиле окон мода (как {@link DealPanel}).
 * <p>
 * Краткий вид (по умолчанию): товар с иконкой и строка цены, которую советуем вписать; до двух коротких
 * плашек-замечаний, только если с табличкой что-то не так; кнопка «Заполнить» (Tab). Подробный вид добавляет
 * график цены, статистику рынка, ползунок «быстрее продать ↔ дороже продать» и все замечания.
 * <p>
 * Панель — обычный виджет экрана, но место для себя она ищет каждый кадр: собирает прямоугольники всех
 * остальных кнопок (ванильных, Stendhal и любых других модов) и самой таблички и встаёт в свободную область —
 * снизу по центру, справа или слева. Если места мало, сворачивается до одной-двух строк; если нет совсем — прячется.
 */
final class SignHintPanel extends AbstractWidget {
    private static final int PAD = PanelKit.PAD;
    private static final int LINE = 10;
    private static final int MAX_WIDTH = 300;
    private static final int MIN_FULL_WIDTH = 190;
    private static final int MIN_COMPACT_WIDTH = 120;
    private static final int MINI_MIN_WIDTH = 120;
    private static final int MINI_MAX_WIDTH = 220;
    private static final int CHART_H = 30;
    private static final int SLIDER_H = 22;
    private static final int BUTTON_H = 14;
    private static final long FETCH_DELAY_MS = 350;
    private static final long REFRESH_INTERVAL_MS = 5_000;
    private static final double MIN_CONFIDENCE = 0.55;

    // цвета — из общей темы окон мода
    private static final int C_TEXT = TradeScreenTheme.TEXT;
    private static final int C_MUTED = TradeScreenTheme.MUTED;
    private static final int C_ACCENT = TradeScreenTheme.ACCENT_TEXT;
    private static final int C_ERROR = TradeScreenTheme.ERROR;
    private static final int C_WARN = PanelKit.WARN_TEXT;
    private static final int C_INFO = TradeScreenTheme.INFO;

    /** Подробный вид: FULL → NO_CHART → COMPACT; краткий: MINI → MINI_SHORT (без плашек замечаний). */
    private enum Mode { FULL, NO_CHART, COMPACT, MINI, MINI_SHORT }

    private static final List<Mode> DETAILED_MODES = List.of(Mode.FULL, Mode.NO_CHART, Mode.COMPACT);
    private static final List<Mode> MINI_MODES = List.of(Mode.MINI, Mode.MINI_SHORT);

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
    /** Табличка сдаёт в аренду: цену продажи не предлагаем и не дописываем. */
    private boolean rental;
    private SignLint.Parts parts;
    private List<ItemNameIndex.Match> matches = List.of();
    private String key;
    private boolean comparisonHidden;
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
    private boolean marketPartial;
    private Double ownUnit;
    private Integer ownPack;
    private Integer packHint;
    private int maxPack;
    private List<SignLint.Issue> issues = List.of();
    /** Замечания для краткого вида: пусто, если с табличкой всё в порядке. */
    private List<SignLint.Issue> briefIssues = List.of();
    /** Есть ли что вписать по Tab / кнопке «Заполнить». */
    private boolean fillUseful;

    // --- ползунок ---
    private double slider = PriceAdvisor.OPTIMAL_AT;
    private String sliderKey;
    private PriceAdvisor.Quote quote;
    private boolean dragging;
    private Rect track;
    private Rect fillButton;

    private Mode mode;
    private Component flash;
    /** То же сообщение коротко — для строки-кнопки в кратком виде. */
    private Component flashShort;
    private boolean flashOk;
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
        rental = SignOfferParser.isRental(lines);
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
        comparisonHidden = !PpltradesConfig.get().shopMapCompetition
                && (ItemVariants.isMapArtKey(key) || ItemVariants.isMapArtKey(barrelKey));
        lastStats = key == null ? null : PriceApi.getPrices(key);
        Integer slotSize = barrel != null && barrel.key().equals(key) ? barrel.slotSize() : null;

        // рынок: запросы только после того, как товар перестал меняться при наборе
        anchors = null;
        weekMedian = null;
        trend = null;
        weekLots = null;
        history = List.of();
        loading = false;
        marketPartial = false;
        if (key != null && confident && !comparisonHidden) {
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
                marketPartial = !entry.listingsComplete && !loading;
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
        boolean blank = blankSign(messages);
        briefIssues = SignLint.brief(issues, blank, SignLint.BRIEF_MAX);
        boolean anyBlank = Arrays.stream(messages).anyMatch(String::isBlank);
        fillUseful = fillUseful(blank, barrel != null || key != null && confident,
                parts.name().isEmpty() && key != null && messages[0].isBlank(),
                offer == null && !rental && quote != null && (barrel == null || barrel.key().equals(key)),
                parts.nickLine() < 0 && anyBlank);
    }

    /**
     * Показывать ли кнопку «Заполнить»: пустую табличку заполняем целиком, если товар известен; на начатой —
     * только дописываем недостающее (название, цену, ник), написанное не трогаем.
     */
    static boolean fillUseful(boolean blank, boolean itemKnown, boolean nameMissing, boolean priceMissing,
                              boolean nickMissing) {
        return blank ? itemKnown : nameMissing || priceMissing || nickMissing;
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

        if (quote != null && !rental && (barrel == null || barrel.key().equals(key))) {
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
            flash("applied", "done", true);
        } else if (quote == null) {
            flash("nothing_to_apply", "nothing", false);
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
            flash("fill_unknown", "unknown", false);
            return false;
        }
        int maxWidth = sign.ppltrades$getSign().getMaxTextLineWidth();
        List<String> name = SignNames.signName(target, font, maxWidth);
        if (name.isEmpty()) {
            flash("fill_unknown", "unknown", false);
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
            flash("filled", "done", true);
        } else {
            flash(loading ? "filled_no_price.loading" : "filled_no_price", loading ? "loading" : "no_price", false);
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

    /** Сообщение после Tab / «Заполнить»: полное (ppltrades.sign.{full}) и короткое (ppltrades.sign.flash.{brief}). */
    private void flash(String full, String brief, boolean ok) {
        flash = Component.translatable("ppltrades.sign." + full);
        flashShort = Component.translatable("ppltrades.sign.flash." + brief);
        flashOk = ok;
        flashUntil = System.currentTimeMillis() + (minimal() ? 2000 : 1500);
    }

    private boolean flashing() {
        return flash != null && System.currentTimeMillis() < flashUntil;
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
        boolean mini = minimal();
        // краткая панель шириной по содержимому, подробная — сколько влезет
        int widest = mini ? miniWidth() : MAX_WIDTH;
        Rect bottom = new Rect(4, maxBottom + 4, sw - 8, sh - maxBottom - 8);
        Rect right = new Rect(maxRight + 6, 4, sw - maxRight - 10, sh - 8);
        Rect left = new Rect(4, 4, minLeft - 10, sh - 8);
        // Область снизу может быть шире, если кнопки по краям выше: ищем самый нижний занятый край в полосе
        // будущей панели, а не по всему экрану.
        int bw = Math.min(widest, sw - 8);
        int bx = (sw - bw) / 2;
        int bandBottom = 0;
        for (Rect r : busy) {
            if (r.right() > bx && r.x() < bx + bw) {
                bandBottom = Math.max(bandBottom, r.bottom());
            }
        }
        Rect band = new Rect(bx, bandBottom + 4, bw, sh - bandBottom - 8);

        for (Mode m : mini ? MINI_MODES : DETAILED_MODES) {
            for (Rect region : List.of(band, bottom, right, left)) {
                int minWidth = mini ? Math.min(widest, MINI_MIN_WIDTH)
                        : m == Mode.COMPACT ? MIN_COMPACT_WIDTH : MIN_FULL_WIDTH;
                if (region.w() < minWidth || region.h() <= 0) {
                    continue;
                }
                int w = Math.min(mini ? widest : region == right || region == left ? 260 : MAX_WIDTH, region.w());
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
    // Краткий вид: товар и цена, замечания только при проблемах, кнопка «Заполнить»
    // =============================================================================================

    /** Настройку читаем каждый кадр, чтобы панель переключалась сразу после сохранения. */
    private static boolean minimal() {
        return PpltradesConfig.get().panelStyle != PpltradesConfig.PanelStyle.DETAILED;
    }

    /** Кнопка видна, пока есть что вписать, и ещё немного после нажатия — чтобы показать результат. */
    private boolean fillShown() {
        return fillUseful || flashing();
    }

    /**
     * Шапка, а под разделителем — плашки замечаний (если есть) и строка-кнопка «Заполнить» (если есть что вписать).
     * Когда места мало ({@link Mode#MINI_SHORT}) — без плашек.
     */
    private void miniRows(List<Row> rows, int inner, boolean withIssues) {
        rows.add(new Row(PanelKit.HEADER_H, p -> drawMiniHeader(p, inner)));
        List<Row> body = new ArrayList<>();
        if (withIssues) {
            for (SignLint.Issue issue : briefIssues) {
                if (!body.isEmpty()) {
                    body.add(new Row(PanelKit.GAP, p -> {
                    }));
                }
                body.add(new Row(PanelKit.PILL_H, p -> drawIssuePill(p, inner, issue)));
            }
        }
        if (fillShown()) {
            if (!body.isEmpty()) {
                body.add(new Row(PanelKit.GAP, p -> {
                }));
            }
            body.add(new Row(PanelKit.ROW_H, p -> drawFillRow(p, inner)));
        }
        if (!body.isEmpty()) {
            rows.add(new Row(PanelKit.DIVIDER_H, p -> PanelKit.divider(current, p[0], p[1], inner)));
            rows.addAll(body);
        }
    }

    private Component miniTitle() {
        if (key == null) {
            return Component.translatable(parts != null && !parts.name().isEmpty()
                    ? "ppltrades.sign.unknown" : "ppltrades.sign.start");
        }
        MutableComponent name = Component.literal(SignNames.displayName(key));
        if (!confident) {
            name = name.append(Component.literal(" ?").withColor(C_WARN));
        }
        return name;
    }

    /** Вторая строка шапки: цена, которую советуем вписать («1 ст - 3 алм»), или почему её пока нет. */
    private Component miniSub() {
        if (comparisonHidden) return null;
        if (key == null) {
            return null;
        }
        if (!confident) {
            return alternatives();
        }
        if (quote != null) {
            return Component.literal(PriceAdvisor.signLine(quote, maxStack));
        }
        return Component.translatable(loading ? "ppltrades.sign.loading" : "ppltrades.sign.no_data");
    }

    private Component issuePillText(SignLint.Issue issue) {
        return Component.translatable(SignLint.shortKey(issue), issue.args().toArray());
    }

    private Component fillLabel() {
        return flashing() && flashShort != null ? flashShort : Component.translatable("ppltrades.sign.fill");
    }

    /** Ширина краткой панели по самой длинной строке. */
    private int miniWidth() {
        int content = PanelKit.headerWidth(font, key != null, miniTitle(), miniSub());
        for (SignLint.Issue issue : briefIssues) {
            content = Math.max(content, PanelKit.pillWidth(font, issuePillText(issue)));
        }
        if (fillShown()) {
            content = Math.max(content, font.width(fillLabel()) + font.width("Tab") + 22);
        }
        return Math.max(MINI_MIN_WIDTH, Math.min(MINI_MAX_WIDTH, content + PAD * 2));
    }

    private void drawMiniHeader(int[] p, int inner) {
        ItemStack icon = key == null ? ItemStack.EMPTY : SignNames.icon(key);
        PanelKit.header(current, font, icon, miniTitle(), key == null ? C_MUTED : C_TEXT, miniSub(), p[0], p[1], inner);
    }

    /** Плашка замечания: ошибка — красная, предупреждение и пропущенный ник — янтарные; полный текст в подсказке. */
    private void drawIssuePill(int[] p, int inner, SignLint.Issue issue) {
        boolean error = issue.severity() == SignLint.Severity.ERROR;
        int w = PanelKit.pill(current, font, p[0], p[1], inner, issuePillText(issue),
                error ? PanelKit.PILL_FILL : PanelKit.WARN_FILL, error ? PanelKit.PILL_BORDER : PanelKit.WARN_BORDER,
                error ? PanelKit.PILL_TEXT : PanelKit.WARN_TEXT);
        if (hoverX >= p[0] && hoverX < p[0] + w && hoverY >= p[1] && hoverY < p[1] + PanelKit.PILL_H) {
            tooltip(issueText(issue));
        }
    }

    /** Строка-кнопка на всю ширину: «Заполнить» слева, клавиша «Tab» справа; после нажатия — коротко, что вышло. */
    private void drawFillRow(int[] p, int inner) {
        Rect r = new Rect(p[0], p[1], inner, PanelKit.ROW_H);
        fillButton = r;
        boolean hover = hoverX >= r.x() && hoverX < r.right() && hoverY >= r.y() && hoverY < r.bottom();
        PanelKit.actionRow(current, r.x(), r.y(), r.w(), hover);
        boolean shown = flashing() && flashShort != null;
        Component hint = Component.literal("Tab");
        int hw = font.width(hint);
        textAt(r.right() - 5 - hw, r.y() + 4, hint, C_MUTED);
        int labelColor = shown ? (flashOk ? C_ACCENT : C_WARN) : C_TEXT;
        textAt(r.x() + 5, r.y() + 4, TextFit.styled(font, fillLabel(), inner - hw - 16), labelColor);
        if (hover) {
            tooltip(shown && !flashOk ? flash : Component.translatable("ppltrades.sign.fill.tip"));
        }
    }

    // =============================================================================================
    // Подробный вид: график, статистика, ползунок, все замечания
    // =============================================================================================

    private List<Row> rows(Mode m, int w) {
        int inner = w - PAD * 2;
        List<Row> rows = new ArrayList<>();
        if (m == Mode.MINI || m == Mode.MINI_SHORT) {
            miniRows(rows, inner, m == Mode.MINI);
            return rows;
        }
        if (m == Mode.COMPACT) {
            MutableComponent head = key == null ? Component.translatable("ppltrades.sign.unknown")
                    : Component.literal(SignNames.displayName(key));
            if (quote != null) {
                head = head.append(": ").append(Component.literal(PriceAdvisor.signLine(quote, maxStack))
                        .withColor(C_ACCENT)).append(Component.literal(" [Tab]").withColor(C_MUTED));
            }
            Component headFinal = head;
            rows.add(new Row(BUTTON_H + 2, p -> {
                int bw = drawFillButton(p[0] + inner, p[1]);
                textAt(p[0], p[1] + 3, ellipsize(headFinal, inner - bw - 4), C_TEXT);
            }));
            SignLint.Issue first = issues.isEmpty() ? null : issues.getFirst();
            if (first != null) {
                rows.add(new Row(LINE, p -> text(p, ellipsize(issueText(first), inner), issueColor(first))));
            }
            return rows;
        }

        // заголовок: иконка, название, альтернативы; под ним разделитель
        rows.add(new Row(PanelKit.HEADER_H, p -> {
            int bw = drawFillButton(p[0] + inner, p[1] + 3);
            drawHeader(p, inner - bw - (bw > 0 ? 4 : 0));
        }));
        rows.add(new Row(PanelKit.DIVIDER_H, p -> PanelKit.divider(current, p[0], p[1], inner)));
        if (marketPartial) {
            Component status = Component.translatable("ppltrades.market.partial");
            rows.add(new Row(LINE, p -> text(p, ellipsize(status, inner), C_WARN)));
        }
        if (key != null && confident && !comparisonHidden) {
            if (m == Mode.FULL && history.size() >= 2) {
                rows.add(new Row(CHART_H + 3, p -> drawChart(p, inner)));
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
                        String total = ru.sink_q.ppltrades.PriceDisplay.amount(Math.round(barrel.count() * quote.unit()));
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
        // замечания: ошибки, предупреждения и справки, отделены от рынка ещё одним разделителем
        List<Row> issueRows = new ArrayList<>();
        for (SignLint.Issue issue : issues) {
            if (issueRows.size() >= 4) {
                break;
            }
            List<net.minecraft.util.FormattedCharSequence> lines = font.split(issueText(issue), inner - 8);
            int count = Math.min(lines.size(), 2);
            int color = issueColor(issue);
            String mark = switch (issue.severity()) {
                case ERROR -> "✖";
                case WARNING -> "⚠";
                case INFO -> "•";
            };
            issueRows.add(new Row(count * LINE, p -> {
                textAt(p[0], p[1], Component.literal(mark), color);
                for (int i = 0; i < count; i++) {
                    textAt(p[0] + 8, p[1] + i * LINE, lines.get(i), color);
                }
            }));
        }
        if (!issueRows.isEmpty()) {
            if (key != null && confident && !comparisonHidden) {
                rows.add(new Row(PanelKit.DIVIDER_H, p -> PanelKit.divider(current, p[0], p[1], inner)));
            }
            rows.addAll(issueRows);
        }
        if (flashing()) {
            Component f = flash;
            rows.add(new Row(LINE + 2, p -> textAt(p[0], p[1] + 2, ellipsize(f, inner), C_ACCENT)));
        }
        // последняя строка не должна упираться в нижний край: разделитель без строк после него не нужен
        if (rows.getLast().height() == PanelKit.DIVIDER_H && rows.size() == 2) {
            rows.removeLast();
        }
        return rows;
    }

    /** Кнопка «Заполнить» в стиле основной кнопки темы, правым краем в {@code right}; возвращает ширину. */
    private int drawFillButton(int right, int y) {
        if (!fillShown()) {
            return 0;
        }
        Component label = Component.translatable("ppltrades.sign.fill");
        int w = font.width(label) + 12;
        int x = right - w;
        fillButton = new Rect(x, y, w, BUTTON_H);
        boolean hover = hoverX >= x && hoverX < x + w && hoverY >= y && hoverY < y + BUTTON_H;
        var colors = TradeScreenTheme.buttonColors(TradeScreenTheme.ButtonStyle.PRIMARY, false, hover, true, false);
        TradeScreenTheme.paintButton(current, x, y, w, BUTTON_H, TradeScreenTheme.ButtonStyle.PRIMARY, colors, false);
        textAt(x + 6, y + 3, label, colors.text());
        if (hover) {
            tooltip(Component.translatable("ppltrades.sign.fill.tip"));
        }
        return w;
    }

    private Component alternatives() {
        List<String> alts = new ArrayList<>();
        for (int i = 1; i < matches.size(); i++) {
            ItemNameIndex.Match m = matches.get(i);
            if (m.score() >= matches.getFirst().score() - 0.12 && !m.key().equals(key)) {
                alts.add(SignNames.displayName(m.key()));
            }
        }
        return alts.isEmpty() ? null : Component.translatable("ppltrades.sign.alternatives", String.join(", ", alts));
    }

    private void drawHeader(int[] p, int inner) {
        if (key == null) {
            PanelKit.header(current, font, null, miniTitle(), C_MUTED, null, p[0], p[1], inner);
            return;
        }
        Component alts = alternatives();
        Component sub = alts != null ? alts
                : barrel != null && barrel.key().equals(key)
                ? Component.translatable("ppltrades.sign.from_barrel", barrel.count())
                : Component.translatable("ppltrades.sign.recognized");
        PanelKit.header(current, font, SignNames.icon(key), miniTitle(), C_TEXT, sub, p[0], p[1], inner);
    }

    private void drawChart(int[] p, int inner) {
        int x0 = p[0];
        int y0 = p[1];
        int h = CHART_H;
        GuiGraphicsExtractor g = g();
        TradeScreenTheme.surface(g, x0, y0, inner, h, 0xFF111113, TradeScreenTheme.ROW_BORDER);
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
        int labelW = Math.max(font.width(price(hi)), font.width(price(lo))) + 6;
        int px = x0 + labelW;
        int pw = inner - labelW - 4;
        int py = y0 + 3;
        int ph = h - 6;
        textAt(x0 + 3, y0 + 2, Component.literal(price(hi)), C_MUTED);
        textAt(x0 + 3, y0 + h - 10, Component.literal(price(lo)), C_MUTED);
        if (quote != null) {
            hline(g, px, pw, yOf(quote.unit(), lo, hi, py, ph), 0xA02DD4BF);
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
        Component week = Component.translatable("ppltrades.sign.week");
        textAt(px + pw - font.width(week), y0 + 2, week, C_MUTED);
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
            parts.add(Component.translatable("ppltrades.sign.stat.median", ru.sink_q.ppltrades.PriceDisplay.perUnit(weekMedian, false)));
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
        return Component.translatable("ppltrades.sign.own", ru.sink_q.ppltrades.PriceDisplay.perUnit(unit, false),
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

    /** Цена за 1 шт. в валюте из настроек: «40 алм», «4 АБ + 4 алм», «0.0078 алм». */
    static String price(double unit) {
        return ru.sink_q.ppltrades.PriceDisplay.amount(unit);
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
            // ползунок только в подробном виде; без него всегда советуем оптимальную цену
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
        PanelKit.background(g, r.x(), r.y(), r.w(), r.h(), dragging);
        int[] cursor = {r.x() + PAD, r.y() + PAD};
        for (Row row : rows(mode, r.w())) {
            int[] at = {cursor[0], cursor[1]};
            row.draw().accept(at);
            cursor[1] += row.height();
        }
        current = null;
    }

    private void tooltip(Component line) {
        current.setComponentTooltipForNextFrame(font, List.of(line), hoverX, hoverY);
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
        return TextFit.styled(font, c, width);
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
    // Мышь: кнопка «Заполнить» и ползунок; остальная панель клики не перехватывает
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
            // то же, что Tab: пустую табличку заполняет целиком, на начатой дописывает недостающее
            applySuggestion();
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
