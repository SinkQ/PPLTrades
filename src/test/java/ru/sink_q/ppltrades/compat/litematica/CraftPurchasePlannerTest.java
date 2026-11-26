package ru.sink_q.ppltrades.compat.litematica;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Focused checks for bounded mixed purchase/craft planning. */
public final class CraftPurchasePlannerTest {
    public static void main(String[] args) {
        scaledOffersChooseTheCheaperAccountingUnit();
        mixedPistonPlanSharesIngredientDemand();
        onlyReachableWoodAlternativeIsCrafted();
        replayPrunesUnexecutableCraftRuns();
        inventoryIsUsedAndUnfilledDemandRemains();
        cyclicRecipesCannotMintItems();
        System.out.println("CraftPurchasePlannerTest: OK");
    }

    private static void scaledOffersChooseTheCheaperAccountingUnit() {
        List<CraftPurchasePlanner.Offer> offers = new ArrayList<>();
        offers.add(offer("dust", 576, 576, 2, 0)); // one block, already scaled to nine dust per block
        for (int i = 1; i <= 5; i++) {
            offers.add(offer("dust", 64, 64, 1, i));
        }

        CraftPurchasePlanner.Result result = CraftPurchasePlanner.plan(
                Map.of("dust", 300L), Map.of(), List.of(), offers);
        check(result.cost() == 2 && result.purchases().size() == 1,
                "one scaled block offer beats five full dust stacks");
        check(result.purchases().getFirst().quantity() == 576
                        && result.purchases().getFirst().offer().lot().x() == 0,
                "scaled pack counts retain their logical dust quantity");
    }

    private static void mixedPistonPlanSharesIngredientDemand() {
        CraftPurchasePlanner.Recipe piston = new CraftPurchasePlanner.Recipe("piston", 1,
                Map.of("iron", 1, "wood", 1, "redstone", 1));
        List<CraftPurchasePlanner.Offer> offers = List.of(
                offer("piston", 64, 16, 2, 0),
                offer("piston", 512, 16, 8, 1),
                offer("redstone", 1_024, 64, 1, 2));

        CraftPurchasePlanner.Result result = CraftPurchasePlanner.plan(
                Map.of("piston", 200L, "redstone", 100L),
                Map.of("iron", 136L, "wood", 136L), List.of(piston), offers);
        check(result.cost() == 12, "buying the cheap piston prefix and crafting the remainder is cheapest");
        check(result.crafts().size() == 1 && result.crafts().getFirst().recipe().equals(piston)
                        && result.crafts().getFirst().runs() == 136,
                "the remaining 136 pistons are craftable with known inventory");
        check(packsBought(result, "piston", 0) == 4 && packsBought(result, "piston", 1) == 0,
                "mixed purchase uses only the four cheap piston packs");
        check(packsBought(result, "redstone", 2) == 4,
                "root and recipe redstone requirements share one aggregate purchase plan");
        check(result.missing().isEmpty(), "the selected mixed plan is fully executable");
    }

    private static void onlyReachableWoodAlternativeIsCrafted() {
        List<CraftPurchasePlanner.Recipe> recipes = new ArrayList<>();
        String[] planks = {
                "oak_planks", "spruce_planks", "birch_planks", "jungle_planks",
                "acacia_planks", "dark_oak_planks", "mangrove_planks", "cherry_planks",
                "bamboo_planks", "crimson_planks", "warped_planks", "pale_oak_planks"
        };
        String[] logs = {
                "oak_log", "spruce_log", "birch_log", "jungle_log",
                "acacia_log", "dark_oak_log", "mangrove_log", "cherry_log",
                "bamboo_block", "crimson_stem", "warped_stem", "pale_oak_log"
        };
        for (int i = 0; i < planks.length; i++) {
            recipes.add(new CraftPurchasePlanner.Recipe(planks[i], 4, Map.of(logs[i], 1)));
            recipes.add(new CraftPurchasePlanner.Recipe("piston", 1,
                    Map.of(planks[i], 1, "iron", 1, "redstone", 1)));
        }

        CraftPurchasePlanner.Result result = CraftPurchasePlanner.plan(
                Map.of("piston", 1L), Map.of("oak_log", 1L, "iron", 1L, "redstone", 1L),
                recipes, List.of());
        check(result.missing().isEmpty(), "the reachable oak recipe covers the piston demand");
        check(result.crafts().stream().anyMatch(craft -> craft.recipe().output().equals("piston")
                        && craft.recipe().ingredients().containsKey("oak_planks")),
                "the planner chooses the usable oak-plank alternative");
        check(result.crafts().stream().noneMatch(craft ->
                        craft.recipe().output().equals("piston")
                                && !craft.recipe().ingredients().containsKey("oak_planks")),
                "unreachable wood alternatives are not returned as crafts");
    }

    private static void replayPrunesUnexecutableCraftRuns() {
        CraftPurchasePlanner.Recipe recipe = new CraftPurchasePlanner.Recipe("widget", 1,
                Map.of("iron", 2));
        CraftPurchasePlanner.Result result = CraftPurchasePlanner.plan(
                Map.of("widget", 5L), Map.of("iron", 6L), List.of(recipe), List.of());
        check(result.crafts().size() == 1 && result.crafts().getFirst().runs() == 3,
                "replay reports only the three runs supported by available iron");
        check(result.missing().get("widget") == 2L && result.missing().get("iron") == 4L,
                "partial replay shows both root shortage and missing intermediate ingredients");
    }

    private static void inventoryIsUsedAndUnfilledDemandRemains() {
        CraftPurchasePlanner.Result result = CraftPurchasePlanner.plan(
                Map.of("iron", 10L), Map.of("iron", 4L), List.of(), List.of());
        check(result.cost() == 0 && result.missing().equals(Map.of("iron", 6L)),
                "known inventory is consumed once and the remainder stays unfilled");
    }

    private static void cyclicRecipesCannotMintItems() {
        List<CraftPurchasePlanner.Recipe> recipes = List.of(
                new CraftPurchasePlanner.Recipe("block", 1, Map.of("dust", 9)),
                new CraftPurchasePlanner.Recipe("dust", 9, Map.of("block", 1)));
        CraftPurchasePlanner.Result result = CraftPurchasePlanner.plan(
                Map.of("block", 1L), Map.of(), recipes, List.of());
        check(result.crafts().isEmpty() && result.missing().equals(Map.of("block", 1L)),
                "cyclic conversions cannot be used to create free stock");
    }

    private static int packsBought(CraftPurchasePlanner.Result result, String item, int x) {
        return result.purchases().stream()
                .filter(bought -> bought.offer().item().equals(item) && bought.offer().lot().x() == x)
                .mapToInt(CraftPurchasePlanner.Bought::packs)
                .sum();
    }

    private static CraftPurchasePlanner.Offer offer(String item, int count, int packSize, int price, int x) {
        PurchasePlan.Lot lot = new PurchasePlan.Lot("world", "minecraft:overworld", x, 64, 0,
                count, packSize, price, List.of("sign"));
        return new CraftPurchasePlanner.Offer(item, lot);
    }

    private static void check(boolean condition, String description) {
        if (!condition) {
            throw new AssertionError(description);
        }
    }
}
