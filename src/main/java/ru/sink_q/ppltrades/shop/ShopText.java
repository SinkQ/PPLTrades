package ru.sink_q.ppltrades.shop;

import net.minecraft.ChatFormatting;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import ru.sink_q.ppltrades.PpltradesConfig;
import ru.sink_q.ppltrades.PriceDisplay;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/** Названия товаров, суммы и время для экрана «Мои бочки» и уведомлений о покупках. */
public final class ShopText {
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("dd.MM HH:mm");
    /** Если покупку заметили позже, чем через столько секунд после прошлого осмотра, показываем интервал. */
    private static final long EXACT_WINDOW_SECONDS = 15 * 60;

    private ShopText() {
    }

    /** Ванильный предмет по id без "minecraft:", иначе барьер (неизвестный предмет). */
    public static ItemStack stack(String path) {
        Identifier id = Identifier.tryParse("minecraft:" + path);
        Item item = id == null ? null : BuiltInRegistries.ITEM.getOptional(id).orElse(null);
        return new ItemStack(item == null || item == Items.AIR ? Items.BARRIER : item);
    }

    public static ItemStack stack(String path, int count) {
        ItemStack stack = stack(path);
        stack.setCount(Math.max(1, Math.min(count, 99)));
        return stack;
    }

    /** «Незеритовый слиток», «Зачарованная книга (Острота V)», «Зелье (Скорость)». */
    public static MutableComponent itemName(String path, String variant) {
        MutableComponent name = stack(path).getHoverName().copy();
        if (variant == null || variant.isEmpty() || "map_art".equals(variant)) {
            return name;
        }
        MutableComponent detail = Component.empty();
        if ("enchanted_book".equals(path)) {
            String[] parts = variant.split(",");
            for (int i = 0; i < parts.length && i < 3; i++) {
                String[] kv = parts[i].split("=", 2);
                if (i > 0) {
                    detail.append(", ");
                }
                detail.append(kv[0].contains(":") ? Component.literal(kv[0])
                        : Component.translatable("enchantment.minecraft." + kv[0]));
                if (kv.length == 2 && !"1".equals(kv[1])) {
                    detail.append(" ").append(Component.translatable("enchantment.level." + kv[1]));
                }
            }
            if (parts.length > 3) {
                detail.append(", …");
            }
        } else if (path.endsWith("potion") || "tipped_arrow".equals(path)) {
            String base = variant.replaceFirst("^(strong|long)_", "");
            detail.append(base.contains(":") ? Component.literal(base)
                    : Component.translatable("effect.minecraft." + base));
        } else if (ru.sink_q.ppltrades.price.ItemVariants.NAMED.equals(variant)) {
            detail.append(Component.translatable("ppltrades.variant.named"));
        } else {
            detail.append(variant);
        }
        return name.append(" (").append(detail).append(")");
    }

    /** Короткое число для угла ячейки: «960», «1.7k», «27k». */
    public static String compactCount(int count) {
        if (count < 1000) {
            return Integer.toString(Math.max(count, 0));
        }
        if (count < 10_000) {
            int tenths = count / 100;
            return tenths % 10 == 0 ? (tenths / 10) + "k" : (tenths / 10) + "." + (tenths % 10) + "k";
        }
        return (count / 1000) + "k";
    }

    /** Строки подсказки шалкера в превью бочки: «960 × Золотая морковь», «пусто» или «неизвестно». */
    public static java.util.List<Component> shulkerLines(ShopData.Slot slot) {
        java.util.List<Component> lines = new java.util.ArrayList<>();
        if (slot.contents() == null) {
            lines.add(Component.translatable("ppltrades.shop.slot.contents_unknown").withStyle(ChatFormatting.DARK_GRAY));
            return lines;
        }
        if (slot.contents().isEmpty() && slot.contentsMore() == 0) {
            lines.add(Component.translatable("ppltrades.shop.slot.contents_empty").withStyle(ChatFormatting.GRAY));
            return lines;
        }
        for (ShopData.Content c : slot.contents()) {
            lines.add(Component.translatable("ppltrades.shop.slot.content", Integer.toString(c.count()),
                    itemName(c.item(), c.variant())).withStyle(ChatFormatting.GRAY));
        }
        if (slot.contentsMore() > 0) {
            lines.add(Component.translatable("ppltrades.shop.slot.contents_more", Integer.toString(slot.contentsMore()))
                    .withStyle(ChatFormatting.DARK_GRAY));
        }
        return lines;
    }

