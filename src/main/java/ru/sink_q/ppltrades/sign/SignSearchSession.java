package ru.sink_q.ppltrades.sign;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.PpltradesConfig.PriceUnit;
import ru.sink_q.ppltrades.PpltradesConfig.TargetSort;
import ru.sink_q.ppltrades.TradeCategories;
import ru.sink_q.ppltrades.price.ItemVariants;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.SequencedSet;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** Search state and bounded scanner. A tick reads live block entities; rendering reads the published snapshot. */
final class SignSearchSession {
    static final int RANGE = 64;
    static final int CATEGORY_BEAM_RANGE = 64;
    private static final int CATEGORY_ARRIVAL_RANGE = 10;
    private static final long CATEGORY_FADE_NANOS = 2_000_000_000L;
    private static final double TARGET_ARRIVAL_DISTANCE = 3.0;
    private static final String[] TARGET_ARROWS = {"↑", "↗", "→", "↘", "↓", "↙", "←", "↖"};
    private static final int CHUNK_RADIUS = RANGE / 16;
    static final int CHUNKS_PER_TICK = 6;
    static final int ENTITIES_PER_TICK = 48;
    static final long SCAN_BUDGET_NANOS = 4_000_000;
    private static final List<ChunkPos> NEARBY = nearbyOffsets();
    static final Comparator<BlockPos> POSITION_ORDER = Comparator.<BlockPos>comparingInt(BlockPos::getX)
            .thenComparingInt(BlockPos::getY).thenComparingInt(BlockPos::getZ);

    record Candidate(BlockPos barrel, AABB board, List<String> front, List<String> back, BarrelContents contents) {}
    record ChunkView(Object identity, Collection<BlockPos> livePositions, Function<BlockPos, Candidate> read) {}
    enum Style { STANDARD, CHEAPEST, EMPTY, INSUFFICIENT }
    record Marker(BlockPos pos, BlockPos barrel, SignSearchGeometry.Board board, SignSearchOffer.Label label,
                  Style style, String seller) {}
    record ItemSummary(ItemStack item, int found, int empty, int insufficient) {}
    record Navigation(BlockPos barrel, boolean sameWorld, boolean arrived, double distance, String direction,
                      int deltaX, int deltaY, int deltaZ) {}
    private record Published(Object world, List<Marker> markers, ItemSummary itemSummary) {}
    private record Entry(Candidate candidate, SignSearchOffer.Listing listing) {}
    private record Scan(ChunkPos pos, Object identity, Iterator<BlockPos> positions, Map<BlockPos, Entry> entries) {}
    private record BeamFade(long started, float from, float to) {
        float opacity(long now) {
            float progress = Math.clamp((now - started) / (float) CATEGORY_FADE_NANOS, 0.0F, 1.0F);
            float eased = progress * progress * (3.0F - 2.0F * progress);
            return from + (to - from) * eased;
        }
    }
    private record BeamFades(Object world, Map<TradeCategoryBeam, BeamFade> transitions) {}
    private static final BeamFades NO_BEAMS = new BeamFades(null, Map.of());

    private interface Search {
        SignSearchOffer.Listing find(Candidate candidate,
                                     BiFunction<List<String>, BarrelContents, SignSearchOffer.Listing> resolve);
    }

    private Object world;
    private Search search;
    private ChunkPos center;
    private BlockPos cameraBlock;
    private final SequencedSet<ChunkPos> queued = new LinkedHashSet<>();
    private final Map<ChunkPos, Map<BlockPos, Entry>> areas = new HashMap<>();
    private final LongSupplier nanoTime;
    private Scan scan;
    private PriceUnit priceUnit;
    private PriceCurrency priceCurrency;
    private char separator;
    private Object names;
    private boolean dirty;
    private TradeCategoryBeam categoryBeam;
    private boolean categoryBeamActive;
    private boolean categoryReached;
    private BlockPos targetBarrel;
    private List<BlockPos> targets = List.of();
    private int targetIndex = -1;
    private BlockPos searchOrigin;
    private TargetSort targetSort = TargetSort.PRICE;
    private boolean manualTarget;
    private record Rank(double price, int stock, double distance) {}
    private Map<BlockPos, Rank> ranks = Map.of();
    private boolean targetCleared;
    private volatile BeamFades beamFades = NO_BEAMS;
    private volatile Published published = new Published(null, List.of(), null);

