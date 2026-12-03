package ru.sink_q.ppltrades;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.RenderPipeline;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.joml.Vector4f;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

public final class BarrelHudHighlight {
    private static final float NEAR_PLANE = 0.05f;

    record Point(float x, float y) {}

    private BarrelHudHighlight() {}

    public record Frame(Vec3 camera, Matrix4fc viewProjection, int width, int height) {
        Fill project(AABB box, int color) {
            return project(box, color, 0);
        }

        public Fill project(AABB box, int color, int edgeColor) {
            if (box.contains(camera)) {
                return null;
            }
            Vector4f[] clip = new Vector4f[8];
            List<Point> points = new ArrayList<>(16);
            for (int i = 0; i < clip.length; i++) {
                float x = (float) (((i & 1) == 0 ? box.minX : box.maxX) - camera.x);
                float y = (float) (((i & 2) == 0 ? box.minY : box.maxY) - camera.y);
                float z = (float) (((i & 4) == 0 ? box.minZ : box.maxZ) - camera.z);
                Vector4f vertex = viewProjection.transform(new Vector4f(x, y, z, 1));
                if (!vertex.isFinite()) {
                    return null;
                }
                clip[i] = vertex;
                if (vertex.w >= NEAR_PLANE) {
                    points.add(screen(vertex));
                }
            }
            // Include the visible portion of a box crossing the camera's near plane.
            for (int i = 0; i < clip.length; i++) {
                for (int bit = 1; bit <= 4; bit <<= 1) {
                    if ((i & bit) == 0) {
                        Vector4f a = clip[i], b = clip[i | bit];
                        if ((a.w < NEAR_PLANE) != (b.w < NEAR_PLANE)) {
                            points.add(screen(new Vector4f(a).lerp(b, (NEAR_PLANE - a.w) / (b.w - a.w))));
                        }
                    }
                }
            }
            if (points.size() < 3) {
                return null;
            }
            List<Point> silhouette = hull(points);
            ScreenRectangle bounds = bounds(silhouette);
            if (silhouette.size() < 3 || bounds == null) {
                return null;
            }
            if (edgeColor != 0) {
                bounds = new ScreenRectangle(bounds.left() - 1, bounds.top() - 1, bounds.width() + 2, bounds.height() + 2);
            }
            return new Fill(List.copyOf(silhouette), color, edgeColor, bounds, new ScreenRectangle(0, 0, width, height));
        }

        private Point screen(Vector4f clip) {
            return new Point((1 + clip.x / clip.w) * width * 0.5f, (1 - clip.y / clip.w) * height * 0.5f);
        }

        private ScreenRectangle bounds(List<Point> polygon) {
            float minX = width, minY = height, maxX = 0, maxY = 0;
            for (Point point : polygon) {
                minX = Math.min(minX, point.x());
                minY = Math.min(minY, point.y());
                maxX = Math.max(maxX, point.x());
                maxY = Math.max(maxY, point.y());
            }
            int x = Math.max(0, (int) Math.floor(minX));
            int y = Math.max(0, (int) Math.floor(minY));
            int right = Math.min(width, (int) Math.ceil(maxX));
            int bottom = Math.min(height, (int) Math.ceil(maxY));
            return right <= x || bottom <= y ? null : new ScreenRectangle(x, y, right - x, bottom - y);
        }
    }

    private static List<Point> hull(List<Point> points) {
        points.sort(Comparator.comparingDouble(Point::x).thenComparingDouble(Point::y));
        List<Point> lower = new ArrayList<>();
        List<Point> upper = new ArrayList<>();
        for (int i = 0; i < points.size(); i++) {
            push(lower, points.get(i));
            push(upper, points.get(points.size() - 1 - i));
        }
        lower.removeLast();
        upper.removeLast();
        lower.addAll(upper);
        return lower;
    }

    private static void push(List<Point> chain, Point point) {
        while (chain.size() >= 2) {
            Point a = chain.get(chain.size() - 2), b = chain.getLast();
            if ((b.x - a.x) * (point.y - a.y) > (b.y - a.y) * (point.x - a.x)) {
                break;
            }
            chain.removeLast();
        }
        chain.add(point);
    }

    public record Fill(List<Point> polygon, int color, int edgeColor, ScreenRectangle bounds, ScreenRectangle scissorArea)
            implements GuiElementRenderState {
        @Override
        public RenderPipeline pipeline() {
            return RenderPipelines.GUI;
        }

        @Override
        public TextureSetup textureSetup() {
            return TextureSetup.noTexture();
        }

        @Override
        public void buildVertices(VertexConsumer builder) {
            // Reverse the hull's winding for the GUI and repeat one vertex to emit a quad.
            Point first = polygon.getFirst();
            for (int i = 1; i < polygon.size() - 1; i++) {
                Point b = polygon.get(i + 1), c = polygon.get(i);
                vertex(builder, first.x, first.y, color);
                vertex(builder, b.x, b.y, color);
                vertex(builder, c.x, c.y, color);
                vertex(builder, c.x, c.y, color);
            }
            if (edgeColor != 0) {
                for (int i = 0; i < polygon.size(); i++) {
                    edge(builder, polygon.get(i), polygon.get((i + 1) % polygon.size()));
                }
            }
        }

        private void edge(VertexConsumer builder, Point a, Point b) {
            float dx = b.x - a.x, dy = b.y - a.y;
            float scale = 0.6f / (float) Math.hypot(dx, dy);
            float x = -dy * scale, y = dx * scale;
            vertex(builder, a.x - x, a.y - y, edgeColor);
            vertex(builder, a.x + x, a.y + y, edgeColor);
            vertex(builder, b.x + x, b.y + y, edgeColor);
            vertex(builder, b.x - x, b.y - y, edgeColor);
        }

        private static void vertex(VertexConsumer builder, float x, float y, int tint) {
            builder.addVertex(x, y, 0).setColor(tint);
        }
    }
}
