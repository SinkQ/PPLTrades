package ru.sink_q.ppltrades.compat.litematica;

import ru.sink_q.ppltrades.TextFit;
import fi.dy.masa.litematica.gui.GuiMaterialList;
import fi.dy.masa.litematica.materials.MaterialListBase;
import fi.dy.masa.litematica.materials.MaterialListEntry;
import fi.dy.masa.litematica.materials.MaterialListUtils;
import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import fi.dy.masa.malilib.util.data.ItemType;
import fi.dy.masa.malilib.util.input.ScanCodes;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.BarrelHighlight;
import ru.sink_q.ppltrades.PepeLand;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.PriceDisplay;
import ru.sink_q.ppltrades.price.ItemVariants;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;

public final class LitematicaPrices {
    public static final int FOOTER_HEIGHT = 15;
    public static final int TOOLBAR_HEIGHT = 22;
    public static final int NORMAL = 0xFFB7EEEE;
    public static final int SHORTAGE = 0xFFFFAA33;
    public static final int MUTED = 0xFFAAAAAA;
    private static final String KEY = "ppltrades.litematica.";
    private static final Component DASH = Component.literal("—");
    private static final java.util.concurrent.Executor PLANNER = Executors.newSingleThreadExecutor(job -> {
        Thread thread = new Thread(job, "PPLTrades-MaterialPlan");
        thread.setDaemon(true);
        return thread;
    });

    private LitematicaPrices() {}

    public static boolean active() {
        return PpltradesConfig.get().litematicaPrices && PepeLand.isConnected()
                && !PpltradesConfig.activeApiUrl().isEmpty();
    }

