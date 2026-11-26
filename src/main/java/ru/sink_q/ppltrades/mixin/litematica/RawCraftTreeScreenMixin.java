package ru.sink_q.ppltrades.mixin.litematica;

import fi.dy.masa.malilib.gui.GuiListBase;
import fi.dy.masa.malilib.render.GuiContext;
import fi.dy.masa.malilib.util.input.ScanCodes;
import io.github.naari3.rawmats.gui.GuiCraftTree;
import io.github.naari3.rawmats.gui.WidgetCraftTreeEntry;
import io.github.naari3.rawmats.gui.WidgetListCraftTree;
import io.github.naari3.rawmats.materials.MatRow;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import org.lwjgl.sdl.SDLKeycode;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import ru.sink_q.ppltrades.compat.litematica.LitematicaPrices;
import ru.sink_q.ppltrades.compat.litematica.RawMaterialsPurchases;
import ru.sink_q.ppltrades.compat.litematica.RawPurchaseTable;

@Mixin(value = GuiCraftTree.class, remap = false)
abstract class RawCraftTreeScreenMixin extends GuiListBase<MatRow, WidgetCraftTreeEntry, WidgetListCraftTree>
        implements RawMaterialsPurchases.PlanHost {
    @Unique private Boolean ppltrades$hadPurchaseAction;
    @Unique private final RawPurchaseTable ppltrades$purchaseTable = new RawPurchaseTable();

    protected RawCraftTreeScreenMixin() {
        super(10, 46);
    }

    @Override
    public RawPurchaseTable ppltrades$purchaseTable() {
        return ppltrades$purchaseTable;
    }

    @Unique
    private boolean ppltrades$showingPlan() {
        return ppltrades$purchaseTable.visible() && LitematicaPrices.active();
    }

    @Inject(method = "initGui", at = @At("HEAD"))
    private void ppltrades$refreshPurchaseLayout(CallbackInfo ci) {
        boolean active = LitematicaPrices.active();
        if (ppltrades$hadPurchaseAction != null && ppltrades$hadPurchaseAction != active) {
            reCreateListWidget();
        }
        ppltrades$hadPurchaseAction = active;
    }

    @Inject(method = "initGui", at = @At("TAIL"))
    private void ppltrades$addPurchaseAction(CallbackInfo ci) {
        if (LitematicaPrices.active()) {
            RawMaterialsPurchases.addButton((GuiCraftTree) (Object) this);
        }
    }

    @ModifyVariable(method = "createListWidget(II)Lio/github/naari3/rawmats/gui/WidgetListCraftTree;",
            at = @At("HEAD"), argsOnly = true, ordinal = 1)
    private int ppltrades$makePurchaseToolbarRoom(int y) {
        return LitematicaPrices.active() ? y + LitematicaPrices.TOOLBAR_HEIGHT : y;
    }

    @Inject(method = "getBrowserHeight", at = @At("RETURN"), cancellable = true)
    private void ppltrades$shortenList(CallbackInfoReturnable<Integer> cir) {
        if (LitematicaPrices.active()) {
            cir.setReturnValue(Math.max(0, cir.getReturnValueI() - LitematicaPrices.TOOLBAR_HEIGHT));
        }
    }

    @Inject(method = "drawContents", at = @At("HEAD"), cancellable = true)
    private void ppltrades$drawPlan(GuiContext ctx, int x, int y, float delta, CallbackInfo ci) {
        if (ppltrades$showingPlan()) {
            ppltrades$purchaseTable.draw(ctx.getGuiGraphics(), font, x, y, getScreenWidth(), getScreenHeight());
            ci.cancel();
        }
    }

    @Override
    protected void drawHoveredWidget(GuiContext ctx, int mouseX, int mouseY) {
        if (!ppltrades$showingPlan()) {
            super.drawHoveredWidget(ctx, mouseX, mouseY);
        }
    }

    @Inject(method = "onMouseClicked", at = @At("HEAD"), cancellable = true)
    private void ppltrades$clickPlan(MouseButtonEvent click, boolean doubleClick, CallbackInfoReturnable<Boolean> cir) {
        if (ppltrades$showingPlan() && ppltrades$purchaseTable.click(click.x(), click.y(), click.button(),
                getScreenWidth(), getScreenHeight())) {
            cir.setReturnValue(true);
        }
    }

    @Override
    public boolean onMouseScrolled(double x, double y, double horizontal, double vertical) {
        return (ppltrades$showingPlan() && ppltrades$purchaseTable.scroll(x, y, vertical,
                getScreenWidth(), getScreenHeight())) || super.onMouseScrolled(x, y, horizontal, vertical);
    }

    @Inject(method = "onKeyTyped", at = @At("HEAD"), cancellable = true)
    private void ppltrades$keyPlan(KeyEvent event, CallbackInfoReturnable<Boolean> cir) {
        if (!ppltrades$showingPlan()) {
            return;
        }
        switch (event.key()) {
            case ScanCodes.SCAN_ESCAPE, SDLKeycode.SDLK_ESCAPE -> ppltrades$purchaseTable.toggle();
            case ScanCodes.SCAN_UP, SDLKeycode.SDLK_UP -> ppltrades$purchaseTable.move(-1);
            case ScanCodes.SCAN_DOWN, SDLKeycode.SDLK_DOWN -> ppltrades$purchaseTable.move(1);
            case ScanCodes.SCAN_PAGE_UP, SDLKeycode.SDLK_PAGEUP -> ppltrades$purchaseTable.page(-1);
            case ScanCodes.SCAN_PAGE_DOWN, SDLKeycode.SDLK_PAGEDOWN -> ppltrades$purchaseTable.page(1);
            case ScanCodes.SCAN_HOME, SDLKeycode.SDLK_HOME -> ppltrades$purchaseTable.move(Integer.MIN_VALUE);
            case ScanCodes.SCAN_END, SDLKeycode.SDLK_END -> ppltrades$purchaseTable.move(Integer.MAX_VALUE);
            default -> { return; }
        }
        cir.setReturnValue(true);
    }
}
