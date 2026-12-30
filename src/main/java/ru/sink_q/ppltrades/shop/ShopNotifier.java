package ru.sink_q.ppltrades.shop;

import com.google.gson.JsonObject;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.price.PriceApi;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;

/**
 * Уведомления продавцу. Сервер хранит покупки и «товар закончился», пока мод их не подтвердит, поэтому:
 * <ul>
 *     <li>первый опрос после входа на сервер показывает в чате всё, что случилось, пока игрока не было;</li>
 *     <li>дальше новые события приходят всплывающим уведомлением и строкой в чате. Как часто спрашивать
 *     сервер, решает {@link ShopPollPolicy}: без бочек периодический опрос выключен.</li>
 * </ul>
 */
public final class ShopNotifier {
    /** Сколько пропущенных событий показать в чате при входе; остальные — в «Мои бочки». */
    private static final int MAX_MISSED_LINES = 8;
    private static final SystemToast.SystemToastId SALE_TOAST = new SystemToast.SystemToastId(6000L);
    private static final SystemToast.SystemToastId UNDERPAYMENT_TOAST = new SystemToast.SystemToastId(10000L);
    private static final SystemToast.SystemToastId SOLD_OUT_TOAST = new SystemToast.SystemToastId(10000L);
    private static final SystemToast.SystemToastId LOW_STOCK_TOAST = new SystemToast.SystemToastId(8000L);
    private static final SystemToast.SystemToastId UNDERCUT_TOAST = new SystemToast.SystemToastId(10000L);

    private static final ShopPollPolicy POLICY = new ShopPollPolicy(now());
    private static boolean firstPoll = true;
    private static boolean polling;
    /** Меняется при входе и выходе: ответ из старого подключения не должен отображаться или подтверждаться. */
    private static int session;

    private ShopNotifier() {
    }

    private static long now() {
        return System.nanoTime() / 1_000_000L;
    }

    public static void onJoin() {
        session++;
        firstPoll = true;
        polling = false;
        POLICY.reset(now());
    }

    public static void onDisconnect() {
        session++;
        polling = false;
        POLICY.reset(now());
    }

    /** Ответ на отчёты из бочек ({@code POST /v1/reports}) принёс состояние бочек игрока. Игровой поток. */
    public static void onReportState(int tracked, int unread) {
        if (Minecraft.getInstance().player != null) {
            POLICY.onReportState(now(), tracked, unread);
        }
    }

    /** Игрок открыл бочку со своим ником на табличке. Игровой поток. */
    public static void onOwnBarrel() {
        POLICY.onOwnBarrel(now());
    }

    /** «Мои бочки» загрузили список. Игровой поток. */
    public static void onShopLoaded(int barrels, int unread) {
        POLICY.onShopLoaded(now(), barrels, unread);
    }

    /** Каждый тик, пока игрок на PepeLand и адрес сервиса задан. */
    public static void tick(Minecraft mc) {
        Object connection = mc.getConnection();
        if (!PpltradesConfig.get().shopNotifications || mc.player == null || connection == null
                || polling || !POLICY.due(now())) {
            return;
        }
        POLICY.onCheckStarted(now());
        polling = true;
        int current = session;
        UUID account = mc.getUser().getProfileId();
        PriceApi.shopRequest("/v1/shop/events?unread=true&limit=100", null, (status, json) -> {
            if (current != session) {
                return;
            }
            polling = false;
            if (!isCurrent(mc, current, connection, account)) {
                return;
            }
            if (status != 200 || json == null) {
                // 401: офлайн-аккаунт или Mojang недоступен; 404: старый сервер без панели продавца.
                POLICY.onCheckFailed(now());
                return;
            }
            List<ShopData.Event> events = ShopData.events(json).stream()
                    .sorted(Comparator.comparingLong(ShopData.Event::id)).toList();
            // Старые серверы этих полей не присылают: тогда умеренный адаптивный опрос.
            Integer tracked = ShopData.optionalCount(json, "tracked");
            Integer unread = ShopData.optionalCount(json, "unread");
            boolean missed = firstPoll;
            if (events.isEmpty()) {
                firstPoll = false;
                POLICY.onCheckResult(now(), 0, 0, tracked, unread);
                return;
            }
            if (PpltradesConfig.get().shopUndercutAlerts && !PpltradesConfig.get().shopMapCompetition
                    && events.stream().anyMatch(ShopData.Event::needsContents)) {
                polling = true;
                PriceApi.shopRequest("/v1/shop", null, (code, shop) -> {
                    if (current != session) return;
                    polling = false;
                    if (!isCurrent(mc, current, connection, account)) return;
                    finishPoll(mc, events, missed, tracked, unread,
                            code == 200 && shop != null ? ShopData.overview(shop) : null);
                });
            } else {
                finishPoll(mc, events, missed, tracked, unread, null);
            }
        });
    }

