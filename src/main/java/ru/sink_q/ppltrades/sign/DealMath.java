package ru.sink_q.ppltrades.sign;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Насколько выгодна покупка в открытой бочке. Чистая логика без Minecraft: на вход — цена с таблички этой бочки
 * и живые лоты того же товара у других продавцов, на выход — оценка, место в «стакане» и где дешевле.
 * <p>
 * Покупатель хочет заплатить минимум, поэтому главный ориентир — сколько предложений дороже этого
 * (перцентиль) и насколько цена ниже медианы рынка. Медиана и квартили устойчивы к одиночным демпингам
 * и опечаткам на табличках, а z-оценка считается по логарифму цены: цены на ТЗ мультипликативны
 * («вдвое дороже» одинаково плохо и для угля, и для незерита).
 */
public final class DealMath {
    /** Сколько дешёвых альтернатив показывать. */
    public static final int MAX_ALTERNATIVES = 3;
    public static final int HISTOGRAM_BINS = 24;

    public enum Grade { S, A, B, C, D, F }

    /**
     * Лот другого продавца.
     *
     * @param unit       цена за 1 предмет в алмазах
     * @param count      сколько товара в бочке
     * @param pack       партия с таблички или 0, если неизвестна
     * @param ageSeconds сколько секунд назад бочку видели
     */
    public record Lot(double unit, int count, int pack, String seller, long ageSeconds, int x, int y, int z,
                      String world, String dimension) {
        public Lot(double unit, int count, int pack, String seller, long ageSeconds, int x, int y, int z) {
            this(unit, count, pack, seller, ageSeconds, x, y, z, "", "");
        }

        boolean in(String world, String dimension) {
            return this.world.equals(world) && this.dimension.equals(dimension);
        }

        /** Цена партии, которую реально придётся заплатить. */
        public double packPrice() {
            return unit * Math.max(1, pack);
        }
    }

    /**
     * Эта бочка.
     *
     * @param unit  цена за 1 предмет
     * @param pack  партия с таблички
     * @param stock сколько товара лежит
     */
    public record Here(double unit, int pack, int stock, int x, int y, int z, String world, String dimension) {
        public Here(double unit, int pack, int stock, int x, int y, int z) {
            this(unit, pack, stock, x, y, z, "", "");
        }

        public double packPrice() {
            return unit * pack;
        }
    }

    /**
     * Стоимость выкупа {@code qty} предметов: здесь и если брать с самых дешёвых бочек по очереди.
     *
     * @param sellers у скольких продавцов пришлось бы покупать
     */
    public record Fill(int qty, double here, double market, int sellers) {
        public double saving() {
            return here - market;
        }
    }

    /**
     * @param competitors  живые лоты других продавцов по возрастанию цены
     * @param cheaper      сколько предложений дешевле этого
     * @param same         сколько по той же цене
     * @param pricier      сколько дороже
     * @param beatShare    доля предложений, которые дороже этого (0–1), равные считаются наполовину
     * @param median       медиана цен конкурентов или NaN
     * @param q1           первый квартиль (25% лотов дешевле) или NaN
     * @param q3           третий квартиль или NaN
     * @param zScore       z-оценка логарифма цены или NaN, если лотов мало
     * @param vsMedian     отклонение от медианы рынка (-0.1 = на 10% дешевле) или NaN
     * @param vsWeek       отклонение от недельной медианы сделок или NaN
     * @param score        0–100, чем больше, тем выгоднее; NaN — не с чем сравнить
     * @param cheaperItems сколько предметов продаётся дешевле
     * @param cheaperSellers у скольких продавцов
     * @param alternatives самые дешёвые лоты дешевле этого
     * @param nextPricier  ближайший лот дороже (если эта бочка самая дешёвая)
     * @param histogram    число лотов в корзинах логарифмической шкалы цен
     * @param histLo       нижняя граница шкалы
     * @param histHi       верхняя граница шкалы
     */
    public record Verdict(Here here, List<Lot> competitors, int cheaper, int same, int pricier, double beatShare,
                          double median, double q1, double q3, double zScore, double vsMedian, double vsWeek,
                          double score, Grade grade, int cheaperItems, int cheaperSellers, List<Lot> alternatives,
                          Lot nextPricier, int[] histogram, double histLo, double histHi, Fill fill) {
        public int rank() {
            return cheaper + 1;
        }

        public int total() {
            return competitors.size() + 1;
        }

        public Lot best() {
            return alternatives.isEmpty() ? null : alternatives.getFirst();
        }

        /** Переплата за одну партию по сравнению с самым дешёвым лотом (в алмазах, 0 если дешевле нет). */
        public double overpayPerPack() {
            Lot best = best();
            return best == null ? 0 : Math.max(0, (here.unit() - best.unit()) * here.pack());
        }

        public boolean hasMarket() {
            return !Double.isNaN(score);
        }
    }