    public static void register() {
        if (LitematicaMixinPlugin.rawMaterialsSupported()) {
            RawMaterialsPurchases.register();
        }
        // MaLiLib can reinitialize or reopen a screen without recreating its material-list widget.
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            if (client.gui.screen() instanceof GuiMaterialList gui && active()) {
                View view = viewOf(gui);
                if (view != null) {
                    view.tick(client);
                }
            }
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> MaterialMarket.clear());
    }

    /** Attached to the native screen and delegated to by its list widget. */
    public interface ViewHost {
        View ppltrades$priceView();
    }

    public static View viewOf(Object host) {
        return host instanceof ViewHost viewHost ? viewHost.ppltrades$priceView() : null;
    }

    private record Planned(long needed, MaterialMarket.Snapshot market, PurchasePlan plan) {
        boolean shortage() {
            return market.complete() && !plan.complete() && (!market.unknownTerms() || market.stock() < needed || plan.quantity() > 0);
        }
    }

    public record Row(String key, MaterialQuote quote, long demand, Planned chosen,
                      boolean sharedPrice, boolean byPack, boolean marketPartial, Component label) {
        public boolean shortOnStock() {
            return byPack && chosen != null ? chosen.shortage() : quote.shortage(demand);
        }

        public int color() {
            return shortOnStock() ? SHORTAGE : label == DASH || sharedPrice ? MUTED : NORMAL;
        }

        public List<Component> tooltip(MaterialListEntry entry) {
            var lines = new ArrayList<Component>();
            lines.add(entry.getStack().getHoverName().copy().withStyle(ChatFormatting.WHITE));
            lines.add(text("needed", quote.needed()));
            if (quote.needed() == 0) {
                return lines;
            }
            if (marketPartial) {
                lines.add(Component.translatable("ppltrades.market.partial").withStyle(ChatFormatting.GOLD));
            }
            if (byPack) {
                if (chosen == null) {
                    lines.add(text(key == null ? "purchase_no_terms" : "purchase_loading").withStyle(ChatFormatting.GRAY));
                } else {
                    PurchasePlan plan = chosen.plan();
                    if (demand > quote.needed()) {
                        lines.add(text("shared", demand));
                    }
                    if (plan.quantity() > 0) {
                        lines.add(text("purchase_line", packMoney(plan.cost()), plan.quantity()));
                        lines.add(text("purchase_barrels", plan.purchases().size()));
                        if (sharedPrice) {
                            lines.add(text("purchase_shared").withStyle(ChatFormatting.GRAY));
                        }
                        if (plan.quantity() > demand) {
                            lines.add(text("purchase_excess", plan.quantity() - demand).withStyle(ChatFormatting.GRAY));
                        }
                    }
                    if (!plan.complete()) {
                        if (shortOnStock()) {
                            lines.add(text("purchase_short", demand - plan.quantity()).withStyle(ChatFormatting.GOLD));
                        }
                        if (chosen.market().unknownTerms()) {
                            lines.add(text("purchase_no_terms").withStyle(ChatFormatting.GRAY));
                        }
                    }
                    lines.add(text("purchase_note").withStyle(ChatFormatting.GRAY));
                }
                return lines;
            }
            if (quote.unitPrice() != null) {
                lines.add(text("line_price", money(quote.cost())));
                lines.add(text("unit_price", money(quote.unitPrice())));
            } else {
                lines.add(text("no_price").withStyle(ChatFormatting.GRAY));
            }
            Long stock = quote.stock();
            if (stock == null) {
                lines.add(text("stock_unknown").withStyle(ChatFormatting.GRAY));
            } else {
                lines.add(text("stock", stock));
                if (demand > quote.needed()) {
                    lines.add(text("shared", demand));
                }
                if (shortOnStock()) {
                    lines.add(text("shortage", demand - stock).withStyle(ChatFormatting.GOLD));
                }
                lines.add(text("stock_note").withStyle(ChatFormatting.GRAY));
            }
            return lines;
        }
    }

    public static Component title() {
        return text("column").withStyle(ChatFormatting.BOLD);
    }

    private static Component money(double diamonds) {
        return PriceDisplay.withUnit(diamonds, PpltradesConfig.get().litematicaCurrency);
    }

    private static Component packMoney(long diamonds) {
        return PriceDisplay.wholeDiamonds(diamonds, PpltradesConfig.get().litematicaCurrency);
    }

    private static net.minecraft.network.chat.MutableComponent text(String key, Object... values) {
        return Component.translatable(KEY + key, values);
    }

    private record Amount(MaterialListEntry entry, String key, long needed) {}

    public static final class View {
        private final MaterialListBase material;
        private final Map<MaterialListEntry, Row> rows = new IdentityHashMap<>();
        private final Map<String, Planned> plans = new HashMap<>();
        private final LinkedHashSet<String> visible = new LinkedHashSet<>();
        private List<String> requested = List.of();
        private int ticks;
        private Component footer;
        private int shortages;
        private boolean byPack = PpltradesConfig.get().litematicaPurchasePrices;
        private int unaddressable;
        private int pending;
        private int unfilled;
        private int calculating;
        private boolean markRequested;
        private CompletableFuture<Map<String, Planned>> planJob;
        private ButtonGeneric markButton;
        private int markWidth;
        private boolean marked;
        private List<MaterialListEntry> quotedEntries;
        private int quotedMultiplier;

        public View(MaterialListBase material) {
            this.material = material;
        }

        public void addToolbar(GuiMaterialList gui, Minecraft mc) {
            markButton = null;
            byPack = PpltradesConfig.get().litematicaPurchasePrices;
            update(mc);
            Font font = mc.font;
            int width = gui.getScreenWidth() - 24;
            markWidth = Math.min(width / 2, Math.max(font.width(text("mark")), font.width(text("unmark"))) + 14);
            int modeWidth = Math.min(width - markWidth - 4,
                    Math.max(font.width(text("mode_packs")), font.width(text("mode_estimate"))) + 14);
            if (markWidth < 20 || modeWidth < 20) {
                return;
            }
            marked = BarrelHighlight.hasShops();
            markButton = gui.addButton(new ButtonGeneric(12, 45, markWidth, 20,
                    TextFit.plain(font, text(marked ? "unmark" : "mark").getString(), markWidth - 8),
                    text("mark_hint").getString()), (button, mouseButton) -> {
                if (mouseButton == ScanCodes.OFFSET_MOUSE_LEFT) {
                    toggleMarks(gui, mc);
                }
            });
            gui.addButton(new ButtonGeneric(12 + markWidth + 4, 45, modeWidth, 20,
                    TextFit.plain(font, text(byPack ? "mode_packs" : "mode_estimate").getString(), modeWidth - 8),
                    text("mode_hint").getString()), (button, mouseButton) -> {
                if (mouseButton == ScanCodes.OFFSET_MOUSE_LEFT && active()) {
                    var config = PpltradesConfig.get();
                    config.litematicaPurchasePrices = !config.litematicaPurchasePrices;
                    byPack = config.litematicaPurchasePrices;
                    PpltradesConfig.save();
                    update(mc);
                    button.setDisplayString(TextFit.plain(font, text(byPack ? "mode_packs" : "mode_estimate").getString(), modeWidth - 8));
                }
            });
        }

        private void toggleMarks(GuiMaterialList gui, Minecraft mc) {
            if (BarrelHighlight.hasShops()) {
                markRequested = false;
                BarrelHighlight.clearShops();
                refreshMarkButton();
                return;
            }
            if (!active()) {
                return;
            }
            markRequested = true;
            update(mc);
            if (calculating > 0) {
                gui.addMessage(MessageType.INFO, KEY + "mark_wait");
                return;
            }
            showMarks(gui);
        }

        private void showMarks(GuiMaterialList gui) {
            markRequested = false;
            if (requested.isEmpty() && unaddressable == 0) {
                gui.addMessage(MessageType.INFO, KEY + "mark_nothing");
                return;
            }
            if (pending > 0 && plans.isEmpty()) {
                gui.addMessage(MessageType.INFO, KEY + "mark_wait");
                return;
            }
            var targets = new LinkedHashSet<BarrelHighlight.ShopTarget>();
            int selected = 0;
            for (String key : requested) {
                Planned planned = plans.get(key);
                if (planned == null) {
                    continue;
                }
                for (var purchase : planned.plan().purchases()) {
                    selected++;
                    var lot = purchase.lot();
                    if (!lot.world().isEmpty() && !lot.dimension().isEmpty() && !lot.sign().isEmpty()) {
                        targets.add(new BarrelHighlight.ShopTarget(lot.world(), lot.dimension(),
                                new BlockPos(lot.x(), lot.y(), lot.z()), lot.sign()));
                    }
                }
            }
            if (targets.isEmpty()) {
                gui.addMessage(MessageType.WARNING, KEY + (pending == 0 ? "mark_empty" : "mark_wait"));
                return;
            }
            int accepted = BarrelHighlight.showShops(targets);
            refreshMarkButton();
            gui.addMessage(MessageType.SUCCESS, KEY + "mark_done", accepted, selected);
            if (pending != 0 || unfilled != 0 || unaddressable != 0) {
                gui.addMessage(MessageType.WARNING, KEY + "mark_partial");
            }
        }

        private void refreshMarkButton() {
            if (markButton == null) {
                return;
            }
            boolean shown = BarrelHighlight.hasShops();
            if (marked != shown) {
                marked = shown;
                markButton.setDisplayString(TextFit.plain(Minecraft.getInstance().font,
                        text(marked ? "unmark" : "mark").getString(), markWidth - 8));
            }
        }

        private void tick(Minecraft mc) {
            if (++ticks % 10 == 0 || footer == null || planJob != null && planJob.isDone()) {
                update(mc);
            }
            if (markRequested && calculating == 0 && mc.gui.screen() instanceof GuiMaterialList gui) {
                showMarks(gui);
            }
            refreshMarkButton();
            var keys = new LinkedHashSet<>(visible);
            keys.addAll(requested);
            MaterialMarket.tick(keys);
        }

        public Row row(MaterialListEntry entry) {
            return rows.get(entry);
        }

        public void prioritize(Row row) {
            if (row.key() != null && row.quote().needed() > 0) {
                visible.add(row.key());
            }
        }

        public void prepareRows(Minecraft mc) {
            visible.clear();
            // Refresh immediately when an async task or a replacement swaps the native entries.
            if (quotedEntries != material.getMaterialsAll() || quotedMultiplier != material.getMultiplier()) {
                update(mc);
            }
        }

        private void update(Minecraft mc) {
            if (!active() || mc.player == null) {
                return;
            }
            byPack = PpltradesConfig.get().litematicaPurchasePrices;
            // Use Litematica's inventory matching (including carried boxes/bundles), not remote ender-chest caches.
            var inventory = MaterialListUtils.getInventoryItemCounts(mc.player.getInventory());
            var entries = new ArrayList<Amount>();
            var demand = new LinkedHashMap<String, Long>();
            int multiplier = quotedMultiplier = material.getMultiplier();
            quotedEntries = material.getMaterialsAll();
            for (var entry : quotedEntries) {
                var stack = entry.getStack();
                if (stack.isEmpty()) {
                    continue;
                }
                var type = new ItemType(stack, true, false);
                int available = inventory.getInt(type);
                long required = MaterialQuote.needed(entry.getCountTotal(), entry.getCountMissing(), 0, multiplier);
                long needed = MaterialQuote.needed(entry.getCountTotal(), entry.getCountMissing(), available, multiplier);
                if (available > 0) {
                    // If there are duplicate equivalent entries, don't apply the same inventory to both.
                    inventory.addTo(type, -(int) Math.min(available, required));
                }
                String key = ItemVariants.priceKey(stack);
                entries.add(new Amount(entry, key, needed));
                if (key != null && needed > 0) {
                    demand.merge(key, needed, (a, b) -> a + Math.min(b, Long.MAX_VALUE - a));
                }
            }
            rows.clear();
            updatePlans(demand);
            var shortKeys = new LinkedHashSet<String>();
            int unpriced = 0;
            int priced = 0;
            double subtotal = 0;
            var charged = new LinkedHashSet<String>();
            for (Amount a : entries) {
                MaterialQuote quote = MaterialMarket.quote(a.needed() == 0 ? null : a.key(), a.needed());
                long demandForKey = demand.getOrDefault(a.key(), a.needed());
                Planned chosen = a.needed() == 0 ? null : plans.get(a.key());
                boolean hasPurchase = byPack && chosen != null && chosen.plan().quantity() > 0;
                boolean sharedPrice = hasPurchase && !charged.add(a.key());
                Component label = byPack
                        ? !hasPurchase ? DASH : sharedPrice ? Component.literal("↳") : packMoney(chosen.plan().cost())
                        : a.needed() == 0 || quote.unitPrice() == null
                            ? DASH : Component.literal("≈ ").append(money(quote.cost()));
                var snapshot = a.needed() == 0 ? null : MaterialMarket.snapshot(a.key());
                var row = new Row(a.key(), quote, demandForKey, chosen, sharedPrice, byPack,
                        snapshot != null && !snapshot.complete(), label);
                rows.put(a.entry(), row);
                if (a.needed() == 0) {
                    continue;
                }
                if (row.shortOnStock()) {
                    shortKeys.add(a.key());
                }
                if (a.key() == null) {
                    unaddressable++;
                }
                if (!byPack && quote.unitPrice() != null) {
                    subtotal += quote.cost();
                    priced++;
                } else if (!byPack) {
                    unpriced++;
                }
            }
            shortages = shortKeys.size();
            footer = byPack ? purchaseFooter() : priced == 0 && unpriced != 0 ? text("total_unknown", unpriced)
                    : unpriced != 0 ? text("total_partial", money(subtotal), unpriced)
                    : subtotal == 0 ? text("total_zero") : text("total", money(subtotal));
            if (shortages != 0) {
                footer = footer.copy().append("  ·  ").append(text("total_shortage", shortages));
            }
            requested = List.copyOf(demand.keySet());
        }

        private record PlanInput(long needed, MaterialMarket.Snapshot market) {
            boolean matches(Planned p) {
                return p != null && p.needed() == needed && p.market() == market;
            }

            Planned solve() {
                return new Planned(needed, market, PurchasePlan.choose(needed, market.lots()));
            }
        }

        private void updatePlans(Map<String, Long> demand) {
            Map<String, Planned> finished = Map.of();
            if (planJob != null && planJob.isDone()) {
                try {
                    finished = planJob.join();
                } catch (CompletionException failure) {
                    ru.sink_q.ppltrades.Ppltrades.LOGGER.warn("Material purchase planning failed", failure);
                }
                planJob = null;
            }
            pending = 0;
            unfilled = 0;
            unaddressable = 0;
            calculating = 0;
            if (!byPack && !markRequested) {
                plans.clear();
                return;
            }
            plans.keySet().retainAll(demand.keySet());
            var missing = new LinkedHashMap<String, PlanInput>();
            for (var item : demand.entrySet()) {
                String key = item.getKey();
                var market = MaterialMarket.snapshot(key);
                if (market == null) {
                    plans.remove(key);
                    pending++;
                    continue;
                }
                var input = new PlanInput(item.getValue(), market);
                Planned p = plans.get(key);
                if (!input.matches(p)) {
                    p = finished.get(key);
                    if (input.matches(p)) {
                        plans.put(key, p);
                    } else {
                        plans.remove(key);
                        missing.put(key, input);
                        pending++;
                        continue;
                    }
                }
                if (!p.plan().complete() || !market.complete()) {
                    unfilled++;
                }
            }
            calculating = missing.size();
            if (!missing.isEmpty() && planJob == null) {
                // The worker never reads Minecraft or the cache. Only results still matching
                // both demand and snapshot identity are published on the game thread.
                planJob = CompletableFuture.supplyAsync(() -> {
                    var result = new HashMap<String, Planned>();
                    missing.forEach((key, input) -> result.put(key, input.solve()));
                    return result;
                }, PLANNER);
            }
        }

        private Component purchaseFooter() {
            long cost = 0;
            for (var p : plans.values()) {
                cost += p.plan().cost();
            }
            int incomplete = pending + unfilled + unaddressable;
            if (incomplete == 0) {
                return cost == 0 ? text("total_zero") : text("purchase_total", packMoney(cost));
            }
            return cost == 0 ? text("purchase_total_unknown", incomplete)
                    : text("purchase_total_partial", packMoney(cost), incomplete);
        }

        public void drawFooter(GuiGraphicsExtractor g, int mouseX, int mouseY) {
            if (!active() || footer == null) {
                return;
            }
            Font font = Minecraft.getInstance().font;
            int y = g.guiHeight() - 36 - FOOTER_HEIGHT;
            int right = Math.min(g.guiWidth() - 12, 22 + font.width(footer));
            if (right <= 22) {
                return;
            }
            g.fill(12, y, right, y + 12, 0xB0202020);
            g.text(font, TextFit.plain(font, footer.getString(), right - 20), 16, y + 2,
                    shortages == 0 ? NORMAL : SHORTAGE, false);
            if (mouseX >= 12 && mouseX < right && mouseY >= y && mouseY < y + 12) {
                g.setComponentTooltipForNextFrame(font, List.of(footer,
                                text(byPack ? "purchase_note" : "estimate_note").withStyle(ChatFormatting.GRAY)),
                        mouseX, mouseY);
            }
        }
    }
}
