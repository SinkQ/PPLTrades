package ru.sink_q.ppltrades.sign;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Разбор таблички на части (название, цена, ник) и замечания по формату и правилам торговой зоны.
 * Чистая логика: тексты замечаний — ключи перевода с аргументами.
 */
public final class SignLint {
    public enum Severity { ERROR, WARNING, INFO }

    public record Issue(Severity severity, String key, List<Object> args) {
        public Issue(Severity severity, String key, Object... args) {
            this(severity, key, List.of(args));
        }
    }

    /** Части таблички: склеенное название товара, номер строки с ником или -1. */
    public record Parts(String name, int nickLine, int nameLines) {
    }

    /** Ник или несколько ников через «/», с украшениями по краям: «☀ Silphy08 ☀», «APCHItik/c48wx». */
    private static final Pattern NICK = Pattern.compile(
            "[^A-Za-z0-9_]*[A-Za-z0-9_]{3,16}(?:\\s*[/,&]\\s*[A-Za-z0-9_]{3,16})*[^A-Za-z0-9_\\p{L}]*");
    private static final Pattern HAS_LETTER = Pattern.compile("\\p{L}");

    /** Запрещено к продаже в ТЗ (правила PepeLand 9.11, вики «Продажа запрещена»). */
    static final Set<String> FORBIDDEN = Set.of("dragon_egg", "shulker_shell", "gold_nugget", "iron_nugget",
            "copper_nugget");
    /** Потолок цены за 1 шт. в алмазах (правило 9.9.1: элитры — 32 АБ). */
    static final Map<String, Integer> PRICE_CAP = Map.of("elytra", 32 * 9);
    /** Валюта сервера: не товар. */
    static final Set<String> CURRENCY = Set.of("diamond", "diamond_block");

    private SignLint() {
    }

    public static Parts parts(List<String> lines, SignOfferParser.Offer offer, String playerName) {
        int nick = -1;
        for (int i = lines.size() - 1; i >= 0; i--) {
            String line = lines.get(i).strip();
            if (playerName != null && !line.isEmpty() && stripDecor(line).equalsIgnoreCase(playerName)) {
                nick = i;
                break;
            }
        }
        if (nick < 0) {
            // ник пишут после цены; без цены — последней непустой строкой, если строк хотя бы две
            int from = offer != null ? offer.line() + 1 : 1;
            int nonEmpty = 0;
            for (String l : lines) {
                if (!l.isBlank()) {
                    nonEmpty++;
                }
            }
            for (int i = lines.size() - 1; i >= from; i--) {
                String line = lines.get(i).strip();
                if (line.isEmpty()) {
                    continue;
                }
                if ((offer != null || nonEmpty >= 2) && NICK.matcher(line).matches()) {
                    nick = i;
                }
                break;
            }
        }
        StringBuilder name = new StringBuilder();
        int nameLines = 0;
        for (int i = 0; i < lines.size(); i++) {
            if (i == nick) {
                continue;
            }
            String line = lines.get(i);
            if (offer != null && i == offer.line()) {
                line = line.substring(0, offer.start()) + " " + line.substring(offer.end());
            }
            if (!HAS_LETTER.matcher(line).find()) {
                continue;
            }
            if (offer != null && i > offer.line()) {
                continue; // после цены — приписки вроде «опт пишите в лс»
            }
            name.append(line).append(' ');
            nameLines++;
        }
        return new Parts(name.toString().strip(), nick, nameLines);
    }

    static String stripDecor(String s) {
        return s.replaceAll("^[^A-Za-z0-9_]+|[^A-Za-z0-9_]+$", "");
    }

    /** Всё, что знаем о табличке, для проверок. */
    public record Input(List<String> lines, SignOfferParser.Offer offer, Parts parts,
                        String itemKey, boolean itemConfident, String itemName,
                        String barrelKey, String barrelItemName, Integer barrelSlotSize, int maxStack,
                        Double referenceUnit, boolean formattingCodes, boolean dyed, boolean glowing,
                        boolean nonOak, String exampleLine) {
    }

