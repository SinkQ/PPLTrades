package ru.sink_q.ppltrades;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.item.v1.ItemTooltipCallback;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenKeyboardEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.options.controls.KeyBindsScreen;
import net.minecraft.resources.Identifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.sink_q.ppltrades.compat.litematica.LitematicaMixinPlugin;
import ru.sink_q.ppltrades.compat.litematica.LitematicaPrices;
import ru.sink_q.ppltrades.compat.modmenu.PpltradesConfigScreen;
import ru.sink_q.ppltrades.price.BarrelCollector;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.price.SignScanner;

public class Ppltrades implements ClientModInitializer {
    public static final String MOD_ID = "ppltrades";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);
    public static final KeyMapping.Category KEY_CATEGORY =
            KeyMapping.Category.register(Identifier.fromNamespaceAndPath(MOD_ID, "main"));

    /** Список торговых миров и номер свежей версии меняются редко. */
    private static final int CONFIG_REFRESH_TICKS = 30 * 60 * 20;
    /** Пока настройки не получены (сервер ответил ошибкой), бочки не читаются: спрашиваем чаще. */
    private static final int CONFIG_MISSING_RETRY_TICKS = 5 * 60 * 20;
    private static final int REPORTS_FLUSH_TICKS = 15 * 20;

    private static int ticks;
    private static String lastWorld;
    private static KeyMapping settingsKey;

    /** Клавиша настроек (F7 по умолчанию) — для подсказок вроде «включите … в F7». */
    public static net.minecraft.network.chat.Component settingsKeyName() {
        return settingsKey == null ? net.minecraft.network.chat.Component.literal("F7")
                : settingsKey.getTranslatedKeyMessage();
    }

    @Override
    public void onInitializeClient() {
        PpltradesConfig.load();
        TradeCategories.load();
        SignSearch.register();
        settingsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.open_settings",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_F7, KEY_CATEGORY));
        SiteLoginCommand.register();
        ru.sink_q.ppltrades.shop.ShopScreen.register();
        ru.sink_q.ppltrades.exchange.ExchangeScreen.register();
        BarrelHighlight.register();
        ru.sink_q.ppltrades.sign.SignHints.register();
        if (LitematicaMixinPlugin.supported()) {
            LitematicaPrices.register();
        }

        ItemTooltipCallback.EVENT.register((stack, context, flag, lines) -> TooltipHandler.append(stack, lines));

        ScreenEvents.AFTER_INIT.register((client, screen, width, height) -> {
            // Все экраны: инвентари/сундуки, а также окно рецептов JEI.
            ScreenKeyboardEvents.afterKeyPress(screen).register((current, event) -> {
                if (client.gui.screen() == current && !(current instanceof PpltradesConfigScreen)
                        && !(current instanceof KeyBindsScreen) && settingsKey.matches(event)
                        && !SignSearch.isTyping(current)) {
                    client.gui.setScreen(new PpltradesConfigScreen(current));
                    return;
                }
                SignSearch.onScreenKeyPress(current, event);
            });
            // открыли подсвеченную бочку — подсветка больше не нужна (в любом мире)
            if (screen instanceof net.minecraft.client.gui.screens.inventory.ContainerScreen && client.level != null) {
                BarrelHighlight.onBarrelOpened(BarrelCollector.findTargetBarrel(client));
            }
            if (isCollectingActive()) {
                BarrelCollector.onScreenOpened(client, screen);
            }
        });

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            PriceApi.collectionContext(handler, PepeLand.worldId());
            ticks = 0;
            ru.sink_q.ppltrades.shop.ShopNotifier.onJoin();
            ru.sink_q.ppltrades.exchange.WalletNotifier.reset();
            refreshVisiblePrices();
            if (isPriceTrackingActive()) {
                PriceApi.refreshConfig();
            }
        });
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register((client, next) -> {
            PriceApi.invalidateCollection();
            BarrelCollector.reset();
            // The next level may not be a trading world, so the scanner may never tick there.
            SignScanner.reset();
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            PriceApi.invalidateCollection();
            BarrelCollector.reset();
            ru.sink_q.ppltrades.shop.ShopNotifier.onDisconnect();
            ru.sink_q.ppltrades.exchange.WalletNotifier.reset();
            SignScanner.onDisconnect();
            PriceApi.clearPrices();
            PriceApi.saveQueue();
        });
        ClientLifecycleEvents.CLIENT_STOPPING.register(client -> {
            PriceApi.invalidateCollection();
            PriceApi.finishQueue();
        });
        PriceApi.loadQueue();

        ClientTickEvents.END_CLIENT_TICK.register(Ppltrades::onTick);
    }

    private static void onTick(Minecraft mc) {
        while (settingsKey.consumeClick()) {
            if (mc.gui.screen() == null && mc.player != null) {
                mc.gui.setScreen(new PpltradesConfigScreen(null));
            }
        }
        ru.sink_q.ppltrades.shop.ShopScreen.tick(mc);
        ru.sink_q.ppltrades.exchange.ExchangeScreen.tickOpen(mc);
        if (PriceApi.localBackend() && !PepeLand.isConnected()) {
            ru.sink_q.ppltrades.shop.ShopNotifier.tick(mc); // проверка уведомлений в одиночной игре
        }
        if (!isPriceTrackingActive()) {
            PriceApi.invalidateCollection();
            return;
        }
        ru.sink_q.ppltrades.shop.ShopNotifier.tick(mc);
        ru.sink_q.ppltrades.exchange.WalletNotifier.tick(mc);
        ticks++;
        boolean retry = PriceApi.retryDue(); // после сбоя связи — и цены, и настройки
        if (retry || ticks % (PpltradesConfig.get().priceRefreshMinutes * 60 * 20) == 0) {
            refreshVisiblePrices();
        }
        if (retry || ticks % CONFIG_REFRESH_TICKS == 0
                || (!PriceApi.hasConfig() && ticks % CONFIG_MISSING_RETRY_TICKS == 0)) {
            PriceApi.refreshConfig();
        }
        String world = PepeLand.worldId();
        PriceApi.collectionContext(mc.getConnection(), world);
        if (world != null && !world.equals(lastWorld)) { // переход между мирами PepeLand
            lastWorld = world;
            LOGGER.info("Мир PepeLand: {} ({})", world,
                    PriceApi.isTradingWorld(world) ? "сбор цен включён" : "не торговый, бочки не читаются");
        }
        if (isCollectingActive()) {
            BarrelCollector.tick(mc);
            SignScanner.tick(mc);
            if ((ticks % REPORTS_FLUSH_TICKS == 0 && PriceApi.hasQueued()) || PriceApi.hasFullBatch()) {
                PriceApi.flush(PepeLand.currentAddress());
            }
        }
    }

    public static void refreshVisiblePrices() {
        var config = PpltradesConfig.get();
        if ((config.showPrices || (config.litematicaPrices && LitematicaMixinPlugin.supported())) && isPriceTrackingActive()) {
            PriceApi.refreshPrices();
        }
    }

    /** Цены собираются и показываются только на серверах PepeLand и при заданном адресе бэкенда. */
    private static boolean isPriceTrackingActive() {
        return !PpltradesConfig.activeApiUrl().isEmpty() && PepeLand.isConnected();
    }

    /** Бочки читаются только в торговом мире (список миров сервер отдаёт в /v1/config). */
    public static boolean isCollectingActive() {
        return isPriceTrackingActive() && PpltradesConfig.get().collectPrices
                && PriceApi.isTradingWorld(PepeLand.worldId());
    }
}
