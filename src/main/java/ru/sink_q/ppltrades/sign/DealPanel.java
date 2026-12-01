package ru.sink_q.ppltrades.sign;

import com.mojang.blaze3d.platform.InputConstants;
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
    private static final int PAD = 5;
    private static final int LINE = 10;
    private static final int MAX_WIDTH = 236;
    private static final int MIN_WIDTH = 168;
    private static final int HEADER_H = 26;
    private static final int HIST_H = 26;
    private static final int SPARK_H = 24;
    private static final int CHEST_WIDTH = 176;

    private static final int C_BG = 0xE0101418;
    private static final int C_BORDER = 0xFF3C4650;
    private static final int C_TEXT = 0xFFFFFFFF;
    private static final int C_MUTED = 0xFFA0A8B0;
    private static final int C_DIM = 0xFF6A737C;
    private static final int C_GOOD = 0xFF55DD77;
    private static final int C_BAD = 0xFFFF6060;
    private static final int C_WARN = 0xFFFFC850;
    private static final int C_INFO = 0xFF80C8FF;
    private static final int C_HOVER = 0x30FFFFFF;

    /** Свёрнута ли панель: запоминается до перезапуска игры. */
    private static boolean collapsed;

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
    private DealMath.Verdict verdict;
    private boolean loading;
    private Double weekMedian;
    private Double trend;
    private List<SignMarket.Point> history = List.of();
    private int wallet;

    // --- отрисовка ---
    private GuiGraphicsExtractor g;
    private int mouseX;
    private int mouseY;
    private Rect headerRect;
    private final List<AltHit> altHits = new ArrayList<>();
    private boolean compact;
    private Component flash;
    private long flashUntil;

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
        widgets.add(new DealPanel(screen, barrel));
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
        wallet = diamonds;
        String player = mc.getUser().getName();

        // содержимое бочки по ключам цены (без алмазов — это оплата)
        Container container = menu.getContainer();
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, ItemStack> samples = new HashMap<>();
        Map<String, List<Integer>> slots = new HashMap<>();
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty() || stack.is(Items.DIAMOND) || stack.is(Items.DIAMOND_BLOCK)) {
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

        if (counts.isEmpty()) {
            status = Status.NO_ITEM;
            key = null;
            verdict = null;
            return;
        }
        // товар: тот из бочки, о котором написано на табличке; иначе — которого больше всего
        String chosen = null;
        if (!parts.name().isEmpty()) {
            for (ItemNameIndex.Match m : SignNames.index().search(parts.name(), false, SignNames::popularity, 6)) {
                if (counts.containsKey(m.key()) && m.score() >= 0.4) {
                    chosen = m.key();
                    break;
                }
            }
        }
        if (chosen == null) {
            chosen = counts.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
        }
        if (!chosen.equals(key)) {
            key = chosen;
        }
        ItemStack sample = samples.get(key);
        icon = sample.copyWithCount(1);
        maxStack = sample.getMaxStackSize();
        Integer slotSize = BarrelMemory.uniformSlot(slots.get(key));
        int stock = counts.get(key);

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
        SignMarket.Data entry = SignMarket.get(key);
        loading = entry.listings == null && !entry.listingsFailed;
        history = entry.history == null ? List.of() : entry.history;

        int pack = offer == null ? -1 : offer.packSize(maxStack, slotSize);
        if (offer == null || pack <= 0) {
            status = Status.NO_PRICE;
            verdict = null;
            return;
        }
        DealMath.Here here = new DealMath.Here(offer.priceDiamonds() / pack, pack, stock,
                barrelPos.getX(), barrelPos.getY(), barrelPos.getZ());
        verdict = DealMath.evaluate(here, SignMarket.dealLots(entry), player, weekMedian);
        status = Status.READY;
        if (!loading && !own) {
            DealStats.record(barrelPos.toShortString() + "|" + key + "|" + here.unit(), key, verdict);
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

    private Rect place() {
        int sw = screen.width;
        int sh = screen.height;
        int chestH = 114 + menu.getRowCount() * 18;
        int left = (sw - CHEST_WIDTH) / 2;
        int top = (sh - chestH) / 2;
        int leftSpace = left - 10;
        int rightSpace = sw - (left + CHEST_WIDTH) - 10;
        compact = false;
        int w;
        int x;
        if (leftSpace >= MIN_WIDTH) {
            w = Math.min(MAX_WIDTH, leftSpace);
            x = left - 6 - w;
        } else if (rightSpace >= MIN_WIDTH) {
            w = Math.min(MAX_WIDTH, rightSpace);
            x = left + CHEST_WIDTH + 6;
        } else {
            compact = true;
            w = CHEST_WIDTH;
            int h = measure(w, top - 6);
            if (h <= 0 || top - 4 - h < 2) {
                return null;
            }
            return new Rect(left, top - 4 - h, w, h);
        }
        int h = measure(w, sh - 8);
        if (h <= 0) {
            return null;
        }
        int y = Math.max(4, Math.min(top, sh - 4 - h));
        return new Rect(x, y, w, h);
    }

    private int measure(int w, int maxH) {
        int h = PAD * 2;
        for (Row r : fit(rows(w), maxH)) {
            h += r.height();
        }
        return h > maxH ? -1 : h;
    }

    /** Убирает наименее важные строки, пока панель не поместится по высоте. */
    private static List<Row> fit(List<Row> rows, int maxH) {
        List<Row> out = new ArrayList<>(rows);
        while (true) {
            int h = PAD * 2;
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
        int inner = w - PAD * 2;
        List<Row> rows = new ArrayList<>();
        if (status == Status.WAITING) {
            return rows;
        }
        if (compact) {
            compactRows(rows, inner);
            return rows;
        }
        rows.add(new Row(HEADER_H, 0, p -> drawHeader(p, inner)));
        if (collapsed) {
            if (verdict != null && verdict.hasMarket()) {
                rows.add(new Row(LINE, 0, p -> text(p, clip(summaryLine(), inner), C_MUTED)));
            }
            return rows;
        }
        switch (status) {
            case NO_ITEM -> rows.add(new Row(LINE, 0, p -> text(p, clip(tr("empty"), inner), C_MUTED)));
            case NO_PRICE -> rows.add(new Row(LINE * 2, 0, p -> wrap(p, tr(offer == null ? "no_price" : "bad_pack"),
                    inner, C_WARN, 2)));
            default -> readyRows(rows, inner);
        }
        if (flash != null && System.currentTimeMillis() < flashUntil) {
            Component f = flash;
            rows.add(new Row(LINE + 2, 0, p -> text(new int[]{p[0], p[1] + 2}, clip(f, inner), C_GOOD)));
        }
        return rows;
    }

    private void readyRows(List<Row> rows, int inner) {
        DealMath.Verdict v = verdict;
        if (own) {
            rows.add(new Row(LINE, 0, p -> text(p, clip(tr("own"), inner), C_INFO)));
        }
        if (!v.hasMarket()) {
            Component msg = tr(loading ? "loading" : "no_market");
            rows.add(new Row(LINE, 0, p -> text(p, clip(msg, inner), C_MUTED)));
            rows.add(new Row(LINE + 3, 9, p -> drawFooter(p, inner)));
            return;
        }
        // вердикт
        rows.add(new Row(LINE + 1, 0, p -> text(p, clip(verdictLine(v), inner), C_TEXT)));
        if (!v.competitors().isEmpty()) {
            rows.add(new Row(LINE + 1, 1, p -> text(p, clip(rankLine(v), inner), C_MUTED)));
            rows.add(new Row(HIST_H + 18, 3, p -> drawHistogram(p, inner, v)));
            Component spread = spreadLine(v);
            if (spread != null) {
                rows.add(new Row(LINE, 6, p -> text(p, clip(spread, inner), C_MUTED)));
            }
        }
        if (history.size() >= 2) {
            rows.add(new Row(SPARK_H + 3, 5, p -> drawSparkline(p, inner, v)));
        }
        // где дешевле
        if (!v.alternatives().isEmpty()) {
            rows.add(new Row(LINE + 3, 2, p -> text(new int[]{p[0], p[1] + 3},
                    clip(tr("cheaper_header", v.cheaper()), inner), C_WARN)));
            for (int i = 0; i < v.alternatives().size(); i++) {
                int index = i;
                rows.add(new Row(LINE + 1, 2 + i, p -> drawAlternative(p, inner, index, v.alternatives().get(index))));
            }
            if (v.overpayPerPack() >= 0.5) {
                rows.add(new Row(LINE, 2, p -> text(p, clip(tr("overpay", money(v.overpayPerPack()),
                        PriceAdvisor.quantityText(v.here().pack(), maxStack)), inner), C_BAD)));
            }
        } else if (v.competitors().size() >= 1) {
            rows.add(new Row(LINE + 3, 1, p -> text(new int[]{p[0], p[1] + 3}, clip(cheapestLine(v), inner), C_GOOD)));
        }
        // выкуп бочки и кошелёк
        DealMath.Fill fill = v.fill();
        if (fill != null && !own) {
            rows.add(new Row(LINE, 4, p -> text(p, clip(fillLine(fill), inner), C_MUTED)));
        }
        if (!own) {
            rows.add(new Row(LINE, 7, p -> text(p, clip(walletLine(v), inner), C_MUTED)));
        }
        Component trendLine = trendAdvice();
        if (trendLine != null) {
            rows.add(new Row(LINE, 8, p -> text(p, clip(trendLine, inner), C_MUTED)));
        }
        rows.add(new Row(LINE + 3, 9, p -> drawFooter(p, inner)));
    }

    private void compactRows(List<Row> rows, int inner) {
        if (status != Status.READY || verdict == null) {
            return;
        }
        DealMath.Verdict v = verdict;
        if (!v.hasMarket()) {
            if (loading) {
                rows.add(new Row(LINE, 0, p -> text(p, clip(tr("loading"), inner), C_MUTED)));
            }
            return;
        }
        rows.add(new Row(LINE, 0, p -> text(p, clip(Component.literal("[" + v.grade() + "] ").withColor(gradeColor(v.grade()))
                .append(summaryLine()), inner), C_TEXT)));
        DealMath.Lot best = v.best();
        if (best != null) {
            rows.add(new Row(LINE, 1, p -> text(p, clip(tr("compact_best", sellerName(best), price(best.unit()),
                    percent(best.unit() / v.here().unit() - 1)), inner), C_WARN)));
        }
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

    private Component rankLine(DealMath.Verdict v) {
        MutableComponent c = tr("rank", v.rank(), v.total());
        if (v.same() > 0) {
            c.append(tr("rank_same", v.same()));
        }
        c.append(Component.literal(" · ")).append(tr("median", price(v.median())))
                .append(Component.literal(" " + signedPercent(v.vsMedian())).withColor(deltaColor(v.vsMedian())));
        return c;
    }

    private Component spreadLine(DealMath.Verdict v) {
        List<Component> parts = new ArrayList<>();
        if (v.competitors().size() >= 4) {
            parts.add(tr("iqr", price(v.q1()), price(v.q3())));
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
        return next == null ? tr("cheapest") : tr("cheapest_next", sellerName(next), price(next.unit()),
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
            return tr("wallet_best", wallet, here, pack, items, sellerName(best));
        }
        return tr("wallet", wallet, here, pack);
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
        DealMath.Grade grade = verdict != null && verdict.hasMarket() ? verdict.grade() : null;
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
                    .append(Component.literal(price(verdict.here().unit()) + " " + tr("per_item").getString()).withColor(C_MUTED));
        } else {
            sub = tr("title").withColor(C_MUTED);
        }
        g.text(font, clip(sub, tw), tx, y + 12, C_MUTED, false);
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
        g.text(font, Component.literal("▼"), hx - font.width("▼") / 2 + 1, y0 - 8, C_TEXT, false);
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
            tooltip(tr("hist_tip", price(from), price(to), hist[bin]));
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
                    tr("week_tip.here", price(v.here().unit())));
        }
    }

    private void drawAlternative(int[] p, int inner, int index, DealMath.Lot lot) {
        Rect r = new Rect(p[0] - 2, p[1] - 1, inner + 4, LINE + 1);
        altHits.add(new AltHit(r, lot));
        boolean hover = r.contains(mouseX, mouseY);
        if (hover) {
            g.fill(r.x(), r.y(), r.right(), r.bottom(), C_HOVER);
        }
        String delta = signedPercent(lot.unit() / verdict.here().unit() - 1);
        MutableComponent left = Component.literal((index + 1) + ". ").withColor(C_DIM)
                .append(Component.literal(sellerName(lot)).withColor(hover ? C_TEXT : C_MUTED))
                .append(Component.literal(" " + price(lot.unit())).withColor(C_GOOD))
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
            tip.add(tr("tip.unit", price(lot.unit()), delta));
            tip.add(tr("tip.stock", lot.count()));
            tip.add(tr("tip.pos", lot.x(), lot.y(), lot.z()));
            tip.add(tr("tip.seen", age(lot.ageSeconds())));
            if (verdict.here().pack() > 0) {
                double save = (verdict.here().unit() - lot.unit()) * verdict.here().pack();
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
        mouseX = mx;
        mouseY = my;
        headerRect = null;
        altHits.clear();
        Rect r = status == Status.WAITING ? null : place();
        if (r == null) {
            setSize(0, 0);
            g = null;
            return;
        }
        setX(r.x());
        setY(r.y());
        setSize(r.w(), r.h());
        g.fill(r.x(), r.y(), r.right(), r.bottom(), C_BG);
        int border = verdict != null && verdict.hasMarket() && !compact ? (gradeColor(verdict.grade()) & 0x00FFFFFF) | 0x90000000
                : C_BORDER;
        g.outline(r.x(), r.y(), r.w(), r.h(), border);
        int[] cursor = {r.x() + PAD, r.y() + PAD};
        for (Row row : fit(rows(r.w()), compact ? r.h() : screen.height - 8)) {
            row.draw().accept(new int[]{cursor[0], cursor[1]});
            cursor[1] += row.height();
        }
        g = null;
    }

    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        if (event.button() != InputConstants.MOUSE_BUTTON_LEFT || !isMouseOver(event.x(), event.y())) {
            return false;
        }
        for (AltHit hit : altHits) {
            if (hit.rect().contains(event.x(), event.y())) {
                DealMath.Lot lot = hit.lot();
                BarrelHighlight.show(new BlockPos(lot.x(), lot.y(), lot.z()));
                flash = tr("highlighted", sellerName(lot), lot.x(), lot.y(), lot.z());
                flashUntil = System.currentTimeMillis() + 3000;
                playDownSound(Minecraft.getInstance().getSoundManager());
                return true;
            }
        }
        if (headerRect != null && headerRect.contains(event.x(), event.y())) {
            collapsed = !collapsed;
            playDownSound(Minecraft.getInstance().getSoundManager());
            return true;
        }
        return true; // клик по панели не должен выбрасывать предмет из курсора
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
        g.setComponentTooltipForNextFrame(font, List.of(lines), mouseX, mouseY);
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
        if (font.width(c) <= width) {
            return c;
        }
        String cut = font.plainSubstrByWidth(c.getString(), Math.max(0, width - font.width("…")));
        return Component.literal(cut + "…").withStyle(c.getStyle());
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
        return new String[]{"↑", "↗", "→", "↘", "↓", "↙", "←", "↖"}[sector];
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

    static String price(double unit) {
        return SignHintPanel.price(unit);
    }

    /** Сумма в алмазах: целые, если больше 10, иначе с десятыми. */
    private static String money(double diamonds) {
        if (Math.abs(diamonds) >= 10) {
            return Long.toString(Math.round(diamonds));
        }
        String s = String.format(Locale.ROOT, "%.1f", diamonds);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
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
