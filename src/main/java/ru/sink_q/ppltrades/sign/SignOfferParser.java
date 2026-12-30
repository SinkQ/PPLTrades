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
    public enum Unit { PIECE, BLOCK, STACK, SLOT, SHULKER }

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
                case PIECE, BLOCK -> 1;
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

        int tradePackSize(int maxStack, Integer slotSize) {
            if (form == Form.NO_CURRENCY || !wholePrice()
                    || unit == Unit.SLOT && slotSize == null && maxStack > 1) {
                return -1;
            }
            return packSize(maxStack, slotSize);
        }

        private boolean validNumbers() {
            return quantity > 0 && quantity <= 10_000 && price > 0 && price <= 100_000;
        }
    }

    private static final String NUM = "(?<![\\p{L}\\d.,])([-−]?\\d{1,6}(?:[.,]\\d{1,2})?)";
    private static final String UNIT = "(?<![\\p{L}])(шт(?:ук[аи]?|уки)?|pcs|ст(?:ак(?:а|ов|и)?|ек(?:а|ов|и)?|к)?|stacks?|слот(?:а|ов)?|сл"
            + "|шалкер(?:а|ов)?|шалк|шулкер(?:а|ов)?|шб|бл(?:ок(?:а|ов)?)?)(?![\\p{L}])\\.?";
    private static final String CUR = "(?<![\\p{L}])(аб|ab|а\\.\\s*б|a\\.\\s*b|алм(?:аз(?:ик)?(?:а|ов|ы|ик(?:а|ов)?)?)?|ал|diamonds?|dia)(?![\\p{L}])\\.?";
    private static final String RELATION = "[-‐‑‒–—―=:]";
    private static final String SEPARATOR = "[-‐‑‒–—―=:→>/\\\\|]";
    private static final String SEP = "\\s*(?:" + separators(SEPARATOR) + "|за|по)?\\s*";

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE | Pattern.UNICODE_CHARACTER_CLASS;
    /** «1 шт - 40 алм», «стак = 2 алмаза». */
    private static final Pattern QTY_FIRST = Pattern.compile("(?:" + NUM + "\\s*)?" + UNIT + SEP + NUM + "\\s*" + CUR, FLAGS);
    /** «2 алм - 1 шт», «42алм/шт». */
    private static final Pattern PRICE_FIRST = Pattern.compile(NUM + "\\s*" + CUR + SEP + "(?:" + NUM + "\\s*)?" + UNIT, FLAGS);
    /** «1 шт - 40» без валюты. */
    private static final Pattern NO_CURRENCY = Pattern.compile("(?:" + NUM + "\\s*)?" + UNIT + SEP + NUM
            + "(?!\\s*[\\p{L}\\d])", FLAGS);
    /** «64 - 1 алмаз»: количество без единицы, значит штуки. */
    private static final Pattern BARE_QTY = Pattern.compile(NUM + "\\s*" + separators(RELATION) + "\\s*" + NUM + "\\s*" + CUR, FLAGS);
    /** «1 алм». */
    private static final Pattern PRICE_ONLY = Pattern.compile(NUM + "\\s*" + CUR, FLAGS);
    private static final List<Pattern> FORMS = List.of(QTY_FIRST, PRICE_FIRST, BARE_QTY, NO_CURRENCY, PRICE_ONLY);

    /** «губки аренда / 1 час = 1 алм», «Прокат элитр», «1 алм / сутки»: плата за время, а не цена товара. */
    private static final Pattern RENTAL_WORD = Pattern.compile("(?<![\\p{L}])(?:аренд|прокат)", FLAGS);
    private static final String TIME = "(?:" + NUM + "\\s*)?(?<![\\p{L}])(?:час(?:а|ов)?|ч|сутки|суток|сут|день|дня|дней"
            + "|недел\\p{L}*|hours?)(?![\\p{L}])\\.?"; // без минут: «8 мин» у зелья — это длительность
    private static final String TIME_SEP = "\\s*(?:" + separators(SEPARATOR) + "|(?<![\\p{L}])(?:за|в|per)(?![\\p{L}]))?\\s*";
    private static final Pattern RENTAL_PRICE = Pattern.compile(
            TIME + TIME_SEP + NUM + "\\s*" + CUR + "|" + NUM + "\\s*" + CUR + TIME_SEP + TIME, FLAGS);

    private SignOfferParser() {
    }

    /** Табличка сдаёт предмет в аренду: её цена не цена продажи и не участвует в сравнении. */
    public static boolean isRental(List<String> lines) {
        StringBuilder text = new StringBuilder();
        for (String line : lines) {
            if (line != null && !line.isBlank()) {
                text.append(fixMixedScript(line)).append(' ');
            }
        }
        return RENTAL_WORD.matcher(text).find() || RENTAL_PRICE.matcher(text).find();
    }

    private static String separators(String chars) {
        // After the first separator, a dash attached to digits belongs to the number.
        return chars + "(?:(?!-\\d)" + chars + ")*";
    }

    /** Первая строка с полной записью цены; если таких нет — с неполной. null, если цены нет. */
    public static Offer parse(List<String> lines) {
        var parsed = inspect(lines);
        return parsed.malformed() ? null : parsed.first();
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

    /** Keep malformed spans for title extraction and suppress prices from that side. */
    record Parsed(Offer first, List<Offer> offers, boolean malformed) {}

    static Parsed inspect(List<String> lines) {
        if (isRental(lines)) {
            return new Parsed(null, List.of(), false);
        }
        List<Offer> offers = new ArrayList<>();
        Offer first = null;
        int firstPriority = FORMS.size();
        boolean malformed = false;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line == null || line.isBlank()) {
                continue;
            }
            String normalized = fixMixedScript(line);
            List<Span> spans = new ArrayList<>();
            for (int priority = 0; priority < FORMS.size(); priority++) {
                Pattern pattern = FORMS.get(priority);
                Matcher matcher = pattern.matcher(normalized);
                while (matcher.find()) {
                    int start = matcher.start();
                    int end = matcher.end();
                    if (spans.stream().anyMatch(span -> span.overlaps(start, end))) {
                        continue;
                    }
                    spans.add(new Span(start, end));
                    Offer offer = toOffer(pattern, i, matcher);
                    if (priority < firstPriority) {
                        first = offer;
                        firstPriority = priority;
                    }
                    malformed |= !offer.validNumbers();
                    offers.add(offer);
                }
            }
        }
        return new Parsed(first, malformed ? List.of() : offers, malformed);
    }

    /** In «Острот 5 - 10 алм», a recognized book title can own the number before the dash. */
    static Offer priceAfterBareQuantity(String line, Offer offer) {
        Matcher matcher = BARE_QTY.matcher(fixMixedScript(line)).region(offer.start(), offer.end());
        return matcher.matches() ? new Offer(offer.line(), matcher.start(2), offer.end(), 1, Unit.PIECE,
                offer.price(), offer.currency(), Form.NO_QUANTITY) : null;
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
        return new Offer(line, m.start(), m.end(), qty, unit, price, currency, form);
    }

    private static double number(String s) {
        return Double.parseDouble(asciiDigits(s).replace(',', '.').replace('−', '-'));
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
        if (w.startsWith("бл")) {
            return Unit.BLOCK;
        }
        if (w.startsWith("шт") || w.startsWith("pcs")) {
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
        String w = word.toLowerCase(Locale.ROOT).replaceAll("[.\\s]", ""); // «а.б.» = «аб»
        return w.equals("аб") || w.equals("ab") ? Currency.BLOCK : Currency.DIAMOND;
    }
}
