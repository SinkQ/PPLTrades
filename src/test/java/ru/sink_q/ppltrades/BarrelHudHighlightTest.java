package ru.sink_q.ppltrades;

import net.minecraft.client.renderer.RenderPipelines;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4f;

public final class BarrelHudHighlightTest {
    public static void main(String[] args) {
        var pos = net.minecraft.core.BlockPos.ZERO;
        int normal = BarrelHighlight.STANDARD_COLOR;
        var selected = BarrelHighlight.Tint.selected(pos, normal, 0, true);
        expect(selected.color() == 0xA6FF409F && selected.edgeColor() == 0xFFFF8AC9, "pink during search");
        expect(BarrelHighlight.Tint.selected(pos, normal, 0, false).color() == normal, "normal outside search");
        expect(BarrelHighlight.Tint.selected(pos, 0x709B63F0, 0, true).color() == 0x709B63F0, "own barrel unchanged");
        var projection = new Matrix4f().perspective((float) Math.toRadians(70), 4f / 3, 0.05f, 256, true);
        var frame = new BarrelHudHighlight.Frame(Vec3.ZERO, projection, 320, 240);
        var barrel = new AABB(-0.5, -0.5, -5, 0.5, 0.5, -4);
        int barrelColor = 0x602DD4BF;
        var fill = frame.project(barrel, barrelColor);
        expect(fill != null && fill.polygon().size() == 4 && fill.color() == barrelColor,
                "barrel fill keeps the projected outline and original color");
        expect(fill.pipeline() == RenderPipelines.GUI && fill.pipeline().getDepthStencilState() == null,
                "Iris fallback uses a standard GUI pipeline and ignores world depth");
        GuiMeshAssertions.frontFacingQuads(fill, fill.polygon().size() - 2);
        expect(fill.bounds().containsPoint(160, 120), "barrel is centered on screen");

        var sign = new AABB(-0.5, -0.25, -4, 0.5, 0.25, -3.875);
        int rainbow = 0x80FFC350;
        var signFill = frame.project(sign, rainbow);
        expect(signFill != null && signFill.color() == rainbow && signFill.bounds().height() < fill.bounds().height(),
                "shop sign uses its own bounds and retains the supplied highlight color");
        GuiMeshAssertions.frontFacingQuads(signFill, signFill.polygon().size() - 2);
        expect(frame.project(barrel.move(0, 0, 10), barrelColor) == null, "box behind the camera is culled");
        expect(frame.project(barrel.move(30, 0, 0), barrelColor) == null, "box outside the screen is culled");
        var near = frame.project(new AABB(0.04, -0.08, -0.6, 0.22, 0.08, 0.2), barrelColor);
        expect(near != null && near.polygon().stream().allMatch(p -> Float.isFinite(p.x()) && Float.isFinite(p.y())),
                "a box crossing the near plane still projects to finite points");
        GuiMeshAssertions.frontFacingQuads(near, near.polygon().size() - 2);
    }

    private static void expect(boolean condition, String scenario) {
        if (!condition) {
            throw new AssertionError(scenario);
        }
    }
}
