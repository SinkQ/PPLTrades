package ru.sink_q.ppltrades.shop;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Статистика продавца по истории покупок за 30 дней: графики по дням, часам и дням недели (в часовом поясе
 * игрока), темп продаж, покупатели, прогноз распродажи и влияние конкурента, который поставил цену ниже.
 * Без Minecraft: считается в тестах как есть.
 */
public final class ShopStats {
    public static final int DAYS = 30;
    private static final long DAY = 86_400;
    private static final long HOUR = 3_600;
    /** Минимальный срок до и после того, как обошли по цене, чтобы сравнивать темп продаж. */
    private static final long MIN_COMPARE_SECONDS = 6 * HOUR;

    /** Значения одного столбика графика. */
    public record Bucket(int sales, int quantity, double revenue) {
        static final Bucket ZERO = new Bucket(0, 0, 0);

        Bucket plus(ShopData.Sale s) {
            return new Bucket(sales + 1, quantity + s.quantity(), revenue + s.revenue());
        }
    }

    /** Темп продаж бочки до и после появления более дешёвого предложения (предметов в день). */
    public record UndercutImpact(double beforePerDay, double afterPerDay) {
        /** Изменение в процентах; null, если до этого продаж не было. */
        public Double changePercent() {
            return beforePerDay > 0 ? (afterPerDay - beforePerDay) * 100.0 / beforePerDay : null;
        }
    }

    public record Summary(
            List<LocalDate> days, Bucket[] daily, Bucket[] hourly, Bucket[] weekday,
            Bucket today, Bucket week, Bucket previousWeek, Bucket month,
            int buyers, int returningBuyers, int anonymousSales,
            double salesPerHour, double salesPerDay, double itemsPerDay,
            double averageQuantity, double averageRevenue,
            int bestHour, DayOfWeek bestWeekday, int bestBarrel, int streakDays, int activeDays,
            long lastSale) {

        /** Выручка за неделю по сравнению с предыдущей, %; null, если на прошлой неделе продаж не было. */
        public Double weekOverWeek() {
            return previousWeek.revenue() > 0
                    ? (week.revenue() - previousWeek.revenue()) * 100.0 / previousWeek.revenue() : null;
        }
    }

    private ShopStats() {
    }

