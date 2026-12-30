package ru.sink_q.ppltrades;

import com.mojang.blaze3d.platform.InputConstants;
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
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import ru.sink_q.ppltrades.compat.jei.PpltradesJeiPlugin;
import ru.sink_q.ppltrades.compat.rei.PpltradesReiPlugin;
import ru.sink_q.ppltrades.mixin.AbstractContainerScreenAccessor;
import ru.sink_q.ppltrades.mixin.CreativeModeInventoryScreenAccessor;
import ru.sink_q.ppltrades.price.ItemVariants;
import ru.sink_q.ppltrades.sign.SignSearchWorld;

import java.util.function.Predicate;
import java.util.stream.Collectors;

/** Точки входа в поиск по табличкам из инвентаря, карточки предмета и чата. */
public final class SignSearch {
    /** Торговые названия из поиска по табличкам: их же используют подсказки при редактировании таблички. */
    public static java.util.Map<String, java.util.List<String>> tradeNames() {
        return SignSearchMask.builtInNames();
    }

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
        SignSearchCommands.register();
        SignSearchWorld.register();
        SignSearchWorld.registerControls();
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
        if (search && event.hasShiftDown()) {
            new ItemInfoScreen(screen, stack).openSearchFilters(screen);
        } else if (search) {
            search(stack);
        } else {
            Minecraft.getInstance().gui.setScreen(new ItemInfoScreen(screen, stack));
        }
    }

    /** Возвращает true сразу после запуска сессии, даже если в мире пока нет совпадений. */
    public static boolean search(ItemStack stack) {
        return search(stack, () -> {});
    }

    static boolean search(ItemStack stack, Runnable afterStarted) {
        return search(stack, null, afterStarted);
    }

    static boolean search(ItemStack stack, SignSearchWorld.OfferFilter filter, Runnable afterStarted) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || stack.isEmpty()) {
            return false;
        }

        if (stack.is(Items.ENCHANTED_BOOK)) {
            var enchantments = stack.get(DataComponents.STORED_ENCHANTMENTS);
            if (enchantments != null && !enchantments.isEmpty()) {
                String variant = ItemVariants.variant(stack);
                String title = enchantments.entrySet().stream()
                        .map(entry -> Enchantment.getFullname(entry.getKey(), entry.getIntValue()).getString())
                        .sorted().collect(Collectors.joining(", "));
                return launchItemSearch(variant, query -> SignSearchWorld.startBook(mc, query, stack, filter), () -> {
                    notifySearch(mc, Component.literal(title), variant);
                    afterStarted.run();
                });
            }
        }

        var id = BuiltInRegistries.ITEM.getKey(stack.getItem());
        String vanillaPath = "minecraft".equals(id.getNamespace()) ? id.getPath() : null;
        TradeCategories.Entry entry = vanillaPath == null ? null : TradeCategories.get(stack);
        Component itemName = stack.getItemName();
        String mask = SignSearchMask.build(vanillaPath, entry == null ? null : entry.mask(), itemName.getString(),
                PpltradesConfig.get().signSearchAliases.get(id.toString()));
        return launchItemSearch(mask, query -> SignSearchWorld.startMask(mc, query, stack, filter), () -> {
            notifySearch(mc, itemName, mask);
            afterStarted.run();
        });
    }

    static boolean launchItemSearch(String mask, Predicate<String> startLocal, Runnable afterStarted) {
        if (mask == null || !startLocal.test(mask)) {
            return false;
        }
        afterStarted.run();
        return true;
    }

    public static void returnToWorld(Screen origin) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.gui.screen() == origin) {
            if (mc.player != null && mc.player.containerMenu != mc.player.inventoryMenu) {
                mc.player.closeContainer();
            } else {
                mc.gui.setScreen(null);
            }
        }
    }

    static int searchText(String query) {
        if (query.isBlank()) {
            SignSearchWorld.clear();
            return 1;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !SignSearchWorld.startText(mc, query)) {
            return 0;
        }
        notifySearch(mc, Component.literal(query), query);
        return 1;
    }

    private static void notifySearch(Minecraft mc, Component searchName, String filter) {
        notify(mc, searchMessage(PpltradesConfig.get().searchOverlay, searchName, filter));
    }

    static void notifyHighlight(Minecraft mc, Component body) {
        if (PpltradesConfig.get().searchOverlay != PpltradesConfig.SearchOverlay.OFF) {
            notify(mc, searchNotice(body));
        }
    }

    private static void notify(Minecraft mc, Component message) {
        if (message != null && mc.player != null) {
            mc.player.sendSystemMessage(message);
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.AMETHYST_BLOCK_RESONATE, 1.0F, 0.5F));
        }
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
        return body == null ? null : searchNotice(body);
    }

    private static Component searchNotice(Component body) {
        return Component.empty()
                .append(Component.literal("[PPLTrades]").withColor(BRAND_ACCENT))
                .append(" ")
                .append(body.copy().withStyle(ChatFormatting.WHITE));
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
