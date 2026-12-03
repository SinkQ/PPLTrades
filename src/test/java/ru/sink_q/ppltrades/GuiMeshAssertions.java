package ru.sink_q.ppltrades;

import com.mojang.blaze3d.vertex.VertexConsumer;
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology;
import net.minecraft.client.gui.render.TextureSetup;
import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.client.renderer.state.gui.ColoredRectangleRenderState;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import org.joml.Matrix3x2f;

import java.util.ArrayList;
import java.util.List;

public final class GuiMeshAssertions {
    private GuiMeshAssertions() {}

    public static void frontFacingQuads(GuiElementRenderState element, int expectedQuads) {
        if (element.pipeline() != RenderPipelines.GUI || !element.pipeline().isCull()
                || element.pipeline().getPrimitiveTopology() != PrimitiveTopology.QUADS) {
            throw new AssertionError("Expected the vanilla culled GUI quad pipeline");
        }
        var vanilla = new ColoredRectangleRenderState(RenderPipelines.GUI, TextureSetup.noTexture(), new Matrix3x2f(),
                0, 0, 10, 10, -1, -1, null);
        float front = Math.signum(new Vertices(vanilla).triangle(0, 1, 2));
        var mesh = new Vertices(element);
        if (mesh.points.size() != expectedQuads * 4) {
            throw new AssertionError("Expected " + expectedQuads + " quads, got " + mesh.points.size() / 4);
        }
        for (int i = 0; i < mesh.points.size(); i += 4) {
            float first = mesh.triangle(i, i + 1, i + 2) * front;
            float second = mesh.triangle(i, i + 2, i + 3) * front;
            if (!Float.isFinite(first + second) || first < 0 || second < 0 || first + second == 0) {
                throw new AssertionError("Quad " + i / 4 + " would be culled by Minecraft's GUI pipeline");
            }
        }
    }

    private record Point(float x, float y) {}

    private static final class Vertices implements VertexConsumer {
        private final List<Point> points = new ArrayList<>();

        Vertices(GuiElementRenderState element) {
            element.buildVertices(this);
        }

        float triangle(int first, int second, int third) {
            Point a = points.get(first), b = points.get(second), c = points.get(third);
            return (b.x() - a.x()) * (c.y() - a.y()) - (b.y() - a.y()) * (c.x() - a.x());
        }

        @Override public VertexConsumer addVertex(float x, float y, float z) {
            points.add(new Point(x, y));
            return this;
        }

        @Override public VertexConsumer setColor(int color) { return this; }
        @Override public VertexConsumer setColor(int r, int g, int b, int a) { return this; }
        @Override public VertexConsumer setUv(float u, float v) { return this; }
        @Override public VertexConsumer setUv1(int u, int v) { return this; }
        @Override public VertexConsumer setUv2(int u, int v) { return this; }
        @Override public VertexConsumer setUv3(float u, float v) { return this; }
        @Override public VertexConsumer setNormal(float x, float y, float z) { return this; }
        @Override public VertexConsumer setLineWidth(float width) { return this; }
    }
}
