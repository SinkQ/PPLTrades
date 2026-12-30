package ru.sink_q.ppltrades.price;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.maps.MapId;
import ru.sink_q.ppltrades.sign.BarrelMemory;
import ru.sink_q.ppltrades.sign.BarrelSigns;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.Ppltrades;
import ru.sink_q.ppltrades.TradeCategories;

/**
 * Собирает цены из бочек-магазинов: когда игрок открывает бочку, к которой прикреплена табличка,
 * запоминаем предмет, который в ней лежит, и текст табличек. Цену из текста разбирает бэкенд.
 * Пустая бочка с табличкой отправляется как «распродано», чтобы её старая цена перестала учитываться.
 */
public final class BarrelCollector {
    /** Валюта сервера: не может быть товаром. */
    private static boolean currency(ItemStack stack) {
        return stack.is(Items.DIAMOND) || stack.is(Items.DIAMOND_BLOCK);
    }

    /** Сколько разных товаров бочки отправлять серверу для выбора по табличке. */
    private static final int MAX_CANDIDATES = 10;

    private static Pending pending;
    /** Бочка с товаром, о которой уже отправлен отчёт: ждём закрытия, чтобы заметить выкуп. */
    private static Watched watched;
    private static PendingMapPreview pendingMapPreview;

    record Pending(ChestMenu menu, BlockPos barrelPos, Level level) {
        boolean stillOpen(AbstractContainerMenu current, Level currentLevel) {
            return menu == current && level == currentLevel;
        }

        boolean matches(AbstractContainerMenu current, Level currentLevel, int menuId) {
            return stillOpen(current, currentLevel) && menu.containerId == menuId;
        }
    }

    record MapSetScan(ItemVariants.MapSet mapSet, boolean hasMapContainer) {
    }

    /** @param opened отчёт при открытии без служебных полей: при закрытии отправляем, только если что-то изменилось */
    private record Watched(ChestMenu menu, BlockPos barrelPos, Level level, String opened, String openId) {
    }

    private record PendingMapPreview(ChestMenu menu, BlockPos barrelPos, Level level, ItemVariants.MapSet mapSet,
                                     List<ItemStack> contents, List<List<String>> signs, JsonObject report,
                                     CollectionGate.Ticket ticket) {
    }

    private record MapPreviewResult(String preview, boolean waiting) {
    }

    private BarrelCollector() {
    }

    public static void reset() {
        pending = null;
        watched = null;
        pendingMapPreview = null;
    }

    /** Вызывается при открытии любого экрана. Бочку определяем по прицелу. */
    public static void onScreenOpened(Minecraft mc, Screen screen) {
        if (!(screen instanceof ContainerScreen containerScreen)
                || containerScreen.getMenu().getType() != MenuType.GENERIC_9x3
                || mc.level == null) {
            // ReplayMod may initialize an auxiliary screen before the full contents packet.
            // The player's live menu, not screen initialization, determines whether it closed.
            var current = mc.player == null ? null : mc.player.containerMenu;
            if (pending != null && !pending.stillOpen(current, mc.level)) pending = null;
            if (pendingMapPreview != null && (pendingMapPreview.menu() != current || pendingMapPreview.level() != mc.level)) {
                pendingMapPreview = null;
            }
            return;
        }
        ChestMenu menu = containerScreen.getMenu();
        if (pendingMapPreview != null && pendingMapPreview.menu() != menu) {
            pendingMapPreview = null;
        }
        if ((pending != null && pending.menu() == menu && pending.level() == mc.level)
                || (watched != null && watched.menu() == menu && watched.level() == mc.level)) return;
        BlockPos barrel = BarrelMemory.openedBarrel(mc.level, menu);
        if (barrel == null) barrel = findTargetBarrel(mc);
        pending = barrel == null ? null : new Pending(menu, barrel, mc.level);
    }