    public static List<Issue> check(Input in) {
        List<Issue> out = new ArrayList<>();
        // --- правила оформления (9.4, 9.11.2) ---
        if (in.nonOak()) {
            out.add(new Issue(Severity.ERROR, "ppltrades.sign.issue.non_oak"));
        }
        if (in.formattingCodes()) {
            out.add(new Issue(Severity.ERROR, "ppltrades.sign.issue.formatting"));
        }
        if (in.dyed() || in.glowing()) {
            out.add(new Issue(Severity.ERROR, "ppltrades.sign.issue.dye"));
        }

        // --- товар ---
        String key = in.itemKey();
        String base = key == null ? null : key.contains("@") ? key.substring(0, key.indexOf('@')) : key;
        if (in.parts().name().isEmpty()) {
            if (in.barrelKey() == null) {
                out.add(new Issue(Severity.INFO, "ppltrades.sign.issue.no_name"));
            }
        } else if (key == null || !in.itemConfident()) {
            out.add(new Issue(Severity.WARNING, "ppltrades.sign.issue.unknown_item"));
        }
        if (base != null && (FORBIDDEN.contains(base) || base.endsWith("shulker_box"))) {
            out.add(new Issue(Severity.ERROR, "ppltrades.sign.issue.forbidden", in.itemName()));
        }
        if (base != null && CURRENCY.contains(base)) {
            out.add(new Issue(Severity.ERROR, "ppltrades.sign.issue.currency_item"));
        }
        if (key != null && in.itemConfident() && in.barrelKey() != null && !sameItem(key, in.barrelKey())) {
            out.add(new Issue(Severity.WARNING, "ppltrades.sign.issue.barrel_mismatch", in.barrelItemName(), in.itemName()));
        }

        // --- цена ---
        SignOfferParser.Offer offer = in.offer();
        if (offer == null) {
            out.add(in.exampleLine() == null
                    ? new Issue(Severity.ERROR, "ppltrades.sign.issue.no_price")
                    : new Issue(Severity.ERROR, "ppltrades.sign.issue.no_price.example", in.exampleLine()));
        } else {
            switch (offer.form()) {
                case NO_CURRENCY -> out.add(new Issue(Severity.WARNING, "ppltrades.sign.issue.no_currency"));
                case NO_QUANTITY -> out.add(new Issue(Severity.INFO, "ppltrades.sign.issue.no_quantity"));
                default -> {
                }
            }
            if (!offer.wholePrice()) {
                out.add(new Issue(Severity.ERROR, "ppltrades.sign.issue.fractional_price"));
            }
            int pack = offer.packSize(in.maxStack(), in.barrelSlotSize());
            if (pack < 0) {
                out.add(new Issue(Severity.WARNING, "ppltrades.sign.issue.fractional_pack"));
            }
            if (offer.unit() == SignOfferParser.Unit.SLOT && in.barrelSlotSize() == null && in.maxStack() > 1) {
                out.add(new Issue(Severity.INFO, "ppltrades.sign.issue.slot"));
            }
            if (offer.unit() == SignOfferParser.Unit.STACK && in.maxStack() == 1) {
                out.add(new Issue(Severity.WARNING, "ppltrades.sign.issue.stack_unstackable"));
            }
            if (pack > 0 && offer.wholePrice()) {
                double unit = offer.priceDiamonds() / pack;
                Integer cap = base == null ? null : PRICE_CAP.get(base);
                if (cap != null && unit > cap) {
                    out.add(new Issue(Severity.ERROR, "ppltrades.sign.issue.price_cap", cap / 9));
                }
                Double ref = in.referenceUnit();
                if (ref != null && ref > 0) {
                    double ratio = unit / ref;
                    if (ratio >= 2.5) {
                        out.add(new Issue(Severity.WARNING, "ppltrades.sign.issue.too_expensive", ratioText(ratio)));
                    } else if (ratio <= 0.4) {
                        out.add(new Issue(Severity.WARNING, "ppltrades.sign.issue.too_cheap", ratioText(1 / ratio)));
                    }
                }
            }
        }
        if (in.parts().nickLine() < 0) {
            out.add(new Issue(Severity.INFO, "ppltrades.sign.issue.no_nick"));
        }
        out.sort((a, b) -> a.severity().compareTo(b.severity()));
        return out;
    }

    /** Сколько замечаний показывает краткая подсказка. */
    public static final int BRIEF_MAX = 2;

    /**
     * Замечания для краткого вида: только то, что стоит исправить (ошибки, предупреждения и пропущенный ник),
     * не больше {@code max}. На пустой табличке — ничего: её целиком заполняет кнопка.
     */
    public static List<Issue> brief(List<Issue> issues, boolean blankSign, int max) {
        if (blankSign) {
            return List.of();
        }
        List<Issue> out = new ArrayList<>();
        for (Issue issue : issues) {
            if (out.size() >= max) {
                break;
            }
            if (issue.severity() != Severity.INFO || issue.key().equals("ppltrades.sign.issue.no_nick")) {
                out.add(issue);
            }
        }
        return out;
    }

    /** Короткий текст замечания для плашки: «Нет цены», «Нет ника». */
    public static String shortKey(Issue issue) {
        String key = issue.key();
        return (key.endsWith(".example") ? key.substring(0, key.length() - ".example".length()) : key) + ".short";
    }

    private static boolean sameItem(String key, String barrelKey) {
        if (key.equals(barrelKey)) {
            return true;
        }
        // на табличке «Починка», в бочке книга с той же чарой — ключи совпадут; иначе сравниваем предмет
        String a = key.contains("@") ? key.substring(0, key.indexOf('@')) : key;
        String b = barrelKey.contains("@") ? barrelKey.substring(0, barrelKey.indexOf('@')) : barrelKey;
        return a.equals(b) && !(key.contains("@") && barrelKey.contains("@"));
    }

    static String ratioText(double ratio) {
        return ratio >= 10 ? Long.toString(Math.round(ratio)) : String.format(Locale.ROOT, "%.1f", ratio);
    }
}