    SignSearchSession() {
        this(System::nanoTime);
    }

    SignSearchSession(LongSupplier nanoTime) {
        this.nanoTime = nanoTime;
    }

    static Predicate<String> mask(String mask) {
        return Pattern.compile(mask).asPredicate();
    }

    static Predicate<String> text(String query) {
        List<String> words = Arrays.stream(normalize(query).split("(?U)\\s+")).filter(word -> !word.isEmpty()).toList();
        return words.isEmpty() ? null : side -> {
            String normalized = normalize(side);
            return words.stream().anyMatch(normalized::contains);
        };
    }

    private static String normalize(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFC).toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    static boolean matchesSide(Predicate<String> query, List<String> side) {
        return side.stream().anyMatch(line -> !line.isBlank()) && query.test(String.join(" ", side));
    }

    boolean start(Object world, Predicate<String> query) {
        return start(world, query, ItemStack.EMPTY);
    }

    boolean start(Object world, Predicate<String> query, ItemStack item) {
        return start(world, query, item, null);
    }

    boolean start(Object world, Predicate<String> query, ItemStack item, SignSearchWorld.OfferFilter filter) {
        String target = item.isEmpty() ? null : ItemVariants.priceKey(item);
        return startSearch(world, query == null ? null : (candidate, resolve) -> findOnSides(candidate, side -> {
            if (!matchesSide(query, side)) {
                return null;
            }
            var listing = resolve.apply(side, candidate.contents());
            String product = listing.productKey();
            return target == null || product == null || product.equals(target) || product.startsWith(target + "@")
                    ? listing : null;
        }, filter), item);
    }

    boolean startBook(Object world, SignBookOffers books, ItemStack item) {
        return startBook(world, books, item, null);
    }

    boolean startBook(Object world, SignBookOffers books, ItemStack item, SignSearchWorld.OfferFilter filter) {
        return startSearch(world, (candidate, resolve) -> findOnSides(candidate,
                side -> books.inspect(side, candidate.contents()), filter), item);
    }

    private static SignSearchOffer.Listing findOnSides(Candidate candidate,
            Function<List<String>, SignSearchOffer.Listing> resolve, SignSearchWorld.OfferFilter filter) {
        var front = filtered(candidate, candidate.front(), resolve, filter);
        if (hasAvailablePrice(front)) {
            return front;
        }
        var back = filtered(candidate, candidate.back(), resolve, filter);
        return front == null || hasAvailablePrice(back)
                || front.observedEmpty() && back != null && !back.observedEmpty()
                ? back : front;
    }

    private static SignSearchOffer.Listing filtered(Candidate candidate, List<String> side,
            Function<List<String>, SignSearchOffer.Listing> resolve, SignSearchWorld.OfferFilter filter) {
        var listing = resolve.apply(side);
        if (filter == null || listing == null) return listing;
        if (!hasAvailablePrice(listing) || SignOfferParser.isRental(side)) return null;
        return filter.matches(candidate.barrel(), listing.offer().diamondsPerPiece(), listing.seller(),
                candidate.contents().observedCount(listing.productKey())) ? listing : null;
    }

    private static boolean hasAvailablePrice(SignSearchOffer.Listing listing) {
        return listing != null && listing.hadEnoughStock() && listing.offer() != null;
    }

    private boolean startSearch(Object world, Search search, ItemStack item) {
        if (this.world == world) {
            clear();
        } else {
            changeWorld(world);
        }
        targetBarrel = null;
        targetCleared = false;
        if (world == null || search == null) {
            return false;
        }
        this.world = world;
        this.search = search;
        categoryBeam = item.isEmpty() ? null : TradeCategoryBeam.forEntry(TradeCategories.get(item));
        var summary = item.isEmpty() ? null : new ItemSummary(item.copyWithCount(1), 0, 0, 0);
        published = new Published(world, List.of(), summary);
        return true;
    }

