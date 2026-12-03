package ru.sink_q.ppltrades;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.ProjectionType;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.CompareOp;
import com.mojang.renderpearl.api.pipeline.DepthStencilState;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.StagedVertexBuffer;
import net.minecraft.client.renderer.rendertype.RenderSetup;
import net.minecraft.client.renderer.rendertype.RenderType;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import ru.sink_q.ppltrades.shop.ShopNotifier;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Predicate;

/**
 * Tracks explicitly selected barrels and draws depth-tested barrels for all search actions.
 *
 * The box rendering is based on Pochatok's SignBoxRenderer (MIT License,
 * Copyright (c) 2024 TheEvilM, https://modrinth.com/mod/pochatok).
 */
public final class BarrelHighlight {
    private static final long DURATION_MS = 5 * 60_000;
    private static final long SHOP_DURATION_MS = 10 * 60_000;
    public static final int STANDARD_COLOR = 0x702DD4BF;
    private static final int OWN_BARREL_COLOR = 0x709B63F0;
    private static final int OWN_BARREL_EDGE = 0xFFDAB8FF;
    private static final int SHOP_COLOR = 0x80FFF8DF;
    private static final double SHOP_RANGE_SQUARED = 64.0 * 64.0;
    private static final int MAX_SHOP_DRAWS = 32;
    private static final int MAX_SHOP_TARGETS = 4096;
    private static final int BOX_VERTEX_COUNT = 6 * 4 * 3;
    private static final int VERTEX_BYTES = 16;
    private static final boolean IRIS_LOADED = FabricLoader.getInstance().isModLoaded("iris");

