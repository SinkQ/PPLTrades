package ru.sink_q.ppltrades.sign;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.CollisionContext;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import ru.sink_q.ppltrades.BarrelHudHighlight;
import ru.sink_q.ppltrades.BarrelHighlight;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.TradeScreenTheme;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ru.sink_q.ppltrades.sign.SignSearchSession.Style.EMPTY;

final class SignSearchRenderer {
    private static final int SEARCH_EDGE = 0xFF91F4DB;
    static final int BEST_EDGE = 0xFFFFCF64;
    private static final int EMPTY_EDGE = 0x4C8D9A9F;
    private static final int EDGE_SHADOW = 0xD8121920;
    private static final int CLASSIC_BACKGROUND = 0xD51B1E26;
    private static final int CLASSIC_TEXT = 0xFFF4FAFF;
    private static final int CLASSIC_CROSS = 0xFFFF6B6B;
    private static final int INSUFFICIENT_COLOR = 0xFFE6AD74;
    private static final int ROW_HEIGHT = 16;
    private static final int CROSS_SIZE = 7;
    private static final int CLASSIC_CROSS_SIZE = 13;
    private static final int PAD = 3;
    private static final int ICON = 12;
    private static final int ICON_GAP = 2;
    private static final int AVATAR_GAP = 4;
    private static final int MAX_WORLD_HIGHLIGHTS = 192;
    private static final double[] SIGHT_SAMPLES = {0.5, 0.06, 0.94};
    static final RenderPipeline OUTLINE_PIPELINE = RenderPipelines.GUI;

    private SignSearchRenderer() {}

    private static boolean drawsWithWorldDepth(PpltradesConfig config) {
        return config.signSearchHighlights && !config.signSearchThroughBlocks
                && BarrelHighlight.canDrawWithWorldDepth();
    }

    static void drawWorldHighlights(Minecraft mc, GameRenderState state, GpuBufferSlice worldProjection,
                                    PpltradesConfig config) {
        if (!drawsWithWorldDepth(config)) {
            return;
        }
        var camera = state.levelRenderState.cameraRenderState;
        var tints = BarrelHighlight.visible(mc.level, camera.pos, config, SignSearchWorld.active(mc.level));
        tints.values().removeIf(target -> !camera.cullFrustum.isVisible(new AABB(target.barrel())));
        if (!config.signSearchClassicMode) {
            var candidates = SignSearchGeometry.byPriority(SignSearchWorld.snapshot(mc.level), camera.pos).iterator();
            while (candidates.hasNext() && tints.size() < MAX_WORLD_HIGHLIGHTS) {
                var marker = candidates.next();
                if (!tints.containsKey(marker.barrel()) && camera.cullFrustum.isVisible(new AABB(marker.barrel()))) {
                    tints.put(marker.barrel(), new BarrelHighlight.Tint(marker.barrel(), tint(marker.style()), 0));
                }
            }
        }
        BarrelHighlight.drawWithWorldDepth(mc, camera.pos, camera.viewRotationMatrix, worldProjection, tints.values());
    }

    static void draw(Minecraft mc, GuiGraphicsExtractor graphics, GameRenderState state, Matrix4fc projection,
                     PpltradesConfig config) {
        var snapshot = SignSearchWorld.snapshot(mc.level);
        int width = graphics.guiWidth(), height = graphics.guiHeight();
        var camera = state.levelRenderState.cameraRenderState;
        var viewProjection = new Matrix4f(projection).mul(camera.viewRotationMatrix);
        var frame = new SignSearchGeometry.Frame(camera.pos, viewProjection, width, height);
        var barrels = new BarrelHudHighlight.Frame(camera.pos, viewProjection, width, height);
        boolean classic = config.signSearchClassicMode, throughBlocks = config.signSearchThroughBlocks;
        boolean hudHighlights = config.signSearchHighlights && !drawsWithWorldDepth(config);
        var explicit = hudHighlights ? BarrelHighlight.visible(mc.level, camera.pos, config, SignSearchWorld.active(mc.level))
                : Map.<BlockPos, BarrelHighlight.Tint>of();
        var markers = frame.visible(snapshot, SignSearchGeometry.MAX_MARKERS,
                marker -> project(frame, barrels, marker, mc.level, classic, throughBlocks,
                        config.signSearchHighlights && (classic || hudHighlights && !explicit.containsKey(marker.barrel()))));
        if (explicit.isEmpty() && markers.isEmpty()) {
            return;
        }

        graphics.nextStratum();
        for (var target : explicit.values()) {
            var fill = projectBarrel(barrels, mc.level, target.barrel(), target.color(), target.edgeColor(), throughBlocks);
            if (fill != null) {
                state.guiRenderState.addGuiElement(fill);
            }
        }
        if (markers.isEmpty()) {
            return;
        }
        var screen = new ScreenRectangle(0, 0, width, height);
        if (classic) {
            drawClassic(mc.font, graphics, state, frame, markers, screen);
        } else {
            drawBarrels(mc, graphics, state, markers, screen);
        }
    }

