package ru.sink_q.ppltrades.sign;

import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import ru.sink_q.ppltrades.PpltradesConfig.PriceCurrency;
import ru.sink_q.ppltrades.PpltradesConfig.PriceUnit;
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
    }

    private void resetSearch() {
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
        BlockPos cheapest = cheapest();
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
                        : pos.equals(cheapest) ? Style.CHEAPEST : Style.STANDARD;
                var candidate = entry.candidate();
                markers.add(new Marker(pos, candidate.barrel(), SignSearchGeometry.board(candidate.board(), pos, candidate.barrel()),
                        SignSearchOffer.label(listing.offer(), priceUnit, priceCurrency, separator), style, listing.seller()));
            }
        }
        published = new Published(world, List.copyOf(markers),
                summary == null ? null : new ItemSummary(summary.item(), found, empty, insufficient));
        dirty = false;
    }

    private BlockPos cheapest() {
        BlockPos best = null;
        double bestPrice = Double.POSITIVE_INFINITY;
        double bestDistance = Double.POSITIVE_INFINITY;
        String product = null;
        for (var entries : areas.values()) {
            for (var entry : entries.entrySet()) {
                var listing = entry.getValue().listing();
                if (listing == null) {
                    continue;
                }
                BlockPos pos = entry.getKey();
                double distance = pos.distSqr(cameraBlock);
                if (distance > RANGE * RANGE) {
                    continue;
                }
                String key = listing.productKey();
                if (key != null) {
                    if (product != null && !product.equals(key)) {
                        return null;
                    }
                    product = key;
                }
                if (!listing.hadEnoughStock() || listing.offer() == null) {
                    continue;
                }
                double price = listing.offer().diamondsPerPiece();
                if (price < bestPrice || price == bestPrice && (distance < bestDistance
                        || distance == bestDistance && POSITION_ORDER.compare(pos, best) < 0)) {
                    best = pos;
                    bestPrice = price;
                    bestDistance = distance;
                }
            }
        }
        return best;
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