    /** Вызывается каждый клиентский тик. */
    public static void tick(Minecraft mc) {
        retryMapPreviews(mc);
        tickWatched(mc);
        if (pending != null && (mc.player == null || !pending.stillOpen(mc.player.containerMenu, mc.level))) {
            pending = null;
        }
    }

    /** After vanilla applied the full packet; state ID zero is a valid synchronized menu. */
    public static void onContentsReceived(Minecraft mc, int menuId) {
        Pending p = pending;
        if (p == null || mc.player == null || !p.matches(mc.player.containerMenu, mc.level, menuId)) return;
        pending = null;
        pendingMapPreview = null;
        if (!Ppltrades.isCollectingActive()) return;
        // Capture now, before a quick close can discard this menu on the next client tick.
        tickWatched(mc);
        JsonObject report = buildReport(p.level(), p.barrelPos(), p.menu().getContainer());
        if (report != null) {
            var admitted = PriceApi.enqueueWithStatus(report);
            watched = new Watched(p.menu(), p.barrelPos(), p.level(), stateOf(report), report.get("observationId").getAsString());
            scheduleMapPreviewRetry(mc, p, report, admitted);
            if (ru.sink_q.ppltrades.shop.ShopNotifier.signsMention(BarrelSigns.read(p.level(), p.barrelPos()), mc.getUser().getName())) {
                // Своя бочка: сервер начнёт её отслеживать — пора снова проверять покупки.
                ru.sink_q.ppltrades.shop.ShopNotifier.onOwnBarrel();
            }
        }
    }

    /**
     * Отчёт отправляется при открытии, поэтому выкуп всего товара за один заход иначе не виден до
     * следующего открытия бочки (issue #1). При закрытии смотрим последнее содержимое меню и, если оно
     * изменилось, отправляем его с {@code phase=close}: пустая бочка — «распродано» для статистики, а
     * любое изменение — покупка (или пополнение владельцем) для панели «Мои бочки» продавца. Сервер
     * записывает отчёты по порядку, поэтому даже в одной пачке с отчётом об открытии последним считается этот.
     */
    private static void tickWatched(Minecraft mc) {
        Watched w = watched;
        if (w == null || (mc.player != null && mc.player.containerMenu == w.menu() && mc.level == w.level())) {
            return;
        }
        watched = null;
        if (mc.player == null || mc.level != w.level() || !ru.sink_q.ppltrades.PpltradesConfig.get().reportSoldOutOnClose) {
            return; // вышли из мира: содержимое бочки неизвестно
        }
        JsonObject report = buildReport(w.level(), w.barrelPos(), w.menu().getContainer());
        if (report != null && !stateOf(report).equals(w.opened())) {
            report.addProperty("phase", "close");
            report.addProperty("openObservationId", w.openId());
            PriceApi.enqueue(report);
        }
    }

    /** Бочка под прицелом. Если прицел на табличке, висящей на бочке, берём бочку за ней. */
    public static BlockPos findTargetBarrel(Minecraft mc) {
        HitResult hit = mc.hitResult;
        if (!(hit instanceof BlockHitResult blockHit) || hit.getType() != HitResult.Type.BLOCK) {
            return null;
        }
        return targetBarrel(mc.level, blockHit.getBlockPos());
    }

