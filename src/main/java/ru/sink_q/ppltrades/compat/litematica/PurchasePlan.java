package ru.sink_q.ppltrades.compat.litematica;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;

/**
 * A purchase plan for whole, fixed-size packs from a set of listings.
 *
 * <p>Normal-sized inputs are solved as a bounded knapsack. Very large inputs use a deterministic
 * cost-per-item heuristic so a planner request cannot allocate unbounded state or run indefinitely;
 * that fallback is feasible, but is not guaranteed to be optimal.</p>
 */
public record PurchasePlan(long needed, long quantity, long cost, List<Purchase> purchases) {
    private static final int MAX_DP_STATES = 100_000;
    private static final int MAX_GROUPS = 100_000;
    private static final long MAX_DP_OPERATIONS = 20_000_000L;
    private static final long MAX_TRACE_BITS = 32_000_000L;

    public PurchasePlan {
        purchases = List.copyOf(purchases);
    }

    /** Whether the chosen whole packs cover the requested quantity. */
    public boolean complete() {
        return quantity >= needed;
    }

    /** Data for one listing. Coordinates and sign text are intentionally game-independent. */
    public record Lot(String world, String dimension, int x, int y, int z, int count, int packSize,
                      int packPrice, List<String> sign) {
        public Lot {
            sign = sign == null ? List.of() : List.copyOf(sign);
        }
    }

    /** A number of full packs bought from one listing. */
    public record Purchase(Lot lot, int packs) {
        public long quantity() {
            return (long) lot.packSize() * packs;
        }

        public long cost() {
            return (long) lot.packPrice() * packs;
        }
    }

    /**
     * Chooses full packs covering {@code needed}, minimizing whole-diamond cost and then
     * over-purchase. Invalid listings (nonpositive stock/pack size or negative price) are ignored.
     * If stock is insufficient, all available full packs are returned.
     */
    public static PurchasePlan choose(long needed, List<Lot> lots) {
        long demand = Math.max(0L, needed);
        if (demand == 0) {
            return plan(0, List.of());
        }

        List<Lot> validLots = new ArrayList<>();
        long availableQuantity = 0;
        int maxPackSize = 0;
        int packSizeGcd = 0;
        if (lots != null) {
            for (Lot lot : lots) {
                if (lot == null || lot.count() <= 0 || lot.packSize() <= 0 || lot.packPrice() < 0) {
                    continue;
                }
                int availablePacks = lot.count() / lot.packSize();
                if (availablePacks == 0) {
                    continue;
                }
                validLots.add(lot);
                availableQuantity = saturatedAdd(availableQuantity,
                        (long) availablePacks * lot.packSize());
                maxPackSize = Math.max(maxPackSize, lot.packSize());
                packSizeGcd = gcd(packSizeGcd, lot.packSize());
            }
        }

        if (validLots.isEmpty()) {
            return plan(demand, List.of());
        }
        if (availableQuantity < demand) {
            return allAvailable(demand, validLots);
        }
        if (maxPackSize == packSizeGcd) {
            // All packs are the same size: the cheapest sufficient number is optimal.
            return greedy(demand, validLots);
        }

        long maxUsefulQuantity = saturatedAdd(demand, maxPackSize - 1L);
        long maxState = maxUsefulQuantity / packSizeGcd;
        long targetState = ceilDiv(demand, packSizeGcd);
        if (maxState >= MAX_DP_STATES) {
            return greedy(demand, validLots);
        }

        List<Group> groups = groups(validLots, packSizeGcd, maxState);
        if (groups == null || (long) groups.size() * (maxState + 1) > MAX_TRACE_BITS) {
            return greedy(demand, validLots);
        }

        long estimatedOperations = 0;
        long processedCapacity = 0;
        for (Group group : groups) {
            long upper = Math.min(maxState, saturatedAdd(processedCapacity, group.quantity));
            if (upper >= group.quantity) {
                estimatedOperations += upper - group.quantity + 1;
                if (estimatedOperations > MAX_DP_OPERATIONS) {
                    return greedy(demand, validLots);
                }
            }
            processedCapacity = Math.min(maxState, saturatedAdd(processedCapacity, group.quantity));
        }

        long[] costs = new long[(int) maxState + 1];
        Arrays.fill(costs, -1L); // -1 denotes unreachable; Long.MAX_VALUE is a valid cost.
        costs[0] = 0;
        BitSet[] chosen = new BitSet[groups.size()];
        processedCapacity = 0;

        for (int i = 0; i < groups.size(); i++) {
            Group group = groups.get(i);
            int groupQuantity = (int) group.quantity;
            int upper = (int) Math.min(maxState, saturatedAdd(processedCapacity, group.quantity));
            BitSet groupChoices = null;
            for (int state = upper; state >= groupQuantity; state--) {
                long previousCost = costs[state - groupQuantity];
                if (previousCost < 0 || previousCost > Long.MAX_VALUE - group.cost) {
                    continue;
                }
                long candidateCost = previousCost + group.cost;
                if (costs[state] < 0 || candidateCost < costs[state]) {
                    costs[state] = candidateCost;
                    if (groupChoices == null) {
                        groupChoices = new BitSet((int) maxState + 1);
                    }
                    groupChoices.set(state);
                }
            }
            chosen[i] = groupChoices;
            processedCapacity = Math.min(maxState, saturatedAdd(processedCapacity, group.quantity));
        }

        int bestState = -1;
        long bestCost = Long.MAX_VALUE;
        for (int state = (int) targetState; state <= (int) maxState; state++) {
            if (costs[state] >= 0 && (bestState < 0 || costs[state] < bestCost)) {
                bestState = state;
                bestCost = costs[state];
            }
        }
        if (bestState < 0) {
            // This can only occur when every covering combination has an unrepresentable cost.
            return greedy(demand, validLots);
        }

        int[] packCounts = new int[validLots.size()];
        int state = bestState;
        for (int i = groups.size() - 1; i >= 0; i--) {
            if (chosen[i] != null && chosen[i].get(state)) {
                Group group = groups.get(i);
                packCounts[group.lotIndex] += group.packs;
                state -= (int) group.quantity;
            }
        }
        return plan(demand, purchases(validLots, packCounts));
    }

