package ru.sink_q.ppltrades.sign;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Разбирает строку цены на табличке торговой бочки так, как её пишут на PepeLand:
 * «1 шт - 40 алм», «2,5 ст - 1 алмаз», «1 стак = 3 алм», «1шт - 6аб», «42алм/шт», «2 алм - 1 шт», «слот - 3 алм».
 * Чистая логика без Minecraft: размер стака и «слота» подставляет вызывающий код.
 */
public final class SignOfferParser {
    public enum Unit { PIECE, STACK, SLOT, SHULKER }

    public enum Currency { DIAMOND, BLOCK }

    /** Как записана цена: от этого зависят подсказки по формату. */
    public enum Form {
        /** Количество (или единица) и цена с валютой: «1 шт - 40 алм», «2 алм - 1 шт». */
        FULL,
        /** Количество есть, валюты нет: «1 шт - 40». */
        NO_CURRENCY,
        /** Только цена: «1 алм». Считаем за 1 шт. */
        NO_QUANTITY
    }

    /**
     * Распознанное предложение.
     *
     * @param line     номер строки таблички (0–3)
     * @param start    начало записи цены в строке
     * @param end      конец записи цены в строке
     * @param quantity число единиц (1.5 для «1.5 ст»)
     * @param price    число в валюте (2 для «2 аб»)
     */
    public record Offer(int line, int start, int end, double quantity, Unit unit, double price,
                        Currency currency, Form form) {

        /** Сколько предметов в партии или -1, если получается дробное число. */
        public int packSize(int maxStack, Integer slotSize) {
            int unitSize = switch (unit) {
                case PIECE -> 1;
                case STACK -> maxStack;
                case SLOT -> slotSize != null ? slotSize : maxStack;
                case SHULKER -> 27 * maxStack;
            };
            double size = quantity * unitSize;
            long rounded = Math.round(size);
            return rounded >= 1 && Math.abs(size - rounded) < 1e-6 && rounded <= 100_000 ? (int) rounded : -1;
        }

        /** Цена партии в алмазах (может быть дробной — это ошибка формата). */
        public double priceDiamonds() {
            return currency == Currency.BLOCK ? price * 9 : price;
        }

        public boolean wholePrice() {
            double d = priceDiamonds();
            return d >= 1 && Math.abs(d - Math.rint(d)) < 1e-6;
        }
    }

    private static final String NUM = "(?<![\\p{L}\\d.,])(\\d{1,6}(?:[.,]\\d{1,2})?)";
    private static final String UNIT = "(?<![\\p{L}])(шт(?:ук[аи]?|уки)?|pcs|ст(?:ак(?:а|ов|и)?|ек(?:а|ов|и)?|к)?|stacks?|слот(?:а|ов)?|сл"
            + "|шалкер(?:а|ов)?|шалк|шулкер(?:а|ов)?|шб|бл(?:ок(?:а|ов)?)?)(?![\\p{L}])\\.?";
    private static final String CUR = "(?<![\\p{L}])(аб|ab|алм(?:аз(?:ик)?(?:а|ов|ы|ик(?:а|ов)?)?)?|ал|diamonds?|dia)(?![\\p{L}])\\.?";
    private static final String SEP = "\\s*(?:[-‐‑‒–—―=:→>/\\\\|]+|за|по)?\\s*";

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;
    /** «1 шт - 40 алм», «стак = 2 алмаза». */
    private static final Pattern QTY_FIRST = Pattern.compile("(?:" + NUM + "\\s*)?" + UNIT + SEP + NUM + "\\s*" + CUR, FLAGS);
    /** «2 алм - 1 шт», «42алм/шт». */
    private static final Pattern PRICE_FIRST = Pattern.compile(NUM + "\\s*" + CUR + SEP + "(?:" + NUM + "\\s*)?" + UNIT, FLAGS);
    /** «1 шт - 40» без валюты. */
    private static final Pattern NO_CURRENCY = Pattern.compile("(?:" + NUM + "\\s*)?" + UNIT + SEP + NUM
            + "(?!\\s*[\\p{L}\\d])", FLAGS);
    /** «64 - 1 алмаз»: количество без единицы, значит штуки. */
    private static final Pattern BARE_QTY = Pattern.compile(NUM + "\\s*[-‐‑‒–—―=:]+\\s*" + NUM + "\\s*" + CUR, FLAGS);
    /** «1 алм». */
    private static final Pattern PRICE_ONLY = Pattern.compile(NUM + "\\s*" + CUR, FLAGS);
    private static final List<Pattern> FORMS = List.of(QTY_FIRST, PRICE_FIRST, BARE_QTY, NO_CURRENCY, PRICE_ONLY);

    private SignOfferParser() {
    }

