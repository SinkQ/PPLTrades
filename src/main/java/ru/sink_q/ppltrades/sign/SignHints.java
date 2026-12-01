package ru.sink_q.ppltrades.sign;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import com.mojang.blaze3d.platform.InputConstants;
import ru.sink_q.ppltrades.PepeLand;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.mixin.AbstractSignEditScreenAccessor;
import ru.sink_q.ppltrades.price.PriceApi;

/**
 * Подсказки при редактировании таблички на торговой бочке в торговом мире PepeLand.
 * Для проверки вне PepeLand: {@code -Dppltrades.signHintsAnywhere=true}.
 */
public final class SignHints {
    private SignHints() {
    }

    public static void register() {
        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            if (active(client)) {
                BarrelMemory.onScreenOpened(client, screen);
            }
            if (screen instanceof AbstractSignEditScreen signScreen) {
                attach(client, signScreen);
            }
        });
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            SignMarket.clear();
            SignNames.invalidate();
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> SignMarket.clear());
    }

    private static boolean active(Minecraft mc) {
        if (!PpltradesConfig.get().signHints || mc.level == null) {
            return false;
        }
        return Boolean.getBoolean("ppltrades.signHintsAnywhere") || PepeLand.isConnected() && PriceApi.isTradingWorld(PepeLand.worldId());
    }

    private static void attach(Minecraft mc, AbstractSignEditScreen screen) {
        if (!active(mc) || hasPanel(screen)) {
            return;
        }
        SignBlockEntity sign = ((AbstractSignEditScreenAccessor) screen).ppltrades$getSign();
        BlockPos barrel = barrelBehind(mc, sign);
        if (barrel == null) {
            return; // только таблички на бочках
        }
        SignHintPanel panel = new SignHintPanel(screen, barrel);
        // Виджет добавляем после всех остальных (включая кнопки Stendhal): он рисуется последним,
        // а место выбирает так, чтобы ни с чем не пересекаться.
        Screens.getWidgets(screen).add(panel);
        ScreenKeyboardEvents.allowKeyPress(screen).register((current, event) -> {
            if (event.key() == InputConstants.KEY_TAB && event.modifiers() == 0 && mc.gui.screen() == current) {
                return !panel.applySuggestion();
            }
            return true;
        });
    }

    /** Бочка, на которой висит настенная табличка, или null. */
    private static BlockPos barrelBehind(Minecraft mc, SignBlockEntity sign) {
        if (sign == null || mc.level == null) {
            return null;
        }
        BlockState state = sign.getBlockState();
        if (!(state.getBlock() instanceof WallSignBlock)) {
            return null;
        }
        BlockPos behind = sign.getBlockPos().relative(state.getValue(WallSignBlock.FACING).getOpposite());
        return mc.level.getBlockState(behind).getBlock() instanceof BarrelBlock ? behind : null;
    }

    /** Чтобы не дублировать: экран, у которого уже есть панель. */
    static boolean hasPanel(Screen screen) {
        return Screens.getWidgets(screen).stream().anyMatch(w -> w instanceof SignHintPanel);
    }
}
