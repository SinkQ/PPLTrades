package ru.sink_q.ppltrades;

import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import ru.sink_q.ppltrades.sign.PriceAdvisor;
import ru.sink_q.ppltrades.sign.SignSearchWorld;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static ru.sink_q.ppltrades.TradeScreenTheme.*;

/** Live sign search and, from the sell tab, competitor selection. */
final class SellFilterScreen extends Screen {
    record Filter(double min, double max, int unit, int stock, int hours, String seller) {
        static final Filter ALL = new Filter(0, Double.POSITIVE_INFINITY, 1, 1, 72, "");

        static Filter parse(String from, String to, int unit, String stock, int hours, String seller) {
            if (!from.matches("[0-9]*([.,][0-9]*)?") || !to.matches("[0-9]*([.,][0-9]*)?")
                    || !stock.matches("[0-9]*") || !seller.matches("[a-zA-Z0-9_]*")) throw new IllegalArgumentException();
            double min = from.isBlank() ? 0 : Double.parseDouble(from.replace(',', '.'));
            double max = to.isBlank() ? Double.POSITIVE_INFINITY : Double.parseDouble(to.replace(',', '.'));
            int count = stock.isBlank() ? 1 : Integer.parseInt(stock);
            if (!Double.isFinite(min) || min < 0 || !to.isBlank() && !Double.isFinite(max)
                    || max <= 0 || min > max || count < 1) throw new IllegalArgumentException();
            return new Filter(min, max, unit, count, hours, seller.strip());
        }

        SignSearchWorld.OfferFilter search(Map<BlockPos, PriceAdvisor.Lot> known, boolean requireStock) {
            return (pos, price, owner, observed) -> {
                if (price * unit < min || price * unit > max
                        || !seller.isEmpty() && !seller.equalsIgnoreCase(owner)) return false;
                var lot = known.get(pos);
                if (lot != null && (Math.abs(lot.unitPrice() - price) > 1e-6
                        || !(owner == null ? "" : owner).equalsIgnoreCase(lot.seller()))) lot = null;
                if (hours > 0 && (lot == null || lot.ageSeconds() > hours * 3600L)) return false;
                if (observed != null) return observed >= stock;
                return !requireStock || lot != null && lot.count() >= stock;
            };
        }

        boolean matches(PriceAdvisor.Lot lot) {
            double price = lot.unitPrice() * unit;
            return price >= min && price <= max && lot.count() >= stock && lot.ageSeconds() <= hours * 3600L
                    && (seller.isEmpty() || seller.equalsIgnoreCase(lot.seller()));
        }
    }

    private final Screen parent;
    private final ItemInfoScreen info;
    private final ItemStack item;
    private final List<PriceAdvisor.Lot> competitors;
    private final Consumer<Filter> apply;
    private final int stack;
    private int unit, hours, x, y, w;
    private String low, high, count, nick;
    private TradeEditBox from, to, stock, seller;
    private TradeScreenButton save, size, age, find;
    private Filter current;
    private Component status;

    SellFilterScreen(Screen parent, ItemInfoScreen info, Filter filter, ItemStack item,
                     List<PriceAdvisor.Lot> competitors, Consumer<Filter> apply) {
        super(label("title"));
        this.parent = parent;
        this.item = item;
        this.info = info;
        this.stack = item.getMaxStackSize();
        this.competitors = competitors;
        this.apply = apply;
        unit = filter.unit();
        hours = filter.equals(Filter.ALL) ? 0 : filter.hours();
        low = filter.min() == 0 ? "" : number(filter.min());
        high = Double.isInfinite(filter.max()) ? "" : number(filter.max());
        count = filter.stock() == 1 ? "" : Integer.toString(filter.stock());
        nick = filter.seller();
    }