    static SignSearchGeometry.Projected project(SignSearchGeometry.Frame frame, BarrelHudHighlight.Frame barrels,
                                                 SignSearchSession.Marker marker, BlockGetter level,
                                                 boolean classic, boolean throughBlocks, boolean highlights) {
        if (classic) {
            var projected = frame.classic(marker, highlights,
                    corner -> throughBlocks || lineOfSight(level, frame.camera(), corner, marker.pos()));
            return projected != null && (throughBlocks || !projected.corners().isEmpty()
                    || boardVisible(level, frame.camera(), marker))
                    ? projected : null;
        }

        var panel = marker.style() == EMPTY ? null : frame.panel(marker.board());
        if (panel != null && !throughBlocks && !boardVisible(level, frame.camera(), marker)) {
            panel = null;
        }
        BarrelHudHighlight.Fill barrel = null;
        if (highlights) {
            int edge = marker.style() == SignSearchSession.Style.STANDARD ? TradeScreenTheme.ACCENT_TEXT : color(marker.style());
            barrel = projectBarrel(barrels, level, marker.barrel(), tint(marker.style()), edge, throughBlocks);
        }
        return barrel == null && panel == null ? null
                : new SignSearchGeometry.Projected(marker, List.of(), panel, null, barrel);
    }

    private static BarrelHudHighlight.Fill projectBarrel(BarrelHudHighlight.Frame frame, BlockGetter level,
                                                          BlockPos barrel, int tint, int edge, boolean throughBlocks) {
        var fill = frame.project(new AABB(barrel), tint, edge);
        return fill != null && (throughBlocks || barrelVisible(level, frame.camera(), barrel)) ? fill : null;
    }

