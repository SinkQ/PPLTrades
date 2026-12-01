package ru.sink_q.ppltrades;

import com.mojang.blaze3d.platform.InputConstants;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import ru.sink_q.ppltrades.compat.jei.PpltradesJeiPlugin;
import ru.sink_q.ppltrades.compat.rei.PpltradesReiPlugin;
import ru.sink_q.ppltrades.mixin.AbstractContainerScreenAccessor;
import ru.sink_q.ppltrades.mixin.CreativeModeInventoryScreenAccessor;

/** Поиск предмета под курсором по табличкам модом Pochatok (клавиша N). */
public final class SignSearch {
    /** Торговые названия из поиска по табличкам: их же используют подсказки при редактировании таблички. */
    public static java.util.Map<String, java.util.List<String>> tradeNames() {
        return SignSearchMask.builtInNames();
    }

    private static final String POCHATOK_ID = "pochatok";
    private static final String SEARCH_COMMAND = "signsearchmask";
    private static final int BRAND_ACCENT = 0x2DD4BF;
    private static final int SEARCH_ITEM_COLOR = 0xC6D8E5;
    private static final boolean JEI_LOADED = FabricLoader.getInstance().isModLoaded("jei");
    private static final boolean REI_LOADED = FabricLoader.getInstance().isModLoaded("roughlyenoughitems");

    private static KeyMapping searchKey;
    private static KeyMapping infoKey;
    private static KeyMapping pickerKey;

    private SignSearch() {
    }

    public static void register() {
        searchKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.ppltrades.sign_search",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_N,
                Ppltrades.KEY_CATEGORY
        ));
        infoKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.ppltrades.item_info",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_I,
                Ppltrades.KEY_CATEGORY
        ));
        // ' — на русской раскладке это клавиша Э
        pickerKey = KeyMappingHelper.registerKeyMapping(new KeyMapping(
                "key.ppltrades.item_picker",
                InputConstants.Type.KEYBOARD,
                InputConstants.KEY_APOSTROPHE,
                Ppltrades.KEY_CATEGORY
        ));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (pickerKey.consumeClick()) {
                if (mc.gui.screen() == null && mc.player != null) {
                    mc.gui.setScreen(new ItemPickerScreen(null));
                }
            }
        });
    }

    public static void onScreenKeyPress(Screen screen, KeyEvent event) {
        if (pickerKey.matches(event) && !(screen instanceof ItemPickerScreen) && !isTyping(screen)) {
            Minecraft.getInstance().gui.setScreen(new ItemPickerScreen(screen));
            return;
        }
        boolean search = searchKey.matches(event);
        boolean info = infoKey.matches(event) && !(screen instanceof ItemInfoScreen);
        if (!(search || info) || isTyping(screen)) {
            return;
        }

        ItemStack stack = getHoveredStack(screen);
        if (stack == null || stack.isEmpty()) {
            return;
        }
        if (search) {
            search(stack);
        } else {
            Minecraft.getInstance().gui.setScreen(new ItemInfoScreen(screen, stack));
        }
    }

    /** Запустить поиск по табличкам (Pochatok). Возвращает true, если команда была отправлена. */
    public static boolean search(ItemStack stack) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return false;
        }

        if (!FabricLoader.getInstance().isModLoaded(POCHATOK_ID)) {
            mc.player.sendOverlayMessage(Component.translatable("ppltrades.message.no_pochatok")
                    .withStyle(ChatFormatting.RED));
            return false;
        }

        var dispatcher = ClientCommands.getActiveDispatcher();
        if (dispatcher == null || dispatcher.getRoot().getChild(SEARCH_COMMAND) == null) {
            mc.player.sendOverlayMessage(Component.translatable("ppltrades.message.no_signsearchmask")
                    .withStyle(ChatFormatting.RED));
            return false;
        }

        var id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        String vanillaPath = "minecraft".equals(id.getNamespace()) ? id.getPath() : null;
        TradeCategories.Entry entry = vanillaPath == null ? null : TradeCategories.get(stack);
        Component itemName = stack.getItemName();
        String mask = SignSearchMask.build(vanillaPath, entry == null ? null : entry.mask(), itemName.getString(),
                PpltradesConfig.get().signSearchAliases.get(id.toString()));
        if (mask == null) {
            return false;
        }

        // Клиентская команда Pochatok; Fabric перехватывает её и не отправляет на сервер.
        mc.player.connection.sendCommand(SEARCH_COMMAND + " " + mask);
        // Pochatok сразу пишет маску над хотбаром. Убираем эту строку перед сообщением в чате.
        mc.gui.hud.setOverlayMessage(Component.empty(), false);
        Component message = searchMessage(PpltradesConfig.get().searchOverlay, itemName, mask);
        if (message != null) {
            mc.player.sendSystemMessage(message);
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.AMETHYST_BLOCK_RESONATE, 1.0F, 0.5F));
        }
        return true;
    }

    static Component searchMessage(PpltradesConfig.SearchOverlay mode, Component itemName, String mask) {
        var body = switch (mode) {
            case OFF -> null;
            case ITEM_NAME -> Component.translatable("ppltrades.message.searching_signs",
                    itemName.copy().withColor(SEARCH_ITEM_COLOR));
            case FILTER -> Component.translatable("ppltrades.message.searching_signs",
                    Component.literal(mask).withStyle(ChatFormatting.GOLD));
            case BOTH -> Component.translatable("ppltrades.message.searching_signs.both",
                    itemName.copy().withColor(SEARCH_ITEM_COLOR), Component.literal(mask).withStyle(ChatFormatting.GOLD));
        };
        if (body == null) {
            return null;
        }
        return Component.empty()
                .append(Component.literal("[PPLTrades]").withColor(BRAND_ACCENT))
                .append(" ")
                .append(body.withStyle(ChatFormatting.WHITE));
    }

    /** Предмет под курсором: слот контейнера, затем JEI и REI (список, закладки, окно рецептов). */
    static ItemStack getHoveredStack(Screen screen) {
        if (screen instanceof AbstractContainerScreen<?>) {
            Slot slot = ((AbstractContainerScreenAccessor) screen).ppltrades$getHoveredSlot();
            if (slot != null && slot.hasItem()) {
                return slot.getItem();
            }
        }
        ItemStack stack = JEI_LOADED ? PpltradesJeiPlugin.getStackUnderMouse() : null;
        if ((stack == null || stack.isEmpty()) && REI_LOADED) {
            stack = PpltradesReiPlugin.getStackUnderMouse(screen);
        }
        return stack;
    }

    /** Не реагируем на клавишу, пока игрок печатает в текстовом поле (поиск в творческом/JEI, наковальня и т.п.). */
    static boolean isTyping(Screen screen) {
        if (screen.getFocused() instanceof EditBox box && box.isFocused()) {
            return true;
        }
        if ((JEI_LOADED && PpltradesJeiPlugin.hasKeyboardFocus())
                || (REI_LOADED && PpltradesReiPlugin.hasKeyboardFocus())) {
            return true;
        }
        if (screen instanceof CreativeModeInventoryScreen creative) {
            EditBox searchBox = ((CreativeModeInventoryScreenAccessor) creative).ppltrades$getSearchBox();
            return searchBox != null && searchBox.isVisible() && searchBox.isFocused();
        }
        return false;
    }
}