    void clear() {
        fadeOutCategoryBeam();
        resetSearch();
        clearTarget();
    }

    private void resetSearch() {
        ranks = Map.of();
        manualTarget = false;
        targets = List.of();
        targetIndex = -1;
        searchOrigin = null;
        world = null;
        search = null;
        center = null;
        cameraBlock = null;
        scan = null;
        queued.clear();
        areas.clear();
        published = new Published(null, List.of(), null);
        names = null;
        dirty = false;
        categoryBeam = null;
        categoryBeamActive = false;
        categoryReached = false;
    }

    void changeWorld(Object next) {
        if (next == null) clearTarget();
        if (world != next) {
            resetSearch();
        }
        if (beamFades.world() != next) {
            beamFades = NO_BEAMS;
        }
    }

    boolean active(Object current) {
        return search != null && world == current;
    }

    boolean showing(Object current) {
        return current != null && published.world() == current;
    }

    boolean hasNavigationTarget() {
        return targetBarrel != null;
    }

    void clearTarget() {
        manualTarget = false;
        targetBarrel = null;
        targetIndex = -1;
        targetCleared = true;
        refreshTargetMarker();
    }

    int targetCount() { return targets.size(); }
    void setTargetSort(TargetSort sort) {
        if (targetSort == sort) return;
        targetSort = sort;
        ranks = Map.of();
        manualTarget = false;
        dirty = true;
    }
    int targetNumber() { return targetIndex + 1; }
    BlockPos activeTarget() { return targetIndex < 0 ? null : targetBarrel; }

    boolean nextTarget() {
        return cycleTarget(false);
    }

    boolean cycleTarget(boolean backwards) {
        if (targets.isEmpty()) {
            return false;
        }
        int current = backwards && targetIndex < 0 ? 0 : targetIndex;
        targetIndex = Math.floorMod(current + (backwards ? -1 : 1), targets.size());
        targetBarrel = targets.get(targetIndex);
        manualTarget = true;
        targetCleared = false;
        refreshTargetMarker();
        return true;
    }

    Navigation navigation(Object current, Vec3 player, float yaw) {
        if (targetBarrel == null) {
            return null;
        }
        if (world == null || current != world) {
            return new Navigation(targetBarrel, false, false, Double.NaN, null, 0, 0, 0);
        }
        return navigateTo(targetBarrel, player, yaw);
    }

    static Navigation navigateTo(BlockPos targetBarrel, Vec3 player, float yaw) {
        if (player == null) {
            return null;
        }
        BlockPos playerBlock = BlockPos.containing(player.x, player.y, player.z);
        Vec3 offset = Vec3.atCenterOf(targetBarrel).subtract(player);
        double distance = offset.length();
        return new Navigation(targetBarrel, true, distance <= TARGET_ARRIVAL_DISTANCE, distance,
                direction(targetBarrel, player, yaw), targetBarrel.getX() - playerBlock.getX(),
                targetBarrel.getY() - playerBlock.getY(), targetBarrel.getZ() - playerBlock.getZ());
    }

    static String direction(BlockPos target, Vec3 player, float yaw) {
        double targetX = target.getX() + 0.5 - player.x;
        double targetZ = target.getZ() + 0.5 - player.z;
        if (Math.hypot(targetX, targetZ) < 0.01) {
            return "•";
        }
        double radians = Math.toRadians(yaw);
        double forward = targetX * -Math.sin(radians) + targetZ * Math.cos(radians);
        double right = -targetX * Math.cos(radians) - targetZ * Math.sin(radians);
        int sector = (int) Math.floor((Math.toDegrees(Math.atan2(right, forward)) + 22.5) / 45.0);
        return TARGET_ARROWS[Math.floorMod(sector, TARGET_ARROWS.length)];
    }

    List<Marker> snapshot(Object current) {
        Published currentSnapshot = published;
        return currentSnapshot.world() == current ? currentSnapshot.markers() : List.of();
    }

    ItemSummary itemSummary(Object current) {
        Published currentSnapshot = published;
        return currentSnapshot.world() == current ? currentSnapshot.itemSummary() : null;
    }

