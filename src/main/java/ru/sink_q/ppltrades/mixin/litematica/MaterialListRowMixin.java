package ru.sink_q.ppltrades.mixin.litematica;

import ru.sink_q.ppltrades.TextFit;
import fi.dy.masa.litematica.gui.widgets.WidgetListMaterialList;
import fi.dy.masa.litematica.gui.widgets.WidgetMaterialListEntry;
import fi.dy.masa.litematica.materials.MaterialListEntry;
import fi.dy.masa.malilib.render.GuiContext;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import ru.sink_q.ppltrades.compat.litematica.LitematicaPrices;

@Mixin(value = WidgetMaterialListEntry.class, remap = false)
abstract class MaterialListRowMixin {
    @Shadow @Final private WidgetListMaterialList listWidget;
    @Shadow @Final private MaterialListEntry entry;
    @Shadow private static int maxNameLength;
    @Shadow private static int maxCountLength1;
    @Shadow private static int maxCountLength2;
    @Shadow private static int maxCountLength3;
    @Shadow protected abstract int getColumnPosX(int column);

    @Unique private int ppltrades$buttonsX = Integer.MAX_VALUE;
    @Unique private static final int PRICE_MIN = 52;

    @Unique
    private WidgetMaterialListEntry ppltrades$widget() {
        return (WidgetMaterialListEntry) (Object) this;
    }

    @Inject(method = "createButtonGeneric", at = @At("RETURN"))
    private void ppltrades$rememberButtonBounds(CallbackInfoReturnable<Integer> cir) {
        ppltrades$buttonsX = Math.min(ppltrades$buttonsX, cir.getReturnValueI());
    }

    /** The native column gaps are generous. Reclaim part of them and then trim the name if needed. */
    @Unique
    private int ppltrades$compression() {
        if (!LitematicaPrices.active() || ppltrades$buttonsX == Integer.MAX_VALUE) {
            return 0;
        }
        int uncompressed = ppltrades$widget().getX() + 4 + maxNameLength + maxCountLength1 + maxCountLength2 + maxCountLength3 + 100;
        int needed = uncompressed - (ppltrades$buttonsX - PRICE_MIN - 6);
        return needed > 0 && needed <= 48 + Math.max(0, maxNameLength - 36) ? needed : 0;
    }

    @Inject(method = "getColumnPosX", at = @At("RETURN"), cancellable = true)
    private void ppltrades$makeRoom(int column, CallbackInfoReturnable<Integer> cir) {
        if (column < 1 || column > 4) {
            return;
        }
        int compression = ppltrades$compression();
        if (compression != 0) {
            cir.setReturnValue(cir.getReturnValueI() - Math.min(compression, 12 * column)
                    - Math.max(0, compression - 48));
        }
    }

    @ModifyArg(method = "render", at = @At(value = "INVOKE",
            target = "Lfi/dy/masa/litematica/gui/widgets/WidgetMaterialListEntry;drawString(Lfi/dy/masa/malilib/render/GuiContext;IIILjava/lang/String;)V",
            ordinal = 4), index = 4)
    private String ppltrades$clipMaterialName(String name) {
        if (ppltrades$compression() == 0) {
            return name;
        }
        var font = net.minecraft.client.Minecraft.getInstance().font;
        return TextFit.plain(font, name, getColumnPosX(1) - getColumnPosX(0) - 24);
    }

    @Inject(method = "render", at = @At("TAIL"))
    private void ppltrades$drawPrice(GuiContext ctx, int mouseX, int mouseY, boolean selected, CallbackInfo ci) {
        if (!LitematicaPrices.active() || ppltrades$buttonsX == Integer.MAX_VALUE) {
            return;
        }
        int x = getColumnPosX(4);
        int w = Math.min(164, ppltrades$buttonsX - x - 6);
        if (w < PRICE_MIN) {
            return;
        }
        var font = ctx.fontRenderer();
        int y = ppltrades$widget().getY();
        if (entry == null) {
            ctx.outline(x - 2, y + 1, w + 2, ppltrades$widget().getHeight() - 2, 0x80666666);
            ctx.text(font, LitematicaPrices.title(), x + 1, y + 7, 0xFFFFFFFF, false);
            return;
        }
        var view = LitematicaPrices.viewOf(listWidget);
        var row = view == null ? null : view.row(entry);
        if (row != null) {
            view.prioritize(row);
            Component text = row.label();
            ctx.text(font, TextFit.plain(font, text.getString(), w - 4), x + 1, y + 7, row.color(), false);
        }
    }

    @Inject(method = "postRenderHovered", at = @At("HEAD"), cancellable = true)
    private void ppltrades$priceTooltip(GuiContext ctx, int mouseX, int mouseY, boolean selected, CallbackInfo ci) {
        if (entry == null || !LitematicaPrices.active() || ppltrades$buttonsX == Integer.MAX_VALUE) {
            return;
        }
        int x = getColumnPosX(4);
        int w = Math.min(164, ppltrades$buttonsX - x - 6);
        int y = ppltrades$widget().getY();
        if (w < PRICE_MIN || mouseX < x - 2 || mouseX >= x + w
                || mouseY < y || mouseY >= y + ppltrades$widget().getHeight()) {
            return;
        }
        var view = LitematicaPrices.viewOf(listWidget);
        var row = view == null ? null : view.row(entry);
        if (row != null) {
            ctx.getGuiGraphics().setComponentTooltipForNextFrame(ctx.fontRenderer(), row.tooltip(entry), mouseX, mouseY);
            ci.cancel();
        }
    }
}
