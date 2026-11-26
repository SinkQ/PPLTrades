package ru.sink_q.ppltrades;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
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
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

/**
 * Highlights the most recently selected barrel and matching shop signs for a purchase plan.
 *
 * The box rendering is based on Pochatok's SignBoxRenderer (MIT License,
 * Copyright (c) 2024 TheEvilM, https://modrinth.com/mod/pochatok).
 */
public final class BarrelHighlight {
    private static final long DURATION_MS = 5 * 60_000;
    private static final long SHOP_DURATION_MS = 10 * 60_000;
    private static final int COLOR = 0x602DD4BF;
    private static final int SHOP_COLOR = 0x80FFF8DF;
    private static final double SHOP_RANGE_SQUARED = 64.0 * 64.0;
    private static final int MAX_SHOP_DRAWS = 32;
    private static final int MAX_SHOP_TARGETS = 4096;
    private static final int BOX_VERTEX_COUNT = 6 * 4 * 3;
    private static final int VERTEX_BYTES = 16;

    private static final RenderPipeline PIPELINE = RenderPipelines.register(
            RenderPipeline.builder(RenderPipelines.DEBUG_FILLED_SNIPPET)
                    .withLocation(Identifier.parse(Ppltrades.MOD_ID + ":pipeline/barrel_highlight"))
                    .withCull(false)
                    .withDepthStencilState(Optional.empty())
                    .build());
    private static final RenderType BOX = RenderType.create(Ppltrades.MOD_ID + ":barrel_highlight",
            RenderSetup.builder(PIPELINE).createRenderSetup());

    private static BlockPos target;
    private static ClientLevel level;
    private static long untilMs;
    private static volatile ShopSet activeShops = new ShopSet(List.of(), 0);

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
        LevelRenderEvents.END_MAIN.register(context -> render(context.poseStack()));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> clearShops());
    }

    /** Highlights one barrel in the current client level. */
    public static void show(BlockPos pos) {
        Minecraft mc = Minecraft.getInstance();
        target = pos.immutable();
        level = mc.level;
        untilMs = System.currentTimeMillis() + DURATION_MS;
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
        return target != null && target.equals(pos) && System.currentTimeMillis() <= untilMs;
    }

    public static void clear() {
        target = null;
    }

    /** Removes the applicable highlight after a barrel is opened. */
    public static void onBarrelOpened(BlockPos pos) {
        if (pos == null) {
            return;
        }
        if (pos.equals(target)) {
            target = null;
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

    private static void render(PoseStack poseStack) {
        Minecraft mc = Minecraft.getInstance();
        long now = System.currentTimeMillis();
        boolean showSingle = target != null;
        if (showSingle && (mc.level == null || mc.level != level || now > untilMs)) {
            target = null;
            showSingle = false;
        }

        if (mc.level == null) {
            return;
        }
        ShopSet currentShops = activeShops;
        List<ShopTarget> shops = currentShops.targets();
        boolean showShops = !shops.isEmpty() && now <= currentShops.untilMs() && PepeLand.isConnected();
        if (!showShops && !shops.isEmpty() && now > currentShops.untilMs()
                && activeShops == currentShops) {
            clearShops();
        }
        if (!showSingle && !showShops) {
            return;
        }

        Vec3 cameraPosition = mc.gameRenderer.mainCamera().position();
        List<AABB> matchingSigns = showShops ? matchingSigns(mc.level, shops, cameraPosition) : List.of();
        if (!showSingle && matchingSigns.isEmpty()) {
            return;
        }
        int bufferSize = 4096 + matchingSigns.size() * BOX_VERTEX_COUNT * VERTEX_BYTES;
        try (StagedVertexBuffer buffer = new StagedVertexBuffer(() -> Ppltrades.MOD_ID, bufferSize)) {
            StagedVertexBuffer.Draw draw = buffer.appendDraw(BOX.format(), BOX.primitiveTopology(),
                    BOX.sortOnUpload() ? RenderSystem.getProjectionType().vertexSorting() : null);
            VertexConsumer consumer = buffer.getVertexBuilder(draw);
            Vec3 renderOffset = cameraPosition.reverse();

            if (showSingle) {
                drawBox(new AABB(target).inflate(0.02).move(renderOffset), COLOR, poseStack, consumer);
            }
            if (!matchingSigns.isEmpty()) {
                int color = shopColor(now);
                for (AABB sign : matchingSigns) {
                    drawBox(sign.inflate(0.03).move(renderOffset), color, poseStack, consumer);
                }
            }

            buffer.upload();
            StagedVertexBuffer.ExecuteInfo info = buffer.getExecuteInfo(draw);
            if (info != null) {
                RenderTarget main = mc.gameRenderer.mainRenderTarget();
                try (RenderPass pass = RenderSystem.getDevice().createCommandEncoder().createRenderPass(
                        () -> Ppltrades.MOD_ID + ":barrel_highlight", main.getColorTextureView(), Optional.empty(),
                        main.getDepthTextureView(), OptionalDouble.empty())) {
                    RenderSystem.bindDefaultUniforms(pass);
                    BOX.prepare().drawFromBuffer(info, pass);
                }
            }
            buffer.endDraw();
        }
    }

    private static int shopColor(long now) {
        if (PpltradesConfig.get().litematicaHighlightMode != PpltradesConfig.LitematicaHighlightMode.RAINBOW) {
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

    private static List<AABB> matchingSigns(Level level, List<ShopTarget> shops, Vec3 cameraPosition) {
        String world = PepeLand.worldId();
        if (world == null) {
            return List.of();
        }
        String dimension = level.dimension().identifier().toString();
        List<AABB> signs = new ArrayList<>(Math.min(MAX_SHOP_DRAWS, shops.size()));
        for (ShopTarget shop : shops) {
            if (!shop.world().equals(world) || !shop.dimension().equals(dimension)) {
                continue;
            }
            BlockPos barrel = shop.barrel();
            double dx = barrel.getX() + 0.5 - cameraPosition.x;
            double dy = barrel.getY() + 0.5 - cameraPosition.y;
            double dz = barrel.getZ() + 0.5 - cameraPosition.z;
            if (dx * dx + dy * dy + dz * dz > SHOP_RANGE_SQUARED) {
                continue;
            }
            AABB sign = findMatchingSign(level, barrel, shop.sign());
            if (sign != null) {
                signs.add(sign);
                if (signs.size() >= MAX_SHOP_DRAWS) {
                    break;
                }
            }
        }
        return signs;
    }

    private static AABB findMatchingSign(Level level, BlockPos barrel, List<String> advertisedSign) {
        if (!level.hasChunkAt(barrel)) {
            return null;
        }
        if (!(level.getBlockState(barrel).getBlock() instanceof BarrelBlock)) {
            return null;
        }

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
            if (matchesSign(sign, advertisedSign)) {
                var shape = state.getShape(level, signPos);
                return shape.isEmpty() ? new AABB(signPos) : shape.bounds().move(signPos);
            }
        }
        return null;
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