    /** Сумма в выбранной в настройках валюте; оценка по табличке помечается «≈». */
    public static MutableComponent money(double diamonds, boolean estimated) {
        MutableComponent amount = PriceDisplay.withUnit(diamonds, PpltradesConfig.get().priceCurrency);
        return estimated ? Component.literal("≈").append(amount) : amount;
    }

    /** Цена за штуку: «7 алм/шт». */
    public static MutableComponent price(Double perItem) {
        if (perItem == null) {
            return Component.literal("?");
        }
        return Component.translatable("ppltrades.shop.per_item",
                PriceDisplay.withUnit(perItem, PpltradesConfig.get().priceCurrency));
    }

    public static MutableComponent coords(int x, int y, int z) {
        return Component.literal(x + " " + y + " " + z);
    }

    public static MutableComponent underpaymentTitle(ShopData.Event e) {
        return Component.translatable("ppltrades.shop.underpayment.title", e.quantity(),
                itemName(e.item(), e.variant()));
    }

    public static MutableComponent underpaymentDetail(ShopData.Underpayment amounts) {
        return Component.translatable("ppltrades.shop.underpayment.detail", money(amounts.expected(), false),
                money(amounts.actual(), false), money(amounts.difference(), false));
    }

    /** «14:30», «вчера 14:30» как «30.11 14:30», или интервал, если точное время неизвестно. */
    public static MutableComponent when(long ts, Long since) {
        if (since != null && since > 0 && ts - since > EXACT_WINDOW_SECONDS) {
            return Component.translatable("ppltrades.shop.between", time(since), time(ts));
        }
        return Component.literal(time(ts));
    }

    public static String time(long epochSeconds) {
        ZonedDateTime at = Instant.ofEpochSecond(epochSeconds).atZone(ZoneId.systemDefault());
        return (at.toLocalDate().equals(LocalDate.now()) ? TIME : DATE_TIME).format(at);
    }

    /** «5 мин назад» для отметки последнего осмотра бочки. */
    /** Строка события для чата и истории: «14:30 · Купили 3 × Незеритовый слиток — 27 алм (12 64 -5)». */
    public static MutableComponent event(ShopData.Event e, boolean withCoords) {
        MutableComponent line = Component.empty()
                .append(when(e.ts(), e.since()).withStyle(ChatFormatting.GRAY))
                .append(Component.literal(" · ").withStyle(ChatFormatting.DARK_GRAY));
        MutableComponent item = itemName(e.item(), e.variant()).withStyle(ChatFormatting.WHITE);
        if (e.isSoldOut()) {
            line.append(Component.translatable("ppltrades.shop.event.sold_out", item).withStyle(ChatFormatting.RED));
        } else if (e.isUndercut()) {
            line.append(Component.translatable("ppltrades.shop.event.undercut", item,
                    price(e.price()).withStyle(ChatFormatting.YELLOW), price(e.myPrice()).withStyle(ChatFormatting.WHITE))
                    .withStyle(ChatFormatting.GOLD));
            if (e.cx() != null && e.cy() != null && e.cz() != null) {
                line.append(Component.literal(" → ").withStyle(ChatFormatting.DARK_GRAY))
                        .append(coords(e.cx(), e.cy(), e.cz()).withStyle(ChatFormatting.GRAY));
            }
        } else if (e.underpayment() != null) {
            line.append(underpaymentTitle(e).withStyle(ChatFormatting.GOLD)).append(" — ")
                    .append(underpaymentDetail(e.underpayment()));
        } else {
            line.append(Component.translatable("ppltrades.shop.event.sale",
                    Component.literal(Integer.toString(e.quantity())).withStyle(ChatFormatting.WHITE), item)
                    .withStyle(ChatFormatting.GRAY));
            if (e.revenue() != null) {
                line.append(Component.literal(" — ").withStyle(ChatFormatting.DARK_GRAY))
                        .append(money(e.revenue(), e.estimated()).withStyle(ChatFormatting.AQUA));
            }
        }
        if (withCoords) {
            line.append(Component.literal(" (").append(coords(e.x(), e.y(), e.z())).append(")")
                    .withStyle(ChatFormatting.DARK_GRAY));
        }
        return line;
    }
}
