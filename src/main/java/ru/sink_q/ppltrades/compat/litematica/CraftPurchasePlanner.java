package ru.sink_q.ppltrades.compat.litematica;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;

/**
 * Bounded planner for material lists which may be satisfied by either purchasing or crafting.
 *
 * <p>Crafted outputs are expanded in output-first topological order, so ingredient needs from
 * different requested materials are combined before they are priced. Cyclic recipe dependencies
 * are not used: they cannot be a source of free material.</p>
 */
public final class CraftPurchasePlanner {
    private static final int MAX_ITEMS = 4_096;
    private static final int MAX_RECIPES = 512;
    private static final int MAX_RECIPES_PER_OUTPUT = 32;
    private static final int MAX_INGREDIENTS_PER_RECIPE = 64;
    private static final int MAX_OFFERS_PER_ITEM = 256;
    private static final int BEAM_WIDTH = 48;
    private static final int MAX_ACTIONS_PER_STATE = 64;
    private static final int MAX_MIXED_SELECTIONS = 32;
    private static final int MAX_MIXED_PER_RECIPE = 8;

    private static final int[] MIXED_RUN_THRESHOLDS =
            {1, 2, 3, 4, 5, 6, 8, 12, 16, 24, 32, 48, 64, 96, 128, 192, 256, 512, 1_024};

    private CraftPurchasePlanner() {
    }

