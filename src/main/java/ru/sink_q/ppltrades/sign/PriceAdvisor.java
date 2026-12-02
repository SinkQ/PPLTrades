package ru.sink_q.ppltrades.sign;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Рекомендация цены для таблички. Чистая логика: на вход — текущие лоты конкурентов и статистика.
 * <p>
 * Покупатель в ТЗ обычно идёт к самому дешёвому продавцу, поэтому скорость продажи определяется тем,
 * сколько конкурентов дешевле тебя. Ползунок от 0 до 1 плавно двигает цену от «распродать быстро»
 * (чуть дешевле самого дешёвого) через «оптимально» (около 30-го перцентиля лотов, ты среди первых, но
 * без демпинга) до «максимум» (медиана лотов: дороже, но продаваться будет медленнее).
 */
public final class PriceAdvisor {
    /** Лоты старше этого считаем неактуальными. */
    static final long ACTIVE_SECONDS = 3 * 86_400L;
    public static final double FAST_AT = 0.15;
    public static final double OPTIMAL_AT = 0.5;
    public static final double MAX_AT = 0.85;

    /** Лот конкурента: цена за 1 предмет в алмазах. */
    /** @param packSize партия на табличке конкурента (64 для «1 ст - 3 алм») или 0, если неизвестна */
    public record Lot(double unitPrice, int count, long ageSeconds, String seller, boolean sameBarrel, int packSize) {
        public Lot(double unitPrice, int count, long ageSeconds, String seller, boolean sameBarrel) {
            this(unitPrice, count, ageSeconds, seller, sameBarrel, 0);
        }
    }

    /** @param trend изменение недельной медианы относительно прошлой недели (0.1 = +10%) или null */
    public record Market(List<Lot> lots, Double weekMedian, Double trend) {
    }

    /** Три опорные точки ползунка и края шкалы, цены за 1 предмет. */
    /**
     * @param active      цены всех живых конкурентов (для «дешевле N из M»)
     * @param marketPacks партии, которыми торгуют конкуренты, от самой популярной
     * @param cheapest    самый дешёвый конкурент без аномально дешёвых лотов
     * @param outliers    сколько лотов не учтено как аномально дешёвые или дорогие
     * @param queue       живые лоты конкурентов по возрастанию цены: покупатель идёт к самому дешёвому,
     *                    поэтому лот продаётся, когда раскуплено всё, что дешевле него
     */
    public record Anchors(double low, double fast, double optimal, double max, double high,
                          List<Double> active, boolean fromListings, List<Integer> marketPacks,
                          double cheapest, int outliers, List<Lot> queue) {
        /** Самая популярная партия у конкурентов или null. */
        public Integer typicalPack() {
            return marketPacks.isEmpty() ? null : marketPacks.getFirst();
        }
    }

    public enum Speed { FASTEST, FAST, MEDIUM, SLOW, VERY_SLOW }

    /**
     * @param cheaper      сколько активных лотов дешевле, {@code pricier} — дороже
     * @param aheadItems   сколько предметов продаётся дешевле: их раскупят раньше
     * @param aheadSellers у скольких продавцов
     */
    public record Position(int cheaper, int same, int pricier, int aheadItems, int aheadSellers, Speed speed) {
        public int total() {
            return cheaper + same + pricier;
        }
    }

    /** Партия и цена за неё в целых алмазах. */
    public record Quote(int pack, int price) {
        public double unit() {
            return (double) price / pack;
        }
    }

    private PriceAdvisor() {
    }

    /** Цены активных конкурентов по возрастанию (без своих лотов и этой же бочки). */
    public static List<Double> active(List<Lot> lots, String playerName) {
        return activeLots(lots, playerName).stream().map(Lot::unitPrice).toList();
    }

    /** Живые лоты конкурентов по возрастанию цены. */
    public static List<Lot> activeLots(List<Lot> lots, String playerName) {
        List<Lot> out = new ArrayList<>();
        for (Lot lot : lots) {
            // Пустая бочка (или меньше одной партии) — не конкурент: купить у него нечего.
            if (!inStock(lot) || lot.ageSeconds() > ACTIVE_SECONDS || lot.sameBarrel()
                    || !(lot.unitPrice() > 0) || !Double.isFinite(lot.unitPrice())) {
                continue;
            }
            if (playerName != null && lot.seller() != null && lot.seller().equalsIgnoreCase(playerName)) {
                continue;
            }
            out.add(lot);
        }
        out.sort(java.util.Comparator.comparingDouble(Lot::unitPrice));
        return out;
    }

