package ru.sink_q.ppltrades.sign;

import com.google.gson.JsonParser;
import ru.sink_q.ppltrades.sign.DealMath.Grade;
import ru.sink_q.ppltrades.sign.DealMath.Here;
import ru.sink_q.ppltrades.sign.DealMath.Lot;
import ru.sink_q.ppltrades.sign.DealMath.Verdict;

import java.util.ArrayList;
import java.util.List;

/** Оценка покупки в торговой бочке. */
public final class DealMathTest {
    public static void main(String[] args) {
        overpricedNetherite();
        cheapestIsAtLeastA();
        tieForCheapestIsA();
        ignoresStaleOwnAndEmpty();
        locationsIncludeWorldAndDimension();
        weekMedianFallback();
        fillWalksTheBook();
        histogramAndStats();
        briefShownOnlyWhenOverpriced();
        briefHiddenWhenCheapest();
        spongeRentalIsNotACheaperPurchase();
        System.out.println("DealMathTest: OK");
    }

    private static void spongeRentalIsNotACheaperPurchase() {
        long now = System.currentTimeMillis() / 1000;
        var response = JsonParser.parseString("""
                {"listings":[
                  {"x":54,"y":0,"z":-1,"price":0.140625,"count":576,"lastSeen":%d,
                   "signs":[["Губки Аренда","64.шт - 1.АБ/ч","","Kr1sTaJl"]]},
                  {"x":87,"y":3,"z":-7,"price":1,"count":5,"lastSeen":%d,
                   "signs":[["губки аренда","1 губка","1 час = 1 алм","Trader"]]},
                  {"x":59,"y":3,"z":6,"price":63,"count":26,"lastSeen":%d,
                   "signs":[["Губка","1 шт - 7 АБ","","Seller"]]}
                ]}
                """.formatted(now, now, now)).getAsJsonObject();
        var data = new SignMarket.Data();
        data.listings = SignMarket.parseListings(response);
        var lots = SignMarket.dealLots(data);
        check(lots.size() == 1 && lots.getFirst().unit() == 63, "Only the genuine sale should remain");
        var here = new Here(45, 1, 27, 55, 0, -6);
        check(DealMath.brief(DealMath.evaluate(here, lots, null, 72.0)) == null,
                "A 5-block sponge is cheaper than 7 blocks, not 31900% overpriced");
        check(DealMath.brief(DealMath.evaluate(new Here(90, 1, 27, 55, 0, -6), lots, null, 72.0)) != null,
                "A genuinely cheaper sale must still trigger the warning");
    }

    private static void locationsIncludeWorldAndDimension() {
        var here = new Here(5, 1, 10, 4, 64, 8, "abc", "minecraft:overworld");
        var same = new Lot(1, 10, 1, "Seller", 0, 4, 64, 8, "abc", "minecraft:overworld");
        var otherWorld = new Lot(2, 10, 1, "Seller", 0, 4, 64, 8, "def", "minecraft:overworld");
        var otherDimension = new Lot(3, 10, 1, "Seller", 0, 4, 64, 8, "abc", "minecraft:the_nether");
        equal(List.of(otherWorld, otherDimension), DealMath.competitors(List.of(same, otherWorld, otherDimension), here, null),
                "Only the identical barrel should be excluded by position");
        check(!otherWorld.in(here.world(), here.dimension()) && !otherDimension.in(here.world(), here.dimension()),
                "Neither remote barrel can be highlighted in the current world and dimension");
    }

    private static Lot lot(double unit, int count, String seller, int x) {
        return new Lot(unit, count, 1, seller, 600, x, 64, 0);
    }

