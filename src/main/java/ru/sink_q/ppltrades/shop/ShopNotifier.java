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
    /** Увеличивается при каждом входе: ответ из прошлой сессии не должен показываться в новой. */
    private static int session;

    private ShopNotifier() {
    }

    public static void onJoin() {
        session++;
        firstPoll = true;
        polling = false;
        ticksUntilPoll = FIRST_POLL_TICKS;
    }

    /** Каждый тик, пока игрок на PepeLand и адрес сервиса задан. */
    public static void tick(Minecraft mc) {
        if (!PpltradesConfig.get().shopNotifications || mc.player == null || polling || --ticksUntilPoll > 0) {
            return;
        }
        ticksUntilPoll = POLL_TICKS;
        polling = true;
        int current = session;
        PriceApi.shopRequest("/v1/shop/events?unread=true&limit=100", null, (status, json) -> {
            if (current != session) {
                return;
            }
            polling = false;
            if (status != 200 || json == null) {
                // 401: офлайн-аккаунт или Mojang недоступен; 404: старый сервер без панели продавца.
                ticksUntilPoll = BACKOFF_TICKS;
                return;
            }
            List<ShopData.Event> events = ShopData.events(json).stream()
                    .sorted(Comparator.comparingLong(ShopData.Event::id)).toList();
            boolean missed = firstPoll;
            firstPoll = false;
            if (events.isEmpty()) {
                return;
            }
            if (missed) {
                showMissed(mc, events);
            } else {
                events.forEach(e -> showLive(mc, e));
            }
            JsonObject ack = new JsonObject();
            ack.addProperty("upTo", events.getLast().id());
            PriceApi.shopRequest("/v1/shop/events/ack", ack, (s, j) -> {
            });
        });
    }

    private static void showLive(Minecraft mc, ShopData.Event e) {
        if (mc.player == null) {
            return;
        }
        MutableComponent item = ShopText.itemName(e.item(), e.variant());
        if (e.isUndercut()) {
            if (!PpltradesConfig.get().shopUndercutAlerts) {
                return;
            }
            SystemToast.add(mc.gui.toastManager(), UNDERCUT_TOAST,
                    Component.translatable("ppltrades.shop.toast.undercut", item),
                    Component.translatable("ppltrades.shop.toast.undercut.detail", ShopText.price(e.price()),
                            ShopText.price(e.myPrice())));
        } else if (e.isSoldOut()) {
            SystemToast.add(mc.gui.toastManager(), SOLD_OUT_TOAST,
                    Component.translatable("ppltrades.shop.toast.sold_out", item),
                    Component.translatable("ppltrades.shop.toast.restock", ShopText.coords(e.x(), e.y(), e.z())));
        } else {
            Component detail = e.revenue() != null
                    ? Component.translatable("ppltrades.shop.toast.earned", ShopText.money(e.revenue(), e.estimated()))
                    : ShopText.coords(e.x(), e.y(), e.z());
            SystemToast.add(mc.gui.toastManager(), SALE_TOAST,
                    Component.translatable("ppltrades.shop.toast.sale", e.quantity(), item), detail);
        }
        mc.player.sendSystemMessage(prefix().append(ShopText.event(e, true)));
    }

    private static void showMissed(Minecraft mc, List<ShopData.Event> events) {
        if (mc.player == null) {
            return;
        }
        if (!PpltradesConfig.get().shopUndercutAlerts) {
            events = events.stream().filter(e -> !e.isUndercut()).toList();
            if (events.isEmpty()) {
                return;
            }
        }
        int sales = 0;
        int quantity = 0;
        double revenue = 0;
        boolean estimated = false;
        for (ShopData.Event e : events) {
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
        int from = Math.max(0, events.size() - MAX_MISSED_LINES);
        for (ShopData.Event e : events.subList(from, events.size())) {
            mc.player.sendSystemMessage(Component.literal("  ").append(ShopText.event(e, true)));
        }
        if (from > 0) {
            mc.player.sendSystemMessage(Component.translatable("ppltrades.shop.missed.more", from,
                    ShopScreen.keyName()).withStyle(ChatFormatting.GRAY));
        }
        long undercuts = events.stream().filter(ShopData.Event::isUndercut).count();
        if (undercuts > 0) {
            SystemToast.add(mc.gui.toastManager(), UNDERCUT_TOAST,
                    Component.translatable("ppltrades.shop.toast.missed_undercut", undercuts),
                    Component.translatable("ppltrades.shop.toast.open", ShopScreen.keyName()));
        }
        long soldOut = events.stream().filter(ShopData.Event::isSoldOut).count();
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

    private static MutableComponent prefix() {
        return Component.literal("[PPLTrades] ").withStyle(ChatFormatting.DARK_AQUA);
    }
}
