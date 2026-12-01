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
import java.util.List;
import java.util.UUID;

/**
 * Уведомления продавцу. Сервер хранит покупки и «товар закончился», пока мод их не подтвердит, поэтому:
 * <ul>
 *     <li>первый опрос после входа на сервер показывает в чате всё, что случилось, пока игрока не было;</li>
 *     <li>дальше раз в полминуты новые события приходят всплывающим уведомлением и строкой в чате.</li>
 * </ul>
 */
public final class ShopNotifier {
    private static final int FIRST_POLL_TICKS = 10 * 20;
    private static final int POLL_TICKS = 30 * 20;
    private static final int BACKOFF_TICKS = 5 * 60 * 20;
    /** Сколько пропущенных событий показать в чате при входе; остальные — в «Мои бочки». */
    private static final int MAX_MISSED_LINES = 8;
    private static final SystemToast.SystemToastId SALE_TOAST = new SystemToast.SystemToastId(6000L);
    private static final SystemToast.SystemToastId SOLD_OUT_TOAST = new SystemToast.SystemToastId(10000L);
    private static final SystemToast.SystemToastId UNDERCUT_TOAST = new SystemToast.SystemToastId(10000L);

    private static int ticksUntilPoll = FIRST_POLL_TICKS;
    private static boolean firstPoll = true;
    private static boolean polling;
    /** Меняется при входе и выходе: ответ из старого подключения не должен отображаться или подтверждаться. */
    private static int session;

    private ShopNotifier() {
    }

    public static void onJoin() {
        session++;
        firstPoll = true;
        polling = false;
        ticksUntilPoll = FIRST_POLL_TICKS;
    }

    public static void onDisconnect() {
        session++;
        polling = false;
        ticksUntilPoll = FIRST_POLL_TICKS;
    }

    /** Каждый тик, пока игрок на PepeLand и адрес сервиса задан. */
    public static void tick(Minecraft mc) {
        Object connection = mc.getConnection();
        if (!PpltradesConfig.get().shopNotifications || mc.player == null || connection == null
                || polling || --ticksUntilPoll > 0) {
            return;
        }
        ticksUntilPoll = POLL_TICKS;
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
                ticksUntilPoll = BACKOFF_TICKS;
                return;
            }
            List<ShopData.Event> events = ShopData.events(json).stream()
                    .sorted(Comparator.comparingLong(ShopData.Event::id)).toList();
            boolean missed = firstPoll;
            if (events.isEmpty()) {
                firstPoll = false;
                return;
            }
            boolean undercutAlerts = PpltradesConfig.get().shopUndercutAlerts;
            Long upTo;
            if (missed) {
                upTo = showMissed(mc, events, undercutAlerts);
            } else {
                upTo = showLiveEvents(mc, events, undercutAlerts);
            }
            firstPoll = false;

            if (upTo != null && isCurrent(mc, current, connection, account)) {
                JsonObject ack = new JsonObject();
                ack.addProperty("upTo", upTo);
                // At-least-once: if an ack is lost, unread events are shown again on a later poll.
                PriceApi.shopRequest("/v1/shop/events/ack", ack, (s, j) -> {
                });
            }
        });
    }

    private static boolean isCurrent(Minecraft mc, int current, Object connection, UUID account) {
        return current == session && PpltradesConfig.get().shopNotifications && mc.player != null
                && mc.getConnection() == connection && account.equals(mc.getUser().getProfileId());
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
            SystemToast.add(mc.gui.toastManager(), SOLD_OUT_TOAST,
                    Component.translatable("ppltrades.shop.toast.sold_out", item),
                    Component.translatable("ppltrades.shop.toast.restock", ShopText.coords(e.x(), e.y(), e.z())));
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

    private static Long showLiveEvents(Minecraft mc, List<ShopData.Event> events, boolean undercutAlerts) {
        Long upTo = null;
        boolean prefixDisplayed = true;
        for (ShopData.Event event : events) {
            boolean displayed = showLive(mc, event, undercutAlerts);
            if (!displayed) {
                prefixDisplayed = false;
            } else if (prefixDisplayed) {
                upTo = event.id();
            }
        }
        return upTo;
    }

    private static Long showMissed(Minecraft mc, List<ShopData.Event> events, boolean undercutAlerts) {
        if (mc.player == null) {
            return null;
        }
        List<ShopData.Event> visible = events.stream().filter(ShopNotifier::isKnownEvent)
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
            for (ShopData.Event e : visible.subList(from, visible.size())) {
                mc.player.sendSystemMessage(Component.literal("  ").append(ShopText.event(e, true)));
            }
            if (from > 0) {
                mc.player.sendSystemMessage(Component.translatable("ppltrades.shop.missed.more", from,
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

    private static boolean isKnownEvent(ShopData.Event event) {
        return event.isSale() || event.isSoldOut() || event.isUndercut();
    }

    private static MutableComponent prefix() {
        return Component.literal("[PPLTrades] ").withStyle(ChatFormatting.DARK_AQUA);
    }
}