    private static void finishPoll(Minecraft mc, List<ShopData.Event> events, boolean missed,
                                   Integer tracked, Integer unread, ShopData.Overview shop) {
        boolean alerts = PpltradesConfig.get().shopUndercutAlerts;
        Long upTo = missed ? showMissed(mc, events, alerts, shop) : showLiveEvents(mc, events, alerts, shop);
        showLowStock(mc, lowStock(events, PpltradesConfig.get().shopLowStock));
        firstPoll = false;
        POLICY.onCheckResult(now(), events.size(), ackedCount(events, upTo), tracked, unread);
        if (upTo != null) {
            JsonObject ack = new JsonObject();
            ack.addProperty("upTo", upTo);
            PriceApi.shopRequest("/v1/shop/events/ack", ack, (s, j) -> {});
        }
    }

    private static boolean isCurrent(Minecraft mc, int current, Object connection, UUID account) {
        return current == session && PpltradesConfig.get().shopNotifications && mc.player != null
                && mc.getConnection() == connection && account.equals(mc.getUser().getProfileId());
    }

    // Events arrive oldest first. Report a downward crossing once, using the last count
    // in the batch; a complete buyout supersedes a low-stock warning.
    static List<ShopData.Event> lowStock(List<ShopData.Event> events, int threshold) {
        if (threshold <= 0) return List.of();
        record Place(String world, String dimension, int x, int y, int z) {}
        var alerts = new LinkedHashMap<Place, ShopData.Event>();
        for (var event : events) {
            if (!event.isSale() && !event.isSoldOut()) continue;
            var place = new Place(event.world(), event.dimension(), event.x(), event.y(), event.z());
            var previous = alerts.remove(place);
            Integer left = event.remaining();
            if (event.isSoldOut() || left == null || left <= 0 || left > threshold || event.quantity() <= 0) continue;
            if (event.quantity() > threshold - left || (previous != null && previous.item().equals(event.item())
                    && previous.variant().equals(event.variant()) && previous.remaining() == left + event.quantity())) {
                alerts.put(place, event);
            }
        }
        return List.copyOf(alerts.values());
    }

    private static void showLowStock(Minecraft mc, List<ShopData.Event> alerts) {
        if (alerts.isEmpty() || mc.player == null) return;
        if (alerts.size() > 1) {
            SystemToast.add(mc.gui.toastManager(), LOW_STOCK_TOAST,
                    Component.translatable("ppltrades.shop.toast.low_stock_many", alerts.size()),
                    Component.translatable("ppltrades.shop.toast.open", ShopScreen.keyName()));
        }
        for (var event : alerts.stream().limit(MAX_MISSED_LINES).toList()) {
            var title = Component.translatable("ppltrades.shop.toast.low_stock",
                    ShopText.itemName(event.item(), event.variant()), event.remaining());
            var coords = ShopText.coords(event.x(), event.y(), event.z());
            if (alerts.size() == 1) SystemToast.add(mc.gui.toastManager(), LOW_STOCK_TOAST, title, coords);
            mc.player.sendSystemMessage(prefix().append(title.withStyle(ChatFormatting.GOLD)).append(" ").append(coords));
        }
    }