    /** В бочке есть хотя бы одна партия с таблички. */
    static boolean inStock(Lot lot) {
        return lot.count() > 0 && lot.count() >= Math.max(1, lot.packSize());
    }

    /**
     * Партии, которыми торгуют хотя бы двое конкурентов (без аномальных цен), от самой популярной:
     * у золотой моркови это 16 шт, 32 шт и 1 ст. Так на ТЗ привыкли покупать.
     */
    static List<Integer> marketPacks(List<Lot> lots, String playerName, double lo, double hi) {
        java.util.Map<Integer, Integer> freq = new java.util.HashMap<>();
        for (Lot lot : lots) {
            if (lot.packSize() <= 0 || !inStock(lot) || lot.ageSeconds() > ACTIVE_SECONDS || lot.sameBarrel()
                    || (playerName != null && playerName.equalsIgnoreCase(lot.seller()))
                    || lot.unitPrice() < lo || lot.unitPrice() > hi) {
                continue;
            }
            freq.merge(lot.packSize(), 1, Integer::sum);
        }
        return freq.entrySet().stream()
                .filter(e -> e.getValue() >= 2)
                .sorted(java.util.Map.Entry.<Integer, Integer>comparingByValue().reversed()
                        .thenComparing(java.util.Map.Entry.comparingByKey()))
                .map(java.util.Map.Entry::getKey)
                .toList();
    }

    /** null, если данных для рекомендации нет. */
    public static Anchors anchors(Market market, String playerName) {
        List<Lot> queue = activeLots(market.lots(), playerName);
        List<Double> active = queue.stream().map(Lot::unitPrice).toList();
        // Аномально дешёвые (демпинг, затоваривание, ошибка на табличке) и аномально дорогие лоты
        // не двигают рекомендацию: золотую морковь по 1–3 алм/ст при рынке 6–8 не берём за ориентир.
        double lo = 0;
        double hi = Double.MAX_VALUE;
        List<Double> robust = active;
        if (active.size() >= 5) {
            double med = quantile(active, 0.5);
            lo = med * 0.5;
            hi = med * 3;
            // Аномалия — это меньшинство. Если дешёвых или дорогих лотов больше четверти, это половина рынка
            // (тотемы: 10 лотов по 1 алм и 9 по «3 шт - 1 алм»), а не выброс.
            double l0 = lo;
            double h0 = hi;
            if (active.stream().filter(p -> p < l0).count() * 4 > active.size()) {
                lo = 0;
            }
            if (active.stream().filter(p -> p > h0).count() * 4 > active.size()) {
                hi = Double.MAX_VALUE;
            }
            double l = lo;
            double h = hi;
            List<Double> filtered = active.stream().filter(p -> p >= l && p <= h).toList();
            if (filtered.size() >= 3) {
                robust = filtered;
            } else {
                lo = 0;
                hi = Double.MAX_VALUE;
            }
        }
        double trendAdj = market.trend() == null ? 1 : 1 + clamp(market.trend(), -0.2, 0.2) * 0.25;
        double fast;
        double optimal;
        double max;
        boolean fromListings;
        double high = 0;
        if (robust.size() >= 3) {
            // Покупатели обходят ТЗ и берут самое дешёвое, а не «по медиане». Лот продаётся, когда раскупят
            // всё, что дешевле него, поэтому точки ползунка — места в этой очереди:
            //   быстро — демпинг: заметно ниже рынка (0,7 от самого дешёвого нормального продавца и дешевле
            //            всех вообще), но не ниже половины рынка: за аномальными лотами не гонимся;
            //   оптимально — первым в очереди без лишней скидки: на шаг дешевле самого дешёвого нормального;
            //   дорого — между самым дешёвым и медианой: заработать больше, но подождать очередь.
            double normal = robust.getFirst();
            double all = active.getFirst();
            double median = quantile(robust, 0.5);
            optimal = normal * 0.97;
            fast = Math.max(Math.min(normal * 0.7, all * 0.97), normal * 0.5);
            max = Math.max(optimal * 1.05, (normal + median) / 2 * trendAdj);
            high = Math.max(max * 1.15, median * 1.1);
            fromListings = true;
        } else if (market.weekMedian() != null && market.weekMedian() > 0) {
            double m = market.weekMedian();
            fast = m * 0.85;
            optimal = m * 0.95 * trendAdj;
            max = Math.max(optimal, m * 1.1 * trendAdj);
            if (!active.isEmpty()) { // пара живых лотов дешевле статистики — не выше них ради быстрой продажи
                fast = Math.min(fast, active.getFirst() * 0.97);
                optimal = Math.max(fast, Math.min(optimal, active.getLast()));
            }
            fromListings = false;
        } else if (!active.isEmpty()) {
            fast = active.getFirst() * 0.95;
            optimal = active.getFirst();
            max = Math.max(optimal, active.getLast() * 1.05);
            fromListings = true;
        } else {
            return null;
        }
        if (max <= fast) {
            max = fast * 1.05;
        }
        optimal = clamp(optimal, fast, max);
        return new Anchors(fast * 0.85, fast, optimal, max, high > max ? high : max * 1.3, active, fromListings,
                marketPacks(market.lots(), playerName, lo, hi), robust.isEmpty() ? Double.NaN : robust.getFirst(),
                active.size() - robust.size(), List.copyOf(queue));
    }