    /** Первая строка с полной записью цены; если таких нет — с неполной. null, если цены нет. */
    public static Offer parse(List<String> lines) {
        for (Pattern pattern : FORMS) {
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                if (line == null || line.isBlank()) {
                    continue;
                }
                Offer offer = match(pattern, i, fixMixedScript(line));
                if (offer != null) {
                    return offer;
                }
            }
        }
        return null;
    }

    private static final Pattern MIXED_WORD = Pattern.compile("[\\p{IsLatin}\\p{IsCyrillic}]*\\p{IsCyrillic}[\\p{IsLatin}\\p{IsCyrillic}]*");
    private static final String LATIN = "aceopxykACEOPXYKTHBM";
    private static final String CYRILLIC = "асеорхукАСЕОРХУКТНВМ";

    /** Латинские двойники внутри русского слова: «cт» с латинской «c» — это «ст». */
    static String fixMixedScript(String line) {
        return MIXED_WORD.matcher(line).replaceAll(m -> {
            String word = m.group();
            StringBuilder sb = new StringBuilder(word.length());
            for (char c : word.toCharArray()) {
                int i = LATIN.indexOf(c);
                sb.append(i >= 0 ? CYRILLIC.charAt(i) : c);
            }
            return Matcher.quoteReplacement(sb.toString());
        });
    }

    private record Span(int start, int end) {
        boolean overlaps(int left, int right) {
            return left < end && right > start;
        }
    }

    /** Independent expressions on one side, with the most specific syntax taking precedence on each span. */
    static List<Offer> searchOffers(List<String> lines) {
        List<Offer> offers = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line == null || line.isBlank()) {
                continue;
            }
            String normalized = fixMixedScript(line);
            List<Span> spans = new ArrayList<>();
            for (Pattern pattern : FORMS) {
                Matcher matcher = pattern.matcher(normalized);
                while (matcher.find()) {
                    int start = matcher.start();
                    int end = matcher.end();
                    if (spans.stream().anyMatch(span -> span.overlaps(start, end))) {
                        continue;
                    }
                    spans.add(new Span(start, end));
                    Offer offer = toOffer(pattern, i, matcher);
                    if (offer == null) {
                        return List.of(); // A malformed lot must not turn into a price-only offer.
                    }
                    offers.add(offer);
                }
            }
        }
        return offers;
    }

    /** In «Острот 5 - 10 алм», a recognized book title can own the number before the dash. */
    static Offer priceAfterBareQuantity(String line, Offer offer) {
        Matcher matcher = BARE_QTY.matcher(fixMixedScript(line)).region(offer.start(), offer.end());
        return matcher.matches() ? new Offer(offer.line(), matcher.start(2), offer.end(), 1, Unit.PIECE,
                offer.price(), offer.currency(), Form.NO_QUANTITY) : null;
    }

    private static Offer match(Pattern pattern, int lineIndex, String line) {
        Matcher m = pattern.matcher(line);
        while (m.find()) {
            try {
                Offer offer = toOffer(pattern, lineIndex, m);
                if (offer != null) {
                    return offer;
                }
            } catch (NumberFormatException ignored) {
                // число не разобралось — ищем дальше
            }
        }
        return null;
    }

    private static Offer toOffer(Pattern pattern, int line, Matcher m) {
        if (pattern == QTY_FIRST) {
            double qty = m.group(1) == null ? 1 : number(m.group(1));
            return offer(line, m, qty, unit(m.group(2)), number(m.group(3)), currency(m.group(4)), Form.FULL);
        }
        if (pattern == PRICE_FIRST) {
            double qty = m.group(3) == null ? 1 : number(m.group(3));
            return offer(line, m, qty, unit(m.group(4)), number(m.group(1)), currency(m.group(2)), Form.FULL);
        }
        if (pattern == BARE_QTY) {
            return offer(line, m, number(m.group(1)), Unit.PIECE, number(m.group(2)), currency(m.group(3)), Form.FULL);
        }
        if (pattern == NO_CURRENCY) {
            double qty = m.group(1) == null ? 1 : number(m.group(1));
            return offer(line, m, qty, unit(m.group(2)), number(m.group(3)), Currency.DIAMOND, Form.NO_CURRENCY);
        }
        return offer(line, m, 1, Unit.PIECE, number(m.group(1)), currency(m.group(2)), Form.NO_QUANTITY);
    }

    private static Offer offer(int line, Matcher m, double qty, Unit unit, double price, Currency currency, Form form) {
        if (!(qty > 0) || !(price > 0) || qty > 10_000 || price > 100_000) {
            return null;
        }
        return new Offer(line, m.start(), m.end(), qty, unit, price, currency, form);
    }

    private static double number(String s) {
        return Double.parseDouble(asciiDigits(s).replace(',', '.'));
    }

    static String asciiDigits(String text) {
        StringBuilder normalized = new StringBuilder(text.length());
        for (int offset = 0; offset < text.length();) {
            int character = text.codePointAt(offset);
            int digit = Character.digit(character, 10);
            normalized.appendCodePoint(digit < 0 ? character : '0' + digit);
            offset += Character.charCount(character);
        }
        return normalized.toString();
    }

    static Unit unit(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        if (w.startsWith("шт") || w.startsWith("pcs") || w.startsWith("бл")) {
            return Unit.PIECE;
        }
        if (w.startsWith("сл")) {
            return Unit.SLOT;
        }
        if (w.startsWith("ша") || w.startsWith("шу") || w.startsWith("шб")) { // «шб» — шалкер-бокс
            return Unit.SHULKER;
        }
        return Unit.STACK;
    }

    static Currency currency(String word) {
        String w = word.toLowerCase(Locale.ROOT);
        return w.equals("аб") || w.equals("ab") ? Currency.BLOCK : Currency.DIAMOND;
    }
}