    void setCategoryBeam(TradeCategoryBeam beam) {
        categoryBeam = beam;
    }

    List<TradeCategoryBeam> visibleCategoryBeams(Object current, Vec3 player) {
        var fades = beamFades;
        if (fades.world() != current || fades.transitions().isEmpty()) {
            return List.of();
        }
        long now = nanoTime.getAsLong();
        List<TradeCategoryBeam> visible = new ArrayList<>();
        fades.transitions().forEach((beam, fade) -> {
            float opacity = fade.opacity(now);
            if (opacity > 0 && inCategoryBeamRange(beam.origin().distanceToSqr(player))) {
                visible.add(beam.withOpacity(opacity));
            }
        });
        return visible;
    }

    /** Returns the beam only on the tick it appears, for the spatial sound. */
    TradeCategoryBeam updateCategoryBeam(Object current, Vec3 player) {
        if (!active(current) || categoryBeam == null || categoryReached) {
            return null;
        }
        double distance = categoryBeam.origin().distanceToSqr(player);
        if (distance <= CATEGORY_ARRIVAL_RANGE * CATEGORY_ARRIVAL_RANGE) {
            categoryReached = true;
            fadeOutCategoryBeam();
            return null;
        }
        if (categoryBeamActive || !inCategoryBeamRange(distance)) {
            return null;
        }
        categoryBeamActive = true;
        animateCategoryBeam(1.0F);
        return categoryBeam;
    }

    private static boolean inCategoryBeamRange(double distanceSquared) {
        return distanceSquared <= CATEGORY_BEAM_RANGE * CATEGORY_BEAM_RANGE;
    }

    private void fadeOutCategoryBeam() {
        if (categoryBeamActive) {
            animateCategoryBeam(0.0F);
            categoryBeamActive = false;
        }
    }

    private void animateCategoryBeam(float target) {
        long now = nanoTime.getAsLong();
        var transitions = new HashMap<>(beamFades.transitions());
        BeamFade previous = transitions.remove(categoryBeam);
        float opacity = previous == null ? 0.0F : previous.opacity(now);
        transitions.values().removeIf(fade -> fade.to() == 0 && fade.opacity(now) == 0);
        if (opacity > 0 || target > 0) {
            transitions.put(categoryBeam, new BeamFade(now, opacity, target));
        }
        beamFades = new BeamFades(world, Map.copyOf(transitions));
    }

    void chunkChanged(Object current, ChunkPos pos, boolean unloaded) {
        if (!active(current) || queuedNeighbors(pos).stream().noneMatch(this::near)) {
            return;
        }
        if (scan != null && scan.pos().equals(pos)) {
            scan = null;
        }
        if (unloaded) {
            dirty |= areas.remove(pos) != null;
            for (var entries : areas.values()) {
                dirty |= entries.values().removeIf(entry -> ChunkPos.containing(entry.candidate().barrel()).equals(pos));
            }
            // An in-progress neighbor may have seen a barrel before its chunk was removed.
            if (scan != null && adjacent(scan.pos(), pos)) {
                queued.addFirst(scan.pos());
                scan = null;
            }
            publish();
        } else {
            for (ChunkPos nearby : queuedNeighbors(pos)) {
                if (near(nearby)) {
                    queued.addFirst(nearby);
                }
            }
        }
    }

    private static boolean adjacent(ChunkPos a, ChunkPos b) {
        return Math.abs(a.x() - b.x()) + Math.abs(a.z() - b.z()) <= 1;
    }

    private static List<ChunkPos> queuedNeighbors(ChunkPos pos) {
        int x = pos.x();
        int z = pos.z();
        return List.of(new ChunkPos(x - 1, z), new ChunkPos(x + 1, z), new ChunkPos(x, z - 1),
                new ChunkPos(x, z + 1), pos);
    }

