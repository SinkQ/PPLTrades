package ru.sink_q.ppltrades.compat.litematica;

import ru.sink_q.ppltrades.TextFit;
import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.gui.button.ButtonGeneric;
import fi.dy.masa.malilib.util.input.ScanCodes;
import io.github.naari3.rawmats.gui.GuiCraftTree;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.ItemStack;
import ru.sink_q.ppltrades.BarrelHighlight;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.PriceDisplay;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Optional RawMaterials toolbar action. Never changes the native recipe tree or the player's inventory. */
public final class RawMaterialsPurchases {
    private static final String KEY = "ppltrades.rawplan.";
    private static final int MAX_MARKET_KEYS = 112;
    private static final long MAX_WAIT = TimeUnit.SECONDS.toNanos(65);
    private static Request request;
    private static CompletableFuture<CraftPurchasePlanner.Result> running;

    private record PhysicalOffer(String item, PurchasePlan.Lot lot) {}
    private record ShopPosition(String world, String dimension, int x, int y, int z) {}
    private record Calculation(List<CraftPurchasePlanner.Offer> offers,
                               Map<CraftPurchasePlanner.Offer, PhysicalOffer> physical, int marketUnknown) {}

    public interface PlanHost {
        RawPurchaseTable ppltrades$purchaseTable();
    }

    private static final class Request {
        private final GuiCraftTree gui;
        private final RawPurchaseModel.Input input;
        private final RawPurchaseModel.SourceState source;
        private final List<String> keys;
        private final long started = System.nanoTime();
        private final boolean limited;
        private ButtonGeneric button;
        private CompletableFuture<CraftPurchasePlanner.Result> result;
        private Calculation calculation;

        private Request(GuiCraftTree gui, RawPurchaseModel.Input input,
                        RawPurchaseModel.SourceState source, ButtonGeneric button) {
            this.gui = gui;
            this.input = input;
            this.source = source;
            this.button = button;
            // Roots are the first entries; prioritize actual observations among further recipe inputs.
            var sorted = new ArrayList<>(input.marketKeys());
            sorted.sort(Comparator.<String>comparingInt(key -> input.demand().containsKey(input.unit(key).item()) ? 0 : 1)
                    .thenComparingInt(key -> MaterialMarket.quote(key, 1).unitPrice() != null ? 0 : 1));
            this.limited = input.limited() || sorted.size() > MAX_MARKET_KEYS;
            this.keys = List.copyOf(sorted.subList(0, Math.min(sorted.size(), MAX_MARKET_KEYS)));
        }
    }

    private RawMaterialsPurchases() {}

    public static void register() {
        ClientTickEvents.END_CLIENT_TICK.register(RawMaterialsPurchases::tick);
    }

    public static void addButton(GuiCraftTree gui) {
        var mc = Minecraft.getInstance();
        int available = gui.getScreenWidth() - 24;
        if (available < 132) {
            return;
        }
        var table = table(gui);
        int width = Math.min(available / 2, Math.max(155, mc.font.width(text("action")) + 16));
        int viewWidth = Math.min((available - width - 8) / 2,
                Math.max(mc.font.width(text("show_materials")), mc.font.width(text("show_plan"))) + 16);
        int markWidth = Math.min(available - width - viewWidth - 8,
                Math.max(mc.font.width(text("mark")), mc.font.width(text("unmark"))) + 16);
        String label = TextFit.plain(mc.font, text("action").getString(), width - 8);
        var button = gui.addButton(new ButtonGeneric(12, 45, width, 20, label,
                text("action_hint").getString()), (clicked, mouseButton) -> {
            if (mouseButton != ScanCodes.OFFSET_MOUSE_LEFT || !LitematicaPrices.active()) {
                return;
            }
            if (request != null && request.gui == gui) {
                request = null;
                setLabel((ButtonGeneric) clicked, text("action"));
                return;
            }
            RawPurchaseModel.Input input = RawPurchaseModel.capture(mc, gui.getTree());
            if (input == null) {
                gui.addMessage(MessageType.INFO, KEY + "unavailable");
                return;
            }
            request = new Request(gui, input, RawPurchaseModel.state(mc, gui.getTree()), (ButtonGeneric) clicked);
        });
        if (request != null && request.gui == gui) {
            request.button = button;
        }
        var view = gui.addButton(new ButtonGeneric(16 + width, 45, viewWidth, 20, "",
                text("view_hint").getString()), (clicked, code) -> {
            if (code == ScanCodes.OFFSET_MOUSE_LEFT && LitematicaPrices.active()) {
                table.toggle();
            }
        });
        var mark = gui.addButton(new ButtonGeneric(20 + width + viewWidth, 45, markWidth, 20, "",
                Component.translatable("ppltrades.litematica.mark_hint").getString()), (clicked, code) -> {
            if (code == ScanCodes.OFFSET_MOUSE_LEFT && table.visible() && LitematicaPrices.active()) {
                if (BarrelHighlight.hasShops()) {
                    BarrelHighlight.clearShops();
                } else if (table.data() != null) {
                    BarrelHighlight.showShops(table.data().targets());
                }
                table.refreshButtons();
            }
        });
        table.bindButtons(view, mark);
    }