    private static boolean showLive(Minecraft mc, ShopData.Event e, boolean undercutAlerts) {
        if (mc.player == null) {
            return false;
        }
        MutableComponent item = ShopText.itemName(e.item(), e.variant());
        if (e.isUndercut()) {
            if (!undercutAlerts) {
                return true;
            }
            SystemToast.add(mc.gui.toastManager(), UNDERCUT_TOAST,
                    Component.translatable("ppltrades.shop.toast.undercut", item),
                    Component.translatable("ppltrades.shop.toast.undercut.detail", ShopText.price(e.price()),
                            ShopText.price(e.myPrice())));
        } else if (e.isSoldOut()) {
            if (!PpltradesConfig.get().shopSoldOutAlerts) return true;
            SystemToast.add(mc.gui.toastManager(), SOLD_OUT_TOAST,
                    Component.translatable("ppltrades.shop.toast.sold_out", item),
                    Component.translatable("ppltrades.shop.toast.restock", ShopText.coords(e.x(), e.y(), e.z())));
        } else if (e.underpayment() != null) {
            showUnderpayment(mc, e);
        } else if (e.isSale()) {
            Component detail = e.revenue() != null
                    ? Component.translatable("ppltrades.shop.toast.earned", ShopText.money(e.revenue(), e.estimated()))
                    : ShopText.coords(e.x(), e.y(), e.z());
            SystemToast.add(mc.gui.toastManager(), SALE_TOAST,
                    Component.translatable("ppltrades.shop.toast.sale", e.quantity(), item), detail);
        } else {
            return false;
        }
        mc.player.sendSystemMessage(prefix().append(ShopText.event(e, true)));
        return true;
    }

    private static void showUnderpayment(Minecraft mc, ShopData.Event event) {
        SystemToast.add(mc.gui.toastManager(), UNDERPAYMENT_TOAST,
                ShopText.underpaymentTitle(event), ShopText.underpaymentDetail(event.underpayment()));
    }

    private static Long showLiveEvents(Minecraft mc, List<ShopData.Event> events, boolean undercutAlerts,
                                       ShopData.Overview shop) {
        Long upTo = null;
        boolean prefixDisplayed = true;
        for (ShopData.Event event : events) {
            boolean displayed = showLive(mc, event, undercutAlerts
                    && event.visibleForCompetition(PpltradesConfig.get().shopMapCompetition, shop));
            if (!displayed) {
                prefixDisplayed = false;
            } else if (prefixDisplayed) {
                upTo = event.id();
            }
        }
        return upTo;
    }

