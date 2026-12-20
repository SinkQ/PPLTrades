package ru.sink_q.ppltrades.sign;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientChunkEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLevelEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.state.GameRenderState;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.joml.Matrix4fc;
import ru.sink_q.ppltrades.BarrelHighlight;
import ru.sink_q.ppltrades.PepeLand;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.PriceDisplay;

import java.text.DecimalFormatSymbols;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

public final class SignSearchWorld {
    private static final SignSearchSession SESSION = new SignSearchSession();
    private static KeyMapping modeKey;
    private static KeyMapping throughBlocksKey;
    private static KeyMapping highlightsKey;
    private static KeyMapping clearKey;
    private static KeyMapping targetClearKey;
    private static KeyMapping nextTargetKey;
    private static boolean mainPlusDown;

    private SignSearchWorld() {}

    public static void register() {
        BarrelMemory.register();
        TradeCategoryBeam.register(SESSION);
        ClientTickEvents.END_CLIENT_TICK.register(SignSearchWorld::tick);
        ClientLevelEvents.AFTER_CLIENT_LEVEL_CHANGE.register((mc, level) -> SESSION.changeWorld(level));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, mc) -> SESSION.changeWorld(null));
        ClientChunkEvents.CHUNK_LOAD.register((level, chunk) -> SESSION.chunkChanged(level, chunk.getPos(), false));
        ClientChunkEvents.CHUNK_UNLOAD.register((level, chunk) -> SESSION.chunkChanged(level, chunk.getPos(), true));
    }

    public static void registerControls() {
        modeKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.sign_search_mode",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_LBRACKET, Ppltrades.KEY_CATEGORY));
        throughBlocksKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.sign_search_through_blocks",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_RBRACKET, Ppltrades.KEY_CATEGORY));
        highlightsKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.sign_search_highlights",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_ADD, Ppltrades.KEY_CATEGORY));
        clearKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.sign_search_clear",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_RETURN, Ppltrades.KEY_CATEGORY));
        nextTargetKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.sign_search_next_target",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_BACKSLASH, Ppltrades.KEY_CATEGORY));
        targetClearKey = KeyMappingHelper.registerKeyMapping(new KeyMapping("key.ppltrades.sign_search_target_clear",
                InputConstants.Type.KEYBOARD, InputConstants.KEY_BACKSPACE, Ppltrades.KEY_CATEGORY));
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            while (clearKey.consumeClick()) {
                if (mc.player != null && mc.gui.screen() == null && mc.gui.overlay() == null
                        && (SESSION.active(mc.level) || SESSION.hasNavigationTarget())) {
                    clear();
                }
            }
            while (targetClearKey.consumeClick()) {
                if (mc.player != null && mc.gui.screen() == null && mc.gui.overlay() == null
                        && mc.level != null) {
                    if (BarrelHighlight.selectedBarrel(mc.level) != null) {
                        BarrelHighlight.clear();
                    } else if (SESSION.hasNavigationTarget()) {
                        SESSION.clearTarget();
                    }
                }
            }
            while (nextTargetKey.consumeClick()) {
                if (mc.player != null && mc.gui.screen() == null && mc.gui.overlay() == null) {
                    if (!SESSION.active(mc.level)) {
                        mc.player.sendOverlayMessage(Component.translatable("ppltrades.sign_search.hud.start_first"));
                    } else if (SESSION.targetCount() == 0) {
                        mc.player.sendOverlayMessage(Component.translatable("ppltrades.sign_search.hud.no_targets"));
                    } else {
                        boolean single = SESSION.targetCount() == 1 && SESSION.hasNavigationTarget()
                                && BarrelHighlight.selectedBarrel(mc.level) == null;
                        SESSION.cycleTarget(InputConstants.isKeyDown(InputConstants.KEY_LSHIFT)
                                || InputConstants.isKeyDown(InputConstants.KEY_RSHIFT));
                        BarrelHighlight.clear();
                        mc.player.sendOverlayMessage(single
                                ? Component.translatable("ppltrades.sign_search.hud.only_target")
                                : SignSearchHud.targetLabel(SESSION.targetNumber(), SESSION.targetCount()));
                    }
                }
            }
            boolean changeMode = togglePressed(modeKey) && SESSION.active(mc.level);
            boolean changeVisibility = togglePressed(throughBlocksKey);
            boolean mainPlus = highlightsKey.isDefault() && InputConstants.isKeyDown(InputConstants.KEY_EQUALS)
                    && (InputConstants.isKeyDown(InputConstants.KEY_LSHIFT) || InputConstants.isKeyDown(InputConstants.KEY_RSHIFT));
            boolean changeHighlights = togglePressed(highlightsKey) || mainPlus && !mainPlusDown;
            mainPlusDown = mainPlus;
            if ((SESSION.active(mc.level) || BarrelHighlight.hasSelection(mc.level))
                    && mc.gui.screen() == null && mc.gui.overlay() == null
                    && (changeMode || changeVisibility || changeHighlights)) {
                var config = PpltradesConfig.get();
                config.signSearchClassicMode ^= changeMode;
                config.signSearchThroughBlocks ^= changeVisibility;
                config.signSearchHighlights ^= changeHighlights;
                PpltradesConfig.save();
            }
        });
    }

    private static boolean togglePressed(KeyMapping key) {
        boolean toggle = false;
        while (key.consumeClick()) {
            toggle = !toggle;
        }
        return toggle;
    }

    @FunctionalInterface
    public interface OfferFilter {
        boolean matches(BlockPos barrel, double price, String seller, Integer stock);
    }

    public static boolean startMask(Minecraft mc, String mask, ItemStack item, OfferFilter filter) {
        boolean started = SESSION.start(mc.level, SignSearchSession.mask(mask), item, filter);
        if (started) {
            BarrelHighlight.clear();
            updateCategoryBeam(mc, PpltradesConfig.get());
        }
        return started;
    }

    public static boolean startBook(Minecraft mc, String variant, ItemStack item, OfferFilter filter) {
        boolean started = mc.level != null
                && SESSION.startBook(mc.level, new SignBookOffers(mc.level.registryAccess(), variant), item, filter);
        if (started) {
            BarrelHighlight.clear();
            updateCategoryBeam(mc, PpltradesConfig.get());
        }
        return started;
    }

    public static boolean startText(Minecraft mc, String text) {
        if (!SESSION.start(mc.level, SignSearchSession.text(text))) {
            return false;
        }
        BarrelHighlight.clear();
        var config = PpltradesConfig.get();
        if (supportsCategoryBeam(mc)) {
            var names = SignNames.searchIndex(mc.level.registryAccess(), config.signSearchAliases);
            SESSION.setCategoryBeam(TradeCategoryBeam.forQuery(text, names));
        }
        updateCategoryBeam(mc, config);
        return true;
    }

    public static void clear() {
        SESSION.clear();
    }

    static boolean active(ClientLevel level) {
        return SESSION.active(level);
    }

    static List<SignSearchSession.Marker> snapshot(ClientLevel level) {
        return SESSION.snapshot(level);
    }

    public static void drawWorldHighlights(Minecraft client, GameRenderState state, GpuBufferSlice worldProjection) {
        if (shouldDraw(client, state)) {
            SignSearchRenderer.drawWorldHighlights(client, state, worldProjection, PpltradesConfig.get());
        }
    }

    public static void drawOverlay(Minecraft client, GameRenderState state, Matrix4fc projection) {
        if (!shouldDraw(client, state)) {
            return;
        }
        var graphics = new GuiGraphicsExtractor(client, state.guiRenderState, 0, 0);
        var config = PpltradesConfig.get();
        SignSearchRenderer.draw(client, graphics, state, projection, config);
        var selected = BarrelHighlight.selectedBarrel(client.level);
        var navigation = client.player == null ? null : selected == null
                ? SESSION.navigation(client.level, client.player.position(), client.player.getYRot())
                : SignSearchSession.navigateTo(selected, client.player.position(), client.player.getYRot());
        if (SESSION.showing(client.level) || navigation != null) {
            graphics.nextStratum();
            SignSearchHud.draw(graphics, client.font, SESSION.itemSummary(client.level), modeKey, throughBlocksKey,
                    highlightsKey, clearKey, targetClearKey, nextTargetKey, navigation,
                    SESSION.active(client.level), selected == null ? SESSION.targetNumber() : 0,
                    SESSION.targetCount(), config);
        }
    }

    private static boolean shouldDraw(Minecraft client, GameRenderState state) {
        return client.level != null && (SESSION.showing(client.level) || SESSION.hasNavigationTarget()
                || BarrelHighlight.hasSelection(client.level))
                && !state.guiRenderState.isHudHidden
                && client.gui.screen() == null && client.gui.overlay() == null;
    }

    static void barrelObserved(ClientLevel level, BlockPos pos) {
        SESSION.chunkChanged(level, ChunkPos.containing(pos), false);
    }

    private static void tick(Minecraft mc) {
        var level = mc.level;
        if (mc.player == null) {
            SESSION.changeWorld(null);
            return;
        }
        if (!SESSION.active(level)) {
            return;
        }
        var config = PpltradesConfig.get();
        updateCategoryBeam(mc, config);
        var registries = level.registryAccess();
        ItemNameIndex names = SignNames.searchIndex(registries, config.signSearchAliases);
        char decimal = DecimalFormatSymbols.getInstance(Locale.forLanguageTag(
                mc.getLanguageManager().getSelected().replace('_', '-'))).getDecimalSeparator();
        boolean filtered = mc.isTextFilteringEnabled();
        SESSION.setTargetSort(config.signSearchSort);
        SESSION.tick(level, mc.gameRenderer.mainCamera().blockPosition(),
                pos -> loadedChunk(level, pos, filtered), (side, contents) -> SignSearchOffer.inspect(side, contents,
                        (name, offer) -> SignProduct.search(name, offer, names, contents, registries)),
                names, config.priceUnit, PriceDisplay.currency(), decimal);
    }

    private static void updateCategoryBeam(Minecraft mc, PpltradesConfig config) {
        if (config.signSearchCategoryBeam && mc.player != null && supportsCategoryBeam(mc)) {
            var appeared = SESSION.updateCategoryBeam(mc.level, mc.player.position());
            if (appeared != null && config.signSearchCategoryBeamSound) {
                appeared.playSound(mc);
            }
        }
    }

    private static boolean supportsCategoryBeam(Minecraft mc) {
        return mc.level != null && Level.OVERWORLD.equals(mc.level.dimension())
                && PepeLand.isConnected() && TradeCategoryBeam.supportsWorld(PepeLand.worldId());
    }

    private static SignSearchSession.ChunkView loadedChunk(ClientLevel level, ChunkPos pos, boolean filtered) {
        LevelChunk chunk = level.getChunkSource().getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false);
        if (chunk == null) {
            return null;
        }
        var entities = chunk.getBlockEntities();
        return new SignSearchSession.ChunkView(chunk, entities.keySet(), signPos -> {
            if (!(entities.get(signPos) instanceof SignBlockEntity sign) || sign.isRemoved()) {
                return null;
            }
            BlockState state = chunk.getBlockState(signPos);
            BlockPos barrel = attachedBarrel(signPos, state,
                    support -> level.hasChunkAt(support) ? level.getBlockState(support) : null);
            if (barrel == null) {
                return null;
            }
            var board = state.getShape(level, signPos).bounds().move(signPos);
            return new SignSearchSession.Candidate(barrel, board, lines(sign, SignTextSlot.FRONT, filtered),
                    lines(sign, SignTextSlot.BACK, filtered), BarrelMemory.contents(level, barrel));
        });
    }

    static BlockPos attachedBarrel(BlockPos signPos, BlockState sign, Function<BlockPos, BlockState> loadedSupport) {
        if (!sign.is(Blocks.OAK_WALL_SIGN)) {
            return null;
        }
        BlockPos support = signPos.relative(sign.getValue(WallSignBlock.FACING).getOpposite());
        BlockState state = loadedSupport.apply(support);
        return state != null && state.is(Blocks.BARREL) ? support : null;
    }

    private static List<String> lines(SignBlockEntity sign, SignTextSlot slot, boolean filtered) {
        return sign.getText(slot).getMessages(filtered).stream().map(Component::getString).toList();
    }
}