    private static List<Group> groups(List<Lot> lots, int gcd, long maxState) {
        List<Group> groups = new ArrayList<>();
        for (int lotIndex = 0; lotIndex < lots.size(); lotIndex++) {
            Lot lot = lots.get(lotIndex);
            int remaining = lot.count() / lot.packSize();
            int chunk = 1;
            while (remaining > 0) {
                int packs = Math.min(chunk, remaining);
                remaining -= packs;
                long quantity = (long) (lot.packSize() / gcd) * packs;
                if (quantity <= maxState) {
                    if (groups.size() >= MAX_GROUPS) {
                        return null;
                    }
                    groups.add(new Group(lotIndex, packs, quantity, (long) lot.packPrice() * packs));
                }
                chunk = chunk > Integer.MAX_VALUE / 2 ? Integer.MAX_VALUE : chunk * 2;
            }
        }
        return groups;
    }

    private static PurchasePlan allAvailable(long demand, List<Lot> lots) {
        int[] packCounts = new int[lots.size()];
        for (int i = 0; i < lots.size(); i++) {
            Lot lot = lots.get(i);
            packCounts[i] = lot.count() / lot.packSize();
        }
        return plan(demand, purchases(lots, packCounts));
    }

    /** Deterministic feasible fallback for state spaces too large for the exact solver. */
    private static PurchasePlan greedy(long demand, List<Lot> lots) {
        List<IndexedLot> ordered = new ArrayList<>(lots.size());
        for (int i = 0; i < lots.size(); i++) {
            ordered.add(new IndexedLot(lots.get(i), i));
        }
        // Sort by exact price per item (cross-products fit in a long), with stable input-order ties.
        ordered.sort((a, b) -> {
            long left = (long) a.lot.packPrice() * b.lot.packSize();
            long right = (long) b.lot.packPrice() * a.lot.packSize();
            int comparison = Long.compare(left, right);
            return comparison != 0 ? comparison : Integer.compare(a.index, b.index);
        });

        int[] packCounts = new int[lots.size()];
        long remaining = demand;
        for (IndexedLot entry : ordered) {
            if (remaining == 0) {
                break;
            }
            Lot lot = entry.lot;
            int availablePacks = lot.count() / lot.packSize();
            long requestedPacks = ceilDiv(remaining, lot.packSize());
            int packs = (int) Math.min((long) availablePacks, requestedPacks);
            packCounts[entry.index] = packs;
            long quantity = (long) packs * lot.packSize();
            remaining = quantity >= remaining ? 0 : remaining - quantity;
        }
        return plan(demand, purchases(lots, packCounts));
    }

    private static List<Purchase> purchases(List<Lot> lots, int[] packCounts) {
        List<Purchase> purchases = new ArrayList<>();
        for (int i = 0; i < lots.size(); i++) {
            if (packCounts[i] > 0) {
                purchases.add(new Purchase(lots.get(i), packCounts[i]));
            }
        }
        return purchases;
    }

    private static PurchasePlan plan(long demand, List<Purchase> purchases) {
        long quantity = 0;
        long cost = 0;
        for (Purchase purchase : purchases) {
            quantity = saturatedAdd(quantity, purchase.quantity());
            cost = saturatedAdd(cost, purchase.cost());
        }
        return new PurchasePlan(demand, quantity, cost, purchases);
    }

    private static long ceilDiv(long value, long divisor) {
        return value / divisor + (value % divisor == 0 ? 0 : 1);
    }

    private static long saturatedAdd(long left, long right) {
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    private static int gcd(int left, int right) {
        while (right != 0) {
            int remainder = left % right;
            left = right;
            right = remainder;
        }
        return left;
    }

    private record Group(int lotIndex, int packs, long quantity, long cost) {
    }

    private record IndexedLot(Lot lot, int index) {
    }
}
