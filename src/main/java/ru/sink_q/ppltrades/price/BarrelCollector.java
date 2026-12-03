package ru.sink_q.ppltrades.price;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.ContainerScreen;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.Container;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.MapItem;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.saveddata.maps.MapId;
import net.minecraft.world.level.saveddata.maps.MapItemSavedData;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.TradeCategories;

/**
 * Собирает цены из бочек-магазинов: когда игрок открывает бочку, к которой прикреплена табличка,
 * запоминаем предмет, который в ней лежит, и текст табличек. Цену из текста разбирает бэкенд.
 * Пустая бочка с табличкой отправляется как «распродано», чтобы её старая цена перестала учитываться.
 */
public final class BarrelCollector {
    /** Сколько тиков ждать содержимое бочки от сервера. */
    private static final int MAX_WAIT_TICKS = 40;

    /** Валюта сервера: не может быть товаром. */
    private static final Set<Item> CURRENCY = Set.of(Items.DIAMOND, Items.DIAMOND_BLOCK);

    /** Сколько разных товаров бочки отправлять серверу для выбора по табличке. */
    private static final int MAX_CANDIDATES = 10;

    private static Pending pending;
    /** Бочка с товаром, о которой уже отправлен отчёт: ждём закрытия, чтобы заметить выкуп. */
    private static Watched watched;

    private record Pending(ChestMenu menu, BlockPos barrelPos, Level level, int[] ticks) {
    }

    /** @param opened отчёт при открытии без служебных полей: при закрытии отправляем, только если что-то изменилось */
    private record Watched(ChestMenu menu, BlockPos barrelPos, Level level, String opened) {
    }

    private BarrelCollector() {
    }

    /** Вызывается при открытии любого экрана. Бочку определяем по прицелу. */
    public static void onScreenOpened(Minecraft mc, Screen screen) {
        pending = null;
        if (!(screen instanceof ContainerScreen containerScreen)
                || containerScreen.getMenu().getType() != MenuType.GENERIC_9x3
                || mc.level == null) {
            return;
        }
        BlockPos barrel = findTargetBarrel(mc);
        if (barrel != null) {
            pending = new Pending(containerScreen.getMenu(), barrel, mc.level, new int[]{0});
        }
    }

    /** Вызывается каждый клиентский тик. */
    public static void tick(Minecraft mc) {
        tickWatched(mc);
        Pending p = pending;
        if (p == null) {
            return;
        }
        // Меню закрыто (игрок закрыл бочку), сменился мир или сервер так и не прислал содержимое
        if (mc.player == null || mc.player.containerMenu != p.menu() || mc.level != p.level()
                || ++p.ticks()[0] > MAX_WAIT_TICKS) {
            pending = null;
            return;
        }
        // stateId становится ненулевым, когда сервер прислал содержимое контейнера
        if (p.menu().getStateId() == 0) {
            return;
        }
        pending = null;
        JsonObject report = buildReport(p.level(), p.barrelPos(), p.menu().getContainer());
        if (report != null) {
            PriceApi.enqueue(report);
            watched = new Watched(p.menu(), p.barrelPos(), p.level(), stateOf(report));
            if (ru.sink_q.ppltrades.shop.ShopNotifier.signsMention(signLines(report), mc.getUser().getName())) {
                // Своя бочка: сервер начнёт её отслеживать — пора снова проверять покупки.
                ru.sink_q.ppltrades.shop.ShopNotifier.onOwnBarrel();
            }
        }
    }

    private static List<List<String>> signLines(JsonObject report) {
        List<List<String>> result = new java.util.ArrayList<>();
        com.google.gson.JsonElement signs = report.get("signs");
        if (signs == null || !signs.isJsonArray()) {
            return result;
        }
        for (com.google.gson.JsonElement sign : signs.getAsJsonArray()) {
            if (!sign.isJsonArray()) {
                continue;
            }
            List<String> lines = new java.util.ArrayList<>();
            for (com.google.gson.JsonElement line : sign.getAsJsonArray()) {
                if (line.isJsonPrimitive()) {
                    lines.add(line.getAsString());
                }
            }
            result.add(lines);
        }
        return result;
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

    public static BlockPos targetBarrel(Level level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof WallSignBlock) {
            pos = pos.relative(state.getValue(WallSignBlock.FACING).getOpposite());
            state = level.getBlockState(pos);
        }
        return state.getBlock() instanceof BarrelBlock ? pos : null;
    }

    /** Содержимое отчёта без времени наблюдения и превью карты: для сравнения открытия и закрытия. */
    private static String stateOf(JsonObject report) {
        JsonObject copy = report.deepCopy();
        copy.remove("observedAtMs");
        copy.remove("observationId");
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

    /** Раскладка ячеек для превью бочки у продавца: только ванильные предметы. */
    private static JsonArray slots(Container container) {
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
                if (CURRENCY.contains(stack.getItem())) {
                    continue;
                }
                String key = ItemVariants.priceKey(stack);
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
        JsonArray signs = collectSigns(level, barrel);
        if (signs.isEmpty()) {
            return null;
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
        report.addProperty("observedAtMs", System.currentTimeMillis());
        report.addProperty("observationId", java.util.UUID.randomUUID().toString());
        report.addProperty("payment", payment(container));
        report.add("slots", slots(container));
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
        String variant = ItemVariants.variant(sample);
        if (variant != null) {
            report.addProperty("variant", variant);
        }
        report.addProperty("count", counts.get(key));
        report.addProperty("maxStack", sample.getMaxStackSize());
        // Содержимое шалкеров может дать больше разных предметов, чем ячеек в бочке: сервер принимает до 54
        report.addProperty("distinctItems", Math.min(counts.size(), 54));
        PpltradesConfig config = PpltradesConfig.get();
        if (config.collectPrices && config.uploadMapPreviews && sample.is(Items.FILLED_MAP)) {
            String mapPreview = mapPreview(level, container);
            if (mapPreview != null) {
                report.addProperty("mapPreview", mapPreview);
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
                    String v = ItemVariants.variant(s);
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

    /** Тексты настенных табличек, прикреплённых к бочке. */
    private static JsonArray collectSigns(Level level, BlockPos barrel) {
        JsonArray signs = new JsonArray();
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos signPos = barrel.relative(dir);
            BlockState state = level.getBlockState(signPos);
            if (!(state.getBlock() instanceof WallSignBlock) || state.getValue(WallSignBlock.FACING) != dir) {
                continue;
            }
            BlockEntity be = level.getBlockEntity(signPos);
            if (!(be instanceof SignBlockEntity sign)) {
                continue;
            }
            JsonArray lines = readLines(sign.getText(SignTextSlot.FRONT));
            if (lines == null) {
                lines = readLines(sign.getText(SignTextSlot.BACK));
            }
            if (lines != null) {
                signs.add(lines);
            }
        }
        return signs;
    }

    /** Строки таблички или null, если она пустая. */
    private static JsonArray readLines(SignText text) {
        List<Component> messages = text.getMessages(false);
        JsonArray lines = new JsonArray();
        boolean empty = true;
        for (Component message : messages) {
            String line = message.getString();
            if (line.length() > 90) {
                line = line.substring(0, 90);
            }
            if (!line.isBlank()) {
                empty = false;
            }
            lines.add(line);
        }
        return empty ? null : lines;
    }
}