    private static boolean boardVisible(BlockGetter level, Vec3 camera, SignSearchSession.Marker marker) {
        for (double u : SIGHT_SAMPLES) {
            for (double v : SIGHT_SAMPLES) {
                if (lineOfSight(level, camera, marker.board().surface(u, v), marker.pos())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean barrelVisible(BlockGetter level, Vec3 camera, BlockPos barrel) {
        // Shader packs can use their own depth attachment. For the HUD fallback, check the exposed faces.
        Vec3 center = Vec3.atCenterOf(barrel);
        if (lineOfSight(level, camera, center, barrel)) {
            return true;
        }
        Vec3 eye = camera.subtract(center);
        for (double u : SIGHT_SAMPLES) {
            for (double v : SIGHT_SAMPLES) {
                if (Math.abs(eye.x) > 0.5 && lineOfSight(level, camera,
                        center.add(Math.copySign(0.49, eye.x), u - 0.5, v - 0.5), barrel)
                        || Math.abs(eye.y) > 0.5 && lineOfSight(level, camera,
                        center.add(u - 0.5, Math.copySign(0.49, eye.y), v - 0.5), barrel)
                        || Math.abs(eye.z) > 0.5 && lineOfSight(level, camera,
                        center.add(u - 0.5, v - 0.5, Math.copySign(0.49, eye.z)), barrel)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean lineOfSight(BlockGetter level, Vec3 camera, Vec3 target, BlockPos targetBlock) {
        var hit = level.clip(new ClipContext(camera, target, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE,
                CollisionContext.empty()));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(targetBlock);
    }

    private static void drawClassic(Font font, GuiGraphicsExtractor graphics, GameRenderState state,
                                    SignSearchGeometry.Frame frame, List<SignSearchGeometry.Projected> markers,
                                    ScreenRectangle screen) {
        for (var marker : markers.reversed()) {
            if (!marker.corners().isEmpty()) {
                var style = marker.marker().style();
                state.guiRenderState.addGuiElement(new Outline(marker.corners(), color(style),
                        style != EMPTY, bounds(marker.corners()), screen));
            }
        }

        graphics.nextStratum();
        List<SignSearchGeometry.LabelBox> occupied = new ArrayList<>();
        for (var projected : markers) {
            if (projected.anchor() == null) {
                continue;
            }
            var marker = projected.marker();
            var label = marker.label();
            var line = label.priced() ? measurePriceLine(font, label) : null;
            int width = line == null ? CLASSIC_CROSS_SIZE : line.width();
            int height = line == null ? CLASSIC_CROSS_SIZE : ROW_HEIGHT;
            var stock = stockWarning(marker);
            if (stock != null) {
                width = Math.max(width, font.width(stock) + 2 * PAD);
                height += font.lineHeight + PAD;
            }
            float scale = SignSearchGeometry.labelScale(frame.camera().distanceTo(marker.board().anchor()));
            var box = SignSearchGeometry.placeLabel(projected.anchor(), frame.width(), frame.height(), width, height,
                    scale, occupied);
            if (box == null) {
                continue;
            }
            occupied.add(box);
            graphics.pose().pushMatrix().translate(box.left(), box.top()).scale(scale);
            int border = label.priced() && marker.style() == SignSearchSession.Style.CHEAPEST ? BEST_EDGE : 0;
            TradeScreenTheme.surface(graphics, 0, 0, width, height, CLASSIC_BACKGROUND, border);
            if (line == null) {
                drawCross(graphics, 4, CLASSIC_CROSS);
            } else {
                drawPriceLine(graphics, font, label, line, CLASSIC_TEXT);
            }
            if (stock != null) {
                graphics.text(font, stock, PAD, ROW_HEIGHT, INSUFFICIENT_COLOR, false);
            }
            graphics.pose().popMatrix();
        }
    }

    private static void drawBarrels(Minecraft mc, GuiGraphicsExtractor graphics, GameRenderState state,
                                    List<SignSearchGeometry.Projected> markers, ScreenRectangle screen) {
        var highlights = new HashMap<BlockPos, SignSearchGeometry.Projected>();
        for (var projected : markers) {
            if (projected.barrel() != null) {
                highlights.merge(projected.marker().barrel(), projected, (first, next) ->
                        next.marker().style() == SignSearchSession.Style.CHEAPEST || first.marker().style() == EMPTY
                                ? next : first);
            }
        }
        for (var projected : markers.reversed()) {
            if (highlights.get(projected.marker().barrel()) == projected) {
                state.guiRenderState.addGuiElement(projected.barrel());
            }
        }

        graphics.nextStratum();
        // Paint distant signs first so a nearer panel can cover one directly behind it.
        for (var projected : markers.reversed()) {
            if (projected.panel() != null) {
                drawPanel(mc, graphics, state, projected, screen);
            }
        }
    }

    private static int tint(SignSearchSession.Style style) {
        return switch (style) {
            case STANDARD -> BarrelHighlight.STANDARD_COLOR;
            case CHEAPEST -> 0x78FFCF64;
            case EMPTY -> 0x288D9A9F;
            case INSUFFICIENT -> 0x48E6AD74;
        };
    }

    private static int color(SignSearchSession.Style style) {
        return switch (style) {
            case STANDARD -> SEARCH_EDGE;
            case CHEAPEST -> BEST_EDGE;
            case EMPTY -> EMPTY_EDGE;
            case INSUFFICIENT -> INSUFFICIENT_COLOR;
        };
    }

    record PriceLine(int currencyIcon, int price, int quantity, int itemIcon, int width) {
        static PriceLine measure(int priceWidth, int quantityWidth, boolean currencyIcon) {
            int price = PAD + (currencyIcon ? ICON + ICON_GAP : 0);
            int quantity = price + priceWidth;
            int itemIcon = quantity + quantityWidth + ICON_GAP;
            return new PriceLine(PAD, price, quantity, itemIcon, itemIcon + ICON + PAD);
        }
    }

    private static void drawPanel(Minecraft mc, GuiGraphicsExtractor graphics, GameRenderState state,
                                  SignSearchGeometry.Projected projected, ScreenRectangle screen) {
        var marker = projected.marker();
        var panel = projected.panel();
        var label = marker.label();
        String seller = marker.seller();
        var stock = stockWarning(marker);
        int divider = SignSearchGeometry.PANEL_HEIGHT / 2;
        int border = marker.style() == SignSearchSession.Style.CHEAPEST ? BEST_EDGE : TradeScreenTheme.BORDER;
        state.guiRenderState.addGuiElement(new PanelFill(panel.surface(border), panel.bounds(), screen));

        int priceY = stock != null ? divider - 11 : seller == null ? divider : divider - 9;
        drawPrice(graphics, mc.font, panel, label, priceY);
        if (seller != null) {
            drawSeller(mc, graphics, panel, seller, stock == null ? divider + 9 : divider + 2);
        }
        if (stock != null) {
            Font font = mc.font;
            graphics.pose().pushMatrix().mul(panel.rowPose(font.width(stock), font.lineHeight, divider + 13));
            graphics.text(font, stock, 0, 0, INSUFFICIENT_COLOR, false);
            graphics.pose().popMatrix();
        }
    }

    private static Component stockWarning(SignSearchSession.Marker marker) {
        return marker.style() == SignSearchSession.Style.INSUFFICIENT
                ? Component.translatable("ppltrades.sign_search.insufficient") : null;
    }

    private static void drawPrice(GuiGraphicsExtractor graphics, Font font, SignSearchGeometry.Panel panel,
                                  SignSearchOffer.Label label, float centerY) {
        if (!label.priced()) {
            graphics.pose().pushMatrix().mul(panel.rowPose(CROSS_SIZE, CROSS_SIZE, centerY));
            drawCross(graphics, 1, TradeScreenTheme.ERROR);
            graphics.pose().popMatrix();
            return;
        }

        PriceLine line = measurePriceLine(font, label);
        graphics.pose().pushMatrix().mul(panel.rowPose(line.width(), ROW_HEIGHT, centerY));
        drawPriceLine(graphics, font, label, line, TradeScreenTheme.TEXT);
        graphics.pose().popMatrix();
    }

    private static PriceLine measurePriceLine(Font font, SignSearchOffer.Label label) {
        return PriceLine.measure(font.width(label.price()), font.width(label.quantityText()), !label.currencyIcon().isEmpty());
    }

    private static void drawPriceLine(GuiGraphicsExtractor graphics, Font font, SignSearchOffer.Label label,
                                      PriceLine line, int textColor) {
        int textY = (ROW_HEIGHT - font.lineHeight + 1) / 2;
        if (!label.currencyIcon().isEmpty()) {
            drawIcon(graphics, label.currencyIcon(), line.currencyIcon());
        }
        graphics.text(font, label.price(), line.price(), textY, textColor, false);
        graphics.text(font, label.quantityText(), line.quantity(), textY, textColor, false);
        drawIcon(graphics, label.item(), line.itemIcon());
    }

    private static void drawSeller(Minecraft mc, GuiGraphicsExtractor graphics, SignSearchGeometry.Panel panel,
                                   String seller, float centerY) {
        Font font = mc.font;
        int avatar = font.lineHeight;
        int nickX = avatar + AVATAR_GAP;
        graphics.pose().pushMatrix().mul(panel.rowPose(nickX + font.width(seller), avatar, centerY));
        var texture = SignSearchSkins.texture(mc, seller);
        graphics.blit(RenderPipelines.GUI_TEXTURED, texture, 0, 0, 8, 8, avatar, avatar, 8, 8, 64, 64);
        graphics.blit(RenderPipelines.GUI_TEXTURED, texture, 0, 0, 40, 8, avatar, avatar, 8, 8, 64, 64);
        graphics.text(font, seller, nickX, 0, TradeScreenTheme.MUTED, false);
        graphics.pose().popMatrix();
    }

    private static void drawCross(GuiGraphicsExtractor graphics, int inset, int color) {
        for (int i = 0; i < 5; i++) {
            graphics.fill(inset + i, inset + i, inset + i + 1, inset + i + 1, color);
            if (i != 2) {
                graphics.fill(inset + 4 - i, inset + i, inset + 5 - i, inset + i + 1, color);
            }
        }
    }

    private static void drawIcon(GuiGraphicsExtractor g, ItemStack item, int x) {
        g.pose().pushMatrix().translate(x, (ROW_HEIGHT - ICON) / 2f).scale(ICON / 16f);
        g.item(item, 0, 0);
        g.pose().popMatrix();
    }

    record PanelFill(List<SignSearchGeometry.PanelRect> rectangles,
                     ScreenRectangle bounds, ScreenRectangle scissorArea) implements GuiElementRenderState {
        @Override public RenderPipeline pipeline() { return OUTLINE_PIPELINE; }
        @Override public TextureSetup textureSetup() { return TextureSetup.noTexture(); }

        @Override
        public void buildVertices(VertexConsumer builder) {
            for (var rect : rectangles) {
                vertex(builder, rect.topLeft(), rect.color());
                vertex(builder, rect.bottomLeft(), rect.color());
                vertex(builder, rect.bottomRight(), rect.color());
                vertex(builder, rect.topRight(), rect.color());
            }
        }

        private static void vertex(VertexConsumer builder, SignSearchGeometry.Point point, int color) {
            builder.addVertex(point.x(), point.y(), 0).setColor(color);
        }
    }

    private static ScreenRectangle bounds(List<SignSearchGeometry.Segment> corners) {
        float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY;
        for (var line : corners) {
            minX = Math.min(minX, Math.min(line.start().x(), line.end().x()));
            minY = Math.min(minY, Math.min(line.start().y(), line.end().y()));
            maxX = Math.max(maxX, Math.max(line.start().x(), line.end().x()));
            maxY = Math.max(maxY, Math.max(line.start().y(), line.end().y()));
        }
        int x = (int) Math.floor(minX) - 2, y = (int) Math.floor(minY) - 2;
        return new ScreenRectangle(x, y, (int) Math.ceil(maxX) - x + 2, (int) Math.ceil(maxY) - y + 2);
    }

    record Outline(List<SignSearchGeometry.Segment> segments, int color, boolean emphasized,
                   ScreenRectangle bounds, ScreenRectangle scissorArea) implements GuiElementRenderState {
        @Override
        public RenderPipeline pipeline() {
            return OUTLINE_PIPELINE;
        }

        @Override
        public TextureSetup textureSetup() {
            return TextureSetup.noTexture();
        }

        @Override
        public void buildVertices(VertexConsumer builder) {
            if (emphasized) {
                segments.forEach(segment -> stroke(builder, segment, 1.15f, EDGE_SHADOW));
            }
            segments.forEach(segment -> stroke(builder, segment, emphasized ? 0.6f : 0.4f, color));
        }

        private static void stroke(VertexConsumer builder, SignSearchGeometry.Segment segment, float radius, int color) {
            var a = segment.start();
            var b = segment.end();
            float dx = b.x() - a.x(), dy = b.y() - a.y();
            float length = (float) Math.hypot(dx, dy);
            if (length <= 0) {
                return;
            }
            float nx = -dy / length * radius, ny = dx / length * radius;
            // Screen coordinates face down. Match the winding of Minecraft's GUI rectangles.
            builder.addVertex(a.x() - nx, a.y() - ny, 0).setColor(color);
            builder.addVertex(a.x() + nx, a.y() + ny, 0).setColor(color);
            builder.addVertex(b.x() + nx, b.y() + ny, 0).setColor(color);
            builder.addVertex(b.x() - nx, b.y() - ny, 0).setColor(color);
        }
    }
}
