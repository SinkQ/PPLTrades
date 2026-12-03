package ru.sink_q.ppltrades.price;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.PepeLand;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.sign.SignScanItems;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Таблички торговых бочек вокруг игрока в торговом мире — без открытия бочек. Цена известна по тексту,
 * остаток — нет: сервер показывает такие лоты отдельно (в «Текущих лотах» цена жёлтая, в бочке «?»).
 * <p>
 * Чтобы не было лагов, работа разложена по тикам: за тик обходится несколько чанков (только их блок-сущности,
 * а не блоки) и разбирается несколько бочек, всё в пределах ~1 мс. Бочка отправляется, только если её
 * табличка новая или изменилась (или прошло {@link #RESEND_MS}); пачки уходят не чаще раза в
 * {@link #SEND_SPACING_MS}. Сразу после входа в торговый мир — полный проход, дальше — повторный раз в
 * {@link #RESCAN_MS}, чтобы заметить подгрузившиеся чанки и новые таблички.
 */
public final class SignScanner {
    private static final long TICK_BUDGET_NANOS = 1_000_000L;
    private static final int MAX_CHUNKS_PER_TICK = 32;
    private static final int MAX_RADIUS_CHUNKS = 16;
    private static final long RESCAN_MS = 30_000L;
    private static final long RESEND_MS = 6 * 60 * 60 * 1000L;
    private static final long SEND_SPACING_MS = 5_000L;
    private static final long MIN_BACKOFF_MS = 30_000L;
    private static final long MAX_BACKOFF_MS = 30 * 60 * 1000L;
    private static final int MAX_BATCH = 50;
    /** Сервер принимает тело до 64 КБ. */
    private static final int MAX_BODY_BYTES = 56 * 1024;
    private static final int MAX_PENDING = 3000;
    private static final int MAX_REMEMBERED = 50_000;
    private static final int MAX_SIGN_LINE = 90;

    /** Что уже видели: хэш текста табличек и когда последний раз отправили (0 — не отправляли). */
    private record Seen(int hash, long sentAt) {
    }

    /** Бочка в конкретном мире: у миров PepeLand одинаковые измерения, различает их только id. */
    private record Place(String world, BlockPos pos) {
    }

    private static ClientLevel level;
    private static String world;
    private static final ArrayDeque<long[]> chunks = new ArrayDeque<>();
    private static final ArrayDeque<BlockPos> barrels = new ArrayDeque<>();
    private static final Set<BlockPos> queued = new HashSet<>();
    /** Переживает выход из торгового мира: вернувшись, не отправляем то же самое заново. */
    private static final Map<Place, Seen> seen = new HashMap<>();
    /** Готовые к отправке бочки: при новом тексте старая запись заменяется. */
    private static final LinkedHashMap<BlockPos, JsonObject> pending = new LinkedHashMap<>();
    private static long nextPassAt;
    private static long nextSendAt;
    private static long backoff = MIN_BACKOFF_MS;
    private static boolean sending;
    /** Сервер не знает /v1/sign-scans (старая версия): до перезахода не пытаемся. */
    private static boolean unsupported;

    private SignScanner() {
    }

    /** Каждый тик, пока игрок в торговом мире и сбор цен включён. */
    public static void tick(Minecraft mc) {
        if (!PpltradesConfig.get().scanSigns || mc.level == null || mc.player == null) {
            reset();
            return;
        }
        String currentWorld = PepeLand.worldId();
        if (mc.level != level || currentWorld == null || !currentWorld.equals(world)) {
            reset();
            level = mc.level;
            world = currentWorld;
        }
        long now = System.currentTimeMillis();
        long deadline = System.nanoTime() + TICK_BUDGET_NANOS;
        if (chunks.isEmpty() && barrels.isEmpty() && now >= nextPassAt) {
            startPass(mc);
            nextPassAt = now + RESCAN_MS;
        }
        int chunkCount = 0;
        while (!chunks.isEmpty() && chunkCount++ < MAX_CHUNKS_PER_TICK && System.nanoTime() < deadline) {
            long[] chunk = chunks.poll();
            collectBarrels(chunk[0], chunk[1]);
        }
        while (!barrels.isEmpty() && System.nanoTime() < deadline) {
            BlockPos barrel = barrels.poll();
            queued.remove(barrel);
            inspect(barrel, now);
        }
        if (!pending.isEmpty() && !sending && !unsupported && now >= nextSendAt) {
            send(mc);
        }
    }

    /** Вышли из торгового мира: обход прекращаем, неотправленные бочки пересмотрим в следующий раз. */
    public static void reset() {
        pending.keySet().forEach(pos -> seen.remove(new Place(world, pos)));
        level = null;
        world = null;
        chunks.clear();
        barrels.clear();
        queued.clear();
        pending.clear();
        nextPassAt = 0;
    }

    /** После отключения от сервера: следующий сервер может уже поддерживать сканирование. */
    public static void onDisconnect() {
        reset();
        unsupported = false;
        backoff = MIN_BACKOFF_MS;
        nextSendAt = 0;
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

    private static void collectBarrels(long cx, long cz) {
        LevelChunk chunk = level.getChunkSource().getChunk((int) cx, (int) cz, ChunkStatus.FULL, false);
        if (chunk == null) {
            return;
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

    private static void inspect(BlockPos barrel, long now) {
        if (!level.hasChunkAt(barrel) || !(level.getBlockState(barrel).getBlock() instanceof BarrelBlock)) {
            return;
        }
        List<List<String>> signs = readSigns(barrel);
        if (signs.isEmpty()) {
            return;
        }
        int hash = signs.hashCode();
        Place place = new Place(world, barrel);
        Seen before = seen.get(place);
        if (before != null && before.hash() == hash && (before.sentAt() == 0 || now - before.sentAt() < RESEND_MS)) {
            return; // уже отправлена или не распознана с этим же текстом
        }
        SignScanItems.Guess guess = SignScanItems.identify(signs);
        if (seen.size() >= MAX_REMEMBERED && before == null) {
            seen.clear(); // предел памяти: в худшем случае бочки отправятся ещё раз
        }
        if (guess == null) {
            seen.put(place, new Seen(hash, 0));
            pending.remove(barrel);
            return;
        }
        seen.put(place, new Seen(hash, now));
        if (pending.size() >= MAX_PENDING && !pending.containsKey(barrel)) {
            return; // сервер давно не отвечает: новые бочки подождут следующего прохода
        }
        JsonObject scan = new JsonObject();
        scan.addProperty("x", barrel.getX());
        scan.addProperty("y", barrel.getY());
        scan.addProperty("z", barrel.getZ());
        scan.addProperty("item", guess.item());
        if (!guess.variant().isEmpty()) {
            scan.addProperty("variant", guess.variant());
        }
        scan.addProperty("maxStack", guess.maxStack());
        JsonArray signArray = new JsonArray();
        for (List<String> lines : signs) {
            JsonArray array = new JsonArray();
            lines.forEach(array::add);
            signArray.add(array);
        }
        scan.add("signs", signArray);
        pending.put(barrel, scan);
    }

    /** Непустые таблички на боковых гранях бочки — как в отчёте об открытой бочке (тот же порядок сторон). */
    private static List<List<String>> readSigns(BlockPos barrel) {
        List<List<String>> out = new ArrayList<>(4);
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos pos = barrel.relative(dir);
            if (!level.hasChunkAt(pos)) {
                continue;
            }
            BlockState state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof WallSignBlock) || state.getValue(WallSignBlock.FACING) != dir
                    || !(level.getBlockEntity(pos) instanceof SignBlockEntity sign)) {
                continue;
            }
            List<String> lines = lines(sign.getText(SignTextSlot.FRONT));
            if (lines == null) {
                lines = lines(sign.getText(SignTextSlot.BACK));
            }
            if (lines != null) {
                out.add(lines);
            }
        }
        return out;
    }

    /** Строки стороны таблички или null, если она пустая. */
    private static List<String> lines(SignText text) {
        List<String> lines = new ArrayList<>(4);
        boolean empty = true;
        for (Component message : text.getMessages(false)) {
            String line = message.getString();
            if (line.length() > MAX_SIGN_LINE) {
                line = line.substring(0, MAX_SIGN_LINE);
            }
            empty &= line.isBlank();
            lines.add(line);
        }
        return empty ? null : lines;
    }

    private static void send(Minecraft mc) {
        String server = PepeLand.currentAddress();
        if (server == null || world == null || level == null) {
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("modVersion", FabricLoader.getInstance().getModContainer(Ppltrades.MOD_ID)
                .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("dev"));
        body.addProperty("server", server);
        body.addProperty("world", world);
        body.addProperty("dimension", level.dimension().identifier().toString());
        JsonArray scans = new JsonArray();
        Map<BlockPos, JsonObject> batch = new LinkedHashMap<>();
        int size = body.toString().length() + 16;
        for (Iterator<Map.Entry<BlockPos, JsonObject>> it = pending.entrySet().iterator();
             it.hasNext() && batch.size() < MAX_BATCH; ) {
            Map.Entry<BlockPos, JsonObject> e = it.next();
            int bytes = e.getValue().toString().getBytes(StandardCharsets.UTF_8).length + 1;
            if (size + bytes > MAX_BODY_BYTES && !batch.isEmpty()) {
                break;
            }
            size += bytes;
            scans.add(e.getValue());
            batch.put(e.getKey(), e.getValue());
            it.remove();
        }
        body.add("scans", scans);
        sending = true;
        ClientLevel sentFrom = level;
        String sentWorld = world;
        PriceApi.shopRequest("/v1/sign-scans", body, (status, json) -> {
            sending = false;
            long now = System.currentTimeMillis();
            if (status == 200) {
                backoff = MIN_BACKOFF_MS;
                nextSendAt = now + SEND_SPACING_MS;
                return;
            }
            if (status == 404 || status == 405) {
                unsupported = true;
                seen.clear();
                pending.clear();
                Ppltrades.LOGGER.info("Сервер цен не принимает таблички без открытия бочки");
                return;
            }
            if (status == 400 || status == 422) {
                nextSendAt = now + SEND_SPACING_MS; // пачку не примут и в следующий раз
                return;
            }
            // 0 (сеть), 401, 429, 5xx: вернём пачку и подождём
            if (sentFrom == level) {
                batch.forEach(pending::putIfAbsent);
            } else {
                batch.keySet().forEach(pos -> seen.remove(new Place(sentWorld, pos)));
            }
            nextSendAt = now + backoff;
            backoff = Math.min(MAX_BACKOFF_MS, backoff * 2);
        });
    }
}
