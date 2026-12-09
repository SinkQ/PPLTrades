package ru.sink_q.ppltrades.sign;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import net.fabricmc.fabric.api.client.rendering.v1.RenderStateDataKey;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelExtractionEvents;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderContext;
import net.fabricmc.fabric.api.client.rendering.v1.level.LevelRenderEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.blockentity.BeaconRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.rendertype.RenderTypes;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.ARGB;
import net.minecraft.util.LightCoordsUtil;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.TradeCategories;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

record TradeCategoryBeam(Vec3 origin, int color) {
    // The fixed entrance coordinates belong to this world, which can be recognized before the price API responds.
    private static final String PEPELAND_11_TRADING_WORLD = "cc13cfb228a19c15";
    private static final int CARDINAL_OFFSET = 29;
    private static final int DIAGONAL_OFFSET = 26;
    private static final int BEAM_SIDES = 16;
    private static final float BEAM_RADIUS = 2.5F;
    private static final float TEXTURE_REPEAT_HEIGHT = 32.0F;
    private static final int TEXTURE_SCROLL_TICKS = 80;
    private static final Identifier BEAM_TEXTURE = Identifier.fromNamespaceAndPath(Ppltrades.MOD_ID,
            "textures/entity/category_beam.png");
    private static final Map<String, TradeCategoryBeam> ENTRANCES = Map.of(
            "mob-drops", new TradeCategoryBeam(-DIAGONAL_OFFSET, -1, DIAGONAL_OFFSET, 0xFFFFFFFF),
            "miscellaneous", new TradeCategoryBeam(-CARDINAL_OFFSET, 0, 0, 0xFFF9669E),
            "books", new TradeCategoryBeam(-DIAGONAL_OFFSET, -1, -DIAGONAL_OFFSET, 0xFFFF832F),
            "blocks", new TradeCategoryBeam(0, 0, -CARDINAL_OFFSET, 0xFFFFC934),
            "armor-and-tools", new TradeCategoryBeam(DIAGONAL_OFFSET, -1, -DIAGONAL_OFFSET, 0xFFAC69F2),
            "valuables", new TradeCategoryBeam(CARDINAL_OFFSET, 0, 0, 0xFF28DCE9),
            "food-and-potions", new TradeCategoryBeam(DIAGONAL_OFFSET, -1, DIAGONAL_OFFSET, 0xFFFF4E35),
            "dyes-and-plants", new TradeCategoryBeam(0, 0, CARDINAL_OFFSET, 0xFFA6D935));
    private static final RenderStateDataKey<List<RenderBeam>> RENDER_BEAMS = RenderStateDataKey.create();
    private static final SoundEvent APPEAR = SoundEvent.createVariableRangeEvent(
            Identifier.fromNamespaceAndPath(Ppltrades.MOD_ID, "category_beam"));

    private record Face(Vec3 start, Vec3 end, float u, float nextU, List<List<BeamGlassOcclusion.Point>> visible) {}
    private record RenderBeam(TradeCategoryBeam beam, List<Face> faces) {}

    private TradeCategoryBeam(int x, int y, int z, int color) {
        this(new Vec3(x, y, z), color);
    }

    static boolean supportsWorld(String worldId) {
        return PEPELAND_11_TRADING_WORLD.equals(worldId);
    }

    static TradeCategoryBeam forEntry(TradeCategories.Entry entry) {
        return entry == null ? null : ENTRANCES.get(entry.categoryId());
    }

    static TradeCategoryBeam forQuery(String query, ItemNameIndex names) {
        var keys = names.exactKeys(query);
        if (keys.isEmpty()) {
            keys = exactLeveledBookKeys(query, names);
        }
        var candidates = keys.stream().map(key -> {
            int variant = key.indexOf('@');
            return forEntry(TradeCategories.get(variant < 0 ? key : key.substring(0, variant)));
        }).distinct().toList();
        return candidates.size() == 1 ? candidates.getFirst() : null;
    }

    private static List<String> exactLeveledBookKeys(String query, ItemNameIndex names) {
        String normalized = ItemNameIndex.normalize(query);
        int split = normalized.lastIndexOf(' ');
        if (split < 0) {
            return List.of();
        }
        String numeral = normalized.substring(split + 1);
        int level = numeral.equals("1") ? 1 : SignNames.romanBookLevel(numeral);
        if (level == 0) {
            return List.of();
        }
        // The sign index omits level one and uses Arabic numerals for English book names.
        String base = normalized.substring(0, split);
        return names.exactKeys(level == 1 ? base : base + " " + level).stream()
                .filter(key -> key.startsWith("enchanted_book@") && key.endsWith("=" + level))
                .toList();
    }