    void tick(Object current, BlockPos camera, Function<ChunkPos, ChunkView> loadedChunk,
              BiFunction<List<String>, BarrelContents, SignSearchOffer.Listing> resolve, Object names,
              PriceUnit unit, PriceCurrency currency, char separator) {
        changeWorld(current);
        if (!active(current)) {
            return;
        }
        if (!camera.equals(cameraBlock)) {
            cameraBlock = camera.immutable();
            dirty = true;
        }
        ChunkPos nextCenter = ChunkPos.containing(camera);
        if (this.names != names || center == null) {
            this.names = names;
            areas.clear();
            center = nextCenter;
            scan = null;
            queued.clear();
            queueNearby(null);
            dirty = true;
        } else if (!nextCenter.equals(center)) {
            ChunkPos previousCenter = center;
            center = nextCenter;
            areas.keySet().removeIf(pos -> !near(pos));
            queued.removeIf(pos -> !near(pos));
            if (scan != null && !near(scan.pos())) {
                scan = null;
            }
            queueNearby(previousCenter);
            dirty = true;
        }
        if (priceUnit != unit || priceCurrency != currency || this.separator != separator) {
            priceUnit = unit;
            priceCurrency = currency;
            this.separator = separator;
            dirty = true;
        }

        long started = nanoTime.getAsLong();
        int entities = 0;
        for (int chunks = 0; chunks < CHUNKS_PER_TICK && entities < ENTITIES_PER_TICK; chunks++) {
            if (chunks > 0 && nanoTime.getAsLong() - started >= SCAN_BUDGET_NANOS) {
                break;
            }
            ChunkView chunk;
            if (scan == null) {
                if (queued.isEmpty()) {
                    queueNearby(null);
                    break;
                }
                ChunkPos pos = queued.removeFirst();
                chunk = loadedChunk.apply(pos);
                if (chunk == null) {
                    dirty |= areas.remove(pos) != null;
                    continue;
                }
                // The fastutil map can be edited before the next tick, even while the chunk stays loaded.
                scan = new Scan(pos, chunk.identity(), List.copyOf(chunk.livePositions()).iterator(), new HashMap<>());
            } else {
                chunk = loadedChunk.apply(scan.pos());
            }
            if (chunk == null || scan.identity() != chunk.identity()) {
                dirty |= areas.remove(scan.pos()) != null;
                scan = null;
                continue;
            }
            Map<BlockPos, Entry> previous = areas.getOrDefault(scan.pos(), Map.of());
            while (entities < ENTITIES_PER_TICK && scan.positions().hasNext()
                    && (entities == 0 || nanoTime.getAsLong() - started < SCAN_BUDGET_NANOS)) {
                BlockPos pos = scan.positions().next();
                entities++;
                Candidate candidate = chunk.read().apply(pos);
                if (candidate == null) {
                    continue;
                }
                Entry old = previous.get(pos);
                var entry = old != null && old.candidate().equals(candidate) ? old
                        : new Entry(candidate, search.find(candidate, resolve));
                scan.entries().put(pos, entry);
            }
            if (!scan.positions().hasNext()) {
                scan.entries().keySet().retainAll(chunk.livePositions());
                if (!previous.equals(scan.entries())) {
                    areas.put(scan.pos(), scan.entries());
                    dirty = true;
                }
                scan = null;
            } else {
                break;
            }
        }
        publish();
    }

