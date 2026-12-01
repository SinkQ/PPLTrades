package ru.sink_q.ppltrades.sign;

import java.util.HashSet;
import java.util.Set;

/**
 * Статистика осмотренных бочек за сессию (с входа на сервер): сколько бочек каких оценок,
 * сколько переплаты удалось заметить и самая выгодная находка.
 */
final class DealStats {
    private static final int MAX_SEEN = 4096;

    private static final Set<String> SEEN = new HashSet<>();
    private static final int[] GRADES = new int[DealMath.Grade.values().length];
    private static int barrels;
    private static double overpaySpotted;
    private static String bestKey;
    private static double bestVsMedian;

    private DealStats() {
    }

    static void reset() {
        SEEN.clear();
        java.util.Arrays.fill(GRADES, 0);
        barrels = 0;
        overpaySpotted = 0;
        bestKey = null;
        bestVsMedian = 0;
    }

    /** Учитывает бочку один раз за сессию (по месту, товару и цене). */
    static void record(String id, String key, DealMath.Verdict v) {
        if (v == null || !v.hasMarket() || v.grade() == null || SEEN.size() >= MAX_SEEN || !SEEN.add(id)) {
            return;
        }
        barrels++;
        GRADES[v.grade().ordinal()]++;
        overpaySpotted += v.overpayPerPack();
        if (!Double.isNaN(v.vsMedian()) && v.competitors().size() >= 3 && v.vsMedian() < bestVsMedian) {
            bestVsMedian = v.vsMedian();
            bestKey = key;
        }
    }

    static int barrels() {
        return barrels;
    }

    static int grade(DealMath.Grade g) {
        return GRADES[g.ordinal()];
    }

    static double overpaySpotted() {
        return overpaySpotted;
    }

    static String bestKey() {
        return bestKey;
    }

    static double bestVsMedian() {
        return bestVsMedian;
    }
}