    static void register(SignSearchSession session) {
        LevelExtractionEvents.END_EXTRACTION.register(context -> {
            var client = Minecraft.getInstance();
            var player = client.player;
            List<TradeCategoryBeam> beams = PpltradesConfig.get().signSearchCategoryBeam
                    && player != null && player.level() == context.level()
                    ? session.visibleCategoryBeams(context.level(), player.position()) : List.of();
            if (beams.isEmpty()) {
                context.levelState().setData(RENDER_BEAMS, List.of());
                return;
            }
            var camera = context.camera();
            var frustum = camera.getCullFrustum();
            // Allow for a third-person camera while bounding the scan even with a remote camera.
            int viewDistance = Math.min(client.options.getEffectiveRenderDistance() + 1,
                    SignSearchSession.CATEGORY_BEAM_RANGE / 16 + 1) * 16;
            List<RenderBeam> renderBeams = new ArrayList<>();
            for (var beam : beams) {
                if (frustum.isVisible(beam.bounds())) {
                    var faces = beam.visibleFaces(context.level(), frustum, camera.position(), viewDistance);
                    if (!faces.isEmpty()) {
                        renderBeams.add(new RenderBeam(beam, faces));
                    }
                }
            }
            context.levelState().setData(RENDER_BEAMS, List.copyOf(renderBeams));
        });
        LevelRenderEvents.COLLECT_SUBMITS.register(TradeCategoryBeam::submit);
    }

    TradeCategoryBeam withOpacity(float opacity) {
        return opacity == 1.0F ? this : new TradeCategoryBeam(origin, ARGB.multiplyAlpha(color, opacity));
    }

    private AABB bounds() {
        return new AABB(origin.x - BEAM_RADIUS, origin.y, origin.z - BEAM_RADIUS,
                origin.x + BEAM_RADIUS, origin.y + BeaconRenderer.MAX_RENDER_Y, origin.z + BEAM_RADIUS);
    }

    private List<Face> visibleFaces(ClientLevel level, Frustum frustum, Vec3 eye, int viewDistance) {
        var occlusion = BeamGlassOcclusion.capture(level, frustum, eye, origin, BEAM_RADIUS,
                BeaconRenderer.MAX_RENDER_Y, viewDistance);
        var faces = new ArrayList<Face>(BEAM_SIDES);
        Vec3 start = new Vec3(BEAM_RADIUS, 0, 0);
        for (int side = 0; side < BEAM_SIDES; side++) {
            float u = side / (float) BEAM_SIDES;
            float nextU = (side + 1) / (float) BEAM_SIDES;
            double angle = Math.TAU * nextU;
            var end = new Vec3(BEAM_RADIUS * Math.cos(angle), 0, BEAM_RADIUS * Math.sin(angle));
            var visible = occlusion.visibleSide(origin.add(start), origin.add(end), BeaconRenderer.MAX_RENDER_Y);
            if (!visible.isEmpty()) {
                faces.add(new Face(start, end, u, nextU, visible));
            }
            start = end;
        }
        return faces;
    }

    private static void submit(LevelRenderContext context) {
        var state = context.levelState();
        var beams = state.getDataOrDefault(RENDER_BEAMS, List.of());
        float time = Math.floorMod(state.gameTime, TEXTURE_SCROLL_TICKS) + state.worldPartialTicks;
        float scroll = time / TEXTURE_SCROLL_TICKS;
        for (var render : beams) {
            render.beam.submit(context, render.faces, scroll);
        }
    }

    private void submit(LevelRenderContext context, List<Face> faces, float scroll) {
        var offset = origin.subtract(context.levelState().cameraRenderState.pos);
        var pose = context.poseStack();
        pose.pushPose();
        pose.translate(offset.x, offset.y, offset.z);
        context.submitNodeCollector().submitCustomGeometry(pose, RenderTypes.beaconBeam(BEAM_TEXTURE, true),
                (beamPose, vertices) -> draw(beamPose, vertices, faces, scroll));
        pose.popPose();
    }

    private void draw(PoseStack.Pose pose, VertexConsumer vertices, List<Face> faces, float scroll) {
        float bottomV = 1.0F - scroll;
        for (Face face : faces) {
            for (var polygon : face.visible) {
                if (polygon.size() == 4) {
                    for (var point : polygon) {
                        vertex(pose, vertices, face, point, bottomV);
                    }
                } else {
                    // The vanilla beacon pipeline accepts quads. Three corners plus a duplicate emit one triangle.
                    for (int i = 1; i + 1 < polygon.size(); i++) {
                        vertex(pose, vertices, face, polygon.getFirst(), bottomV);
                        vertex(pose, vertices, face, polygon.get(i), bottomV);
                        vertex(pose, vertices, face, polygon.get(i + 1), bottomV);
                        vertex(pose, vertices, face, polygon.get(i + 1), bottomV);
                    }
                }
            }
        }
    }

    private void vertex(PoseStack.Pose pose, VertexConsumer vertices, Face face, BeamGlassOcclusion.Point point, float bottomV) {
        float x = (float) Mth.lerp(point.u(), face.start.x, face.end.x);
        float z = (float) Mth.lerp(point.u(), face.start.z, face.end.z);
        float y = (float) point.height();
        float u = Mth.lerp((float) point.u(), face.u, face.nextU);
        vertices.addVertex(pose, x, y, z).setColor(color).setUv(u, bottomV + y / TEXTURE_REPEAT_HEIGHT)
                .setOverlay(OverlayTexture.NO_OVERLAY).setLight(LightCoordsUtil.FULL_BRIGHT).setNormal(pose, 0, 1, 0);
    }

    void playSound(Minecraft client) {
        client.getSoundManager().play(new SimpleSoundInstance(APPEAR, SoundSource.BLOCKS, 1.0F, 1.0F,
                RandomSource.create(), origin.x, origin.y, origin.z));
    }
}
