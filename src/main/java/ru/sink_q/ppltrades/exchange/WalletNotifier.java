package ru.sink_q.ppltrades.exchange;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.price.PriceApi;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ru.sink_q.ppltrades.exchange.SpotExchangeData.WalletMovement;
import static ru.sink_q.ppltrades.exchange.SpotExchangeData.Withdrawal;

/** Check for credits in the background, more often while awaiting a pickup. */
public final class WalletNotifier {
    private static final SystemToast.SystemToastId TOAST = new SystemToast.SystemToastId(8000L);
    private static List<Withdrawal> previous = List.of();
    private static final Map<String, Long> lastJournal = new HashMap<>();
    private static String owner, source;
    private static int generation;
    private static long next;
    private static OfficeCheck office;

    // Only the background poll may reuse this public flag, never a balance or authorization.
    record OfficeCheck(String origin, long checkedAt, boolean enabled) {
        boolean fresh(String currentOrigin, long now) {
            return origin.equals(currentOrigin) && now - checkedAt < 15 * 60_000L;
        }
    }

    static long pollDelay(List<Withdrawal> rows) {
        return rows.stream().anyMatch(Withdrawal::active) ? 30_000L : PpltradesConfig.get().walletRefreshMinutes * 60_000L;
    }

    private WalletNotifier() {}

    private static long now() { return System.nanoTime() / 1_000_000L; }

    public static void reset() {
        generation++;
        next = now() + 8_000;
        office = null;
        previous = List.of();
        owner = source = null;
    }

    static boolean changed(List<Withdrawal> before, Withdrawal row) {
        for (Withdrawal old : before) {
            if (old.id() == row.id()) return old.active() && !old.status().equals(row.status());
        }
        return row.active();
    }

    static void observe(Minecraft mc, String origin, String uuid, List<Withdrawal> rows) {
        observe(mc, origin, uuid, rows, null, 0);
    }

    static void observe(Minecraft mc, String origin, String uuid, List<Withdrawal> rows,
                        List<WalletMovement> movements, long historyCursor) {
        if (mc.player == null || !PpltradesConfig.get().walletEnabled
                || !uuid.equals(player(mc)) || !origin.equals(PriceApi.spotPilotOrigin())) return;
        generation++;
        if (!uuid.equals(owner) || !origin.equals(source)) previous = List.of();
        owner = uuid;
        source = origin;
        for (Withdrawal row : rows) {
            if (!PpltradesConfig.get().shopNotifications || !changed(previous, row)) continue;
            Component title = Component.translatable("ppltrades.wallet.toast", row.id(), row.diamonds());
            Component detail = Component.translatable("ppltrades.wallet.toast." + row.status());
            SystemToast.add(mc.gui.toastManager(), TOAST, title, detail);
            mc.player.sendSystemMessage(Component.literal("[PPLTrades] ").withColor(0x5EEAD4)
                    .append(Component.translatable("ppltrades.wallet.status." + row.status(), row.id(), row.diamonds())));
        }
        previous = rows;
        if (movements != null) {
            String key = origin + "\n" + uuid;
            Long seen = lastJournal.get(key);
            if (seen != null) {
                for (WalletMovement movement : movements) {
                    if (!PpltradesConfig.get().shopNotifications || movement.id() <= seen
                            || !"deposit".equals(movement.kind()) || movement.delta() <= 0) continue;
                    String amount = new BigDecimal(movement.delta()).movePointLeft(2).stripTrailingZeros().toPlainString();
                    Component title = Component.translatable("ppltrades.wallet.deposit.toast", amount);
                    Component detail = Component.translatable("ppltrades.wallet.deposit.toast.detail");
                    SystemToast.add(mc.gui.toastManager(), TOAST, title, detail);
                    mc.player.sendSystemMessage(Component.literal("[PPLTrades] ").withColor(0x5EEAD4)
                            .append(Component.translatable("ppltrades.wallet.deposit.toast", amount)));
                }
            }
            long cursor = historyCursor;
            for (WalletMovement movement : movements) cursor = Math.max(cursor, movement.id());
            if (seen == null || cursor > seen) lastJournal.put(key, cursor);
        }
        next = now() + pollDelay(rows);
    }

    private static String player(Minecraft mc) {
        return mc.getUser().getProfileId().toString().replace("-", "");
    }

    public static void tick(Minecraft mc) {
        if (mc.player == null || !PpltradesConfig.get().shopNotifications || !PpltradesConfig.get().walletEnabled
                || now() < next
                || mc.gui.screen() instanceof ExchangeWalletScreen) return;
        String origin = PriceApi.spotPilotOrigin();
        long time = now();
        next = time + pollDelay(previous);
        if (origin.isBlank()) return;
        String uuid = player(mc);
        int token = ++generation;
        if (office != null && office.fresh(origin, time)) {
            if (office.enabled()) pollWallet(mc, origin, uuid, token);
            return;
        }
        PriceApi.exchangeRequest(origin, "/v1/config", null, null, (status, config) -> {
            if (generation != token || !PpltradesConfig.get().shopNotifications
                    || !PpltradesConfig.get().walletEnabled || mc.player == null
                    || !uuid.equals(player(mc)) || !origin.equals(PriceApi.spotPilotOrigin())
                    || status != 200 || config == null) return;
            office = new OfficeCheck(origin, now(), SpotExchangeData.officeEnabled(config));
            if (office.enabled()) pollWallet(mc, origin, uuid, token);
        });
    }

    private static void pollWallet(Minecraft mc, String origin, String uuid, int token) {
        PriceApi.exchangeRequest(origin, "/v1/exchange/wallet", null, uuid, (code, account) -> {
            if (generation != token) return;
            if (code != 200 || SpotExchangeData.wallet(account, uuid) == null) {
                office = null;
                return;
            }
            observe(mc, origin, uuid, SpotExchangeData.withdrawals(account),
                    SpotExchangeData.walletHistory(account), SpotExchangeData.historyCursor(account));
        });
    }
}
