package ru.sink_q.ppltrades.compat.litematica;

import java.util.Arrays;
import java.util.List;

/** Focused checks for whole-pack purchasing, bounded optimization, and overflow handling. */
public final class PurchasePlanTest {
    public static void main(String[] args) {
        packsOnlyAndEmpty();
        equalSizeStock();
        mixedSizes();
        partialAndInvalidListings();
        largeInputsStayBounded();
        System.out.println("PurchasePlanTest: OK");
    }

    private static void packsOnlyAndEmpty() {
        PurchasePlan empty = PurchasePlan.choose(0, List.of(lot(64, 64, 1, 0)));
        check(empty.complete() && empty.quantity() == 0 && empty.purchases().isEmpty(),
                "zero demand is an empty complete plan");

        PurchasePlan onePack = PurchasePlan.choose(4, List.of(lot(64, 64, 1, 0)));
        check(onePack.complete() && onePack.quantity() == 64 && onePack.cost() == 1,
                "a partial pack is still purchased whole");
        check(onePack.purchases().get(0).quantity() == 64
                        && onePack.purchases().get(0).cost() == 1,
                "purchase quantity and cost use long arithmetic");

        PurchasePlan noListings = PurchasePlan.choose(1, List.of());
        check(!noListings.complete() && noListings.quantity() == 0 && noListings.cost() == 0,
                "an empty market has no fictitious price");
    }

    private static void equalSizeStock() {
        List<PurchasePlan.Lot> lots = List.of(
                lot(64, 64, 1, 0),
                lot(64, 64, 2, 1),
                lot(64, 64, 2, 2),
                lot(64, 64, 3, 3),
                lot(64, 64, 10, 4));
        PurchasePlan result = PurchasePlan.choose(96, lots);
        check(result.complete() && result.quantity() == 128 && result.cost() == 3,
                "equal-size demand uses cheapest two distinct barrels");
        check(result.purchases().size() == 2
                        && result.purchases().get(0).lot().x() == 0
                        && result.purchases().get(1).lot().x() == 1,
                "equal-cost selection is deterministic in input order");
    }

    private static void mixedSizes() {
        List<PurchasePlan.Lot> lots = List.of(
                lot(9, 9, 4, 0),
                lot(6, 6, 3, 1),
                lot(5, 5, 3, 2));
        PurchasePlan result = PurchasePlan.choose(10, lots);
        check(result.complete() && result.quantity() == 11 && result.cost() == 6,
                "mixed-size knapsack beats taking the cheapest unit-price pack first");
        check(result.purchases().size() == 2
                        && result.purchases().get(0).lot().x() == 1
                        && result.purchases().get(1).lot().x() == 2,
                "exact mixed-size plan selects the two cheaper covering packs");

        PurchasePlan lessExtra = PurchasePlan.choose(10, List.of(
                lot(9, 9, 4, 0), lot(6, 6, 3, 1), lot(5, 5, 3, 2), lot(10, 10, 6, 3)));
        check(lessExtra.cost() == 6 && lessExtra.quantity() == 10,
                "equal cost prefers fewer extra items");
    }

    private static void partialAndInvalidListings() {
        PurchasePlan partial = PurchasePlan.choose(150, Arrays.asList(
                lot(130, 64, 2, 0),
                lot(63, 64, 1, 1),
                lot(64, 0, 1, 2),
                lot(64, 64, -1, 3),
                null));
        check(!partial.complete() && partial.quantity() == 128 && partial.cost() == 4,
                "shortage buys all available full packs and ignores invalid lots");
        check(partial.purchases().size() == 1 && partial.purchases().get(0).packs() == 2,
                "only purchasable full packs appear in a partial plan");
    }

    private static void largeInputsStayBounded() {
        PurchasePlan large = PurchasePlan.choose(1_500_000_000L,
                List.of(lot(Integer.MAX_VALUE, 1, 2, 0)));
        check(large.complete() && large.quantity() == 1_500_000_000L
                        && large.cost() == 3_000_000_000L,
                "large state spaces use a feasible bounded fallback");

        List<PurchasePlan.Lot> lots = List.of(
                lot(Integer.MAX_VALUE, 1, Integer.MAX_VALUE, 0),
                lot(Integer.MAX_VALUE, 1, Integer.MAX_VALUE, 1),
                lot(Integer.MAX_VALUE, 1, Integer.MAX_VALUE, 2));
        PurchasePlan overflow = PurchasePlan.choose(Long.MAX_VALUE, lots);
        check(!overflow.complete() && overflow.quantity() == 6_442_450_941L
                        && overflow.cost() == Long.MAX_VALUE,
                "unrepresentable aggregate cost saturates instead of overflowing");
    }

    private static PurchasePlan.Lot lot(int count, int packSize, int price, int x) {
        return new PurchasePlan.Lot("world", "dimension", x, 64, 0, count, packSize, price,
                List.of("sign"));
    }

    private static void check(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }
}