    private static String number(double value) {
        return java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    private static Component label(String key, Object... args) {
        return Component.translatable("ppltrades.info.sell.filter." + key, args);
    }

    @Override protected void init() {
        if (from != null) {
            low = from.getValue(); high = to.getValue(); count = stock.getValue(); nick = seller.getValue();
        }
        w = Math.min(308, width - 36);
        x = (width - w) / 2;
        y = (height - 212) / 2;
        int half = (w - 6) / 2;
        from = field("from", x, 58, half, low);
        to = field("to", x + half + 6, 58, half, high);
        stock = field("stock", x, 98, half, count);
        seller = field("seller", x + half + 6, 98, half, nick);
        size = button(x, 21, w, ButtonStyle.OPTION, () -> {
            unit = unit == 1 && stack > 1 ? stack : unit == stack ? stack * 27 : 1;
            refresh();
        });
        age = button(x, 123, w, ButtonStyle.OPTION, () -> {
            hours = switch (hours) { case 0 -> 1; case 1 -> 6; case 6 -> 24; case 24 -> 72; default -> 0; };
            refresh();
        });
        button(x, 187, apply == null ? w : half, ButtonStyle.RESET, () -> {
            unit = 1; hours = 0;
            for (var box : List.of(from, to, stock, seller)) box.setValue("");
            refresh();
        }).setMessage(label("reset"));
        find = button(x, 162, w, ButtonStyle.PRIMARY, () -> {
            if (current == null) return;
            var filter = current.search(info.searchStock(), !stock.getValue().isBlank());
            SignSearch.search(item, filter, () -> SignSearch.returnToWorld(this));
        });
        find.setMessage(label("find", item.getHoverName()));
        if (apply != null) {
            save = button(x + half + 6, 187, half, ButtonStyle.STANDARD, () -> {
                if (current != null) { apply.accept(forSale()); onClose(); }
            });
            save.setMessage(label("apply"));
        }
        button(x + w - 20, -3, 20, ButtonStyle.CLOSE, this::onClose).setMessage(Component.literal("×"));
        for (var box : List.of(from, to, stock, seller)) box.setResponder(s -> refresh());
        refresh();
    }

    private TradeEditBox field(String key, int left, int top, int width, String value) {
        var box = addRenderableWidget(new TradeEditBox(font, left, y + top, width, 19, label(key)));
        box.setMaxLength(16);
        box.setValue(value);
        return box;
    }

    private TradeScreenButton button(int left, int top, int width, ButtonStyle style, Runnable action) {
        var b = addRenderableWidget(new TradeScreenButton(font, Component.empty(), style, action));
        b.place(left, y + top, width, 20, true);
        return b;
    }

    private Filter forSale() {
        return hours != 0 ? current : new Filter(current.min(), current.max(), unit, current.stock(), 72, current.seller());
    }

    @Override public void tick() {
        if (find != null && current != null && !find.active && !info.waitingForStock()) refresh();
    }

    private void refresh() {
        size.setMessage(label("price", Component.translatable("ppltrades.info.unit."
                + (unit == 1 ? "piece" : unit == stack ? "stack" : "shulker")), unit));
        age.setMessage(hours == 0 ? label("any") : label("age", hours));
        boolean waiting = (hours > 0 || !stock.getValue().isBlank()) && info.waitingForStock();
        try {
            current = Filter.parse(from.getValue(), to.getValue(), unit, stock.getValue(), hours, seller.getValue());
            status = waiting ? Component.translatable("ppltrades.info.loading")
                    : apply == null ? label("hint")
                    : label("matches", competitors.stream().filter(forSale()::matches).count(), competitors.size());
        } catch (IllegalArgumentException ex) {
            current = null;
            status = label("invalid");
        }
        find.active = current != null && !waiting;
        if (save != null) save.active = current != null;
    }

    @Override public void extractBackground(GuiGraphicsExtractor g, int mx, int my, float tick) {
        super.extractBackground(g, mx, my, tick);
        g.fill(x - 9, y - 9, x + w + 9, y + 215, PANEL);
        g.text(font, title, x, y + 3, TEXT, false);
        g.text(font, label("from"), x, y + 46, MUTED, false);
        g.text(font, label("to"), to.getX(), y + 46, MUTED, false);
        g.text(font, label("stock"), x, y + 85, MUTED, false);
        g.text(font, label("seller"), seller.getX(), y + 85, MUTED, false);
        g.text(font, status, x, y + 150, current == null ? ERROR : ACCENT_TEXT, false);
    }

    @Override public void onClose() { minecraft.gui.setScreen(parent); }
    @Override public boolean isPauseScreen() { return false; }
}