    /** Цена за предмет в позиции ползунка {@code s} (0–1). Интерполяция в логарифмах: цены мультипликативны. */
    public static double priceAt(Anchors a, double s) {
        s = clamp(s, 0, 1);
        double[] xs = {0, FAST_AT, OPTIMAL_AT, MAX_AT, 1};
        double[] ys = {a.low(), a.fast(), a.optimal(), a.max(), a.high()};
        for (int i = 1; i < xs.length; i++) {
            if (s <= xs[i]) {
                double t = (s - xs[i - 1]) / (xs[i] - xs[i - 1]);
                return Math.exp(Math.log(ys[i - 1]) + t * (Math.log(ys[i]) - Math.log(ys[i - 1])));
            }
        }
        return a.high();
    }

    /** Обратная функция: где на ползунке стоит цена (для отметки «сейчас»). */
    public static double sliderOf(Anchors a, double unit) {
        double[] xs = {0, FAST_AT, OPTIMAL_AT, MAX_AT, 1};
        double[] ys = {a.low(), a.fast(), a.optimal(), a.max(), a.high()};
        if (unit <= ys[0]) {
            return 0;
        }
        for (int i = 1; i < ys.length; i++) {
            if (unit <= ys[i]) {
                double span = Math.log(ys[i]) - Math.log(ys[i - 1]);
                double t = span <= 0 ? 1 : (Math.log(unit) - Math.log(ys[i - 1])) / span;
                return xs[i - 1] + t * (xs[i] - xs[i - 1]);
            }
        }
        return 1;
    }

    /** Место среди активных лотов и оценка скорости продажи. */
    public static Position position(Anchors a, double unit, Double weekMedian) {
        int cheaper = 0;
        int same = 0;
        int pricier = 0;
        int items = 0;
        java.util.Set<String> sellers = new java.util.HashSet<>();
        for (Lot lot : a.queue()) {
            double p = lot.unitPrice();
            if (Math.abs(p - unit) <= unit * 1e-6) {
                same++;
            } else if (p < unit) {
                cheaper++;
                items += lot.count();
                sellers.add(lot.seller() == null ? "#" + cheaper : lot.seller().toLowerCase(java.util.Locale.ROOT));
            } else {
                pricier++;
            }
        }
        int total = cheaper + same + pricier;
        Speed speed;
        if (total >= 3) {
            // Скорость — сколько продавцов впереди в очереди, а не место относительно медианы.
            int ahead = cheaper;
            speed = ahead == 0 ? (same == 0 ? Speed.FASTEST : Speed.FAST)
                    : ahead <= 2 ? Speed.FAST : ahead <= 5 ? Speed.MEDIUM : ahead <= 10 ? Speed.SLOW : Speed.VERY_SLOW;
        } else {
            double ref = weekMedian != null && weekMedian > 0 ? weekMedian : a.optimal();
            double r = unit / ref;
            speed = r < 0.85 ? Speed.FASTEST : r < 0.97 ? Speed.FAST : r < 1.08 ? Speed.MEDIUM
                    : r < 1.3 ? Speed.SLOW : Speed.VERY_SLOW;
        }
        return new Position(cheaper, same, pricier, items, sellers.size(), speed);
    }