    /** Target barrel when aiming at either the barrel itself or a sign attached to it. */
    public static BlockPos targetBarrel(Level level, BlockPos pos) {
        if (level == null) {
            return null;
        }
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof BarrelBlock) {
            return pos;
        }
        return BarrelSigns.barrelBehind(level, pos, state);
    }

    /** Содержимое отчёта без времени наблюдения и превью карты: для сравнения открытия и закрытия. */
    private static String stateOf(JsonObject report) {
        JsonObject copy = report.deepCopy();
        copy.remove("observedAtMs");
        copy.remove("observationId");
        copy.remove("captureClock");
        copy.remove("captureMs");
        copy.remove("mapPreview");
        copy.remove("phase");
        return copy.toString();
    }

    /** Алмазы в бочке (блок = 9): оплата покупателей, по её росту считается выручка продавца. */
    private static int payment(Container container) {
        int diamonds = 0;
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            if (stack.is(Items.DIAMOND)) {
                diamonds += stack.getCount();
            } else if (stack.is(Items.DIAMOND_BLOCK)) {
                diamonds += stack.getCount() * 9;
            }
        }
        return diamonds;
    }

    /**
     * Раскладка ячеек для превью бочки у продавца: только ванильные предметы. У шалкера с известным
     * содержимым — {@code contents: [{item, variant?, count}]} (пустой массив — пустой шалкер) и
     * {@code contentsMore}, если не всё поместилось. Нет поля — содержимое неизвестно (старые моды).
     * Старые серверы лишние поля ячейки игнорируют.
     */
    static JsonArray slots(Container container) {
        JsonArray slots = new JsonArray();
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            String path = stack.isEmpty() ? null : TradeCategories.itemPath(stack);
            if (path == null) {
                continue;
            }
            JsonObject slot = new JsonObject();
            slot.addProperty("slot", i);
            slot.addProperty("item", path);
            slot.addProperty("count", stack.getCount());
            ItemVariants.ShulkerSummary summary = ItemVariants.shulkerSummary(stack);
            if (summary != null) {
                JsonArray contents = new JsonArray();
                for (ItemVariants.ShulkerItem inside : summary.items()) {
                    JsonObject entry = new JsonObject();
                    entry.addProperty("item", inside.item());
                    if (inside.variant() != null) {
                        entry.addProperty("variant", inside.variant());
                    }
                    entry.addProperty("count", inside.count());
                    contents.add(entry);
                }
                slot.add("contents", contents);
                if (summary.more() > 0) {
                    slot.addProperty("contentsMore", summary.more());
                }
            }
            slots.add(slot);
        }
        return slots;
    }

    private static JsonObject buildReport(Level level, BlockPos barrel, Container container) {
        // Преобладающий товар в бочке: считаем по ключу "предмет@вариант", чтобы книги с разными чарами
        // и разные зелья не смешивались. Алмазы и алмазные блоки — оплата покупателей, а не товар.
        Map<String, Integer> counts = new LinkedHashMap<>();
        Map<String, ItemStack> samples = new LinkedHashMap<>();
        Map<String, List<Integer>> slotCounts = new LinkedHashMap<>();
        // Товар, разложенный по шалкерам: считаем содержимое, а не сами коробки («1 шб» = 27 стаков товара)
        Set<String> inShulker = new java.util.HashSet<>();
        boolean hasOther = false;
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack slotStack = container.getItem(i);
            if (slotStack.isEmpty()) {
                continue;
            }
            List<ItemStack> sellable = ItemVariants.sellableStacks(slotStack);
            boolean fromShulker = sellable.size() != 1 || sellable.get(0) != slotStack;
            for (ItemStack stack : sellable) {
                if (currency(stack)) {
                    continue;
                }
                String key = ItemVariants.reportKey(stack);
                if (key == null) {
                    hasOther = true;
                    continue; // предметы модов
                }
                counts.merge(key, stack.getCount(), Integer::sum);
                samples.putIfAbsent(key, stack);
                slotCounts.computeIfAbsent(key, k -> new java.util.ArrayList<>()).add(stack.getCount());
                if (fromShulker) {
                    inShulker.add(key);
                }
            }
        }
        List<List<String>> signLines = BarrelSigns.read(level, barrel);
        if (signLines.isEmpty()) {
            return null;
        }
        JsonArray signs = new JsonArray();
        for (List<String> lines : signLines) {
            JsonArray array = new JsonArray();
            lines.forEach(array::add);
            signs.add(array);
        }

        JsonObject report = new JsonObject();
        report.addProperty("dimension", level.dimension().identifier().toString());
        String world = ru.sink_q.ppltrades.PepeLand.worldId();
        if (world != null) {
            report.addProperty("world", world);
        }
        report.addProperty("x", barrel.getX());
        report.addProperty("y", barrel.getY());
        report.addProperty("z", barrel.getZ());
        report.add("signs", signs);
        ObservationId.stamp(report, System.currentTimeMillis());
        report.addProperty("payment", payment(container));
        report.add("slots", slots(container));
        MapSetScan mapSetScan = mapSet(container);
        ItemVariants.MapSet mapSet = mapSetScan.mapSet();
        if (mapSet != null) {
            addMapSet(report, mapSet);
        }
        if (counts.isEmpty()) {
            if (hasOther) {
                return null; // только предметы модов: сервер о них не знает, но бочка не пустая
            }
            // Пусто или одна оплата алмазами: товар раскупили, сервер уберёт старую цену этой бочки
            report.addProperty("empty", true);
            return report;
        }

        String key = counts.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow().getKey();
        ItemStack sample = samples.get(key);
        report.addProperty("item", TradeCategories.marketItemPath(sample));
        String variant = ItemVariants.reportVariant(sample);
        if (variant != null) {
            report.addProperty("variant", variant);
        }
        report.addProperty("count", counts.get(key));
        report.addProperty("maxStack", sample.getMaxStackSize());
        // Содержимое шалкеров может дать больше разных предметов, чем ячеек в бочке: сервер принимает до 54
        report.addProperty("distinctItems", Math.min(counts.size(), 54));
        PpltradesConfig config = PpltradesConfig.get();
        if (config.collectPrices && config.uploadMapPreviews) {
            if (mapSet != null) {
                MapPreviewResult preview = mapSetPreview(mapSet, level);
                if (preview.preview() != null) {
                    report.addProperty("mapPreview", preview.preview());
                }
            } else if (!mapSetScan.hasMapContainer() && sample.is(Items.FILLED_MAP)) {
                // Preserve the established preview behavior for ordinary loose maps.
                String mapPreview = mapPreview(level, container);
                if (mapPreview != null) {
                    report.addProperty("mapPreview", mapPreview);
                }
            }
        }

        // Все товары бочки: сервер выберет тот, о котором написано на табличке. Наполнитель бывает
        // многочисленнее товара (бочка зарядов ветра, а продаётся книга "Порыв ветра").
        JsonArray candidates = new JsonArray();
        counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(MAX_CANDIDATES)
                .forEach(e -> {
                    ItemStack s = samples.get(e.getKey());
                    JsonObject c = new JsonObject();
                    c.addProperty("item", TradeCategories.marketItemPath(s));
                    String v = ItemVariants.reportVariant(s);
                    if (v != null) {
                        c.addProperty("variant", v);
                    }
                    c.addProperty("count", e.getValue());
                    c.addProperty("maxStack", s.getMaxStackSize());
                    Integer slot = uniformSlotSize(slotCounts.get(e.getKey()));
                    if (slot != null) {
                        c.addProperty("slotSize", slot);
                    }
                    if (inShulker.contains(e.getKey())) {
                        c.addProperty("inShulker", true); // старые серверы лишние поля игнорируют
                    }
                    candidates.add(c);
                });
        report.add("candidates", candidates);
        return report;
    }

    private static void scheduleMapPreviewRetry(Minecraft mc, Pending capture, JsonObject report,
                                                ReportOutbox.Admission admission) {
        pendingMapPreview = null;
        PpltradesConfig config = PpltradesConfig.get();
        if (admission != ReportOutbox.Admission.STORED || !report.has("mapSet") || report.has("mapPreview")
                || !config.collectPrices || !config.uploadMapPreviews
                || !(mc.gui.screen() instanceof ContainerScreen screen) || screen.getMenu() != capture.menu()) {
            return;
        }
        MapSetScan scan = mapSet(capture.menu().getContainer());
        if (scan.mapSet() == null) {
            return;
        }
        MapPreviewResult result = mapSetPreview(scan.mapSet(), capture.level());
        CollectionGate.Ticket ticket = PriceApi.collectionTicket();
        if (!result.waiting() || ticket == null) {
            return;
        }
        pendingMapPreview = new PendingMapPreview(capture.menu(), capture.barrelPos(), capture.level(), scan.mapSet(),
                snapshot(capture.menu().getContainer()), BarrelSigns.read(capture.level(), capture.barrelPos()),
                report.deepCopy(), ticket);
    }

    private static void retryMapPreviews(Minecraft mc) {
        PendingMapPreview retry = pendingMapPreview;
        if (retry == null) {
            return;
        }
        PpltradesConfig config = PpltradesConfig.get();
        Watched current = watched;
        if (!config.collectPrices || !config.uploadMapPreviews || !Ppltrades.isCollectingActive()
                || !PriceApi.collectionStillAllowed(retry.ticket()) || mc.level != retry.level() || mc.player == null
                || mc.player.containerMenu != retry.menu()
                || !(mc.gui.screen() instanceof ContainerScreen screen) || screen.getMenu() != retry.menu()
                || current == null || current.menu() != retry.menu() || current.level() != retry.level()
                || !current.barrelPos().equals(retry.barrelPos())
                || !current.openId().equals(retry.report().get("observationId").getAsString())) {
            pendingMapPreview = null;
            return;
        }

        MapPreviewResult result = mapSetPreview(retry.mapSet(), retry.level());
        if (result.waiting()) {
            return;
        }
        pendingMapPreview = null;
        if (result.preview() == null) {
            return;
        }

        Container container = retry.menu().getContainer();
        MapSetScan scan = mapSet(container);
        if (scan.mapSet() == null || !ItemVariants.sameMapSet(retry.mapSet(), scan.mapSet())
                || !sameContents(retry.contents(), container)
                || !BarrelSigns.read(retry.level(), retry.barrelPos()).equals(retry.signs())) {
            return;
        }
        PriceApi.enqueueWithStatus(withMapPreviewRetry(retry.report(), result.preview(), System.currentTimeMillis()));
    }

    private static List<ItemStack> snapshot(Container container) {
        List<ItemStack> result = new ArrayList<>(container.getContainerSize());
        for (int i = 0; i < container.getContainerSize(); i++) {
            result.add(container.getItem(i).copy());
        }
        return List.copyOf(result);
    }

    private static boolean sameContents(List<ItemStack> snapshot, Container container) {
        if (snapshot.size() != container.getContainerSize()) {
            return false;
        }
        for (int i = 0; i < snapshot.size(); i++) {
            ItemStack before = snapshot.get(i);
            ItemStack now = container.getItem(i);
            if (before.getCount() != now.getCount() || !ItemStack.isSameItemSameComponents(before, now)) {
                return false;
            }
        }
        return true;
    }

    /** One identical map container is sufficient; foreign stock or a different set makes selection ambiguous. */
    static MapSetScan mapSet(Container container) {
        ItemVariants.MapSet first = null;
        boolean hasMapContainer = false;
        boolean foreign = false;
        boolean otherStock = false;
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            if (stack.isEmpty() || currency(stack)) {
                continue;
            }
            if (!ItemVariants.isMapContainer(stack)) {
                otherStock = true;
                continue;
            }
            hasMapContainer = true;
            ItemVariants.MapSet candidate = ItemVariants.mapSet(stack);
            if (candidate == null || !ItemVariants.containsOnlyMapsOr(stack, BarrelCollector::currency)) {
                foreign = true;
                continue;
            }
            if (first == null) {
                first = candidate;
            } else if (!ItemVariants.sameMapSet(first, candidate)) {
                foreign = true;
            }
        }
        return new MapSetScan(hasMapContainer && !foreign && !otherStock ? first : null, hasMapContainer);
    }

    static void addMapSet(JsonObject report, ItemVariants.MapSet mapSet) {
        JsonObject value = new JsonObject();
        value.addProperty("kind", mapSet.kind());
        value.addProperty("count", mapSet.count());
        report.add("mapSet", value);
    }

    /** A retry needs a fresh ID: an already acknowledged ID would be deduplicated without the new image. */
    static JsonObject withMapPreviewRetry(JsonObject capturedReport, String preview, long capturedAtMs) {
        JsonObject retry = capturedReport.deepCopy();
        retry.remove("mapPreview");
        retry.addProperty("mapPreview", preview);
        ObservationId.stamp(retry, capturedAtMs);
        return retry;
    }

    private static MapPreviewResult mapSetPreview(ItemVariants.MapSet mapSet, Level level) {
        ItemVariants.MapChoice choice = ItemVariants.firstLockedMap(mapSet.maps(), stack -> {
            MapId id = stack.get(DataComponents.MAP_ID);
            if (id == null) {
                return ItemVariants.MapState.NOT_LOADED;
            }
            MapItemSavedData data = MapItem.getSavedData(id, level);
            if (data == null) {
                return ItemVariants.MapState.NOT_LOADED;
            }
            return data.locked ? ItemVariants.MapState.LOCKED : ItemVariants.MapState.UNLOCKED;
        });
        if (choice.waiting()) {
            return new MapPreviewResult(null, true);
        }
        if (choice.index() < 0) {
            return new MapPreviewResult(null, false);
        }
        ItemStack firstLocked = mapSet.maps().get(choice.index());
        MapId id = firstLocked.get(DataComponents.MAP_ID);
        MapItemSavedData data = id == null ? null : MapItem.getSavedData(id, level);
        if (data == null) {
            // A map can become unavailable between selecting it and encoding it; retry in order.
            return new MapPreviewResult(null, true);
        }
        return new MapPreviewResult(MapPreview.encodeLockedColors(data.colors, data.locked), false);
    }

    /**
     * Uses only map data already present on the client. Unlocked maps are omitted because their
     * colors can reveal terrain that is still changing; no map packet is requested here.
     */
    private static String mapPreview(Level level, Container container) {
        MapId sharedId = null;
        boolean foundMap = false;
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            if (!stack.is(Items.FILLED_MAP)) {
                continue;
            }
            MapId mapId = stack.get(DataComponents.MAP_ID);
            if (mapId == null || (foundMap && !sharedId.equals(mapId))) {
                return null;
            }
            sharedId = mapId;
            foundMap = true;
        }
        if (!foundMap) {
            return null;
        }
        MapItemSavedData data = MapItem.getSavedData(sharedId, level);
        return data == null ? null : MapPreview.encodeLockedColors(data.colors, data.locked);
    }

    /**
     * Сколько предметов продавец кладёт в одну ячейку, если ячейки заполнены одинаково
     * (например, везде по 8 блоков): тогда «слот» на табличке значит именно это количество.
     * Берём самое частое количество, если им заполнено не меньше 2/3 ячеек и оно наибольшее
     * (неполные остатки после покупок не мешают). Иначе null — «слот» будет считаться полным стаком.
     */
    static Integer uniformSlotSize(List<Integer> counts) {
        if (counts == null || counts.size() < 2) {
            return null;
        }
        Map<Integer, Integer> freq = new java.util.HashMap<>();
        counts.forEach(c -> freq.merge(c, 1, Integer::sum));
        Map.Entry<Integer, Integer> mode = freq.entrySet().stream().max(Map.Entry.comparingByValue()).orElseThrow();
        int max = counts.stream().max(Integer::compare).orElseThrow();
        return mode.getKey() == max && mode.getValue() * 3 >= counts.size() * 2 ? mode.getKey() : null;
    }
}
