package ru.sink_q.ppltrades.price;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import ru.sink_q.ppltrades.PepeLand;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.sign.BarrelSigns;
import ru.sink_q.ppltrades.sign.SignScanItems;

import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Таблички торговых бочек вокруг игрока в торговом мире — без открытия бочек. Цена известна по тексту,
 * остаток — нет: сервер показывает такие лоты отдельно (в «Текущих лотах» цена жёлтая, в бочке «?»).
 */
public final class SignScanner {
    private static final Gson GSON = new Gson();
    private static final long TICK_BUDGET_NANOS = 1_000_000L;
    private static final int MAX_CHUNKS_PER_TICK = 32;
    private static final int MAX_RADIUS_CHUNKS = 16;
    private static final long RESCAN_MS = 30_000L;
    private static final long RESEND_MS = 6 * 60 * 60 * 1000L;
    private static final int MAX_REMEMBERED = 50_000;

    private record Seen(int hash, long queuedAt) {}
    private record Area(String world, String dimension, int x, int z) {}

    // Identity check only: never keep a discarded level and its loaded chunks alive.
    private static WeakReference<ClientLevel> scannedLevel = new WeakReference<>(null);
    private static String world;
    private static String dimension;
    private static final ArrayDeque<long[]> chunks = new ArrayDeque<>();
    private static final ArrayDeque<BlockPos> barrels = new ArrayDeque<>();
    private static final Set<BlockPos> queued = new HashSet<>();
    private static final Map<Area, Map<BlockPos, Seen>> seen = new HashMap<>();
    private static int remembered;
    private static long nextPassAt;
    private static long nextAdmissionAt;

    private SignScanner() {
    }

    /** Каждый тик, пока игрок в торговом мире и сбор цен включён. */
    public static void tick(Minecraft mc) {
        if (!PpltradesConfig.get().scanSigns || mc.level == null || mc.player == null) {
            reset();
            return;
        }
        String currentWorld = PepeLand.worldId();
        ClientLevel level = mc.level;
        if (level != scannedLevel.get() || currentWorld == null || !currentWorld.equals(world)) {
            reset();
            scannedLevel = new WeakReference<>(level);
            world = currentWorld;
            dimension = level.dimension().identifier().toString();
        }
        long now = System.currentTimeMillis();
        if (now < nextAdmissionAt || PriceApi.signQueueFull()) {
            // The durable queue can still drain while local scanning is paused.
            PriceApi.flushSignScans(PepeLand.currentAddress());
            return;
        }
        long deadline = System.nanoTime() + TICK_BUDGET_NANOS;
        if (chunks.isEmpty() && barrels.isEmpty() && now >= nextPassAt) {
            startPass(mc);
            nextPassAt = now + RESCAN_MS;
        }
        int chunkCount = 0;
        while (!chunks.isEmpty() && chunkCount++ < MAX_CHUNKS_PER_TICK && System.nanoTime() < deadline) {
            long[] chunk = chunks.poll();
            collectBarrels(level, chunk[0], chunk[1]);
        }
        while (!barrels.isEmpty() && now >= nextAdmissionAt && System.nanoTime() < deadline
                && !PriceApi.signQueueFull()) {
            BlockPos barrel = barrels.poll();
            queued.remove(barrel);
            inspect(level, barrel, now);
        }
        PriceApi.flushSignScans(PepeLand.currentAddress());
    }

    /** Abandon only the local traversal, not the durable upload queue. */
    public static void reset() {
        scannedLevel.clear();
        world = null;
        dimension = null;
        chunks.clear();
        barrels.clear();
        queued.clear();
        nextPassAt = 0;
        nextAdmissionAt = 0;
    }

    public static void onDisconnect() {
        reset();
        seen.clear();
        remembered = 0;
    }

