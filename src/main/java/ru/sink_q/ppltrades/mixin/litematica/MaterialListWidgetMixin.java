package ru.sink_q.ppltrades.mixin.litematica;

import fi.dy.masa.litematica.gui.GuiMaterialList;
import fi.dy.masa.litematica.gui.widgets.WidgetListMaterialList;
import fi.dy.masa.malilib.render.GuiContext;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import ru.sink_q.ppltrades.compat.litematica.LitematicaPrices;

@Mixin(value = WidgetListMaterialList.class, remap = false)
abstract class MaterialListWidgetMixin implements LitematicaPrices.ViewHost {
    @Shadow @Final private GuiMaterialList gui;

    @Override
    public LitematicaPrices.View ppltrades$priceView() {
        return LitematicaPrices.viewOf(gui);
    }

    @Inject(method = "drawContents", at = @At("HEAD"))
    private void ppltrades$preparePriceRows(GuiContext ctx, int x, int y, float delta, CallbackInfo ci) {
        if (LitematicaPrices.active()) {
            var view = ppltrades$priceView();
            if (view != null) {
                view.prepareRows(Minecraft.getInstance());
            }
        }
    }

    @Inject(method = "drawContents", at = @At("TAIL"))
    private void ppltrades$drawTotal(GuiContext ctx, int x, int y, float delta, CallbackInfo ci) {
        if (LitematicaPrices.active()) {
            var view = ppltrades$priceView();
            if (view != null) {
                view.drawFooter(ctx.getGuiGraphics(), x, y);
            }
        }
    }
}
