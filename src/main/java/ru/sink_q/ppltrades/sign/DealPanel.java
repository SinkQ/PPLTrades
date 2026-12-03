package ru.sink_q.ppltrades.sign;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenMouseEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import ru.sink_q.ppltrades.BarrelHighlight;
import ru.sink_q.ppltrades.TradeScreenTheme;
import ru.sink_q.ppltrades.price.ItemVariants;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.price.PriceStats;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Панель «Оценка сделки» рядом с открытой торговой бочкой: насколько выгодна цена на табличке по сравнению
 * со всеми живыми лотами того же товара, где дешевле (клик подсвечивает бочку), сколько переплачиваешь,
 * гистограмма цен рынка, недельный график и статистика осмотренных за сессию бочек.
 * <p>
 * Стоит слева от окна бочки (справа обычно список JEI/REI); если места нет, справа, а в крайнем случае
 * сжимается до двух строк над окном.
 */
final class DealPanel extends AbstractWidget {
    /** Отступ от края в подробном виде; в кратком — {@link #MINI_PAD}, как в окнах настроек. */
    private static final int PAD = 5;
    private static final int MINI_PAD = PanelKit.PAD;
    private static final int MINI_MIN_WIDTH = 120;
    private static final int LINE = 10;
    private static final int MAX_WIDTH = 236;
    private static final int MIN_WIDTH = 168;
    private static final int HEADER_H = 26;
    private static final int HIST_H = 26;
    private static final int SPARK_H = 24;
    private static final int CHEST_WIDTH = 176;
    /** С какой уверенностью название с таблички считается распознанным (как в подсказке к табличке). */
    private static final double MIN_NAME_CONFIDENCE = 0.55;

    // цвета — из общей темы окон мода (настройки, окно предмета, «Мои бочки»)
    private static final int C_TEXT = TradeScreenTheme.TEXT;
    private static final int C_MUTED = TradeScreenTheme.MUTED;
    private static final int C_DIM = 0xFF6E6E78;
    private static final int C_GOOD = 0xFF55DD77;
    private static final int C_BAD = 0xFFFF6060;
    private static final int C_WARN = 0xFFFFC850;
    private static final int C_INFO = 0xFF80C8FF;

    /** Свёрнута ли панель: запоминается до перезапуска игры. */
    private static boolean collapsed;

    static final double MIN_SCALE = 0.5;
    static final double MAX_SCALE = 2.0;
    private static final int DRAG_THRESHOLD = 3;
    /** Место и размер, которые выбрал игрок (сдвиг от места по умолчанию); общие для всех бочек. */
    private static int offsetX;
    private static int offsetY;
    private static double scale = 1;
    private static boolean loaded;
    private static boolean dirty;

    private enum Status { WAITING, NO_ITEM, NO_PRICE, READY }

    private record Rect(int x, int y, int w, int h) {
        int right() {
            return x + w;
        }

        int bottom() {
            return y + h;
        }

        boolean contains(double mx, double my) {
            return mx >= x && mx < x + w && my >= y && my < y + h;
        }
    }

    /** @param priority чем больше, тем раньше строка убирается, если не хватает высоты */
    private record Row(int height, int priority, Consumer<int[]> draw) {
    }

    private record AltHit(Rect rect, DealMath.Lot lot) {
    }

    private final ContainerScreen screen;
    private final ChestMenu menu;
    private final BlockPos barrelPos;
    private final Font font;

    // --- анализ ---
    private String signature = "";
    private Status status = Status.WAITING;
    private String key;
    private ItemStack icon = ItemStack.EMPTY;
    private int maxStack = 64;
    private SignOfferParser.Offer offer;
    private String offerText;
    private String seller;
    private boolean own;
    /** В бочке есть предметы, но не товар с таблички: это декорация. */
    private boolean decor;
    /** Цены на панели за стак, а не за штуку. */
    private boolean perStack;
    /** Сколько разных товаров в бочке: «Кораллы» на табличке и пять видов внутри. */
    private int kinds;
    private DealMath.Verdict verdict;
    /** Что показать в кратком виде; null — краткая панель не нужна (здесь самое дешёвое или не с чем сравнить). */
    private DealMath.Brief brief;
    private boolean loading;
    private Double weekMedian;
    private Double trend;
    private List<SignMarket.Point> history = List.of();
    private int wallet;

    // --- отрисовка ---
    private GuiGraphicsExtractor g;
    /** Курсор в координатах панели (с учётом масштаба) и на экране — для подсказок. */
    private int mouseX;
    private int mouseY;
    private int realMouseX;
    private int realMouseY;
    private boolean pressed;
    private boolean moved;
    private double pressX;
    private double pressY;
    private int startOffsetX;
    private int startOffsetY;
    private Rect headerRect;
    private final List<AltHit> altHits = new ArrayList<>();
    private boolean compact;

    private DealPanel(ContainerScreen screen, BlockPos barrelPos) {
        super(0, 0, 0, 0, Component.empty());
        this.screen = screen;
        this.menu = screen.getMenu();
        this.barrelPos = barrelPos.immutable();
        this.font = Minecraft.getInstance().font;
    }

    static void attach(ContainerScreen screen, BlockPos barrel) {
        var widgets = net.fabricmc.fabric.api.client.screen.v1.Screens.getWidgets(screen);
        if (barrel == null || widgets.stream().anyMatch(w -> w instanceof DealPanel)) {
            return;
        }
        if (!loaded) {
            loaded = true;
            var config = ru.sink_q.ppltrades.PpltradesConfig.get();
            offsetX = config.dealPanelX;
            offsetY = config.dealPanelY;
            double s = config.dealPanelScale;
            scale = Double.isFinite(s) ? Math.max(MIN_SCALE, Math.min(MAX_SCALE, s)) : 1;
        }
        DealPanel panel = new DealPanel(screen, barrel);
        widgets.add(panel);
        ScreenMouseEvents.allowMouseClick(screen).register((s, event) -> !panel.panelPress(event));
        ScreenMouseEvents.allowMouseDrag(screen).register((s, event, dx, dy) -> !panel.panelDrag(event));
        ScreenMouseEvents.allowMouseRelease(screen).register((s, event) -> !panel.panelRelease(event));
        ScreenMouseEvents.allowMouseScroll(screen).register((s, mx, my, h, v) -> !panel.panelScroll(mx, my, v));
        ScreenEvents.remove(screen).register(s -> panel.panelClosed());
    }

    // =============================================================================================
    // Анализ
    // =============================================================================================

    private void refresh() {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            status = Status.WAITING;
            return;
        }
        if (menu.getStateId() == 0) {
            status = Status.WAITING; // сервер ещё не прислал содержимое
            return;
        }
        int diamonds = diamonds(mc.player.getInventory());
        String sig = menu.getStateId() + "|" + SignMarket.version() + "|" + PriceApi.priceKeys().size() + "|" + diamonds;
        if (sig.equals(signature)) {
            return;
        }
        signature = sig;
        brief = null;
        wallet = diamonds;
        String player = mc.getUser().getName();