    private static void tick(Minecraft mc) {
        if (mc.gui.screen() instanceof GuiCraftTree gui && LitematicaPrices.active()) {
            table(gui).tick(gui, mc);
        }
        Request job = request;
        if (job == null) {
            return;
        }
        if (mc.gui.screen() != job.gui || !LitematicaPrices.active() || mc.player == null) {
            request = null;
            return;
        }
        if (job.result != null) {
            if (!job.result.isDone()) {
                return;
            }
            request = null;
            setLabel(job.button, text("action"));
            if (!checkSource(job, mc)) {
                return;
            }
            try {
                table(job.gui).show(display(job, job.result.join()), job.source);
            } catch (RuntimeException ex) {
                Ppltrades.LOGGER.warn("RawMaterials purchase planning failed", ex);
                job.gui.addMessage(MessageType.ERROR, KEY + "unavailable");
            }
            return;
        }
        int checked = 0;
        for (String key : job.keys) {
            if (MaterialMarket.checked(key)) {
                checked++;
            }
        }
        boolean inventoryEnough = job.input.demand().entrySet().stream()
                .allMatch(e -> job.input.inventory().getOrDefault(e.getKey(), 0L) >= e.getValue());
        if (!inventoryEnough && checked < job.keys.size() && System.nanoTime() - job.started < MAX_WAIT) {
            MaterialMarket.tick(job.keys);
            setLabel(job.button, text("loading", checked, job.keys.size()));
            return;
        }
        if (!checkSource(job, mc)) {
            return;
        }
        setLabel(job.button, text("planning"));
        if (running != null && !running.isDone()) {
            return;
        }
        job.calculation = inventoryEnough ? new Calculation(List.of(), Map.of(), 0) : collect(job);
        var input = job.input;
        var offers = job.calculation.offers();
        job.result = running = CompletableFuture.supplyAsync(() -> CraftPurchasePlanner.plan(input.demand(),
                input.inventory(), inventoryEnough ? List.of() : input.recipes(), offers));
    }

    private static boolean checkSource(Request job, Minecraft mc) {
        if (job.source != null && job.source.matches(RawPurchaseModel.state(mc, job.gui.getTree()))) {
            return true;
        }
        request = null;
        setLabel(job.button, text("action"));
        job.gui.addMessage(MessageType.INFO, KEY + "stale");
        return false;
    }

    private static void setLabel(ButtonGeneric button, Component label) {
        button.setDisplayString(TextFit.plain(Minecraft.getInstance().font, label.getString(), button.getWidth() - 8));
    }

    static void setTableLabel(ButtonGeneric button, String key) {
        setLabel(button, text(key));
    }

    private static RawPurchaseTable table(GuiCraftTree gui) {
        return ((PlanHost) gui).ppltrades$purchaseTable();
    }

    private static Calculation collect(Request job) {
        var offers = new ArrayList<CraftPurchasePlanner.Offer>();
        var physical = new HashMap<CraftPurchasePlanner.Offer, PhysicalOffer>();
        var seen = new HashSet<ShopPosition>();
        int unknown = 0;
        for (String key : job.keys) {
            MaterialMarket.Snapshot snapshot = MaterialMarket.snapshot(key);
            if (snapshot == null) {
                unknown++;
                continue;
            }
            if (snapshot.unknownTerms() || !snapshot.complete()) {
                unknown++;
            }
            RawPurchaseModel.Unit unit = job.input.unit(key);
            for (var lot : snapshot.lots()) {
                if (lot.count() < lot.packSize()) {
                    continue;
                }
                if (!lot.world().isBlank() && !lot.dimension().isBlank()
                        && !seen.add(new ShopPosition(lot.world(), lot.dimension(), lot.x(), lot.y(), lot.z()))) {
                    continue;
                }
                var normalized = new PurchasePlan.Lot(lot.world(), lot.dimension(), lot.x(), lot.y(), lot.z(),
                        lot.count() * unit.factor(), lot.packSize() * unit.factor(), lot.packPrice(), lot.sign());
                var offer = new CraftPurchasePlanner.Offer(unit.item(), normalized);
                if (physical.putIfAbsent(offer, new PhysicalOffer(key, lot)) == null) {
                    offers.add(offer);
                }
            }
        }
        return new Calculation(List.copyOf(offers), Map.copyOf(physical), unknown);
    }