    /**
     * Ближайший конкурент дороже {@code unit}: округление цены не должно ставить лот за ним в очередь.
     * null, если такого нет.
     */
    public static Double nextAbove(Anchors a, double unit) {
        for (double p : a.active()) {
            if (p > unit * (1 + 1e-6)) {
                return p;
            }
        }
        return null;
    }

    /**
     * Запись цены целыми алмазами так, как реально покупают на ТЗ:
     * <ul>
     *     <li>от 4 алм/шт — всегда «1 шт - N алм» (никто не берёт эндерсундуки по 10 штук);</li>
     *     <li>1–4 алм/шт — 1 шт, а 2–4 шт, только если цена за одну сильно искажается («2 шт - 3 алм»);</li>
     *     <li>дешевле алмаза — самая маленькая партия, за которую платят 1–3 алмаза («3 шт - 1 алм», «2 ст - 1 алм»).</li>
     * </ul>
     * Партия игрока и партия, принятая у конкурентов, сохраняются, если не дают перекоса цены.
     *
     * @param preferredPack партия игрока (или размер ячейки в бочке)
     * @param below         если не null, цена за предмет должна быть строго ниже (быстрая продажа)
     * @param maxPack       если больше 0 — партия не больше, чем товара в бочке
     * @param marketPack    партия, которой продаёт большинство конкурентов, или null
     */
    public static Quote snap(double unit, int maxStack, Integer preferredPack, Double below, int maxPack,
                             Integer marketPack) {
        return snap(unit, maxStack, preferredPack, below, maxPack, marketPack == null ? List.of() : List.of(marketPack));
    }

    public static Quote snap(double unit, int maxStack, Integer preferredPack, Double below, int maxPack,
                             List<Integer> marketPacks) {
        if (!(unit > 0) || !Double.isFinite(unit)) {
            return null;
        }
        if (below != null) {
            // Встать перед конкурентом: та же привычная партия, но на алмаз дешевле. Если так не выходит
            // (уже 1 алмаз за партию) — партия чуть больше («4 шт - 1 алм» перед «3 шт - 1 алм»),
            // а если и это сильно дешевле задуманного — наравне с конкурентом.
            Quote base = snap(unit, maxStack, preferredPack, null, maxPack, marketPacks);
            if (base == null || base.unit() < below) {
                return base;
            }
            if (!pow2(base.pack())) { // сначала круглая партия: «1 ст - 3 алм» перед «16 шт - 1 алм»
                for (int pack : packs(maxStack)) {
                    if (!pow2(pack) || pack < base.pack() || pack > base.pack() * 2 || (maxPack > 0 && pack > maxPack)) {
                        continue;
                    }
                    Quote q = fit(unit, pack, below);
                    // не раздуваем: «1 ст - 7 алм» вместо «16 шт - 2 алм» никто брать не станет
                    if (q != null && buyable(q) && q.price() <= base.price() + 1 && error(q, unit) <= 0.25) {
                        return q;
                    }
                }
            }
            Quote near = null;
            for (int pack : nicestFirst(packs(maxStack))) {
                if (pack < base.pack() || pack > base.pack() * 2 || (maxPack > 0 && pack > maxPack)) {
                    continue;
                }
                Quote q = fit(unit, pack, below);
                if (q != null && buyable(q) && error(q, unit) <= 0.2) {
                    return q;
                }
                if (q != null && buyable(q) && error(q, unit) <= 0.3 && (near == null || error(q, unit) < error(near, unit))) {
                    near = q;
                }
            }
            return near != null ? near : base;
        }
        if (preferredPack != null && preferredPack > 0) {
            for (int k = 1; k <= 8; k++) { // партия игрока или кратная размеру ячейки (8, 16, 24… грибосвета)
                int pack = preferredPack * k;
                if (maxPack > 0 && pack > maxPack) {
                    break;
                }
                Quote q = fit(unit, pack, below);
                if (q != null && error(q, unit) <= 0.08 && buyable(q)) {
                    return q;
                }
            }
        }
        for (int marketPack : nicestFirst(marketPacks)) { // от популярной партии: «32 шт - 3 алм», а не «10 шт - 1 алм»
            if (marketPack <= 0 || (maxPack > 0 && marketPack > maxPack)) {
                continue;
            }
            Quote q = fit(unit, marketPack, below);
            if (q != null && error(q, unit) <= 0.12 && buyable(q)) {
                return q;
            }
        }
        if (unit >= 4) {
            Quote q = fit(unit, 1, below);
            return q != null ? q : new Quote(1, (int) Math.max(1, Math.round(unit)));
        }
        if (unit < 1) {
            // дешёвое на ТЗ почти всегда «N - 1 алм»: сначала ищем такую запись
            Quote one = null;
            for (int pack : packs(maxStack)) {
                if (maxPack > 0 && pack > maxPack) {
                    break;
                }
                Quote q = quote(unit, pack);
                if (q != null && q.price() == 1 && error(q, unit) <= 0.2 && (one == null || nicer(q, one, unit))) {
                    one = q;
                }
            }
            if (one != null) {
                return one;
            }
        }
        double tolerance = unit >= 1 ? 0.15 : 0.12;
        Quote best = null;
        for (int pack : packs(maxStack)) { // по возрастанию: первая подходящая — самая маленькая
            if (maxPack > 0 && pack > maxPack) {
                break;
            }
            Quote q = fit(unit, pack, below);
            if (q == null || !buyable(q)) {
                continue;
            }
            if (error(q, unit) <= tolerance) {
                return roundInstead(q, unit, maxStack, below, maxPack, tolerance);
            }
            if (best == null || error(q, unit) < error(best, unit)) {
                best = q;
            }
        }
        if (best == null && maxPack > 0) {
            return snap(unit, maxStack, preferredPack, below, 0, marketPacks);
        }
        if (best == null && below != null) {
            return snap(unit, maxStack, preferredPack, null, maxPack, marketPacks);
        }
        return best;
    }