    /** Незерит за 50 при рынке 38–48: где-то дешевле, переплата видна. */
    private static void overpricedNetherite() {
        List<Lot> lots = List.of(lot(38, 5, "Steve", 1), lot(40, 3, "Alex", 2), lot(42, 10, "Bob", 3),
                lot(45, 2, "Eve", 4), lot(48, 4, "Ann", 5));
        Verdict v = DealMath.evaluate(new Here(50, 1, 7, 100, 64, 0), lots, "Me", 44.0);
        equal(5, v.cheaper(), "all five are cheaper");
        equal(6, v.rank(), "last place");
        check(v.grade() == Grade.F || v.grade() == Grade.D, "50 vs median 42 is a bad deal: " + v.grade() + " " + v.score());
        equal("Steve", v.best().seller(), "cheapest alternative");
        equal(12.0, v.overpayPerPack(), "overpay per piece");
        equal(3, v.alternatives().size(), "top three alternatives");
        check(v.zScore() > 1, "price is well above the log-mean: " + v.zScore());
        check(v.vsMedian() > 0.15 && v.vsMedian() < 0.25, "about +19% vs median");
    }

    private static void cheapestIsAtLeastA() {
        List<Lot> lots = List.of(lot(40, 5, "A", 1), lot(41, 5, "B", 2), lot(60, 5, "C", 3));
        Verdict v = DealMath.evaluate(new Here(39, 1, 3, 100, 64, 0), lots, "Me", null);
        equal(0, v.cheaper(), "nobody cheaper");
        check(v.grade() == Grade.S || v.grade() == Grade.A, "cheapest is S or A: " + v.grade());
        equal("A", v.nextPricier().seller(), "next pricier");
        check(v.best() == null && v.overpayPerPack() == 0, "no overpay");
    }

    /** Факельник: два продавца по 0.5 — ничья за самую низкую цену, лучше не найти. */
    private static void tieForCheapestIsA() {
        Verdict v = DealMath.evaluate(new Here(0.5, 4, 24, 100, 64, 0), List.of(new Lot(0.5, 40, 4, "B", 60, 1, 64, 0)),
                "Me", 0.5);
        equal(Grade.A, v.grade(), "tie at the lowest price: " + v.score());
    }

    private static void ignoresStaleOwnAndEmpty() {
        List<Lot> lots = new ArrayList<>();
        lots.add(new Lot(10, 5, 1, "Old", 5 * 86_400, 1, 64, 0));      // устарел
        lots.add(new Lot(11, 5, 1, "Me/Friend", 60, 2, 64, 0));        // свой
        lots.add(new Lot(12, 0, 1, "Empty", 60, 3, 64, 0));            // раскуплен
        lots.add(new Lot(13, 10, 16, "Small", 60, 4, 64, 0));          // меньше партии
        lots.add(new Lot(14, 5, 1, "Same", 60, 100, 64, 0));           // эта же бочка
        lots.add(new Lot(20, 5, 1, "Real", 60, 5, 64, 0));
        Verdict v = DealMath.evaluate(new Here(15, 1, 3, 100, 64, 0), lots, "me", null);
        equal(1, v.competitors().size(), "only one live competitor");
        equal("Real", v.competitors().getFirst().seller(), "the real one");
        check(SignNicks.includes("Me/Friend", "friend"), "co-owned sign");
    }

    private static void weekMedianFallback() {
        // единственный продавец: недельная медиана — это он сам, оценки нет
        Verdict alone = DealMath.evaluate(new Here(5, 1, 3, 0, 0, 0), List.of(), null, 10.0);
        check(!alone.hasMarket() && alone.grade() == null, "no competitors, no rating");
        equal(-0.5, alone.vsWeek(), "still reports the weekly median");
        // пара конкурентов: недельная медиана помогает
        Verdict few = DealMath.evaluate(new Here(5, 1, 3, 0, 0, 0), List.of(lot(9, 5, "A", 1)), null, 10.0);
        check(few.hasMarket() && few.grade() != null, "one competitor plus weekly median is enough");
    }

    /** Выкуп 64 шт: 10 у дешёвого, 16 (две партии по 8) у второго, остальное здесь. */
    private static void fillWalksTheBook() {
        List<Lot> sorted = List.of(new Lot(1, 10, 1, "A", 60, 1, 0, 0), new Lot(2, 20, 8, "B", 60, 2, 0, 0));
        DealMath.Fill f = DealMath.fill(sorted, new Here(3, 4, 64, 9, 0, 0), 64);
        equal(64, f.qty(), "qty");
        equal(192.0, f.here(), "here cost");
        // 10*1 + 16*2 + ceil(38/4)=10 партий*12 = 10 + 32 + 120
        equal(162.0, f.market(), "market cost");
        equal(3, f.sellers(), "three barrels");
        check(DealMath.fill(sorted, new Here(3, 4, 3, 9, 0, 0), 3) == null, "less than a pack");
        equal(3, DealMath.affordable(40, 12), "affordable packs");
    }