        // содержимое бочки по ключам цены (без алмазов — это оплата)
        Container container = menu.getContainer();
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, ItemStack> samples = new HashMap<>();
        Map<String, List<Integer>> slots = new HashMap<>();
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack slotStack = container.getItem(i);
            if (slotStack.isEmpty()) {
                continue;
            }
            // товар в шалкерах — их содержимое («1 шб» = 27 стаков)
            for (ItemStack stack : ItemVariants.sellableStacks(slotStack)) {
                if (stack.is(Items.DIAMOND) || stack.is(Items.DIAMOND_BLOCK)) {
                    continue;
                }
                String k = ItemVariants.priceKey(stack);
                if (k == null) {
                    continue;
                }
                counts.merge(k, stack.getCount(), Integer::sum);
                samples.putIfAbsent(k, stack);
                slots.computeIfAbsent(k, x -> new ArrayList<>()).add(stack.getCount());
            }
        }

        // табличка: первая с распознанной ценой
        List<List<String>> signs = readSigns(mc.level, barrelPos);
        if (signs.isEmpty()) {
            status = Status.WAITING; // бочка без таблички — склад, а не магазин: панель не нужна
            key = null;
            verdict = null;
            return;
        }
        List<String> lines = signs.isEmpty() ? List.of("", "", "", "") : signs.getFirst();
        offer = null;
        for (List<String> s : signs) {
            SignOfferParser.Offer o = SignOfferParser.parse(s);
            if (o != null) {
                offer = o;
                lines = s;
                break;
            }
        }
        SignLint.Parts parts = SignLint.parts(lines, offer, player);
        seller = parts.nickLine() >= 0 ? SignLint.stripDecor(lines.get(parts.nickLine()).strip()) : null;
        own = DealMath.sameSeller(seller, player);
        offerText = offer == null ? null : lines.get(offer.line()).substring(offer.start(), offer.end()).strip();

        // Товар — тот, что написан на табличке. Содержимое бочки бывает декорацией (золотое яблоко
        // «нет в наличии», заполнитель для красоты), поэтому на него смотрим, только если название
        // не распознано, и при равных шансах предпочитаем то, что действительно лежит в бочке.
        String chosen = null;
        if (!parts.name().isEmpty()) {
            List<ItemNameIndex.Match> found = SignNames.index().search(parts.name(), false,
                    k -> SignNames.popularity(k) + (counts.containsKey(k) ? 0.25 : 0), 6);
            if (!found.isEmpty() && found.getFirst().score() >= MIN_NAME_CONFIDENCE) {
                chosen = found.getFirst().key();
            }
        }
        if (chosen == null && !counts.isEmpty()) {
            chosen = counts.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
        }
        if (chosen == null) {
            status = Status.NO_ITEM;
            key = null;
            verdict = null;
            return;
        }
        key = chosen;
        ItemStack sample = samples.get(key);
        icon = sample != null ? sample.copyWithCount(1) : SignNames.icon(key);
        maxStack = sample != null ? sample.getMaxStackSize() : SignNames.maxStack(key);
        Integer slotSize = BarrelMemory.uniformSlot(slots.get(key));
        perStack = false; // уточняется ниже, когда известна цена
        int stock = counts.getOrDefault(key, 0);
        kinds = counts.size();
        decor = stock == 0 && !counts.isEmpty();

        weekMedian = null;
        trend = null;
        Map<PriceStats.Window, PriceStats.Trend> stats = PriceApi.getPrices(key);
        if (stats != null && stats.get(PriceStats.Window.WEEK) != null) {
            PriceStats.Trend week = stats.get(PriceStats.Window.WEEK);
            if (week.current() != null) {
                weekMedian = week.current().median();
                if (week.previous() != null && week.previous().median() > 0) {
                    trend = week.current().median() / week.previous().median() - 1;
                }
            }
        }
        int pack = offer == null ? -1 : offer.packSize(maxStack, slotSize);
        if (offer == null || pack <= 0) {
            // Без цены на табличке сравнивать нечего: лоты и историю рынка не загружаем.
            loading = false;
            history = List.of();
            status = Status.NO_PRICE;
            verdict = null;
            return;
        }
        SignMarket.Data entry = SignMarket.get(key);
        loading = entry.listings == null && !entry.listingsFailed;
        history = entry.history == null ? List.of() : entry.history;
        // Дешёвое (дешевле алмаза за штуку) показываем за стак: «1 алм/ст» читается лучше, чем «0.016 алм/шт».
        perStack = maxStack > 1 && offer.priceDiamonds() / pack < 1;
        DealMath.Here here = new DealMath.Here(offer.priceDiamonds() / pack, pack, stock,
                barrelPos.getX(), barrelPos.getY(), barrelPos.getZ());
        verdict = DealMath.evaluate(here, SignMarket.dealLots(entry), player, weekMedian);
        brief = DealMath.brief(verdict);
        status = Status.READY;
        if (!loading && !own) {
            if (stock >= pack) {
                DealStats.record(barrelPos.toShortString() + "|" + key + "|" + here.unit(), key, verdict);
            }
        }
    }

    private static int diamonds(Inventory inv) {
        int sum = 0;
        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack s = inv.getItem(i);
            if (s.is(Items.DIAMOND)) {
                sum += s.getCount();
            } else if (s.is(Items.DIAMOND_BLOCK)) {
                sum += s.getCount() * 9;
            }
        }
        return sum;
    }

    /** Строки настенных табличек на бочке (лицевая сторона, если пустая — оборотная). */
    private static List<List<String>> readSigns(Level level, BlockPos barrel) {
        List<List<String>> out = new ArrayList<>();
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos pos = barrel.relative(dir);
            BlockState state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof WallSignBlock) || state.getValue(WallSignBlock.FACING) != dir) {
                continue;
            }
            BlockEntity be = level.getBlockEntity(pos);
            if (!(be instanceof SignBlockEntity sign)) {
                continue;
            }
            for (SignTextSlot slot : new SignTextSlot[]{SignTextSlot.FRONT, SignTextSlot.BACK}) {
                List<String> lines = new ArrayList<>(4);
                boolean blank = true;
                for (Component c : sign.getText(slot).getMessages(false)) {
                    String s = c.getString();
                    lines.add(s);
                    blank &= s.isBlank();
                }
                if (!blank) {
                    out.add(lines);
                    break;
                }
            }
        }
        return out;
    }

    // =============================================================================================
    // Раскладка
    // =============================================================================================

    /**
     * @param area  где панель рисуется в своих координатах (до масштаба)
     * @param x     левый верхний угол на экране
     * @param y     с учётом сдвига игрока
     */
    private record Placement(Rect area, int x, int y) {
    }

    private Placement place() {
        int sw = screen.width;
        int sh = screen.height;
        double s = scale;
        int chestH = 114 + menu.getRowCount() * 18;
        int left = (sw - CHEST_WIDTH) / 2;
        int top = (sh - chestH) / 2;
        int leftSpace = left - 10;
        int rightSpace = sw - (left + CHEST_WIDTH) - 10;
        compact = false;
        // краткая панель шириной по содержимому, подробная — сколько влезет
        boolean mini = minimal();
        int widest = mini ? miniWidth() : MAX_WIDTH;
        int need = mini ? widest : MIN_WIDTH;
        int w;
        int h;
        double ax;
        double ay;
        if (leftSpace >= need) {
            // слева от бочки: растёт влево, чтобы не наползать на окно
            w = Math.min(widest, leftSpace);
            h = measure(w, (int) ((sh - 8) / s));
            ax = left - 6 - w * s;
            ay = Math.max(4, Math.min(top, sh - 4 - h * s));
        } else if (rightSpace >= need) {
            w = Math.min(widest, rightSpace);
            h = measure(w, (int) ((sh - 8) / s));
            ax = left + CHEST_WIDTH + 6;
            ay = Math.max(4, Math.min(top, sh - 4 - h * s));
        } else {
            compact = true;
            w = mini ? Math.min(widest, sw - 8) : CHEST_WIDTH;
            h = measure(w, offsetX == 0 && offsetY == 0 ? (int) ((top - 6) / s) : (int) ((sh - 8) / s));
            ax = left + (CHEST_WIDTH - w * s) / 2;
            ay = top - 4 - h * s;
        }
        if (h <= 0) {
            return null;
        }
        // сдвиг, который выбрал игрок; панель не уходит за край экрана
        int pw = (int) Math.ceil(w * s);
        int ph = (int) Math.ceil(h * s);
        int x = (int) Math.round(ax) + offsetX;
        int y = (int) Math.round(ay) + offsetY;
        x = pw >= sw ? 0 : Math.max(0, Math.min(sw - pw, x));
        y = ph >= sh ? 0 : Math.max(0, Math.min(sh - ph, y));
        return new Placement(new Rect(0, 0, w, h), x, y);
    }

    private int measure(int w, int maxH) {
        int h = pad() * 2;
        for (Row r : fit(rows(w), maxH, pad())) {
            h += r.height();
        }
        return h > maxH ? -1 : h;
    }

    private static int pad() {
        return minimal() ? MINI_PAD : PAD;
    }

    /** Убирает наименее важные строки, пока панель не поместится по высоте. */
    private static List<Row> fit(List<Row> rows, int maxH, int pad) {
        List<Row> out = new ArrayList<>(rows);
        while (true) {
            int h = pad * 2;
            for (Row r : out) {
                h += r.height();
            }
            if (h <= maxH || out.size() <= 1) {
                return out;
            }
            Row drop = out.stream().max(java.util.Comparator.comparingInt(Row::priority)).orElseThrow();
            if (drop.priority() <= 0) {
                return out;
            }
            out.remove(drop);
        }
    }

    // =============================================================================================
    // Содержимое
    // =============================================================================================

    private List<Row> rows(int w) {
        int inner = w - pad() * 2;
        List<Row> rows = new ArrayList<>();
        if (status == Status.WAITING) {
            return rows;
        }
        if (minimal()) {
            if (status == Status.READY && brief != null) {
                miniRows(rows, inner, brief);
            }
            return rows;
        }
        if (compact) {
            compactRows(rows, inner);
            return rows;
        }
        rows.add(new Row(HEADER_H, 0, p -> drawHeader(p, inner)));
        if (collapsed) {
            if (rated()) {
                addText(rows, summaryLine(), C_MUTED, 0, inner, 0, 1);
            } else if (soldOut()) {
                addText(rows, soldOutSummary(), C_WARN, 0, inner, 0, 1);
            }
            return rows;
        }
        switch (status) {
            case NO_ITEM -> addText(rows, tr("empty"), C_MUTED, 0, inner);
            case NO_PRICE -> addText(rows, tr(offer == null ? "no_price" : "bad_pack"), C_WARN, 0, inner);
            default -> {
                if (soldOut()) {
                    soldOutRows(rows, inner);
                } else {
                    readyRows(rows, inner);
                }
            }
        }
        return rows;
    }

    private static boolean minimal() {
        return ru.sink_q.ppltrades.PpltradesConfig.get().panelStyle
                != ru.sink_q.ppltrades.PpltradesConfig.PanelStyle.DETAILED;
    }

    /**
     * Краткая панель видна, только если этот товар где-то заметно дешевле ({@link DealMath#brief}): здесь самое
     * дешёвое, цена вровень, бочка пуста, лоты ещё грузятся или сравнивать не с чем — панели нет.
     */
    private boolean uninformative() {
        return minimal() && (status != Status.READY || brief == null);
    }

    /** Есть что купить и есть с чем сравнить: можно ставить оценку. */
    private boolean rated() {
        return status == Status.READY && verdict != null && verdict.hasMarket() && !soldOut();
    }

    /** Товара с таблички в бочке меньше одной партии: купить здесь нечего, оценки нет. */
    private boolean soldOut() {
        return status == Status.READY && verdict != null && verdict.here().stock() < verdict.here().pack();
    }

    private void readyRows(List<Row> rows, int inner) {
        DealMath.Verdict v = verdict;
        if (own) {
            addText(rows, tr("own"), C_INFO, 0, inner);
        }
        if (kinds >= 2) {
            addText(rows, tr("mixed", kinds, SignNames.displayName(key)), C_DIM, 1, inner);
        }
        if (!v.hasMarket()) {
            if (loading) {
                addText(rows, tr("loading"), C_MUTED, 0, inner);
            } else {
                // единственный продавец: без оценки, но со статистикой, какая есть
                addText(rows, tr("only_seller"), C_INFO, 0, inner, 1, 3);
                if (weekMedian != null) {
                    addText(rows, tr("week_median_only", unitPrice(weekMedian), signedPercent(v.vsWeek())), C_MUTED, 1, inner);
                }
                if (history.size() >= 2) {
                    rows.add(new Row(SPARK_H + 3, 5, p -> drawSparkline(p, inner, v)));
                }
                if (v.fill() != null && !own) {
                    addText(rows, tr("fill_only", PriceAdvisor.quantityText(v.fill().qty(), maxStack),
                            money(v.fill().here())), C_MUTED, 4, inner);
                }
                if (!own) {
                    addText(rows, walletLine(v), C_MUTED, 7, inner);
                }
                Component trendLine = trendAdvice();
                if (trendLine != null) {
                    addText(rows, trendLine, C_MUTED, 8, inner);
                }
            }
            rows.add(new Row(LINE + 3, 9, p -> drawFooter(p, inner)));
            return;
        }
        // вердикт
        addText(rows, verdictLine(v), C_TEXT, 0, inner, 1, 2);
        if (!v.competitors().isEmpty()) {
            addText(rows, rankLine(v), C_MUTED, 1, inner);
            rows.add(new Row(HIST_H + 18, 3, p -> drawHistogram(p, inner, v)));
            Component spread = spreadLine(v);
            if (spread != null) {
                addText(rows, spread, C_MUTED, 6, inner);
            }
        }
        if (history.size() >= 2) {
            rows.add(new Row(SPARK_H + 3, 5, p -> drawSparkline(p, inner, v)));
        }
        // где дешевле
        if (!v.alternatives().isEmpty()) {
            addText(rows, tr("cheaper_header", v.cheaper()), C_WARN, 2, inner, 3, 2);
            alternativeRows(rows, inner, v.alternatives());
            if (v.overpayPerPack() >= 0.5) {
                addText(rows, tr("overpay", money(v.overpayPerPack()),
                        PriceAdvisor.quantityText(v.here().pack(), maxStack)), C_BAD, 2, inner);
            }
        } else if (v.competitors().size() >= 1) {
            addText(rows, cheapestLine(v), C_GOOD, 1, inner, 3, 2);
        }
        // выкуп бочки и кошелёк
        DealMath.Fill fill = v.fill();
        if (fill != null && !own) {
            addText(rows, fillLine(fill), C_MUTED, 4, inner);
        }
        if (!own) {
            addText(rows, walletLine(v), C_MUTED, 7, inner);
        }
        Component trendLine = trendAdvice();
        if (trendLine != null) {
            addText(rows, trendLine, C_MUTED, 8, inner);
        }
        rows.add(new Row(LINE + 3, 9, p -> drawFooter(p, inner)));
    }

    /**
     * Пустая бочка (или товара меньше партии): оценки нет — купить тут нечего. Вместо неё — где этот товар
     * сейчас есть и почём, и общая картина рынка.
     */
    private void soldOutRows(List<Row> rows, int inner) {
        DealMath.Verdict v = verdict;
        int stock = v.here().stock();
        addText(rows, stock > 0 ? tr("short_stock", stock) : decor ? tr("sold_out_decor") : tr("sold_out"), C_WARN, 0, inner, 1, 3);
        if (!v.hasMarket() || v.competitors().isEmpty()) {
            addText(rows, tr(loading ? "loading" : "no_market"), C_MUTED, 0, inner);
            rows.add(new Row(LINE + 3, 9, p -> drawFooter(p, inner)));
            return;
        }
        addText(rows, marketLine(v), C_MUTED, 1, inner);
        rows.add(new Row(HIST_H + 18, 3, p -> drawHistogram(p, inner, v)));
        if (history.size() >= 2) {
            rows.add(new Row(SPARK_H + 3, 5, p -> drawSparkline(p, inner, v)));
        }
        List<DealMath.Lot> where = v.competitors().subList(0, Math.min(DealMath.MAX_ALTERNATIVES, v.competitors().size()));
        addText(rows, tr("where_to_buy", v.competitors().size()), C_INFO, 2, inner, 3, 2);
        alternativeRows(rows, inner, where);
        Component trendLine = trendAdvice();
        if (trendLine != null) {
            addText(rows, trendLine, C_MUTED, 8, inner);
        }
        rows.add(new Row(LINE + 3, 9, p -> drawFooter(p, inner)));
    }

    // --- краткий вид: только товар, цена с таблички, переплата и самый дешёвый продавец ---

    /** Иконка + название, под ним цена с таблички, разделитель, плашка «переплата N%» и строка самого дешёвого лота. */
    private void miniRows(List<Row> rows, int inner, DealMath.Brief b) {
        rows.add(new Row(PanelKit.HEADER_H, 0, p -> drawMiniHeader(p, inner)));
        rows.add(new Row(PanelKit.DIVIDER_H, 0, p -> PanelKit.divider(g, p[0], p[1], inner)));
        rows.add(new Row(PanelKit.PILL_H, 0, p -> drawOverpayPill(p, inner, b)));
        rows.add(new Row(PanelKit.GAP, 0, p -> {
        }));
        rows.add(new Row(PanelKit.ROW_H, 0, p -> drawCheapestRow(p, inner, b.cheapest())));
    }

    private Component miniName() {
        return Component.literal(key == null ? "" : SignNames.displayName(key));
    }

    private Component miniOffer() {
        return Component.literal(offerText == null ? "" : offerText);
    }

    private Component overpayText(DealMath.Brief b) {
        return tr("mini.overpay", b.overpayPercent() + "%");
    }

    private Component cheapestText(DealMath.Lot lot, boolean hover) {
        return Component.literal(sellerName(lot)).withColor(hover ? C_TEXT : C_MUTED)
                .append(Component.literal(" " + unitPrice(lot.unit())).withColor(TradeScreenTheme.ACCENT_TEXT));
    }

    /** Ширина краткой панели по самой длинной строке. */
    private int miniWidth() {
        DealMath.Brief b = brief;
        if (status != Status.READY || b == null) {
            return MINI_MIN_WIDTH;
        }
        int content = PanelKit.headerWidth(font, true, miniName(), miniOffer());
        content = Math.max(content, PanelKit.pillWidth(font, overpayText(b)));
        content = Math.max(content, font.width(cheapestText(b.cheapest(), false)) + 10);
        return Math.max(MINI_MIN_WIDTH, Math.min(MAX_WIDTH, content + MINI_PAD * 2));
    }

    private void drawMiniHeader(int[] p, int inner) {
        int x = p[0];
        int y = p[1];
        headerRect = new Rect(0, 0, inner + MINI_PAD * 2, MINI_PAD + PanelKit.HEADER_H);
        PanelKit.header(g, font, icon, miniName(), C_TEXT, miniOffer(), x, y, inner);
    }

    private void drawOverpayPill(int[] p, int inner, DealMath.Brief b) {
        PanelKit.pill(g, font, p[0], p[1], inner, overpayText(b), PanelKit.PILL_FILL, PanelKit.PILL_BORDER,
                PanelKit.PILL_TEXT);
    }

    /** Самый дешёвый продавец — кнопка на всю ширину: клик подсвечивает его бочку в мире. */
    private void drawCheapestRow(int[] p, int inner, DealMath.Lot lot) {
        Rect r = new Rect(p[0], p[1], inner, PanelKit.ROW_H);
        altHits.add(new AltHit(r, lot));
        boolean hover = r.contains(mouseX, mouseY) && !(pressed && moved);
        PanelKit.actionRow(g, r.x(), r.y(), r.w(), hover);
        g.text(font, clip(cheapestText(lot, hover), inner - 10), r.x() + 5, r.y() + 4, C_TEXT, false);
        if (hover) {
            tooltip(tr("tip.click").withColor(C_MUTED));
        }
    }

    private void alternativeRows(List<Row> rows, int inner, List<DealMath.Lot> lots) {
        for (int i = 0; i < lots.size(); i++) {
            int index = i;
            rows.add(new Row(LINE + 1, 2 + i, p -> drawAlternative(p, inner, index, lots.get(index))));
        }
    }

    private void compactRows(List<Row> rows, int inner) {
        if (status != Status.READY || verdict == null) {
            return;
        }
        DealMath.Verdict v = verdict;
        if (soldOut()) {
            addText(rows, soldOutSummary(), C_WARN, 0, inner, 0, 1);
            return;
        }
        if (!v.hasMarket()) {
            if (loading) {
                addText(rows, tr("loading"), C_MUTED, 0, inner, 0, 1);
            }
            return;
        }
        addText(rows, Component.literal("[" + v.grade() + "] ").withColor(gradeColor(v.grade())).append(summaryLine()),
                C_TEXT, 0, inner, 0, 1);
        DealMath.Lot best = v.best();
        if (best != null) {
            addText(rows, tr("compact_best", sellerName(best), unitPrice(best.unit()),
                    percent(best.unit() / v.here().unit() - 1)), C_WARN, 1, inner, 0, 1);
        }
    }

    /**
     * Строка текста, которая переносится по словам, если не помещается (до {@code maxLines} строк;
     * дальше — многоточие).
     */
    private void addText(List<Row> rows, Component c, int color, int priority, int inner) {
        addText(rows, c, color, priority, inner, 0, 3);
    }

    private void addText(List<Row> rows, Component c, int color, int priority, int inner, int topPad, int maxLines) {
        List<net.minecraft.util.FormattedCharSequence> lines = font.split(c, inner);
        if (lines.size() > maxLines) {
            List<net.minecraft.util.FormattedCharSequence> cut = new ArrayList<>(lines.subList(0, maxLines - 1));
            // последняя строка — всё оставшееся с многоточием
            String rest = c.getString();
            int used = 0;
            for (var l : cut) {
                StringBuilder sb = new StringBuilder();
                l.accept((i, style, cp) -> {
                    sb.appendCodePoint(cp);
                    return true;
                });
                used += sb.length();
            }
            rest = rest.substring(Math.min(rest.length(), used)).stripLeading();
            cut.add(clip(Component.literal(rest).withStyle(c.getStyle()), inner).getVisualOrderText());
            lines = cut;
        }
        List<net.minecraft.util.FormattedCharSequence> finalLines = lines;
        int n = Math.max(1, lines.size());
        rows.add(new Row(topPad + n * LINE, priority, p -> {
            for (int i = 0; i < finalLines.size(); i++) {
                g.text(font, finalLines.get(i), p[0], p[1] + topPad + i * LINE, color, false);
            }
        }));
    }

    // --- строки ---

    private Component verdictLine(DealMath.Verdict v) {
        MutableComponent c = tr("verdict." + v.grade().name().toLowerCase(Locale.ROOT)).withColor(gradeColor(v.grade()));
        if (v.competitors().size() >= 2) {
            c.append(Component.literal(" · ").withColor(C_DIM))
                    .append(tr("beats", Math.round(v.beatShare() * 100)).withColor(C_TEXT));
        } else if (!Double.isNaN(v.vsWeek())) {
            c.append(Component.literal(" · ").withColor(C_DIM))
                    .append(tr("vs_week", signedPercent(v.vsWeek())).withColor(deltaColor(v.vsWeek())));
        }
        return c;
    }

    private Component summaryLine() {
        DealMath.Verdict v = verdict;
        MutableComponent c = tr("verdict." + v.grade().name().toLowerCase(Locale.ROOT)).withColor(gradeColor(v.grade()));
        if (!v.competitors().isEmpty()) {
            c.append(Component.literal(" · ")).append(tr("rank_short", v.rank(), v.total()).withColor(C_MUTED));
        }
        if (!Double.isNaN(v.vsMedian())) {
            c.append(Component.literal(" · ")).append(Component.literal(signedPercent(v.vsMedian()))
                    .withColor(deltaColor(v.vsMedian())));
        }
        return c;
    }

    private Component soldOutSummary() {
        DealMath.Verdict v = verdict;
        MutableComponent c = tr("sold_out_short");
        if (v.hasMarket() && !v.competitors().isEmpty()) {
            DealMath.Lot first = v.competitors().getFirst();
            c.append(Component.literal(" · ")).append(tr("compact_best", sellerName(first), unitPrice(first.unit()),
                    signedPercent(first.unit() / v.here().unit() - 1)));
        }
        return c;
    }

    private Component marketLine(DealMath.Verdict v) {
        return tr("market_line", v.competitors().size(), unitPrice(v.competitors().getFirst().unit()), unitPrice(v.median()));
    }

    private Component rankLine(DealMath.Verdict v) {
        MutableComponent c = tr("rank", v.rank(), v.total());
        if (v.same() > 0) {
            c.append(tr("rank_same", v.same()));
        }
        c.append(Component.literal(" · ")).append(tr("median", unitPrice(v.median())))
                .append(Component.literal(" " + signedPercent(v.vsMedian())).withColor(deltaColor(v.vsMedian())));
        return c;
    }

    private Component spreadLine(DealMath.Verdict v) {
        List<Component> parts = new ArrayList<>();
        if (v.competitors().size() >= 4) {
            parts.add(tr("iqr", price(v.q1()), unitPrice(v.q3())));
        }
        if (!Double.isNaN(v.zScore())) {
            parts.add(Component.literal(String.format(Locale.ROOT, "z = %+.1fσ", v.zScore()))
                    .withColor(deltaColor(v.zScore())));
        }
        if (!Double.isNaN(v.vsWeek())) {
            parts.add(tr("vs_week", signedPercent(v.vsWeek())).withColor(deltaColor(v.vsWeek())));
        }
        return join(parts);
    }

    private Component cheapestLine(DealMath.Verdict v) {
        DealMath.Lot next = v.nextPricier();
        if (v.same() > 0) {
            return tr("cheapest_tied", v.same());
        }
        return next == null ? tr("cheapest") : tr("cheapest_next", sellerName(next), unitPrice(next.unit()),
                signedPercent(next.unit() / v.here().unit() - 1));
    }

    private Component fillLine(DealMath.Fill fill) {
        String qty = PriceAdvisor.quantityText(fill.qty(), maxStack);
        if (fill.saving() >= 0.5) {
            return tr("fill_saving", qty, money(fill.here()), money(fill.market()), money(fill.saving()), fill.sellers());
        }
        return tr("fill_best", qty, money(fill.here()));
    }

    private Component walletLine(DealMath.Verdict v) {
        int here = DealMath.affordable(wallet, v.here().packPrice());
        String pack = PriceAdvisor.quantityText(v.here().pack(), maxStack);
        if (wallet <= 0) {
            return tr("wallet_empty", pack, money(v.here().packPrice()));
        }
        DealMath.Lot best = v.best();
        if (best != null) {
            int items = (int) Math.floor(wallet / best.unit());
            return tr("wallet_best", money(wallet), here, pack, items, sellerName(best));
        }
        return tr("wallet", money(wallet), here, pack);
    }

    private Component trendAdvice() {
        if (trend == null || Math.abs(trend) < 0.05) {
            return null;
        }
        String pct = Math.round(Math.abs(trend) * 100) + "%";
        return trend < 0 ? tr("trend_down", pct).withColor(C_INFO) : tr("trend_up", pct).withColor(C_WARN);
    }

    // --- отрисовка частей ---

    private void drawHeader(int[] p, int inner) {
        int x = p[0];
        int y = p[1];
        headerRect = new Rect(x - PAD, y - PAD, inner + PAD * 2, HEADER_H + PAD);
        int badge = 22;
        DealMath.Grade grade = rated() && !minimal() ? verdict.grade() : null;
        int right = x + inner;
        if (grade != null) {
            int bx = right - badge;
            int color = gradeColor(grade);
            g.fill(bx, y, bx + badge, y + badge, (color & 0x00FFFFFF) | 0x50000000);
            g.outline(bx, y, badge, badge, color);
            g.pose().pushMatrix();
            g.pose().translate(bx + badge / 2f, y + badge / 2f);
            g.pose().scale(2f, 2f);
            String letter = grade.name();
            g.text(font, Component.literal(letter), -font.width(letter) / 2, -4, color, true);
            g.pose().popMatrix();
            String score = Math.round(verdict.score()) + "";
            int sw = font.width(score);
            g.text(font, Component.literal(score).withColor(color), bx - sw - 3, y + 2, color, false);
            g.text(font, Component.literal("/100"), bx - font.width("/100") - 3, y + 12, C_DIM, false);
            right = bx - Math.max(sw, font.width("/100")) - 6;
        }
        if (!icon.isEmpty()) {
            g.item(icon, x, y + 3);
        }
        int tx = x + 20;
        int tw = right - tx;
        Component name = key == null ? tr("title") : Component.literal(SignNames.displayName(key));
        g.text(font, clip(name, tw), tx, y + 1, C_TEXT, false);
        MutableComponent sub;
        if (offerText != null && verdict != null) {
            sub = Component.literal(offerText).withColor(C_INFO).append(Component.literal(" · ").withColor(C_DIM))
                    .append(Component.literal(unitPrice(verdict.here().unit())).withColor(C_MUTED));
        } else {
            sub = tr("title").withColor(C_MUTED);
        }
        g.text(font, clip(sub, tw), tx, y + 12, C_MUTED, false);
        if (!collapsed) {
            g.fill(x, y + HEADER_H - 2, x + inner, y + HEADER_H - 1, TradeScreenTheme.ROW_BORDER);
        }
        String arrow = collapsed ? "▸" : "▾";
        if (headerRect.contains(mouseX, mouseY)) {
            g.text(font, Component.literal(arrow), x - 4, y + 1, C_DIM, false);
        }
    }

    private void drawHistogram(int[] p, int inner, DealMath.Verdict v) {
        int x0 = p[0];
        int y0 = p[1] + 7;
        int h = HIST_H;
        g.fill(x0, y0, x0 + inner, y0 + h, 0x40000000);
        double lo = v.histLo();
        double hi = v.histHi();
        // межквартильный размах — «нормальные» цены
        if (v.competitors().size() >= 4) {
            int a = x0 + (int) Math.round(DealMath.position(v.q1(), lo, hi) * (inner - 1));
            int b = x0 + (int) Math.round(DealMath.position(v.q3(), lo, hi) * (inner - 1));
            g.fill(a, y0, Math.max(a + 1, b + 1), y0 + h, 0x2080C8FF);
        }
        int[] hist = v.histogram();
        int max = 1;
        for (int c : hist) {
            max = Math.max(max, c);
        }
        int bw = inner / DealMath.HISTOGRAM_BINS;
        int offset = (inner - bw * DealMath.HISTOGRAM_BINS) / 2;
        double hereT = DealMath.position(v.here().unit(), lo, hi);
        int hereBin = DealMath.bin(v.here().unit(), lo, hi);
        for (int i = 0; i < hist.length; i++) {
            if (hist[i] == 0) {
                continue;
            }
            int bh = Math.max(2, (int) Math.round((double) hist[i] / max * (h - 4)));
            int bx = x0 + offset + i * bw;
            int color = i < hereBin ? 0xFFE07050 : i == hereBin ? 0xFFD8D8D8 : 0xFF4FAF6A;
            g.fill(bx, y0 + h - bh, bx + Math.max(1, bw - 1), y0 + h, color);
        }
        // медиана
        if (!Double.isNaN(v.median())) {
            int mx = x0 + (int) Math.round(DealMath.position(v.median(), lo, hi) * (inner - 1));
            for (int y = y0; y < y0 + h; y += 2) {
                g.fill(mx, y, mx + 1, y + 1, 0xFFFFC850);
            }
        }
        // эта бочка
        int hx = x0 + (int) Math.round(hereT * (inner - 1));
        g.fill(hx, y0 - 1, hx + 1, y0 + h + 1, 0xFFFFFFFF);
        int tw = font.width("▼");
        int tx = Math.max(x0, Math.min(x0 + inner - tw, hx - tw / 2 + 1));
        g.text(font, Component.literal("▼"), tx, y0 - 8, C_TEXT, false);
        // подписи шкалы
        int ly = y0 + h + 2;
        g.text(font, Component.literal(price(lo)), x0, ly, C_DIM, false);
        String hiText = price(hi);
        g.text(font, Component.literal(hiText), x0 + inner - font.width(hiText), ly, C_DIM, false);
        Component legend = tr("hist_legend");
        g.text(font, legend, x0 + (inner - font.width(legend)) / 2, ly, C_DIM, false);
        if (new Rect(x0, y0, inner, h).contains(mouseX, mouseY)) {
            int bin = (int) Math.min(DealMath.HISTOGRAM_BINS - 1, Math.max(0, (mouseX - x0 - offset) / Math.max(1, bw)));
            double from = Math.exp(Math.log(lo) + (Math.log(hi) - Math.log(lo)) * bin / DealMath.HISTOGRAM_BINS);
            double to = Math.exp(Math.log(lo) + (Math.log(hi) - Math.log(lo)) * (bin + 1) / DealMath.HISTOGRAM_BINS);
            tooltip(tr("hist_tip", price(from), unitPrice(to), hist[bin]));
        }
    }

    private void drawSparkline(int[] p, int inner, DealMath.Verdict v) {
        int x0 = p[0];
        int y0 = p[1] + 2;
        int h = SPARK_H;
        g.fill(x0, y0, x0 + inner, y0 + h, 0x40000000);
        double lo = v.here().unit();
        double hi = v.here().unit();
        for (SignMarket.Point pt : history) {
            lo = Math.min(lo, Math.min(pt.median(), pt.min()));
            hi = Math.max(hi, pt.median());
        }
        if (hi - lo < hi * 0.02) {
            hi *= 1.05;
            lo *= 0.95;
        }
        Component label = tr("week_chart");
        int labelW = font.width(label) + 4;
        int px = x0 + 2;
        int pw = inner - labelW - 4;
        int py = y0 + 2;
        int ph = h - 4;
        long t0 = history.getFirst().t();
        long t1 = Math.max(t0 + 1, history.getLast().t());
        int hy = yOf(v.here().unit(), lo, hi, py, ph);
        for (int i = 0; i < pw; i += 3) {
            g.fill(px + i, hy, px + Math.min(pw, i + 2), hy + 1, 0xC0FFFFFF);
        }
        int prevX = -1;
        int prevY = 0;
        int prevMinY = 0;
        for (SignMarket.Point pt : history) {
            int x = px + (int) Math.round((double) (pt.t() - t0) / (t1 - t0) * pw);
            int y = yOf(pt.median(), lo, hi, py, ph);
            int my = yOf(pt.min(), lo, hi, py, ph);
            if (prevX >= 0) {
                line(prevX, prevMinY, x, my, 0x7055DD77);
                line(prevX, prevY, x, y, 0xFF6FB7FF);
            }
            prevX = x;
            prevY = y;
            prevMinY = my;
        }
        g.text(font, label, x0 + inner - labelW + 2, y0 + 2, C_DIM, false);
        String hiText = price(hi);
        g.text(font, Component.literal(hiText), x0 + inner - font.width(hiText) - 2, y0 + h - 9, C_DIM, false);
        if (new Rect(x0, y0, inner, h).contains(mouseX, mouseY)) {
            tooltip(tr("week_tip.median").withColor(0xFF6FB7FF), tr("week_tip.min").withColor(C_GOOD),
                    tr("week_tip.here", unitPrice(v.here().unit())));
        }
    }

    private void drawAlternative(int[] p, int inner, int index, DealMath.Lot lot) {
        Rect r = new Rect(p[0] - 2, p[1] - 1, inner + 4, LINE + 1);
        altHits.add(new AltHit(r, lot));
        boolean hover = r.contains(mouseX, mouseY);
        if (hover) {
            TradeScreenTheme.surface(g, r.x(), r.y(), r.w(), r.h(), TradeScreenTheme.highlightFill(false, true), 0);
        }
        String delta = signedPercent(lot.unit() / verdict.here().unit() - 1);
        MutableComponent left = Component.literal(index < 0 ? "" : (index + 1) + ". ").withColor(C_DIM)
                .append(Component.literal(sellerName(lot)).withColor(hover ? C_TEXT : C_MUTED))
                .append(Component.literal(" " + unitPrice(lot.unit())).withColor(C_GOOD))
                .append(Component.literal(" " + delta).withColor(C_GOOD));
        Component where = Component.literal(direction(lot) + " " + distance(lot) + tr("blocks").getString()).withColor(C_INFO);
        int ww = font.width(where);
        g.text(font, clip(left, inner - ww - 4), p[0], p[1], C_TEXT, false);
        g.text(font, where, p[0] + inner - ww, p[1], C_INFO, false);
        if (hover) {
            List<Component> tip = new ArrayList<>();
            tip.add(Component.literal(sellerName(lot)).withColor(C_TEXT));
            if (lot.pack() > 0) {
                tip.add(tr("tip.offer", PriceAdvisor.quantityText(lot.pack(), maxStack), money(lot.packPrice())));
            }
            tip.add(tr("tip.unit", unitPrice(lot.unit()), delta));
            tip.add(tr("tip.stock", lot.count()));
            tip.add(tr("tip.pos", lot.x(), lot.y(), lot.z()));
            tip.add(tr("tip.seen", age(lot.ageSeconds())));
            double save = (verdict.here().unit() - lot.unit()) * verdict.here().pack();
            if (save >= 0.5 && !soldOut()) {
                tip.add(tr("tip.save", money(save), PriceAdvisor.quantityText(verdict.here().pack(), maxStack)).withColor(C_GOOD));
            }
            tip.add(tr("tip.click").withColor(C_DIM));
            tooltip(tip.toArray(Component[]::new));
        }
    }

    private void drawFooter(int[] p, int inner) {
        int y = p[1] + 3;
        g.fill(p[0], p[1] + 1, p[0] + inner, p[1] + 2, 0x40FFFFFF);
        int n = DealStats.barrels();
        if (n == 0) {
            g.text(font, clip(tr("session_none"), inner), p[0], y, C_DIM, false);
            return;
        }
        MutableComponent c = tr("session", n).withColor(C_DIM);
        for (DealMath.Grade grade : DealMath.Grade.values()) {
            int count = DealStats.grade(grade);
            if (count > 0) {
                c.append(Component.literal(" " + grade.name() + count).withColor(gradeColor(grade)));
            }
        }
        Component line = c;
        g.text(font, clip(line, inner), p[0], y, C_DIM, false);
        Rect r = new Rect(p[0], y - 1, inner, LINE);
        if (r.contains(mouseX, mouseY)) {
            List<Component> tip = new ArrayList<>();
            tip.add(tr("session_tip.title"));
            tip.add(tr("session_tip.barrels", n));
            tip.add(tr("session_tip.overpay", money(DealStats.overpaySpotted())));
            if (DealStats.bestKey() != null) {
                tip.add(tr("session_tip.best", SignNames.displayName(DealStats.bestKey()),
                        signedPercent(DealStats.bestVsMedian())).withColor(C_GOOD));
            }
            tooltip(tip.toArray(Component[]::new));
        }
    }

    // =============================================================================================
    // Отрисовка и мышь
    // =============================================================================================

    @Override
    protected void extractWidgetRenderState(GuiGraphicsExtractor graphics, int mx, int my, float partialTick) {
        refresh();
        g = graphics;
        realMouseX = mx;
        realMouseY = my;
        headerRect = null;
        altHits.clear();
        Placement pl = status == Status.WAITING || uninformative() ? null : place();
        if (pl == null) {
            setSize(0, 0);
            g = null;
            return;
        }
        Rect r = pl.area();
        float s = (float) scale;
        setX(pl.x());
        setY(pl.y());
        setSize((int) Math.ceil(r.w() * s), (int) Math.ceil(r.h() * s));
        // всё ниже рисуется в координатах панели: (0, 0) — её угол, масштаб применяет pose
        mouseX = (int) Math.floor((mx - pl.x()) / scale);
        mouseY = (int) Math.floor((my - pl.y()) / scale);
        g.pose().pushMatrix();
        g.pose().translate(pl.x(), pl.y());
        g.pose().scale(s, s);
        // скруглённая подложка, как у окон настроек и «Моих бочек»; при перетаскивании рамка подсвечивается
        PanelKit.background(g, 0, 0, r.w(), r.h(), pressed && moved);
        int pad = pad();
        int[] cursor = {pad, pad};
        int maxH = compact && offsetX == 0 && offsetY == 0 ? r.h() : (int) ((screen.height - 8) / scale);
        for (Row row : fit(rows(r.w()), maxH, pad)) {
            row.draw().accept(new int[]{cursor[0], cursor[1]});
            cursor[1] += row.height();
        }
        g.pose().popMatrix();
        if (headerRect != null && headerRect.contains(mouseX, mouseY) && !pressed) {
            if (minimal()) {
                tooltip(tr("controls.move").withColor(C_MUTED), tr("controls.zoom", Math.round(scale * 100)).withColor(C_MUTED),
                        tr("controls.reset").withColor(C_MUTED));
            } else {
                tooltip(tr("controls.move").withColor(C_MUTED), tr("controls.zoom", Math.round(scale * 100)).withColor(C_MUTED),
                        tr("controls.reset").withColor(C_MUTED), tr("controls.collapse").withColor(C_MUTED));
            }
        }
        g = null;
    }

    // --- мышь: события Fabric приходят раньше, чем окно бочки успеет взять или выбросить предмет ---

    /** @return true, если нажатие на панели (тогда инвентарь его не получает) */
    boolean panelPress(MouseButtonEvent event) {
        if (!isMouseOver(event.x(), event.y())) {
            return false;
        }
        if (event.button() == InputConstants.MOUSE_BUTTON_RIGHT) {
            offsetX = 0;
            offsetY = 0;
            scale = 1;
            dirty = true;
            playDownSound(Minecraft.getInstance().getSoundManager());
        } else if (event.button() == InputConstants.MOUSE_BUTTON_LEFT) {
            pressed = true;
            moved = false;
            pressX = event.x();
            pressY = event.y();
            startOffsetX = offsetX;
            startOffsetY = offsetY;
        }
        return true;
    }

    boolean panelDrag(MouseButtonEvent event) {
        if (!pressed) {
            return false;
        }
        double dx = event.x() - pressX;
        double dy = event.y() - pressY;
        if (!moved && dx * dx + dy * dy >= DRAG_THRESHOLD * DRAG_THRESHOLD) {
            moved = true;
        }
        if (moved) {
            offsetX = startOffsetX + (int) Math.round(dx);
            offsetY = startOffsetY + (int) Math.round(dy);
        }
        return true;
    }

    boolean panelRelease(MouseButtonEvent event) {
        if (!pressed) {
            return false;
        }
        pressed = false;
        if (moved) {
            dirty = true;
            // если панель упёрлась в край, запоминаем то место, где её видно
            Placement pl = place();
            if (pl != null) {
                offsetX += pl.x() - getX();
                offsetY += pl.y() - getY();
            }
            return true;
        }
        click((pressX - getX()) / scale, (pressY - getY()) / scale);
        return true;
    }

    boolean panelScroll(double mx, double my, double amount) {
        if (amount == 0 || !isMouseOver(mx, my)) {
            return false;
        }
        double next = Math.round(scale * Math.pow(1.1, Math.signum(amount)) * 20) / 20.0;
        scale = Math.max(MIN_SCALE, Math.min(MAX_SCALE, next));
        dirty = true;
        return true;
    }

    /** Клик без перетаскивания: в координатах панели. */
    private void click(double x, double y) {
        for (AltHit hit : altHits) {
            if (hit.rect().contains(x, y)) {
                DealMath.Lot lot = hit.lot();
                BarrelHighlight.show(new BlockPos(lot.x(), lot.y(), lot.z()));
                playDownSound(Minecraft.getInstance().getSoundManager());
                return;
            }
        }
        if (headerRect != null && headerRect.contains(x, y) && !minimal()) {
            collapsed = !collapsed;
            playDownSound(Minecraft.getInstance().getSoundManager());
        }
    }

    /** Окно бочки закрыто: сохраняем место и размер панели, если их меняли. */
    void panelClosed() {
        if (!dirty) {
            return;
        }
        dirty = false;
        int x = offsetX;
        int y = offsetY;
        double s = scale;
        try {
            ru.sink_q.ppltrades.PpltradesConfig.applyChanges(c -> {
                c.dealPanelX = x;
                c.dealPanelY = y;
                c.dealPanelScale = s;
            });
        } catch (java.io.IOException e) {
            ru.sink_q.ppltrades.Ppltrades.LOGGER.warn("Не удалось сохранить место панели оценки сделки");
        }
    }

    @Override
    public boolean isMouseOver(double mx, double my) {
        return visible && getWidth() > 0 && mx >= getX() && mx < getRight() && my >= getY() && my < getBottom();
    }

    @Override
    public void setFocused(boolean focused) {
        // фокус не забираем: клавиши остаются у инвентаря
    }

    @Override
    public boolean isFocused() {
        return false;
    }

    @Override
    protected void updateWidgetNarration(NarrationElementOutput output) {
    }

    // =============================================================================================
    // Мелочи
    // =============================================================================================

    private void tooltip(Component... lines) {
        g.setComponentTooltipForNextFrame(font, List.of(lines), realMouseX, realMouseY);
    }

    private void text(int[] p, Component c, int color) {
        g.text(font, c, p[0], p[1], color, false);
    }

    private void wrap(int[] p, Component c, int width, int color, int maxLines) {
        var lines = font.split(c, width);
        for (int i = 0; i < Math.min(maxLines, lines.size()); i++) {
            g.text(font, lines.get(i), p[0], p[1] + i * LINE, color, false);
        }
    }

    private Component clip(Component c, int width) {
        return PanelKit.clip(font, c, width);
    }

    private static Component join(List<Component> parts) {
        if (parts.isEmpty()) {
            return null;
        }
        MutableComponent out = Component.empty();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                out.append(Component.literal(" · ").withColor(C_DIM));
            }
            out.append(parts.get(i));
        }
        return out;
    }

    private static MutableComponent tr(String key, Object... args) {
        return Component.translatable("ppltrades.deal." + key, args);
    }

    private String sellerName(DealMath.Lot lot) {
        return lot.seller() == null ? tr("unknown_seller").getString() : lot.seller();
    }

    private String direction(DealMath.Lot lot) {
        var player = Minecraft.getInstance().player;
        if (player == null) {
            return "";
        }
        double dx = lot.x() + 0.5 - player.getX();
        double dz = lot.z() + 0.5 - player.getZ();
        if (dx * dx + dz * dz < 4) {
            return "•";
        }
        // yaw 0 — на юг (+Z), рост yaw — поворот вправо
        double target = Math.toDegrees(Math.atan2(-dx, dz));
        double rel = net.minecraft.util.Mth.wrapDegrees(target - player.getYRot());
        int sector = Math.floorMod((int) Math.round(rel / 45), 8);
        return new String[]{"↑", "↑→", "→", "↓→", "↓", "↓←", "←", "↑←"}[sector];
    }

    private String distance(DealMath.Lot lot) {
        var player = Minecraft.getInstance().player;
        if (player == null) {
            return "?";
        }
        double d = Math.sqrt(player.distanceToSqr(lot.x() + 0.5, lot.y() + 0.5, lot.z() + 0.5));
        return Long.toString(Math.round(d));
    }

    private Component age(long seconds) {
        if (seconds < 3600) {
            return tr("age.min", Math.max(1, seconds / 60));
        }
        if (seconds < 86_400) {
            return tr("age.hour", seconds / 3600);
        }
        return tr("age.day", seconds / 86_400);
    }

    /** Цена за штуку (или за стак, см. {@link #perStack}) в валюте из настроек, без «/шт». */
    private String price(double unit) {
        return ru.sink_q.ppltrades.PriceDisplay.amount(perStack ? unit * maxStack : unit);
    }

    /** То же с единицей: «44 алм/шт», «1 АБ + 2 алм/ст». */
    private String unitPrice(double unit) {
        return ru.sink_q.ppltrades.PriceDisplay.perUnit(perStack ? unit * maxStack : unit, perStack);
    }

    /** Сумма в валюте из настроек: «180 алм», «20 АБ», «2 АБ + 3 алм». */
    private static String money(double diamonds) {
        return ru.sink_q.ppltrades.PriceDisplay.amount(diamonds);
    }

    private static String signedPercent(double delta) {
        if (Double.isNaN(delta)) {
            return "";
        }
        long pct = Math.round(delta * 100);
        return pct == 0 ? "±0%" : (pct > 0 ? "+" : "−") + Math.abs(pct) + "%";
    }

    private static String percent(double delta) {
        return signedPercent(delta);
    }

    /** Для покупателя дешевле — хорошо (зелёный), дороже — плохо. */
    private static int deltaColor(double delta) {
        return delta <= -0.03 ? C_GOOD : delta >= 0.03 ? C_BAD : C_MUTED;
    }

    static int gradeColor(DealMath.Grade grade) {
        return switch (grade) {
            case S -> 0xFFFFD700;
            case A -> 0xFF55DD77;
            case B -> 0xFFA8E05A;
            case C -> 0xFFE0D050;
            case D -> 0xFFFF9A40;
            case F -> 0xFFFF5555;
        };
    }

    private static int yOf(double v, double lo, double hi, int py, int ph) {
        double t = (v - lo) / (hi - lo);
        return py + ph - (int) Math.round(Math.max(0, Math.min(1, t)) * ph);
    }

    private void line(int x1, int y1, int x2, int y2, int color) {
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
}