    public static Quote snap(double unit, int maxStack, Integer preferredPack, Double below, int maxPack) {
        return snap(unit, maxStack, preferredPack, below, maxPack, List.of());
    }

    public static Quote snap(double unit, int maxStack, Integer preferredPack, Double below) {
        return snap(unit, maxStack, preferredPack, below, 0, List.of());
    }

    /** Цена партии, округлённая; для быстрой продажи — строго дешевле конкурента. */
    private static Quote fit(double unit, int pack, Double below) {
        Quote q = quote(unit, pack);
        if (q == null || below == null || q.unit() < below) {
            return q;
        }
        q = q.price() > 1 ? new Quote(pack, q.price() - 1) : null;
        return q != null && q.unit() < below ? q : null;
    }

    /** Степень двойки: 1, 2, 4, 8, 16, 32, 64, 128… — такие партии легко делить и считать. */
    static boolean pow2(int pack) {
        return pack > 0 && (pack & (pack - 1)) == 0;
    }

    /**
     * Круглая партия лучше, если цена почти такая же точная: «16 шт - 3 алм» вместо «12 шт - 2 алм».
     * Иначе из двух выбирается точная.
     */
    private static boolean nicer(Quote a, Quote b, double unit) {
        double bonusA = pow2(a.pack()) ? 0.08 : 0;
        double bonusB = pow2(b.pack()) ? 0.08 : 0;
        return error(a, unit) - bonusA < error(b, unit) - bonusB;
    }

    /** Нашлась некруглая партия: нет ли рядом (до вдвое больше) круглой почти такой же точности. */
    private static Quote roundInstead(Quote q, double unit, int maxStack, Double below, int maxPack, double tolerance) {
        if (pow2(q.pack())) {
            return q;
        }
        Quote out = q;
        for (int pack : packs(maxStack)) {
            if (!pow2(pack) || pack > q.pack() * 2 || (maxPack > 0 && pack > maxPack)) {
                continue;
            }
            Quote r = fit(unit, pack, below);
            if (r != null && buyable(r) && error(r, unit) <= tolerance + 0.03 && nicer(r, out, unit)) {
                out = r;
            }
        }
        return out;
    }

    /** Те же партии, но круглые (степени двойки) первыми; порядок внутри групп сохраняется. */
    private static List<Integer> nicestFirst(List<Integer> packs) {
        List<Integer> out = new ArrayList<>(packs.size());
        for (int p : packs) {
            if (pow2(p)) {
                out.add(p);
            }
        }
        for (int p : packs) {
            if (!pow2(p)) {
                out.add(p);
            }
        }
        return out;
    }