    private DealMath() {
    }

    /**
     * Живые конкуренты: свежие, с товаром хотя бы на одну партию, не эта же бочка и не свои
     * (у себя игрок не покупает).
     */
    public static List<Lot> competitors(List<Lot> lots, Here here, String playerName) {
        List<Lot> out = new ArrayList<>();
        for (Lot lot : lots) {
            if (lot.ageSeconds() > PriceAdvisor.ACTIVE_SECONDS || !(lot.unit() > 0) || !Double.isFinite(lot.unit())
                    || lot.count() <= 0 || lot.count() < Math.max(1, lot.pack())) {
                continue;
            }
            if (here != null && lot.in(here.world(), here.dimension()) && lot.x() == here.x() && lot.y() == here.y() && lot.z() == here.z()) {
                continue;
            }
            if (playerName != null && SignNicks.includes(lot.seller(), playerName)) {
                continue;
            }
            out.add(lot);
        }
        out.sort(Comparator.comparingDouble(Lot::unit));
        return out;
    }

    /** Меньше этой переплаты (доля от самой низкой цены) краткая панель не показывается: «переплата 0%» не новость. */
    public static final double MIN_OVERPAY = 0.005;

    /**
     * Что показывает краткая панель: на сколько процентов эта бочка дороже самого дешёвого лота и сам этот лот.
     *
     * @param overpayPercent переплата в процентах, округлённая, не меньше 1
     */
    public record Brief(long overpayPercent, Lot cheapest) {
    }

    /**
     * Краткая панель видна, только когда здесь можно купить и где-то этот товар заметно дешевле.
     *
     * @return null, если панель не нужна: эта бочка самая дешёвая (или вровень), сравнивать не с чем
     * или товара в бочке меньше партии
     */
    public static Brief brief(Verdict v) {
        if (v == null || !v.hasMarket() || v.here().stock() < v.here().pack()) {
            return null;
        }
        Lot best = v.best();
        if (best == null || !(best.unit() > 0) || !(v.here().unit() > 0)) {
            return null;
        }
        double overpay = v.here().unit() / best.unit() - 1;
        long pct = Math.round(overpay * 100);
        if (!(overpay >= MIN_OVERPAY) || pct < 1) {
            return null;
        }
        return new Brief(pct, best);
    }

    /**
     * @param weekMedian недельная медиана сделок из /v1/prices или null
     */
    public static Verdict evaluate(Here here, List<Lot> lots, String playerName, Double weekMedian) {
        List<Lot> comp = competitors(lots, here, playerName);
        double unit = here.unit();
        double eps = unit * 1e-6;
        int cheaper = 0;
        int same = 0;
        int pricier = 0;
        int cheaperItems = 0;
        Set<String> sellers = new HashSet<>();
        List<Lot> alternatives = new ArrayList<>();
        Lot nextPricier = null;
        for (Lot lot : comp) {
            if (lot.unit() < unit - eps) {
                cheaper++;
                cheaperItems += lot.count();
                sellers.add(lot.seller() == null ? "#" + cheaper : lot.seller().toLowerCase(Locale.ROOT));
                if (alternatives.size() < MAX_ALTERNATIVES) {
                    alternatives.add(lot);
                }
            } else if (lot.unit() <= unit + eps) {
                same++;
            } else {
                pricier++;
                if (nextPricier == null) {
                    nextPricier = lot;
                }
            }
        }
        int n = comp.size();
        List<Double> prices = comp.stream().map(Lot::unit).toList();
        double median = n == 0 ? Double.NaN : PriceAdvisor.quantile(prices, 0.5);
        double q1 = n == 0 ? Double.NaN : PriceAdvisor.quantile(prices, 0.25);
        double q3 = n == 0 ? Double.NaN : PriceAdvisor.quantile(prices, 0.75);
        double beatShare = n == 0 ? Double.NaN : (pricier + 0.5 * same) / n;
        double z = zScore(prices, unit);
        double vsMedian = n == 0 ? Double.NaN : unit / median - 1;
        double vsWeek = weekMedian != null && weekMedian > 0 ? unit / weekMedian - 1 : Double.NaN;

        double score;
        if (n >= 3) {
            score = 100 * (0.6 * beatShare + 0.4 * ratioScore(unit / median));
        } else if (n > 0 && !Double.isNaN(vsWeek)) {
            score = 100 * (0.5 * ratioScore(unit / weekMedian) + 0.5 * beatShare);
        } else if (n > 0) {
            score = 100 * (0.5 * beatShare + 0.5 * ratioScore(unit / median));
        } else {
            // других продавцов нет: недельная медиана, скорее всего, посчитана по этой же бочке —
            // сравнивать цену с ней самой бессмысленно, поэтому без оценки
            score = Double.NaN;
        }
        Grade grade = Double.isNaN(score) ? null : grade(score, n >= 1 && cheaper == 0, same == 0);

        // гистограмма по логарифму цены: и конкуренты, и эта бочка помещаются на шкалу
        double lo = unit;
        double hi = unit;
        for (double p : prices) {
            lo = Math.min(lo, p);
            hi = Math.max(hi, p);
        }
        if (hi <= lo * 1.02) {
            lo /= 1.25;
            hi *= 1.25;
        }
        int[] hist = new int[HISTOGRAM_BINS];
        for (double p : prices) {
            hist[bin(p, lo, hi)]++;
        }
        return new Verdict(here, List.copyOf(comp), cheaper, same, pricier, beatShare, median, q1, q3, z, vsMedian,
                vsWeek, score, grade, cheaperItems, sellers.size(), List.copyOf(alternatives), nextPricier, hist,
                lo, hi, fill(comp, here, here.stock()));
    }

