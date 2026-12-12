package ru.sink_q.ppltrades.sign;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.event.player.UseBlockCallback;
import net.minecraft.util.Util;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import ru.sink_q.ppltrades.price.BarrelCollector;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;

/** Local history only. An observation can identify a product or lot size, but does not indicate current stock. */
public final class BarrelMemory {
    private static final int MAX_ENTRIES = 256;
    private static final long OPEN_TIMEOUT_MS = 5_000;
    private static final LinkedHashMap<BlockPos, Observation> SEEN = new LinkedHashMap<>(16, 0.75f, true);
    private static ClientLevel level;
    private static OpenBarrel open;
    private static Interaction interaction;

    record Seen(String key, int count, Integer slotSize) {}
    private record Observation(WeakReference<BarrelBlockEntity> barrel, BarrelContents contents) {}
    private record Interaction(BarrelBlockEntity barrel, long time) {}

    private static final class OpenBarrel {
        final ChestMenu menu;
        final BarrelBlockEntity barrel;
        boolean synchronizedContents;
        int lastState;

        OpenBarrel(ChestMenu menu, BarrelBlockEntity barrel) {
            this.menu = menu;
            this.barrel = barrel;
        }
    }

    private BarrelMemory() {}

    public static void register() {
        UseBlockCallback.EVENT.register((player, world, hand, hit) -> {
            if (world instanceof ClientLevel current) {
                BlockPos pos = BarrelCollector.targetBarrel(current, hit.getBlockPos());
                interaction = pos != null && current.getBlockEntity(pos) instanceof BarrelBlockEntity barrel
                        ? new Interaction(barrel, Util.getMillis()) : null;
            }
            return InteractionResult.PASS;
        });
        ScreenEvents.AFTER_INIT.register((mc, screen, width, height) -> {
            if (!(screen instanceof ContainerScreen container) || mc.level == null) {
                return;
            }
            if (open != null && open.menu == container.getMenu()) {
                return;
            }
            var clicked = interaction;
            interaction = null;
            if (container.getMenu().getType() == MenuType.GENERIC_9x3 && clicked != null
                    && Util.getMillis() - clicked.time() <= OPEN_TIMEOUT_MS && !clicked.barrel().isRemoved()) {
                OpenBarrel watching = new OpenBarrel(container.getMenu(), clicked.barrel());
                open = watching;
                ScreenEvents.remove(screen).register(closed -> {
                    if (open == watching) {
                        save(mc);
                        open = null;
                    }
                });
            }
        });
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            if (open != null && open.synchronizedContents && mc.player != null
                    && mc.player.containerMenu == open.menu && open.lastState != open.menu.getStateId()) {
                save(mc);
            }
        });
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register((mc, next) -> reset(next));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, mc) -> reset(null));
    }

    /** Called after vanilla has applied a full container-content packet, including state ID zero. */
    public static void onContentsReceived(Minecraft mc, int menuId) {
        if (open != null && open.menu.containerId == menuId && mc.player != null
                && mc.player.containerMenu == open.menu) {
            open.synchronizedContents = true;
            save(mc);
        }
    }

    /** Use the barrel clicked to open this menu, even if the player moved the crosshair. */
    public static BlockPos openedBarrel(Level current, ChestMenu menu) {
        return current != null && current == level && open != null && open.menu == menu && !open.barrel.isRemoved()
                ? open.barrel.getBlockPos().immutable() : null;
    }

    private static void save(Minecraft mc) {
        if (!open.synchronizedContents || mc.level == null || mc.level != level || open.barrel.isRemoved()) {
            return;
        }
        open.lastState = open.menu.getStateId();
        SEEN.put(open.barrel.getBlockPos().immutable(),
                new Observation(new WeakReference<>(open.barrel), BarrelContents.read(open.menu.getContainer())));
        if (SEEN.size() > MAX_ENTRIES) {
            SEEN.pollFirstEntry();
        }
        SignSearchWorld.barrelObserved(mc.level, open.barrel.getBlockPos());
    }

    private static void reset(ClientLevel next) {
        open = null;
        interaction = null;
        SEEN.clear();
        level = next;
    }

    static BarrelContents contents(ClientLevel current, BlockPos pos) {
        if (current != level || pos == null) {
            return BarrelContents.UNOBSERVED;
        }
        Observation observation = SEEN.get(pos);
        if (observation == null) {
            return BarrelContents.UNOBSERVED;
        }
        if (observation.barrel().get() != current.getBlockEntity(pos)) {
            SEEN.remove(pos);
            return BarrelContents.UNOBSERVED;
        }
        return observation.contents();
    }

    static Seen get(ClientLevel current, BlockPos pos) {
        var product = contents(current, pos).dominant();
        return product == null ? null : new Seen(product.getKey(), product.getValue().count(), product.getValue().slotSize());
    }
}