    private static final class BuySummary {
        long quantity;
        long price;
        int lots;
        final List<Component> details = new ArrayList<>();
    }

    private static RawPurchaseTable.Data display(Request job, CraftPurchasePlanner.Result result) {
        var buys = new LinkedHashMap<String, BuySummary>();
        var crafts = new ArrayList<RawPurchaseTable.Line>();
        var missing = new ArrayList<RawPurchaseTable.Line>();
        var targets = new LinkedHashSet<BarrelHighlight.ShopTarget>();
        for (var buy : result.purchases()) {
            PhysicalOffer source = job.calculation.physical().get(buy.offer());
            if (source == null) {
                continue;
            }
            var lot = source.lot();
            long count = (long) buy.packs() * lot.packSize();
            var summary = buys.computeIfAbsent(source.item(), unused -> new BuySummary());
            summary.quantity += count;
            summary.price += buy.cost();
            summary.lots++;
            var details = text("buy_detail", count, buy.packs(), lot.packSize(), money(buy.cost()));
            if (!lot.world().isBlank() && !lot.dimension().isBlank() && !lot.sign().isEmpty()) {
                targets.add(new BarrelHighlight.ShopTarget(lot.world(), lot.dimension(),
                        new BlockPos(lot.x(), lot.y(), lot.z()), lot.sign()));
                details.append("  ·  ").append(text("coords", lot.x(), lot.y(), lot.z()));
            }
            if (summary.details.size() < 8) {
                summary.details.add(details);
            }
        }
        var purchases = new ArrayList<RawPurchaseTable.Line>();
        buys.forEach((item, summary) -> {
            var details = new ArrayList<Component>();
            details.add(text("buy_total", summary.quantity, money(summary.price)));
            RawPurchaseModel.Unit unit = job.input.unit(item);
            if (unit.factor() > 1) {
                details.add(text("equivalent", summary.quantity * unit.factor(), name(job.input, unit.item())));
            }
            details.addAll(summary.details);
            if (summary.lots > summary.details.size()) {
                details.add(text("more_lots", summary.lots - summary.details.size()));
            }
            purchases.add(line(job, item, summary.quantity, summary.price, details));
        });
        // Optimizer traverses outputs before ingredients, but the user needs to craft ingredients first.
        for (var craft : result.crafts().reversed()) {
            var recipe = craft.recipe();
            var ingredients = Component.empty();
            for (var ingredient : recipe.ingredients().entrySet()) {
                if (!ingredients.getSiblings().isEmpty()) {
                    ingredients.append(", ");
                }
                ingredients.append(text("ingredient", multiply(craft.runs(), ingredient.getValue()),
                        name(job.input, ingredient.getKey())));
            }
            long count = multiply(craft.runs(), recipe.yield());
            crafts.add(line(job, recipe.output(), count, null, List.of(text("craft_detail", count, ingredients))));
        }
        result.missing().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry ->
                missing.add(line(job, entry.getKey(), entry.getValue(), null,
                        List.of(text("missing_detail", entry.getValue())))));
        return new RawPurchaseTable.Data(result.cost(), purchases, crafts, missing, List.copyOf(targets),
                job.calculation.marketUnknown(), result.limited() || job.limited);
    }

    private static RawPurchaseTable.Line line(Request job, String key, long count, Long price, List<Component> details) {
        int variant = key.indexOf('@');
        String item = variant < 0 ? key : key.substring(0, variant);
        Identifier id = Identifier.tryParse(item);
        var icon = id == null ? ItemStack.EMPTY : BuiltInRegistries.ITEM.getValue(id).getDefaultInstance();
        return new RawPurchaseTable.Line(icon, name(job.input, key), count, price, details);
    }

    private static long multiply(long count, int factor) {
        return count > Long.MAX_VALUE / factor ? Long.MAX_VALUE : count * factor;
    }

    private static Component money(long value) {
        return PriceDisplay.wholeDiamonds(value, PpltradesConfig.get().litematicaCurrency);
    }

    private static Component name(RawPurchaseModel.Input input, String item) {
        return Component.literal(input.names().getOrDefault(item, item));
    }

    private static net.minecraft.network.chat.MutableComponent text(String key, Object... args) {
        return Component.translatable(KEY + key, args);
    }
}