    private void publish() {
        if (!dirty) {
            return;
        }
        List<Marker> markers = new ArrayList<>();
        if (searchOrigin == null) searchOrigin = cameraBlock;
        Map<BlockPos, Rank> available = new HashMap<>();
        Comparator<Rank> order = switch (targetSort) {
            case PRICE -> Comparator.comparingDouble(Rank::price);
            case DISTANCE -> Comparator.comparingDouble(Rank::distance);
            case STOCK -> Comparator.comparingInt(Rank::stock).reversed();
            case VALUE -> Comparator.comparingDouble(r -> r.price() * (1 + r.distance() / 400));
        };
        var ranking = order.thenComparingDouble(Rank::distance);
        ItemSummary summary = published.itemSummary();
        int found = 0;
        int empty = 0;
        int insufficient = 0;
        for (var entries : areas.values()) {
            for (var match : entries.entrySet()) {
                BlockPos pos = match.getKey();
                Entry entry = match.getValue();
                var listing = entry.listing();
                if (listing == null) {
                    continue;
                }
                if (summary != null && pos.distSqr(cameraBlock) <= RANGE * RANGE) {
                    if (listing.observedEmpty()) {
                        empty++;
                    } else {
                        found++;
                        if (listing.observedInsufficient()) {
                            insufficient++;
                        }
                    }
                }
                Style style = listing.observedEmpty() ? Style.EMPTY
                        : listing.observedInsufficient() ? Style.INSUFFICIENT
                        : Style.STANDARD;
                var candidate = entry.candidate();
                if (listing.hadEnoughStock() && pos.distSqr(cameraBlock) <= RANGE * RANGE) {
                    Integer stock = targetSort == TargetSort.STOCK
                            ? candidate.contents().observedCount(listing.productKey()) : null;
                    double price = listing.offer() == null ? Double.POSITIVE_INFINITY : listing.offer().diamondsPerPiece();
                    var rank = new Rank(price, stock == null ? -1 : stock, Math.sqrt(candidate.barrel().distSqr(searchOrigin)));
                    available.merge(candidate.barrel(), rank, (a, b) -> ranking.compare(a, b) <= 0 ? a : b);
                }
                markers.add(new Marker(pos, candidate.barrel(), SignSearchGeometry.board(candidate.board(), pos, candidate.barrel()),
                        SignSearchOffer.label(listing.offer(), priceUnit, priceCurrency, separator), style, listing.seller()));
            }
        }
        updateTargets(available, ranking);
        markTarget(markers);
        published = new Published(world, List.copyOf(markers),
                summary == null ? null : new ItemSummary(summary.item(), found, empty, insufficient));
        dirty = false;
    }

    private void updateTargets(Map<BlockPos, Rank> available, Comparator<Rank> ranking) {
        if (available.equals(ranks) && available.size() == targets.size()) return;
        ranks = available;
        targets = available.keySet().stream().sorted(Comparator
                .comparing((BlockPos pos) -> available.get(pos), ranking).thenComparing(POSITION_ORDER)).toList();
        if (targetCleared) return;
        int retained = manualTarget ? targets.indexOf(targetBarrel) : -1;
        if (retained < 0) manualTarget = false;
        targetIndex = retained >= 0 ? retained : targets.isEmpty() ? -1 : 0;
        targetBarrel = targetIndex < 0 ? null : targets.get(targetIndex);
    }

    private void refreshTargetMarker() {
        if (published.markers().isEmpty()) return;
        var markers = new ArrayList<>(published.markers());
        markTarget(markers);
        published = new Published(world, List.copyOf(markers), published.itemSummary());
    }

    private void markTarget(List<Marker> markers) {
        markers.replaceAll(m -> {
            if (m.style() == Style.EMPTY || m.style() == Style.INSUFFICIENT) return m;
            Style style = m.barrel().equals(activeTarget()) ? Style.CHEAPEST : Style.STANDARD;
            return m.style() == style ? m : new Marker(m.pos(), m.barrel(), m.board(), m.label(), style, m.seller());
        });
    }

    private boolean near(ChunkPos pos) {
        return near(center, pos);
    }

    private static boolean near(ChunkPos center, ChunkPos pos) {
        return center != null && Math.abs(center.x() - pos.x()) <= CHUNK_RADIUS
                && Math.abs(center.z() - pos.z()) <= CHUNK_RADIUS;
    }

    private void queueNearby(ChunkPos previousCenter) {
        for (ChunkPos offset : NEARBY) {
            var pos = new ChunkPos(center.x() + offset.x(), center.z() + offset.z());
            if (!near(previousCenter, pos)) {
                queued.addLast(pos);
            }
        }
    }

    private static List<ChunkPos> nearbyOffsets() {
        List<ChunkPos> result = new ArrayList<>();
        for (int x = -CHUNK_RADIUS; x <= CHUNK_RADIUS; x++) {
            for (int z = -CHUNK_RADIUS; z <= CHUNK_RADIUS; z++) {
                result.add(new ChunkPos(x, z));
            }
        }
        result.sort(Comparator.comparingInt(pos -> pos.x() * pos.x() + pos.z() * pos.z()));
        return List.copyOf(result);
    }
}