    /** Чанки в радиусе прорисовки, от ближних к дальним. */
    private static void startPass(Minecraft mc) {
        int radius = Math.min(MAX_RADIUS_CHUNKS, Math.max(2, mc.options.getEffectiveRenderDistance()));
        int cx = mc.player.getBlockX() >> 4;
        int cz = mc.player.getBlockZ() >> 4;
        List<long[]> order = new ArrayList<>((2 * radius + 1) * (2 * radius + 1));
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                order.add(new long[]{cx + dx, cz + dz, (long) dx * dx + (long) dz * dz});
            }
        }
        order.sort((a, b) -> Long.compare(a[2], b[2]));
        chunks.addAll(order);
    }

    private static void collectBarrels(ClientLevel level, long cx, long cz) {
        LevelChunk chunk = level.getChunkSource().getChunk((int) cx, (int) cz, ChunkStatus.FULL, false);
        if (chunk == null) {
            return;
        }
        var known = seen.get(new Area(world, dimension, (int) cx, (int) cz));
        if (known != null) {
            for (BlockPos pos : known.keySet()) {
                if (queued.add(pos)) {
                    barrels.add(pos);
                }
            }
        }
        for (BlockEntity be : chunk.getBlockEntities().values()) {
            if (!(be instanceof SignBlockEntity)) {
                continue;
            }
            BlockState state = be.getBlockState();
            if (!(state.getBlock() instanceof WallSignBlock)) {
                continue;
            }
            BlockPos barrel = be.getBlockPos().relative(state.getValue(WallSignBlock.FACING).getOpposite()).immutable();
            if (level.hasChunkAt(barrel) && level.getBlockState(barrel).getBlock() instanceof BarrelBlock
                    && queued.add(barrel)) {
                barrels.add(barrel);
            }
        }
    }

    private static void inspect(ClientLevel level, BlockPos barrel, long now) {
        if (!level.hasChunkAt(barrel)) {
            return;
        }
        Area area = new Area(world, dimension, barrel.getX() >> 4, barrel.getZ() >> 4);
        var known = seen.get(area);
        Seen previous = known == null ? null : known.get(barrel);
        boolean exists = level.getBlockState(barrel).getBlock() instanceof BarrelBlock;
        if (exists && !allSignChunksLoaded(barrel, level::hasChunkAt)) {
            return; // a missing neighbor is not evidence that the seller removed a sign
        }
        List<List<String>> signs = exists ? BarrelSigns.read(level, barrel) : List.of();
        if (signs.isEmpty() && previous == null) {
            return;
        }
        int hash = signs.hashCode();
        if (previous != null && previous.hash() == hash && now - previous.queuedAt() < RESEND_MS) {
            return;
        }
        var guess = SignScanItems.identify(signs);
        JsonObject scan = new JsonObject();
        scan.addProperty("world", world);
        scan.addProperty("dimension", dimension);
        scan.addProperty("x", barrel.getX());
        scan.addProperty("y", barrel.getY());
        scan.addProperty("z", barrel.getZ());
        scan.addProperty("observedAtMs", now);
        if (guess == null) {
            scan.addProperty("withdrawn", true);
        } else {
            scan.addProperty("item", guess.item());
            if (!guess.variant().isEmpty()) {
                scan.addProperty("variant", guess.variant());
            }
            scan.addProperty("maxStack", guess.maxStack());
        }
        scan.add("signs", GSON.toJsonTree(signs));
        var admission = PriceApi.enqueueSignScan(scan);
        if (admission == ReportOutbox.Admission.FULL) {
            // Do not consume the rest of the traversal while the queue is full.
            nextAdmissionAt = now + RESCAN_MS;
            if (queued.add(barrel)) barrels.addFirst(barrel);
            return;
        }
        if (admission == ReportOutbox.Admission.TOO_LARGE) {
            return; // an oversized record must not block other positions
        }
        if (signs.isEmpty()) {
            // No offer remains to refresh. A sign added later is discovered in the normal sweep.
            if (known != null && known.remove(barrel) != null) {
                remembered--;
                if (known.isEmpty()) {
                    seen.remove(area);
                }
            }
            return;
        }
        if (remembered >= MAX_REMEMBERED && previous == null) {
            seen.clear();
            remembered = 0;
        }
        if (seen.computeIfAbsent(area, key -> new HashMap<>()).put(barrel, new Seen(hash, now)) == null) {
            remembered++;
        }
    }

    static boolean allSignChunksLoaded(BlockPos barrel, java.util.function.Predicate<BlockPos> loaded) {
        for (Direction side : Direction.Plane.HORIZONTAL) {
            if (!loaded.test(barrel.relative(side))) {
                return false;
            }
        }
        return true;
    }
}
