package ru.sink_q.ppltrades.mixin.litematica;

import fi.dy.masa.litematica.gui.GuiMaterialList;
import fi.dy.masa.litematica.gui.widgets.WidgetListMaterialList;
import fi.dy.masa.litematica.gui.widgets.WidgetMaterialListEntry;
import fi.dy.masa.litematica.materials.MaterialListEntry;
import fi.dy.masa.malilib.gui.GuiListBase;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import ru.sink_q.ppltrades.compat.litematica.LitematicaPrices;

@Mixin(value = GuiMaterialList.class, remap = false)
abstract class GuiMaterialListMixin extends GuiListBase<MaterialListEntry, WidgetMaterialListEntry, WidgetListMaterialList>
        implements LitematicaPrices.ViewHost {
    @Unique private Boolean ppltrades$hadToolbar;
    @Unique private LitematicaPrices.View ppltrades$view;

    protected GuiMaterialListMixin() {
        super(10, 44);
    }

    @Override
    public LitematicaPrices.View ppltrades$priceView() {
        if (ppltrades$view == null) {
            ppltrades$view = new LitematicaPrices.View(((GuiMaterialList) (Object) this).getMaterialList());
        }
        return ppltrades$view;
    }

    // Litematica uses this factory also when it rebuilds its own toolbar without re-opening the screen.
    @Inject(method = "createButtons", at = @At("TAIL"))
    private void ppltrades$addPriceButtons(CallbackInfo ci) {
        if (LitematicaPrices.active()) {
            ppltrades$priceView().addToolbar((GuiMaterialList) (Object) this, Minecraft.getInstance());
        }
    }

    @Inject(method = "initGui", at = @At("HEAD"))
    private void ppltrades$refreshToolbarLayout(CallbackInfo ci) {
        boolean active = LitematicaPrices.active();
        if (ppltrades$hadToolbar != null && ppltrades$hadToolbar != active) {
            reCreateListWidget();
        }
        ppltrades$hadToolbar = active;
    }

    @ModifyVariable(method = "createListWidget(II)Lfi/dy/masa/litematica/gui/widgets/WidgetListMaterialList;",
            at = @At("HEAD"), argsOnly = true, ordinal = 1)
    private int ppltrades$makeToolbarRoom(int y) {
        return LitematicaPrices.active() ? y + LitematicaPrices.TOOLBAR_HEIGHT : y;
    }

    @Inject(method = "getBrowserHeight", at = @At("RETURN"), cancellable = true)
    private void ppltrades$reserveTotalLine(CallbackInfoReturnable<Integer> cir) {
        if (LitematicaPrices.active()) {
            cir.setReturnValue(Math.max(0,
                    cir.getReturnValueI() - LitematicaPrices.TOOLBAR_HEIGHT - LitematicaPrices.FOOTER_HEIGHT));
        }
    }
}