    /** 1 при цене вдвое ниже ориентира, 0.5 — ровно по нему, 0 — на 60% дороже. */
    static double ratioScore(double ratio) {
        if (!(ratio > 0) || !Double.isFinite(ratio)) {
            return 0.5;
        }
        return PriceAdvisor.clamp((1.6 - ratio) / 1.2, 0, 1);
    }

    /**
     * @param cheapest дешевле нигде не купить (ничья тоже считается)
     * @param alone    и никто не продаёт по той же цене
     */
    static Grade grade(double score, boolean cheapest, boolean alone) {
        Grade g = score >= 88 ? Grade.S : score >= 72 ? Grade.A : score >= 58 ? Grade.B
                : score >= 44 ? Grade.C : score >= 30 ? Grade.D : Grade.F;
        if (g == Grade.S && !(cheapest && alone)) {
            g = Grade.A; // S — только единственное самое дешёвое предложение на рынке
        }
        if (cheapest && g.ordinal() > Grade.A.ordinal()) {
            g = Grade.A; // дешевле нигде нет: лучше этой сделки на ТЗ не найти
        }
        return g;
    }

    /** z-оценка логарифма цены среди конкурентов; NaN, если лотов меньше 4 или все одинаковые. */
    static double zScore(List<Double> prices, double unit) {
        if (prices.size() < 4) {
            return Double.NaN;
        }
        double mean = 0;
        for (double p : prices) {
            mean += Math.log(p);
        }
        mean /= prices.size();
        double var = 0;
        for (double p : prices) {
            double d = Math.log(p) - mean;
            var += d * d;
        }
        double sd = Math.sqrt(var / (prices.size() - 1));
        return sd < 1e-9 ? Double.NaN : (Math.log(unit) - mean) / sd;
    }

    public static int bin(double price, double lo, double hi) {
        double t = (Math.log(price) - Math.log(lo)) / (Math.log(hi) - Math.log(lo));
        return (int) PriceAdvisor.clamp(Math.floor(t * HISTOGRAM_BINS), 0, HISTOGRAM_BINS - 1);
    }

    /** Доля шкалы гистограммы (0–1), где стоит цена. */
    public static double position(double price, double lo, double hi) {
        return PriceAdvisor.clamp((Math.log(price) - Math.log(lo)) / (Math.log(hi) - Math.log(lo)), 0, 1);
    }

    /**
     * Выкупить {@code qty} предметов: сколько стоит здесь и сколько, если идти по бочкам от самой дешёвой
     * (берём всё, что дешевле этой; чего не хватит — докупаем здесь). Партии округляются вверх.
     * null, если qty меньше одной партии.
     */
    public static Fill fill(List<Lot> sorted, Here here, int qty) {
        if (qty < here.pack() || here.pack() <= 0) {
            return null;
        }
        int packs = qty / here.pack();
        qty = packs * here.pack();
        double hereCost = packs * here.packPrice();
        int left = qty;
        double market = 0;
        int sellers = 0;
        for (Lot lot : sorted) {
            if (left <= 0 || lot.unit() >= here.unit()) {
                break;
            }
            int pack = Math.max(1, lot.pack());
            int available = lot.count() / pack * pack;
            if (available <= 0) {
                continue;
            }
            int take = Math.min(available, (left + pack - 1) / pack * pack);
            market += take * lot.unit();
            left -= take;
            sellers++;
        }
        if (left > 0) {
            int restPacks = (left + here.pack() - 1) / here.pack();
            market += restPacks * here.packPrice();
            sellers++;
        }
        return new Fill(qty, hereCost, market, sellers);
    }

    /** Сколько партий по цене {@code packPrice} можно купить на {@code diamonds}. */
    public static int affordable(int diamonds, double packPrice) {
        return packPrice > 0 ? (int) Math.floor(diamonds / packPrice + 1e-9) : 0;
    }
}