    public static Summary summarize(ShopData.Overview overview, long now, ZoneId zone) {
        List<ShopData.Sale> history = overview.history();
        LocalDate todayDate = Instant.ofEpochSecond(now).atZone(zone).toLocalDate();
        LocalDate firstDate = todayDate.minusDays(DAYS - 1);
        List<LocalDate> days = firstDate.datesUntil(todayDate.plusDays(1)).toList();
        Bucket[] daily = filled(DAYS);
        Bucket[] hourly = filled(24);
        Bucket[] weekday = filled(7);
        Bucket today = Bucket.ZERO, week = Bucket.ZERO, previousWeek = Bucket.ZERO, month = Bucket.ZERO;
        Map<Integer, Integer> perBuyer = new HashMap<>();
        Map<Integer, Double> perBarrel = new HashMap<>();
        int anonymous = 0;
        long lastSale = 0;
        Set<LocalDate> active = new HashSet<>();

        for (ShopData.Sale s : history) {
            long age = now - s.ts();
            if (age < 0 || age >= DAYS * DAY) {
                continue;
            }
            ZonedDateTime at = Instant.ofEpochSecond(s.ts()).atZone(zone);
            LocalDate date = at.toLocalDate();
            int dayIndex = (int) (date.toEpochDay() - firstDate.toEpochDay());
            if (dayIndex >= 0 && dayIndex < DAYS) {
                daily[dayIndex] = daily[dayIndex].plus(s);
            }
            hourly[at.getHour()] = hourly[at.getHour()].plus(s);
            weekday[at.getDayOfWeek().getValue() - 1] = weekday[at.getDayOfWeek().getValue() - 1].plus(s);
            month = month.plus(s);
            if (age < 7 * DAY) {
                week = week.plus(s);
                if (s.barrel() >= 0) {
                    perBarrel.merge(s.barrel(), s.revenue(), Double::sum);
                }
            } else if (age < 14 * DAY) {
                previousWeek = previousWeek.plus(s);
            }
            if (date.equals(todayDate)) {
                today = today.plus(s);
            }
            if (s.buyer() != null) {
                perBuyer.merge(s.buyer(), 1, Integer::sum);
            } else {
                anonymous++;
            }
            active.add(date);
            lastSale = Math.max(lastSale, s.ts());
        }

        // Темп считаем за время, пока панель вообще знает о продажах (не больше недели).
        long known = overview.firstSale() != null ? Math.max(HOUR, now - overview.firstSale()) : 7 * DAY;
        double weekHours = Math.min(7 * DAY, known) / (double) HOUR;
        int streak = 0;
        for (LocalDate d = todayDate; active.contains(d); d = d.minusDays(1)) {
            streak++;
        }
        if (streak == 0) { // сегодня ещё не купили: серия со вчерашнего дня не прерывается
            for (LocalDate d = todayDate.minusDays(1); active.contains(d); d = d.minusDays(1)) {
                streak++;
            }
        }
        int returning = (int) perBuyer.values().stream().filter(n -> n > 1).count();
        int bestBarrel = perBarrel.entrySet().stream().max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey).orElse(-1);
        return new Summary(days, daily, hourly, weekday, today, week, previousWeek, month,
                perBuyer.size(), returning, anonymous,
                week.sales() / weekHours, week.sales() * 24 / weekHours, week.quantity() * 24 / weekHours,
                month.sales() > 0 ? month.quantity() / (double) month.sales() : 0,
                month.sales() > 0 ? month.revenue() / month.sales() : 0,
                maxIndex(hourly), month.sales() > 0 ? DayOfWeek.of(maxIndex(weekday) + 1) : null,
                bestBarrel, streak, active.size(), lastSale);
    }

    /** Предметов в день у бочки за последние 7 дней (или с начала отслеживания, если оно короче). */
    public static double itemsPerDay(ShopData.Overview overview, int barrel, long now) {
        ShopData.Barrel b = overview.barrels().get(barrel);
        long span = Math.max(HOUR, Math.min(7 * DAY, now - (b.since() > 0 ? b.since() : now - 7 * DAY)));
        int quantity = 0;
        for (ShopData.Sale s : overview.history()) {
            if (s.barrel() == barrel && s.ts() >= now - span) {
                quantity += s.quantity();
            }
        }
        return quantity * (double) DAY / span;
    }

    /** Через сколько часов при текущем темпе закончится товар; null, если продаж нет или уже пусто. */
    public static Double hoursUntilSoldOut(ShopData.Overview overview, int barrel, long now) {
        ShopData.Barrel b = overview.barrels().get(barrel);
        double perDay = itemsPerDay(overview, barrel, now);
        return b.count() <= 0 || perDay <= 0 ? null : b.count() * 24.0 / perDay;
    }

    /** Темп до и после того, как кто-то поставил цену ниже; null, если сравнивать ещё рано. */
    public static UndercutImpact undercutImpact(ShopData.Overview overview, int barrel, long now) {
        ShopData.Barrel b = overview.barrels().get(barrel);
        Long since = b.competition().undercutSince();
        if (since == null || now - since < MIN_COMPARE_SECONDS) {
            return null;
        }
        long beforeStart = Math.max(since - 7 * DAY, Math.max(b.since(), now - DAYS * DAY));
        if (since - beforeStart < MIN_COMPARE_SECONDS) {
            return null;
        }
        int before = 0, after = 0;
        for (ShopData.Sale s : overview.history()) {
            if (s.barrel() != barrel) {
                continue;
            }
            if (s.ts() >= since) {
                after += s.quantity();
            } else if (s.ts() >= beforeStart) {
                before += s.quantity();
            }
        }
        return new UndercutImpact(before * (double) DAY / (since - beforeStart), after * (double) DAY / (now - since));
    }

    private static Bucket[] filled(int size) {
        Bucket[] buckets = new Bucket[size];
        java.util.Arrays.fill(buckets, Bucket.ZERO);
        return buckets;
    }

    private static int maxIndex(Bucket[] buckets) {
        int best = 0;
        for (int i = 1; i < buckets.length; i++) {
            if (buckets[i].quantity() > buckets[best].quantity()) {
                best = i;
            }
        }
        return best;
    }
}