    private static void histogramAndStats() {
        List<Lot> lots = new ArrayList<>();
        for (int i = 1; i <= 20; i++) {
            lots.add(lot(i, 5, "S" + i, i));
        }
        Verdict v = DealMath.evaluate(new Here(5, 1, 3, 100, 64, 0), lots, null, null);
        int sum = 0;
        for (int c : v.histogram()) {
            sum += c;
        }
        equal(20, sum, "every lot in a bin");
        equal(4, v.cheaper(), "four cheaper");
        equal(1, v.same(), "one tied");
        equal(10.5, v.median(), "median");
        check(v.q1() < v.median() && v.median() < v.q3(), "quartiles ordered");
        equal(0, DealMath.bin(v.histLo(), v.histLo(), v.histHi()), "low edge");
        equal(DealMath.HISTOGRAM_BINS - 1, DealMath.bin(v.histHi(), v.histLo(), v.histHi()), "high edge");
    }

    /** Кактус «64шт – 1 алм» при самом дешёвом лоте 0.5 алм/ст: переплата 100% и продавец этого лота. */
    private static void briefShownOnlyWhenOverpriced() {
        List<Lot> lots = List.of(new Lot(0.5 / 64, 640, 64, "xDragonborn", 60, 1, 64, 0),
                new Lot(0.75 / 64, 640, 64, "Other", 60, 2, 64, 0));
        Verdict v = DealMath.evaluate(new Here(1.0 / 64, 64, 576, 100, 64, 0), lots, "Me", null);
        DealMath.Brief b = DealMath.brief(v);
        check(b != null, "pricier than the cheapest listing: panel is shown");
        equal(100L, b.overpayPercent(), "overpay vs the cheapest listing");
        equal("xDragonborn", b.cheapest().seller(), "cheapest seller");
        // меньше партии в бочке — купить нечего, панель не нужна
        Verdict empty = DealMath.evaluate(new Here(1.0 / 64, 64, 10, 100, 64, 0), lots, "Me", null);
        check(DealMath.brief(empty) == null, "sold out: hidden");
        // переплата меньше полупроцента («0%») не показывается
        Verdict tiny = DealMath.evaluate(new Here(1.001, 1, 5, 100, 64, 0), List.of(lot(1, 5, "A", 1)), "Me", null);
        check(tiny.best() != null && DealMath.brief(tiny) == null, "negligible overpay: hidden");
        // сравнивать не с чем
        check(DealMath.brief(DealMath.evaluate(new Here(5, 1, 3, 0, 0, 0), List.of(), null, 10.0)) == null,
                "no other listings: hidden");
        check(DealMath.brief(null) == null, "no verdict: hidden");
    }

    /** Эта бочка самая дешёвая или вровень с самой дешёвой: панели нет. */
    private static void briefHiddenWhenCheapest() {
        List<Lot> lots = List.of(lot(40, 5, "A", 1), lot(41, 5, "B", 2), lot(60, 5, "C", 3));
        check(DealMath.brief(DealMath.evaluate(new Here(39, 1, 3, 100, 64, 0), lots, "Me", null)) == null,
                "cheapest: hidden");
        check(DealMath.brief(DealMath.evaluate(new Here(40, 1, 3, 100, 64, 0), lots, "Me", null)) == null,
                "tied with the cheapest: hidden");
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    private static void equal(Object expected, Object actual, String what) {
        if (expected instanceof Double e && actual instanceof Double a ? Math.abs(e - a) > 1e-9 : !expected.equals(actual)) {
            throw new AssertionError(what + ": expected " + expected + ", got " + actual);
        }
    }
}