    public record Recipe(String output, int yield, Map<String, Integer> ingredients) {
        public Recipe {
            ingredients = ingredients == null ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(ingredients));
        }
    }

    /** The item is the logical/accounting item; lot sizes are already scaled to that unit. */
    public record Offer(String item, PurchasePlan.Lot lot) {
    }

    public record Bought(Offer offer, int packs) {
        public long quantity() {
            return (long) offer.lot().packSize() * packs;
        }

        public long cost() {
            return (long) offer.lot().packPrice() * packs;
        }
    }

    public record Crafted(Recipe recipe, long runs) {
    }

    public record Result(long cost, Map<String, Long> missing, List<Bought> purchases,
                         List<Crafted> crafts, boolean limited) {
        public Result {
            missing = immutableMap(missing);
            purchases = List.copyOf(purchases);
            crafts = List.copyOf(crafts);
        }
    }

    public static Result plan(Map<String, Long> demand, Map<String, Long> inventory,
                              List<Recipe> recipes, List<Offer> offers) {
        Cut cut = new Cut();
        LinkedHashMap<String, Long> requested = positiveLongs(demand);
        LinkedHashMap<String, Long> availableInventory = positiveLongs(inventory);
        LinkedHashMap<String, Long> omittedDemand = new LinkedHashMap<>();
        LinkedHashMap<String, Integer> itemIndices = new LinkedHashMap<>();

        // Root keys are retained first; if an adversarially large input exceeds the bound, omitted
        // roots are reported as missing rather than silently dropped.
        for (Map.Entry<String, Long> entry : requested.entrySet()) {
            if (!addItem(entry.getKey(), itemIndices)) {
                omittedDemand.put(entry.getKey(), entry.getValue());
                cut.value = true;
            }
        }
        for (String item : availableInventory.keySet()) {
            if (!addItem(item, itemIndices)) {
                cut.value = true;
            }
        }

        List<Offer> inputOffers = offers == null ? List.of() : offers;
        for (Offer offer : inputOffers) {
            if (offer == null || !validItem(offer.item()) || !validLot(offer.lot())) {
                continue;
            }
            if (!addItem(offer.item(), itemIndices)) {
                cut.value = true;
            }
        }

        List<Recipe> inputRecipes = recipes == null ? List.of() : recipes;
        List<Recipe> validRecipes = new ArrayList<>();
        for (Recipe recipe : inputRecipes) {
            if (!validRecipe(recipe)) {
                continue;
            }
            if (validRecipes.size() >= MAX_RECIPES) {
                cut.value = true;
                continue;
            }
            boolean retained = addItem(recipe.output(), itemIndices);
            for (String ingredient : recipe.ingredients().keySet()) {
                retained &= addItem(ingredient, itemIndices);
            }
            if (!retained) {
                cut.value = true;
                continue;
            }
            validRecipes.add(recipe);
        }

        LinkedHashMap<String, List<Offer>> offersByItem = new LinkedHashMap<>();
        for (Offer offer : inputOffers) {
            if (offer == null || !validItem(offer.item()) || !validLot(offer.lot())
                    || !itemIndices.containsKey(offer.item())) {
                continue;
            }
            List<Offer> itemOffers = offersByItem.computeIfAbsent(offer.item(), ignored -> new ArrayList<>());
            if (itemOffers.size() < MAX_OFFERS_PER_ITEM) {
                itemOffers.add(offer);
            } else {
                cut.value = true;
            }
        }

        List<RecipeInfo> infos = new ArrayList<>(validRecipes.size());
        List<List<Integer>> graph = emptyGraph(itemIndices.size());
        for (Recipe recipe : validRecipes) {
            int output = itemIndices.get(recipe.output());
            LinkedHashMap<Integer, Integer> ingredients = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> ingredient : recipe.ingredients().entrySet()) {
                ingredients.put(itemIndices.get(ingredient.getKey()), ingredient.getValue());
            }
            RecipeInfo info = new RecipeInfo(recipe, output, ingredients);
            infos.add(info);
            for (int ingredient : ingredients.keySet()) {
                graph.get(output).add(ingredient);
            }
        }

        int[] components = stronglyConnectedComponents(graph);
        List<RecipeInfo> acyclicRecipes = new ArrayList<>();
        for (RecipeInfo info : infos) {
            boolean cyclicEdge = false;
            for (int ingredient : info.ingredients.keySet()) {
                if (components[ingredient] == components[info.output]) {
                    cyclicEdge = true;
                    break;
                }
            }
            if (cyclicEdge) {
                // Reject the whole recipe, not just its cyclic input edge. Keeping the recipe while
                // dropping that ingredient would turn a reversible stock conversion into a mint.
                cut.value = true;
            } else {
                acyclicRecipes.add(info);
            }
        }

        List<String> items = new ArrayList<>(itemIndices.keySet());
        List<String> orderedItems = outputFirstOrder(items, itemIndices, acyclicRecipes, cut);
        LinkedHashMap<String, List<RecipeInfo>> candidateRecipesByOutput = new LinkedHashMap<>();
        for (RecipeInfo info : acyclicRecipes) {
            List<RecipeInfo> outputRecipes = candidateRecipesByOutput
                    .computeIfAbsent(items.get(info.output), ignored -> new ArrayList<>());
            if (outputRecipes.size() < MAX_RECIPES_PER_OUTPUT) {
                outputRecipes.add(info);
            } else {
                cut.value = true;
            }
        }
        boolean[] reachable = new boolean[items.size()];
        for (int i = 0; i < items.size(); i++) {
            String item = items.get(i);
            reachable[i] = availableInventory.getOrDefault(item, 0L) > 0
                    || !offersByItem.getOrDefault(item, List.of()).isEmpty();
        }
        for (int i = orderedItems.size() - 1; i >= 0; i--) {
            String output = orderedItems.get(i);
            int outputIndex = itemIndices.get(output);
            for (RecipeInfo recipe : candidateRecipesByOutput.getOrDefault(output, List.of())) {
                boolean canMake = true;
                for (int ingredient : recipe.ingredients.keySet()) {
                    if (!reachable[ingredient]) {
                        canMake = false;
                        break;
                    }
                }
                if (canMake) {
                    recipe.reachable = true;
                    reachable[outputIndex] = true;
                }
            }
        }
        LinkedHashMap<String, List<RecipeInfo>> recipesByOutput = new LinkedHashMap<>();
        for (Map.Entry<String, List<RecipeInfo>> entry : candidateRecipesByOutput.entrySet()) {
            List<RecipeInfo> viable = entry.getValue().stream()
                    .filter(recipe -> recipe.reachable).toList();
            if (!viable.isEmpty()) {
                recipesByOutput.put(entry.getKey(), viable);
            }
        }

        PlannerState initial = new PlannerState();
        for (Map.Entry<String, Long> entry : requested.entrySet()) {
            if (itemIndices.containsKey(entry.getKey())) {
                initial.demand.put(entry.getKey(), entry.getValue());
            }
        }
        for (Map.Entry<String, Long> entry : omittedDemand.entrySet()) {
            long used = Math.min(entry.getValue(), availableInventory.getOrDefault(entry.getKey(), 0L));
            initial.inventoryUsed = add(initial.inventoryUsed, used, cut);
            addMissing(initial, entry.getKey(), entry.getValue() - used, cut);
        }

        List<PlannerState> beam = new ArrayList<>();
        beam.add(initial);
        for (String item : orderedItems) {
            List<PlannerState> expanded = new ArrayList<>();
            List<Offer> itemOffers = offersByItem.getOrDefault(item, List.of());
            List<PurchasePlan.Lot> lots = new ArrayList<>(itemOffers.size());
            for (Offer offer : itemOffers) {
                lots.add(offer.lot());
            }
            List<RecipeInfo> itemRecipes = recipesByOutput.getOrDefault(item, List.of());
            Map<Long, PurchasePlan> directCache = new LinkedHashMap<>();
            Map<MixedCacheKey, List<Selection>> mixedCache = new LinkedHashMap<>();

            for (PlannerState state : beam) {
                long required = state.demand.getOrDefault(item, 0L);
                if (required <= 0) {
                    expanded.add(state);
                    continue;
                }

                long usedInventory = Math.min(required, availableInventory.getOrDefault(item, 0L));
                long shortage = required - usedInventory;
                // Bound market-solver calls to one per distinct shortage in this beam round.
                PurchasePlan direct = directCache.computeIfAbsent(shortage,
                        ignored -> PurchasePlan.choose(shortage, lots));
                expanded.add(directCandidate(state, item, shortage, usedInventory,
                        itemOffers, direct, cut));

                if (shortage == 0) {
                    continue;
                }
                int actionCount = 1;
                for (RecipeInfo recipe : itemRecipes) {
                    if (actionCount >= MAX_ACTIONS_PER_STATE) {
                        cut.value = true;
                        break;
                    }
                    expanded.add(craftCandidate(state, shortage, usedInventory, recipe, cut));
                    actionCount++;
                }

                // Reserve pure-craft candidates for every recipe before considering any mixed
                // branch. Mixed candidates are then given a per-recipe round-robin quota.
                List<List<Selection>> mixedByRecipe = new ArrayList<>(itemRecipes.size());
                for (RecipeInfo recipe : itemRecipes) {
                    if (shortage == 0 || actionCount >= MAX_ACTIONS_PER_STATE) {
                        mixedByRecipe.add(List.of());
                        continue;
                    }
                    MixedCacheKey key = new MixedCacheKey(recipe, shortage);
                    mixedByRecipe.add(mixedCache.computeIfAbsent(key,
                            ignored -> mixedSelections(shortage, recipe.recipe, itemOffers, cut)));
                }
                for (int choice = 0; choice < MAX_MIXED_PER_RECIPE; choice++) {
                    for (int recipeIndex = 0; recipeIndex < mixedByRecipe.size(); recipeIndex++) {
                        List<Selection> mixed = mixedByRecipe.get(recipeIndex);
                        if (choice < mixed.size()) {
                            if (actionCount >= MAX_ACTIONS_PER_STATE) {
                                cut.value = true;
                                break;
                            }
                            expanded.add(mixedCandidate(state, shortage, usedInventory,
                                    itemRecipes.get(recipeIndex), mixed.get(choice), cut));
                            actionCount++;
                        }
                    }
                    if (actionCount >= MAX_ACTIONS_PER_STATE) {
                        break;
                    }
                }
            }

            expanded.sort(CraftPurchasePlanner::compareStates);
            if (expanded.size() > BEAM_WIDTH) {
                expanded.subList(BEAM_WIDTH, expanded.size()).clear();
                cut.value = true;
            }
            beam = expanded;
        }

        PlannerState best = beam.isEmpty() ? initial : beam.getFirst();
        Replay bestReplay = replay(best, requested, availableInventory, cut);
        for (int i = 1; i < beam.size(); i++) {
            PlannerState candidate = beam.get(i);
            Replay candidateReplay = replay(candidate, requested, availableInventory, cut);
            if (compareReplays(candidate, candidateReplay, best, bestReplay) < 0) {
                best = candidate;
                bestReplay = candidateReplay;
            }
        }
        return new Result(best.cost, bestReplay.missing, best.purchases, bestReplay.crafts,
                cut.value || best.limited);
    }

    private static PlannerState directCandidate(PlannerState base, String item, long shortage,
                                                long usedInventory, List<Offer> offers,
                                                PurchasePlan plan, Cut cut) {
        PlannerState result = new PlannerState(base);
        result.inventoryUsed = add(result.inventoryUsed, usedInventory, cut);
        long purchased = 0;
        for (PurchasePlan.Purchase purchase : plan.purchases()) {
            Offer offer = findOffer(offers, purchase.lot());
            if (offer == null) {
                continue;
            }
            Bought bought = new Bought(offer, purchase.packs());
            result.purchases.add(bought);
            purchased = add(purchased, bought.quantity(), cut);
            result.cost = add(result.cost, bought.cost(), cut);
        }
        addMissing(result, item, shortage - Math.min(shortage, purchased), cut);
        return result;
    }

    private static PlannerState craftCandidate(PlannerState base, long shortage, long usedInventory,
                                               RecipeInfo recipe, Cut cut) {
        PlannerState result = new PlannerState(base);
        result.inventoryUsed = add(result.inventoryUsed, usedInventory, cut);
        if (shortage > 0) {
            addCraft(result, recipe, ceilDiv(shortage, recipe.recipe.yield()), cut);
        }
        return result;
    }

    private static PlannerState mixedCandidate(PlannerState base, long shortage, long usedInventory,
                                               RecipeInfo recipe, Selection selection, Cut cut) {
        PlannerState result = new PlannerState(base);
        result.inventoryUsed = add(result.inventoryUsed, usedInventory, cut);
        for (Selected selected : selection.selected) {
            Bought bought = new Bought(selected.offer, selected.packs);
            result.purchases.add(bought);
            result.cost = add(result.cost, bought.cost(), cut);
        }
        long remaining = shortage - Math.min(shortage, selection.quantity);
        if (remaining > 0) {
            addCraft(result, recipe, ceilDiv(remaining, recipe.recipe.yield()), cut);
        }
        return result;
    }

    private static void addCraft(PlannerState state, RecipeInfo recipe, long runs, Cut cut) {
        if (runs <= 0) {
            return;
        }
        state.crafts.add(new Crafted(recipe.recipe, runs));
        for (Map.Entry<String, Integer> ingredient : recipe.recipe.ingredients().entrySet()) {
            long quantity = multiply(runs, ingredient.getValue(), cut);
            addDemand(state, ingredient.getKey(), quantity, cut);
        }
    }

    private static List<Selection> mixedSelections(long shortage, Recipe recipe, List<Offer> offers,
                                                   Cut cut) {
        if (shortage <= 1 || offers.isEmpty()) {
            return List.of();
        }
        List<IndexedOffer> ordered = new ArrayList<>();
        for (int i = 0; i < offers.size(); i++) {
            Offer offer = offers.get(i);
            if (validLot(offer.lot()) && offer.lot().count() / offer.lot().packSize() > 0) {
                ordered.add(new IndexedOffer(i, offer));
            }
        }
        ordered.sort((left, right) -> {
            PurchasePlan.Lot a = left.offer.lot();
            PurchasePlan.Lot b = right.offer.lot();
            long crossA = (long) a.packPrice() * b.packSize();
            long crossB = (long) b.packPrice() * a.packSize();
            int comparison = Long.compare(crossA, crossB);
            return comparison != 0 ? comparison : Integer.compare(left.index, right.index);
        });

        List<Selected> prefix = new ArrayList<>();
        long prefixQuantity = 0;
        List<Selection> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (IndexedOffer indexed : ordered) {
            if (prefixQuantity >= shortage) {
                break;
            }
            PurchasePlan.Lot lot = indexed.offer.lot();
            int capacity = lot.count() / lot.packSize();
            long maxUseful = (shortage - 1 - prefixQuantity) / lot.packSize();
            int maxPacks = (int) Math.min((long) capacity, maxUseful);
            if (maxPacks > 0) {
                TreeSet<Integer> counts = new TreeSet<>();
                for (int packs = 1; packs <= Math.min(maxPacks, 8); packs++) {
                    counts.add(packs);
                }
                counts.add(maxPacks);
                for (int runs : MIXED_RUN_THRESHOLDS) {
                    long craftCapacity = multiplyNoFlag(runs - 1L, recipe.yield());
                    if (craftCapacity >= shortage) {
                        continue;
                    }
                    long targetPurchase = shortage - craftCapacity;
                    if (targetPurchase <= prefixQuantity) {
                        continue;
                    }
                    long neededPacks = ceilDiv(targetPurchase - prefixQuantity, lot.packSize());
                    addNearby(counts, neededPacks, maxPacks);
                }

                for (int packs : counts) {
                    List<Selected> selected = new ArrayList<>(prefix);
                    selected.add(new Selected(indexed.offer, packs));
                    long quantity = selectionQuantity(selected);
                    if (quantity <= 0 || quantity >= shortage) {
                        continue;
                    }
                    String signature = selectionSignature(selected);
                    if (!seen.add(signature)) {
                        continue;
                    }
                    if (result.size() >= MAX_MIXED_SELECTIONS) {
                        cut.value = true;
                        break;
                    }
                    result.add(new Selection(List.copyOf(selected), quantity));
                }
            }
            if (capacity > 0) {
                prefix.add(new Selected(indexed.offer, capacity));
                prefixQuantity = addNoFlag(prefixQuantity, (long) capacity * lot.packSize());
            }
            if (result.size() >= MAX_MIXED_SELECTIONS) {
                break;
            }
        }
        return result;
    }

    private static void addNearby(Set<Integer> values, long count, int maximum) {
        for (long candidate = count - 1; candidate <= count + 1; candidate++) {
            if (candidate > 0 && candidate <= maximum) {
                values.add((int) candidate);
            }
        }
    }

    private static long selectionQuantity(List<Selected> selected) {
        long quantity = 0;
        for (Selected entry : selected) {
            quantity = addNoFlag(quantity, entry.offer.lot().packSize() * (long) entry.packs);
        }
        return quantity;
    }

    private static String selectionSignature(List<Selected> selected) {
        StringBuilder result = new StringBuilder();
        for (Selected entry : selected) {
            result.append(entry.offer.item()).append('@')
                    .append(entry.offer.lot().world()).append(':')
                    .append(entry.offer.lot().dimension()).append(':')
                    .append(entry.offer.lot().x()).append(':')
                    .append(entry.offer.lot().y()).append(':')
                    .append(entry.offer.lot().z()).append('=')
                    .append(entry.packs).append(';');
        }
        return result.toString();
    }

    private static Offer findOffer(List<Offer> offers, PurchasePlan.Lot lot) {
        for (Offer offer : offers) {
            if (offer.lot().equals(lot)) {
                return offer;
            }
        }
        return null;
    }

    private static List<String> outputFirstOrder(List<String> items, Map<String, Integer> indices,
                                                 List<RecipeInfo> recipes, Cut cut) {
        List<List<Integer>> edges = emptyGraph(items.size());
        int[] indegree = new int[items.size()];
        for (RecipeInfo recipe : recipes) {
            for (int ingredient : recipe.ingredients.keySet()) {
                edges.get(recipe.output).add(ingredient);
                indegree[ingredient]++;
            }
        }
        PriorityQueue<Integer> ready = new PriorityQueue<>();
        for (int i = 0; i < indegree.length; i++) {
            if (indegree[i] == 0) {
                ready.add(i);
            }
        }
        List<String> result = new ArrayList<>(items.size());
        boolean[] seen = new boolean[items.size()];
        while (!ready.isEmpty()) {
            int output = ready.remove();
            if (seen[output]) {
                continue;
            }
            seen[output] = true;
            result.add(items.get(output));
            for (int ingredient : edges.get(output)) {
                if (--indegree[ingredient] == 0) {
                    ready.add(ingredient);
                }
            }
        }
        if (result.size() != items.size()) {
            cut.value = true;
            for (int i = 0; i < items.size(); i++) {
                if (!seen[i]) {
                    result.add(items.get(i));
                }
            }
        }
        return result;
    }

    private static int[] stronglyConnectedComponents(List<List<Integer>> graph) {
        int count = graph.size();
        List<List<Integer>> reverse = emptyGraph(count);
        for (int from = 0; from < count; from++) {
            for (int to : graph.get(from)) {
                reverse.get(to).add(from);
            }
        }

        boolean[] visited = new boolean[count];
        List<Integer> finish = new ArrayList<>(count);
        int[] nodeStack = new int[count];
        int[] edgeStack = new int[count];
        for (int start = 0; start < count; start++) {
            if (visited[start]) {
                continue;
            }
            int depth = 0;
            nodeStack[0] = start;
            edgeStack[0] = 0;
            visited[start] = true;
            while (depth >= 0) {
                int node = nodeStack[depth];
                if (edgeStack[depth] < graph.get(node).size()) {
                    int next = graph.get(node).get(edgeStack[depth]++);
                    if (!visited[next]) {
                        visited[next] = true;
                        depth++;
                        nodeStack[depth] = next;
                        edgeStack[depth] = 0;
                    }
                } else {
                    finish.add(node);
                    depth--;
                }
            }
        }

        int[] component = new int[count];
        Arrays.fill(component, -1);
        int componentId = 0;
        int[] stack = new int[count];
        for (int i = finish.size() - 1; i >= 0; i--) {
            int start = finish.get(i);
            if (component[start] >= 0) {
                continue;
            }
            int size = 0;
            stack[size++] = start;
            component[start] = componentId;
            while (size > 0) {
                int node = stack[--size];
                for (int next : reverse.get(node)) {
                    if (component[next] < 0) {
                        component[next] = componentId;
                        stack[size++] = next;
                    }
                }
            }
            componentId++;
        }
        return component;
    }

    private static List<List<Integer>> emptyGraph(int size) {
        List<List<Integer>> graph = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            graph.add(new ArrayList<>());
        }
        return graph;
    }

    private static int compareStates(PlannerState left, PlannerState right) {
        int comparison = Long.compare(missingTotal(left.missing), missingTotal(right.missing));
        if (comparison != 0) {
            return comparison;
        }
        comparison = Long.compare(left.cost, right.cost);
        if (comparison != 0) {
            return comparison;
        }
        comparison = Long.compare(right.inventoryUsed, left.inventoryUsed);
        if (comparison != 0) {
            return comparison;
        }
        comparison = Integer.compare(left.purchases.size(), right.purchases.size());
        if (comparison != 0) {
            return comparison;
        }
        return Integer.compare(left.crafts.size(), right.crafts.size());
    }

    /**
     * Replays crafts ingredient-first (the reverse of the planner's output-first order). A craft
     * which lacks ingredients is reduced to the runs that can actually execute; missing inputs
     * and the resulting root-output shortages are both retained for the caller.
     */
    private static Replay replay(PlannerState state, Map<String, Long> rootDemand,
                                 Map<String, Long> inventory, Cut cut) {
        LinkedHashMap<String, Long> inventoryBalance = new LinkedHashMap<>(inventory);
        LinkedHashMap<String, Long> otherBalance = new LinkedHashMap<>();
        for (Bought purchase : state.purchases) {
            addBalance(otherBalance, purchase.offer().item(), purchase.quantity(), cut);
        }

        Crafted[] executable = new Crafted[state.crafts.size()];
        LinkedHashMap<String, Long> missing = new LinkedHashMap<>();
        long inventoryUsed = 0;
        for (int i = state.crafts.size() - 1; i >= 0; i--) {
            Crafted planned = state.crafts.get(i);
            Recipe recipe = planned.recipe();
            long runnable = planned.runs();
            for (Map.Entry<String, Integer> ingredient : recipe.ingredients().entrySet()) {
                long available = balance(inventoryBalance, otherBalance, ingredient.getKey());
                runnable = Math.min(runnable, available / ingredient.getValue());
            }

            for (Map.Entry<String, Integer> ingredient : recipe.ingredients().entrySet()) {
                long required = multiply(planned.runs(), ingredient.getValue(), cut);
                long available = balance(inventoryBalance, otherBalance, ingredient.getKey());
                addMissingMap(missing, ingredient.getKey(), required - Math.min(required, available), cut);
            }

            if (runnable > 0) {
                for (Map.Entry<String, Integer> ingredient : recipe.ingredients().entrySet()) {
                    long consumed = multiply(runnable, ingredient.getValue(), cut);
                    inventoryUsed = add(inventoryUsed,
                            consume(inventoryBalance, otherBalance, ingredient.getKey(), consumed), cut);
                }
                long output = multiply(runnable, recipe.yield(), cut);
                addBalance(otherBalance, recipe.output(), output, cut);
                executable[i] = new Crafted(recipe, runnable);
            }
        }

        long rootMissing = 0;
        for (Map.Entry<String, Long> root : rootDemand.entrySet()) {
            long available = balance(inventoryBalance, otherBalance, root.getKey());
            long used = Math.min(root.getValue(), available);
            inventoryUsed = add(inventoryUsed,
                    consume(inventoryBalance, otherBalance, root.getKey(), used), cut);
            long shortage = root.getValue() - used;
            rootMissing = add(rootMissing, shortage, cut);
            addMissingMap(missing, root.getKey(), shortage, cut);
        }

        List<Crafted> crafts = new ArrayList<>();
        for (Crafted crafted : executable) {
            if (crafted != null) {
                crafts.add(crafted);
            }
        }
        return new Replay(missing, crafts, rootMissing, inventoryUsed);
    }

    private static int compareReplays(PlannerState leftState, Replay left,
                                      PlannerState rightState, Replay right) {
        int comparison = Long.compare(left.rootMissing, right.rootMissing);
        if (comparison != 0) {
            return comparison;
        }
        comparison = Long.compare(missingTotal(left.missing), missingTotal(right.missing));
        if (comparison != 0) {
            return comparison;
        }
        comparison = Long.compare(leftState.cost, rightState.cost);
        if (comparison != 0) {
            return comparison;
        }
        comparison = Long.compare(right.inventoryUsed, left.inventoryUsed);
        return comparison != 0 ? comparison : compareStates(leftState, rightState);
    }

    private static long balance(Map<String, Long> inventory, Map<String, Long> other, String item) {
        return addNoFlag(inventory.getOrDefault(item, 0L), other.getOrDefault(item, 0L));
    }

    private static long consume(Map<String, Long> inventory, Map<String, Long> other,
                                String item, long quantity) {
        if (quantity <= 0) {
            return 0;
        }
        long fromInventory = Math.min(quantity, inventory.getOrDefault(item, 0L));
        reduceBalance(inventory, item, fromInventory);
        long remaining = quantity - fromInventory;
        long fromOther = Math.min(remaining, other.getOrDefault(item, 0L));
        reduceBalance(other, item, fromOther);
        return fromInventory;
    }

    private static void addBalance(Map<String, Long> balance, String item, long quantity, Cut cut) {
        if (quantity > 0) {
            balance.put(item, add(balance.getOrDefault(item, 0L), quantity, cut));
        }
    }

    private static void reduceBalance(Map<String, Long> balance, String item, long quantity) {
        if (quantity <= 0) {
            return;
        }
        long remaining = balance.getOrDefault(item, 0L) - quantity;
        if (remaining > 0) {
            balance.put(item, remaining);
        } else {
            balance.remove(item);
        }
    }

    private static void addMissingMap(Map<String, Long> missing, String item, long quantity, Cut cut) {
        if (quantity > 0) {
            missing.put(item, add(missing.getOrDefault(item, 0L), quantity, cut));
        }
    }

    private static long missingTotal(Map<String, Long> missing) {
        long total = 0;
        for (long quantity : missing.values()) {
            total = addNoFlag(total, quantity);
        }
        return total;
    }

    private static void addDemand(PlannerState state, String item, long quantity, Cut cut) {
        if (quantity > 0) {
            state.demand.put(item, add(state.demand.getOrDefault(item, 0L), quantity, cut));
        }
    }

    private static void addMissing(PlannerState state, String item, long quantity, Cut cut) {
        if (quantity > 0) {
            state.missing.put(item, add(state.missing.getOrDefault(item, 0L), quantity, cut));
        }
    }

    private static long add(long left, long right, Cut cut) {
        if (right > 0 && left > Long.MAX_VALUE - right) {
            cut.value = true;
            return Long.MAX_VALUE;
        }
        return left + right;
    }

    private static long addNoFlag(long left, long right) {
        return right > 0 && left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    private static long multiply(long left, long right, Cut cut) {
        if (left <= 0 || right <= 0) {
            return 0;
        }
        if (left > Long.MAX_VALUE / right) {
            cut.value = true;
            return Long.MAX_VALUE;
        }
        return left * right;
    }

    private static long multiplyNoFlag(long left, long right) {
        if (left <= 0 || right <= 0 || left > Long.MAX_VALUE / right) {
            return left <= 0 || right <= 0 ? 0 : Long.MAX_VALUE;
        }
        return left * right;
    }

    private static long ceilDiv(long value, long divisor) {
        return value / divisor + (value % divisor == 0 ? 0 : 1);
    }

    private static boolean validRecipe(Recipe recipe) {
        if (recipe == null || !validItem(recipe.output()) || recipe.yield() <= 0
                || recipe.ingredients().isEmpty()
                || recipe.ingredients().size() > MAX_INGREDIENTS_PER_RECIPE) {
            return false;
        }
        for (Map.Entry<String, Integer> ingredient : recipe.ingredients().entrySet()) {
            if (!validItem(ingredient.getKey()) || ingredient.getValue() == null
                    || ingredient.getValue() <= 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean validLot(PurchasePlan.Lot lot) {
        return lot != null && lot.count() > 0 && lot.packSize() > 0 && lot.packPrice() >= 0
                && lot.count() / lot.packSize() > 0;
    }

    private static boolean validItem(String item) {
        return item != null && !item.isBlank();
    }

    private static boolean addItem(String item, LinkedHashMap<String, Integer> indices) {
        if (!validItem(item) || indices.containsKey(item)) {
            return validItem(item);
        }
        if (indices.size() >= MAX_ITEMS) {
            return false;
        }
        indices.put(item, indices.size());
        return true;
    }

    private static LinkedHashMap<String, Long> positiveLongs(Map<String, Long> values) {
        LinkedHashMap<String, Long> result = new LinkedHashMap<>();
        if (values == null) {
            return result;
        }
        for (Map.Entry<String, Long> entry : values.entrySet()) {
            if (validItem(entry.getKey()) && entry.getValue() != null && entry.getValue() > 0) {
                result.put(entry.getKey(), entry.getValue());
            }
        }
        return result;
    }

    private static <V> Map<String, V> immutableMap(Map<String, V> source) {
        return Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    private static final class PlannerState {
        private final LinkedHashMap<String, Long> demand = new LinkedHashMap<>();
        private final LinkedHashMap<String, Long> missing = new LinkedHashMap<>();
        private final List<Bought> purchases = new ArrayList<>();
        private final List<Crafted> crafts = new ArrayList<>();
        private long cost;
        private long inventoryUsed;
        private boolean limited;

        private PlannerState() {
        }

        private PlannerState(PlannerState source) {
            demand.putAll(source.demand);
            missing.putAll(source.missing);
            purchases.addAll(source.purchases);
            crafts.addAll(source.crafts);
            cost = source.cost;
            inventoryUsed = source.inventoryUsed;
            limited = source.limited;
        }
    }

    private static final class RecipeInfo {
        private final Recipe recipe;
        private final int output;
        private final LinkedHashMap<Integer, Integer> ingredients;
        private boolean reachable;

        private RecipeInfo(Recipe recipe, int output, LinkedHashMap<Integer, Integer> ingredients) {
            this.recipe = recipe;
            this.output = output;
            this.ingredients = ingredients;
        }
    }

    private record IndexedOffer(int index, Offer offer) {
    }

    private record Selected(Offer offer, int packs) {
    }

    private record Selection(List<Selected> selected, long quantity) {
    }

    private record MixedCacheKey(RecipeInfo recipe, long shortage) {
    }

    private record Replay(Map<String, Long> missing, List<Crafted> crafts,
                          long rootMissing, long inventoryUsed) {
    }

    private static final class Cut {
        private boolean value;
    }
}