    private static final class WorldPass {
        private static final RenderPipeline PIPELINE = RenderPipelines.register(
                RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
                        .withLocation(Identifier.fromNamespaceAndPath(Ppltrades.MOD_ID, "pipeline/search_barrel"))
                        .withDepthStencilState(new DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false))
                        .withCull(true)
                        .build());
        private static final RenderType BOX = RenderType.create(Ppltrades.MOD_ID + ":search_barrel",
                RenderSetup.builder(PIPELINE).createRenderSetup());
    }

    public record Tint(BlockPos barrel, int color, int edgeColor) {}

    private static Selection selection;
    private static volatile ShopSet activeShops = new ShopSet(List.of(), 0);

    private record Selection(ClientLevel level, BlockPos barrel, long untilMs, int color, int edgeColor, String owner) {}

    private record ShopSet(List<ShopTarget> targets, long untilMs) {
    }

    /**
     * Public API location and sign text for an advertised shop.
     * Sign lines are the four visible lines supplied by the price API.
     */
    public record ShopTarget(String world, String dimension, BlockPos barrel, List<String> sign) {
    }

    private BarrelHighlight() {
    }

    public static void register() {
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register((mc, level) -> selection = null);
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            selection = null;
            clearShops();
        });
    }

    /** Highlights one barrel in the current client level. */
    public static boolean show(BlockPos pos) {
        return show(pos, locationMessage(pos));
    }

    public static boolean showOwnBarrel(BlockPos pos) {
        Minecraft mc = Minecraft.getInstance();
        String owner = mc.getUser().getName();
        if (mc.level == null || !canMarkOwnBarrel(mc.level, pos, owner)) {
            return false;
        }
        return show(pos, locationMessage(pos), OWN_BARREL_COLOR, OWN_BARREL_EDGE, owner);
    }

    private static Component locationMessage(BlockPos pos) {
        return Component.translatable("ppltrades.barrel.highlighted",
                pos.getX() + " " + pos.getY() + " " + pos.getZ());
    }

    static boolean show(BlockPos pos, Component message) {
        return show(pos, message, STANDARD_COLOR, TradeScreenTheme.ACCENT_TEXT, null);
    }

    private static boolean show(BlockPos pos, Component message, int color, int edgeColor, String owner) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return false;
        }
        selection = new Selection(mc.level, pos.immutable(), System.currentTimeMillis() + DURATION_MS,
                color, edgeColor, owner);
        SignSearch.notifyHighlight(mc, message);
        return true;
    }

    public static boolean inCurrentWorld(String world, String dimension) {
        ClientLevel level = Minecraft.getInstance().level;
        return level != null && PepeLand.isConnected() && world != null && world.equals(PepeLand.worldId())
                && level.dimension().identifier().toString().equals(dimension);
    }

    /**
     * Replaces advertised shop targets. Targets without a world, dimension, or
     * usable sign text are rejected rather than guessed from their coordinates.
     */
    public static int showShops(Collection<ShopTarget> targets) {
        if (targets == null || targets.isEmpty()) {
            clearShops();
            return 0;
        }

        List<ShopTarget> accepted = new ArrayList<>();
        for (ShopTarget target : targets) {
            ShopTarget copy = copyIfValid(target);
            if (copy != null) {
                accepted.add(copy);
                if (accepted.size() == MAX_SHOP_TARGETS) {
                    break;
                }
            }
        }
        List<ShopTarget> immutable = List.copyOf(accepted);
        long expiry = immutable.isEmpty() ? 0 : System.currentTimeMillis() + SHOP_DURATION_MS;
        activeShops = new ShopSet(immutable, expiry);
        if (!immutable.isEmpty()) {
            int count = immutable.size();
            SignSearch.notifyHighlight(Minecraft.getInstance(), Component.translatable("ppltrades.barrel.highlighted_many", count));
        }
        return immutable.size();
    }

    public static boolean hasShops() {
        ShopSet shops = activeShops;
        return !shops.targets().isEmpty() && System.currentTimeMillis() <= shops.untilMs();
    }

    public static void clearShops() {
        activeShops = new ShopSet(List.of(), 0);
    }

    private static ShopTarget copyIfValid(ShopTarget target) {
        if (target == null || target.world() == null || target.world().isBlank()
                || target.dimension() == null || target.dimension().isBlank()
                || target.barrel() == null || target.sign() == null || target.sign().size() != 4) {
            return null;
        }
        List<String> sign = canonicalize(target.sign());
        if (sign == null || sign.stream().allMatch(String::isBlank)) {
            return null;
        }
        return new ShopTarget(target.world(), target.dimension(), target.barrel().immutable(), sign);
    }

    private static List<String> canonicalize(List<String> lines) {
        List<String> canonical = new ArrayList<>(lines.size());
        for (String line : lines) {
            if (line == null) {
                return null;
            }
            canonical.add(line.length() > 90 ? line.substring(0, 90) : line);
        }
        return List.copyOf(canonical);
    }

    public static boolean isShown(BlockPos pos) {
        Selection current = selection;
        return current != null && current.barrel().equals(pos)
                && selectedIn(Minecraft.getInstance().level, System.currentTimeMillis());
    }

    public static void clear() {
        selection = null;
    }

    public static boolean hasSelection(ClientLevel level) {
        return selectedIn(level, System.currentTimeMillis()) || hasShops();
    }

    private static boolean selectedIn(ClientLevel level, long now) {
        Selection current = selection;
        return current != null && current.level() == level && now <= current.untilMs();
    }

    /** Removes the applicable highlight after a barrel is opened. */
    public static void onBarrelOpened(BlockPos pos) {
        if (pos == null) {
            return;
        }
        if (isShown(pos)) {
            clear();
        }

        ShopSet current = activeShops;
        Minecraft mc = Minecraft.getInstance();
        if (current.targets().isEmpty() || mc.level == null) {
            return;
        }
        String world = PepeLand.worldId();
        String dimension = mc.level.dimension().identifier().toString();
        if (world == null || dimension.isBlank()) {
            return;
        }
        List<ShopTarget> remaining = current.targets().stream()
                .filter(shop -> !(shop.barrel().equals(pos)
                        && shop.world().equals(world)
                        && shop.dimension().equals(dimension)))
                .toList();
        if (remaining.size() != current.targets().size() && activeShops == current) {
            activeShops = new ShopSet(remaining, remaining.isEmpty() ? 0 : current.untilMs());
        }
    }

    public static Map<BlockPos, Tint> visible(ClientLevel level, Vec3 camera, PpltradesConfig config) {
        Map<BlockPos, Tint> tints = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        if (selectedIn(level, now) && isLoadedBarrel(level, selection.barrel())
                && (selection.owner() == null || hasOwnedSign(level, selection.barrel(), selection.owner()))) {
            BlockPos barrel = selection.barrel();
            tints.put(barrel, new Tint(barrel, selection.color(), selection.edgeColor()));
        }

        ShopSet shops = activeShops;
        if (shops.targets().isEmpty() || now > shops.untilMs() || !PepeLand.isConnected()) {
            return tints;
        }
        String world = PepeLand.worldId();
        String dimension = level.dimension().identifier().toString();
        int color = shopColor(now, config.litematicaHighlightMode);
        for (ShopTarget shop : shops.targets()) {
            BlockPos barrel = shop.barrel();
            if (shop.world().equals(world) && shop.dimension().equals(dimension)
                    && !tints.containsKey(barrel)
                    && Vec3.atCenterOf(barrel).distanceToSqr(camera) <= SHOP_RANGE_SQUARED
                    && isLoadedBarrel(level, barrel) && hasMatchingSign(level, barrel, shop.sign())) {
                tints.put(barrel, new Tint(barrel, color, color | 0xFF000000));
                if (tints.size() >= MAX_SHOP_DRAWS) {
                    break;
                }
            }
        }
        return tints;
    }

    public static boolean canDrawWithWorldDepth() {
        return !IRIS_LOADED;
    }

    public static void drawWithWorldDepth(Minecraft mc, Vec3 camera, Matrix4fc view, GpuBufferSlice projection,
                                          Collection<Tint> tints) {
        if (tints.isEmpty()) {
            return;
        }
        var oldProjection = RenderSystem.getProjectionMatrixBuffer();
        var oldProjectionType = RenderSystem.getProjectionType();
        var modelView = RenderSystem.getModelViewStack();
        modelView.pushMatrix().identity();
        RenderSystem.setProjectionMatrix(projection, ProjectionType.PERSPECTIVE);
        try (StagedVertexBuffer buffer = new StagedVertexBuffer(() -> Ppltrades.MOD_ID + ":search_barrel",
                tints.size() * BOX_VERTEX_COUNT * VERTEX_BYTES)) {
            RenderType box = WorldPass.BOX;
            var draw = buffer.appendDraw(box.format(), box.primitiveTopology(), null);
            var vertices = buffer.getVertexBuilder(draw);
            PoseStack pose = new PoseStack();
            pose.mulPose(view);
            Vec3 offset = camera.reverse();
            for (var tint : tints) {
                drawBox(new AABB(tint.barrel()).inflate(0.001).move(offset), tint.color(), pose, vertices);
            }
            buffer.upload();
            var info = buffer.getExecuteInfo(draw);
            if (info != null) {
                RenderTarget main = mc.gameRenderer.mainRenderTarget();
                try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                        () -> Ppltrades.MOD_ID + ":search_barrel", main.getColorTextureView(), Optional.empty(),
                        main.getDepthTextureView(), OptionalDouble.empty())) {
                    RenderSystem.bindDefaultUniforms(pass);
                    box.prepare().drawFromBuffer(info, pass);
                }
            }
            buffer.endDraw();
        } finally {
            RenderSystem.setProjectionMatrix(oldProjection, oldProjectionType);
            modelView.popMatrix();
        }
    }

    private static int shopColor(long now, PpltradesConfig.LitematicaHighlightMode mode) {
        if (mode != PpltradesConfig.LitematicaHighlightMode.RAINBOW) {
            return SHOP_COLOR;
        }
        double hue = (now % 6000L) / 6000.0;
        double sector = hue * 6.0;
        int index = (int) sector;
        double fraction = sector - index;
        double p = 0.28;
        double q = 1.0 - 0.72 * fraction;
        double t = 0.28 + 0.72 * fraction;
        double red;
        double green;
        double blue;
        switch (index) {
            case 0 -> { red = 1.0; green = t; blue = p; }
            case 1 -> { red = q; green = 1.0; blue = p; }
            case 2 -> { red = p; green = 1.0; blue = t; }
            case 3 -> { red = p; green = q; blue = 1.0; }
            case 4 -> { red = t; green = p; blue = 1.0; }
            default -> { red = 1.0; green = p; blue = q; }
        }
        int r = (int) Math.round(red * 255);
        int g = (int) Math.round(green * 255);
        int b = (int) Math.round(blue * 255);
        return 0x80000000 | r << 16 | g << 8 | b;
    }

    private static boolean isLoadedBarrel(Level level, BlockPos barrel) {
        return level.hasChunkAt(barrel) && level.getBlockState(barrel).is(Blocks.BARREL);
    }

    private static boolean hasMatchingSign(Level level, BlockPos barrel, List<String> advertisedSign) {
        return hasAttachedSign(level, barrel, sign -> matchesSign(sign, advertisedSign));
    }

    private static boolean canMarkOwnBarrel(Level level, BlockPos barrel, String owner) {
        if (!level.hasChunkAt(barrel)) {
            return true;
        }
        if (!isLoadedBarrel(level, barrel)) {
            return false;
        }
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            if (!level.hasChunkAt(barrel.relative(direction))) {
                return true;
            }
        }
        return hasOwnedSign(level, barrel, owner);
    }

    private static boolean hasOwnedSign(Level level, BlockPos barrel, String owner) {
        return hasAttachedSign(level, barrel, sign -> ShopNotifier.signsMention(
                List.of(signLines(sign, SignTextSlot.FRONT), signLines(sign, SignTextSlot.BACK)), owner));
    }

    private static List<String> signLines(SignBlockEntity sign, SignTextSlot side) {
        return sign.getText(side).getMessages(false).stream().map(Component::getString).toList();
    }

    private static boolean hasAttachedSign(Level level, BlockPos barrel, Predicate<SignBlockEntity> matches) {
        for (Direction direction : Direction.Plane.HORIZONTAL) {
            BlockPos signPos = barrel.relative(direction);
            if (!level.hasChunkAt(signPos)) {
                continue;
            }
            BlockState state = level.getBlockState(signPos);
            if (!(state.getBlock() instanceof WallSignBlock)
                    || state.getValue(WallSignBlock.FACING) != direction) {
                continue;
            }
            BlockEntity blockEntity = level.getBlockEntity(signPos);
            if (!(blockEntity instanceof SignBlockEntity sign)) {
                continue;
            }
            if (!sign.isRemoved() && matches.test(sign)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesSign(SignBlockEntity sign, List<String> advertisedSign) {
        return matchesSignText(sign.getText(SignTextSlot.FRONT), advertisedSign)
                || matchesSignText(sign.getText(SignTextSlot.BACK), advertisedSign);
    }

    private static boolean matchesSignText(net.minecraft.world.level.block.entity.SignText text,
                                           List<String> advertisedSign) {
        List<Component> messages = text.getMessages(false);
        if (messages.size() != 4) {
            return false;
        }
        for (int i = 0; i < messages.size(); i++) {
            String line = messages.get(i).getString();
            if (!(line.length() > 90 ? line.substring(0, 90) : line).equals(advertisedSign.get(i))) {
                return false;
            }
        }
        return true;
    }

    /** Draws the six faces of one box. */
    private static void drawBox(AABB box, int color, PoseStack poseStack, VertexConsumer consumer) {
        PoseStack.Pose pose = poseStack.last();
        float x1 = (float) box.minX, y1 = (float) box.minY, z1 = (float) box.minZ;
        float x2 = (float) box.maxX, y2 = (float) box.maxY, z2 = (float) box.maxZ;
        float[][] quads = {
                {x1, y1, z1, x2, y1, z1, x2, y1, z2, x1, y1, z2},
                {x1, y2, z1, x1, y2, z2, x2, y2, z2, x2, y2, z1},
                {x1, y1, z1, x1, y2, z1, x2, y2, z1, x2, y1, z1},
                {x2, y1, z1, x2, y2, z1, x2, y2, z2, x2, y1, z2},
                {x1, y1, z2, x2, y1, z2, x2, y2, z2, x1, y2, z2},
                {x1, y1, z1, x1, y1, z2, x1, y2, z2, x1, y2, z1},
        };
        for (float[] quad : quads) {
            for (int i = 0; i < 12; i += 3) {
                consumer.addVertex(pose, quad[i], quad[i + 1], quad[i + 2]).setColor(color);
            }
        }
    }
}
