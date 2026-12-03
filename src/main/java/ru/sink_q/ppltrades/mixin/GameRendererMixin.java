package ru.sink_q.ppltrades.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import ru.sink_q.ppltrades.sign.SignSearchWorld;

@Mixin(GameRenderer.class)
abstract class GameRendererMixin {
    @Unique
    private Matrix4f ppltrades$worldProjection;
    @Unique
    private GpuBufferSlice ppltrades$worldProjectionBuffer;

    @Inject(method = "render", at = @At("HEAD"))
    private void ppltrades$beginFrame(CallbackInfo ci) {
        ppltrades$worldProjectionBuffer = null;
    }

    // Capture the matrix passed to the world, after camera bob and the screen distortion effects.
    @WrapOperation(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;"))
    private GpuBufferSlice ppltrades$captureWorldProjection(ProjectionMatrixBuffer buffer, Matrix4f projection,
                                                            Operation<GpuBufferSlice> original) {
        if (ppltrades$worldProjection == null) {
            ppltrades$worldProjection = new Matrix4f();
        }
        ppltrades$worldProjection.set(projection);
        ppltrades$worldProjectionBuffer = original.call(buffer, projection);
        return ppltrades$worldProjectionBuffer;
    }

    // The hand and GUI can clear the main depth buffer after this point.
    @Inject(method = "renderLevel", at = @At(value = "INVOKE", shift = At.Shift.AFTER, target =
            "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Lorg/joml/Vector4f;ZZ)V"))
    private void ppltrades$drawDepthTestedBarrels(CallbackInfo ci) {
        if (ppltrades$worldProjectionBuffer != null) {
            var renderer = (GameRenderer) (Object) this;
            SignSearchWorld.drawWorldHighlights(Minecraft.getInstance(), renderer.gameRenderState(),
                    ppltrades$worldProjectionBuffer);
        }
    }

    @Inject(method = "render", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/render/GuiRenderer;render()V"))
    private void ppltrades$drawWorldHighlightsBeforeGui(CallbackInfo ci) {
        if (ppltrades$worldProjectionBuffer != null) {
            var renderer = (GameRenderer) (Object) this;
            Minecraft mc = Minecraft.getInstance();
            var state = renderer.gameRenderState();
            SignSearchWorld.drawOverlay(mc, state, ppltrades$worldProjection);
        }
    }
}