    /** Партию больше одной штуки берут, только если штука дешевле 4 алм и вся партия стоит не больше 16 алм. */
    private static boolean buyable(Quote q) {
        return q.pack() == 1 || (q.unit() < 4 && q.price() <= 16);
    }

    private static Quote quote(double unit, int pack) {
        long price = Math.round(unit * pack);
        if (price < 1 || price > 5000) {
            return null;
        }
        return new Quote(pack, (int) price);
    }

    private static double error(Quote q, double unit) {
        return Math.abs(q.unit() / unit - 1);
    }

    static List<Integer> packs(int maxStack) {
        List<Integer> out = new ArrayList<>();
        if (maxStack <= 1) {
            for (int p : new int[]{1, 2, 3, 4, 5, 6, 8, 10}) {
                out.add(p);
            }
            return out;
        }
        for (int p : new int[]{1, 2, 3, 4, 5, 6, 8, 10, 12, 16, 20, 24, 32, 48}) {
            if (p < maxStack) {
                out.add(p);
            }
        }
        for (double k : new double[]{1, 1.5, 2, 2.5, 3, 4, 5, 6, 8, 9, 10, 12, 16, 18, 27}) {
            double size = k * maxStack;
            if (size == Math.rint(size) && !out.contains((int) size)) {
                out.add((int) size);
            }
        }
        return out;
    }

    /** С этой суммы цену в блоках округляем до целых АБ: ошибка округления не больше ~10%. */
    static final int BLOCKS_FROM = 45;

    /**
     * С валютой «блоки» или «блоки + остаток» дорогую цену пишем целыми блоками: 175 → 180 алм («20 аб»).
     * Ближайшее кратное 9; если вверх лот встаёт за следующим конкурентом — вниз (171, «19 аб»).
     */
    public static Quote toBlocks(Quote q, Double below, ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency currency) {
        if (q == null || currency == null || currency == ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency.DIAMONDS
                || q.price() < BLOCKS_FROM || q.price() % 9 == 0) {
            return q;
        }
        int down = q.price() / 9 * 9;
        int up = down + 9;
        boolean upAllowed = below == null || (double) up / q.pack() < below;
        int price = upAllowed && up - q.price() <= q.price() - down ? up : down;
        return new Quote(q.pack(), price);
    }

    /** Текст строки цены для таблички: «16 шт - 3 алм», «2 ст - 1 алм», «1 шт - 2 аб». */
    public static String signLine(Quote q, int maxStack) {
        return quantityText(q.pack(), maxStack) + " - " + priceText(q.price());
    }

    public static String quantityText(int pack, int maxStack) {
        if (maxStack > 1 && pack >= maxStack && pack % maxStack == 0) {
            return pack / maxStack + " ст";
        }
        if (maxStack > 1 && pack > maxStack && (pack * 2) % maxStack == 0) {
            return String.format(Locale.ROOT, "%.1f ст", (double) pack / maxStack);
        }
        return pack + " шт";
    }

    public static String priceText(int diamonds) {
        return priceText(diamonds, ru.sink_q.ppltrades.PpltradesConfig.get().priceCurrency);
    }

    /**
     * Сумма для таблички. Смешанную запись («2 аб 3 алм») табличка не понимает, поэтому блоками пишем,
     * только когда сумма делится на 9: с валютой «блоки» или «блоки + остаток» — уже с 1 аб, с алмазами — с 2 аб.
     */
    public static String priceText(int diamonds, ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency currency) {
        int minBlocks = currency == null || currency == ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency.DIAMONDS ? 2 : 1;
        if (diamonds >= 9 * minBlocks && diamonds % 9 == 0) {
            return diamonds / 9 + " аб";
        }
        return diamonds + " алм";
    }

    static double quantile(List<Double> sorted, double q) {
        if (sorted.size() == 1) {
            return sorted.getFirst();
        }
        double pos = q * (sorted.size() - 1);
        int i = (int) Math.floor(pos);
        int j = Math.min(sorted.size() - 1, i + 1);
        double t = pos - i;
        return sorted.get(i) * (1 - t) + sorted.get(j) * t;
    }

    static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