    private static Long showMissed(Minecraft mc, List<ShopData.Event> events, boolean undercutAlerts,
                                   ShopData.Overview shop) {
        if (mc.player == null) {
            return null;
        }
        List<ShopData.Event> visible = events.stream().filter(ShopNotifier::isKnownEvent)
                .filter(e -> e.visibleForCompetition(PpltradesConfig.get().shopMapCompetition, shop))
                .filter(e -> PpltradesConfig.get().shopSoldOutAlerts || !e.isSoldOut())
                .filter(e -> undercutAlerts || !e.isUndercut()).toList();
        if (!visible.isEmpty()) {
            int sales = 0;
            int quantity = 0;
            double revenue = 0;
            boolean estimated = false;
            for (ShopData.Event e : visible) {
                if (e.isSale()) {
                    sales++;
                    quantity += e.quantity();
                    if (e.revenue() != null) {
                        revenue += e.revenue();
                        estimated |= e.estimated();
                    }
                }
            }
            mc.player.sendSystemMessage(prefix().append(Component.translatable("ppltrades.shop.missed.header",
                    sales, quantity, ShopText.money(revenue, estimated).withStyle(ChatFormatting.AQUA))
                    .withStyle(ChatFormatting.GOLD)));
            int from = Math.max(0, visible.size() - MAX_MISSED_LINES);
            int omitted = from;
            // Reserve a chat line for the latest possible shortfall if it falls outside the cap.
            for (int i = visible.size() - 1; i >= 0; i--) {
                ShopData.Event event = visible.get(i);
                if (event.underpayment() != null) {
                    if (i < from) {
                        mc.player.sendSystemMessage(Component.literal("  ").append(ShopText.event(event, true)));
                        from++;
                    }
                    showUnderpayment(mc, event);
                    break;
                }
            }
            for (ShopData.Event e : visible.subList(from, visible.size())) {
                mc.player.sendSystemMessage(Component.literal("  ").append(ShopText.event(e, true)));
            }
            if (omitted > 0) {
                mc.player.sendSystemMessage(Component.translatable("ppltrades.shop.missed.more", omitted,
                        ShopScreen.keyName()).withStyle(ChatFormatting.GRAY));
            }
            long undercuts = visible.stream().filter(ShopData.Event::isUndercut).count();
            if (undercuts > 0) {
                SystemToast.add(mc.gui.toastManager(), UNDERCUT_TOAST,
                        Component.translatable("ppltrades.shop.toast.missed_undercut", undercuts),
                        Component.translatable("ppltrades.shop.toast.open", ShopScreen.keyName()));
            }
            long soldOut = visible.stream().filter(ShopData.Event::isSoldOut).count();
            if (soldOut > 0) {
                SystemToast.add(mc.gui.toastManager(), SOLD_OUT_TOAST,
                        Component.translatable("ppltrades.shop.toast.missed_sold_out", soldOut),
                        Component.translatable("ppltrades.shop.toast.open", ShopScreen.keyName()));
            }
            if (sales > 0) {
                SystemToast.add(mc.gui.toastManager(), SALE_TOAST,
                        Component.translatable("ppltrades.shop.toast.missed", sales),
                        Component.translatable("ppltrades.shop.toast.earned", ShopText.money(revenue, estimated)));
            }
        }
        // The summary/toasts represent all known events; suppressed undercuts are an intentional filter.
        return acknowledgedThrough(events, undercutAlerts);
    }

    static Long acknowledgedThrough(List<ShopData.Event> events, boolean undercutAlerts) {
        Long upTo = null;
        for (ShopData.Event event : events) {
            if (event.isUndercut() && !undercutAlerts) {
                upTo = event.id(); // Explicitly suppressed by the player's alert preference.
            } else if (isKnownEvent(event)) {
                upTo = event.id();
            } else {
                break; // An unsupported event was not displayed; do not skip it with the cursor.
            }
        }
        return upTo;
    }

    /** Сколько событий из ответа закрывает подтверждение до {@code upTo}. */
    static int ackedCount(List<ShopData.Event> events, Long upTo) {
        if (upTo == null) {
            return 0;
        }
        return (int) events.stream().filter(e -> e.id() <= upTo).count();
    }

    /** Ник игрока стоит на табличке отдельным словом (без учёта регистра), как считает сервер. */
    public static boolean signsMention(List<List<String>> signs, String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        String needle = name.toLowerCase(java.util.Locale.ROOT);
        for (List<String> sign : signs) {
            for (String line : sign) {
                String hay = line == null ? "" : line.toLowerCase(java.util.Locale.ROOT);
                for (int i = hay.indexOf(needle); i >= 0; i = hay.indexOf(needle, i + 1)) {
                    int end = i + needle.length();
                    if ((i == 0 || !isNameChar(hay.charAt(i - 1))) && (end == hay.length() || !isNameChar(hay.charAt(end)))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isNameChar(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
    }

    private static boolean isKnownEvent(ShopData.Event event) {
        return event.isSale() || event.isSoldOut() || event.isUndercut();
    }

    private static MutableComponent prefix() {
        return ru.sink_q.ppltrades.TradeScreenTheme.chatPrefix();
    }
}
