package ru.sink_q.ppltrades.sign;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToDoubleFunction;
import java.util.regex.Pattern;

/**
 * Нечёткий поиск товара по тексту таблички. Чистая логика: названия (русские, английские, торговые
 * сокращения) передаются извне. Учитывает регистр, ё/е, формы слов («незеритовые» ~ «незеритовый»),
 * сокращения («кол. глуб. сланец»), опечатки и недописанное последнее слово.
 */
public final class ItemNameIndex {
    /** Кандидат: ключ цены ({@code netherite_ingot}, {@code enchanted_book@mending=1}) и уверенность 0–1+. */
    public record Match(String key, double score, String matchedName) {
    }

    private record Name(String key, String text, String[] tokens) {
    }

    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}]+");
    /** Слова, которые пишут на табличках, но которые не относятся к названию товара. */
    private static final Set<String> STOPWORDS = Set.of(
            "продам", "продаю", "продажа", "продается", "продаётся", "шт", "штук", "штуки", "ст", "стак", "стака",
            "стаков", "слот", "слота", "алм", "алмаз", "алмаза", "алмазов", "ал", "аб", "топ", "дешево", "дешёво",
            "берите", "есть", "опт", "оптом", "пишите", "в", "лс", "и", "на", "с", "для", "по", "за", "из", "от",
            "the", "of", "for", "sale", "new", "новые", "новый", "качество", "лучшие", "лучший");

    /**
     * Названия инструментов и брони: «Кирка шёлк / удача» — это кирка с чарами, а не книга «Шёлковое касание».
     * Если в тексте есть такое слово, зачарованные книги отодвигаются вниз.
     */
    private static final Pattern GEAR = Pattern.compile("(?:^| )(?:кирк|топор|лопат|мотыг|меч|шлем|нагрудн|понож|ботин"
            + "|сапог|удочк|лук|арбалет|трезуб|булав|элитр|pickaxe|axe|shovel|hoe|sword|helmet|chestplate|leggings"
            + "|boots|rod|bow|crossbow|trident|mace)");

    private final List<Name> names = new ArrayList<>();
    private final Map<String, List<Name>> byFirstChar = new HashMap<>();

    public ItemNameIndex(Map<String, ? extends Collection<String>> namesByKey) {
        namesByKey.forEach((key, list) -> list.forEach(name -> add(key, name)));
    }

    public void add(String key, String name) {
        if (key == null || name == null) {
            return;
        }
        String normalized = normalize(name);
        String[] tokens = tokens(normalized, false);
        if (tokens.length == 0 || tokens.length > 8) {
            return;
        }
        Name n = new Name(key, normalized, tokens);
        names.add(n);
        for (String t : tokens) {
            byFirstChar.computeIfAbsent(t.substring(0, 1), k -> new ArrayList<>()).add(n);
        }
    }

    public int size() {
        return names.size();
    }

    List<String> exactKeys(String text) {
        String normalized = normalize(text);
        return names.stream().filter(name -> name.text().equals(normalized)).map(Name::key).distinct().toList();
    }

    /**
     * Лучшие кандидаты по убыванию уверенности, не больше {@code limit}.
     *
     * @param text      название товара с таблички (строки склеены пробелом)
     * @param typing    последнее слово, возможно, ещё дописывается
     * @param bonus     надбавка к оценке ключа (популярность на рынке, содержимое бочки)
     */
    public List<Match> search(String text, boolean typing, ToDoubleFunction<String> bonus, int limit) {
        String normalized = normalize(text);
        String[] query = tokens(normalized, true);
        if (query.length == 0) {
            return List.of();
        }
        boolean gear = GEAR.matcher(normalized).find();
        // Кандидаты — названия, у которых хотя бы одно слово начинается на ту же букву, что и слово запроса.
        // Опечатку в первой букве не ловим, зато поиск быстрый.
        Map<Name, Boolean> candidates = new LinkedHashMap<>();
        for (String q : query) {
            List<Name> bucket = byFirstChar.get(q.substring(0, 1));
            if (bucket != null) {
                bucket.forEach(n -> candidates.put(n, Boolean.TRUE));
            }
        }
        Map<String, Match> best = new HashMap<>();
        for (Name name : candidates.keySet()) {
            double s = score(query, name.tokens(), typing);
            if (s <= 0.2) {
                continue;
            }
            Match prev = best.get(name.key());
            if (prev == null || s > prev.score()) {
                best.put(name.key(), new Match(name.key(), s, name.text()));
            }
        }
        List<Match> out = new ArrayList<>(best.size());
        for (Match m : best.values()) {
            double b = bonus == null ? 0 : bonus.applyAsDouble(m.key());
            if (gear && m.key().startsWith("enchanted_book")) {
                b -= 0.3;
            }
            out.add(new Match(m.key(), m.score() + b, m.matchedName()));
        }
        out.sort(Comparator.comparingDouble(Match::score).reversed().thenComparing(Match::key));
        return out.size() > limit ? List.copyOf(out.subList(0, limit)) : out;
    }

    /** Насколько запрос похож на название: 1 — полное совпадение. */
    static double score(String[] query, String[] name, boolean typing) {
        double[] qBest = new double[query.length];
        double[] nameBest = new double[name.length];
        for (int i = 0; i < query.length; i++) {
            boolean partial = typing && i == query.length - 1;
            for (int j = 0; j < name.length; j++) {
                double s = similarity(query[i], name[j], partial);
                qBest[i] = Math.max(qBest[i], s);
                nameBest[j] = Math.max(nameBest[j], s);
            }
        }
        // До 40% слов запроса могут быть описанием («фулл чар», «топ», «удача / шёлк»), а не названием.
        int keep = query.length < 4 ? query.length
                : Math.min(query.length, Math.max(name.length, (int) Math.ceil(query.length * 0.6)));
        java.util.Arrays.sort(qBest);
        double qSum = 0;
        for (int i = query.length - keep; i < query.length; i++) {
            qSum += qBest[i];
        }
        double nSum = 0;
        for (double v : nameBest) {
            nSum += v;
        }
        double qCoverage = qSum / keep;
        double nCoverage = nSum / name.length;
        return 0.6 * qCoverage + 0.4 * nCoverage;
    }

    static double similarity(String q, String n, boolean partial) {
        if (q.equals(n)) {
            return 1;
        }
        boolean digits = Character.isDigit(q.charAt(0)) || Character.isDigit(n.charAt(0));
        if (digits) {
            return 0; // уровни чар и числа сравниваем только точно
        }
        int ql = q.length();
        int nl = n.length();
        if (n.startsWith(q) && (ql >= 3 || (partial && ql >= 2))) {
            return 0.55 + 0.4 * ql / nl; // сокращение или недописанное слово: «кол» → «колотый»
        }
        if (q.startsWith(n) && nl >= 3) {
            return 0.6 + 0.35 * nl / ql; // «аметистовые» → «аметист»
        }
        int prefix = commonPrefix(q, n);
        if (prefix >= 4 && prefix * 10 >= Math.min(ql, nl) * 6) {
            return 0.5 + 0.45 * prefix / Math.max(ql, nl); // формы слова: «незеритовые» ~ «незеритовый»
        }
        if (ql >= 4 && nl >= 4) {
            int d = damerau(q, n, 2);
            if (d == 1) {
                return 0.75;
            }
            if (d == 2 && Math.min(ql, nl) >= 7) {
                return 0.6;
            }
        }
        return 0;
    }

    private static int commonPrefix(String a, String b) {
        int n = Math.min(a.length(), b.length());
        int i = 0;
        while (i < n && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        return i;
    }

    /** Расстояние Дамерау–Левенштейна с ранним выходом, если оно больше {@code max}. */
    static int damerau(String a, String b, int max) {
        int la = a.length();
        int lb = b.length();
        if (Math.abs(la - lb) > max) {
            return max + 1;
        }
        int[][] d = new int[la + 1][lb + 1];
        for (int i = 0; i <= la; i++) {
            d[i][0] = i;
        }
        for (int j = 0; j <= lb; j++) {
            d[0][j] = j;
        }
        for (int i = 1; i <= la; i++) {
            int rowMin = Integer.MAX_VALUE;
            for (int j = 1; j <= lb; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                int v = Math.min(Math.min(d[i - 1][j] + 1, d[i][j - 1] + 1), d[i - 1][j - 1] + cost);
                if (i > 1 && j > 1 && a.charAt(i - 1) == b.charAt(j - 2) && a.charAt(i - 2) == b.charAt(j - 1)) {
                    v = Math.min(v, d[i - 2][j - 2] + 1);
                }
                d[i][j] = v;
                rowMin = Math.min(rowMin, v);
            }
            if (rowMin > max) {
                return max + 1;
            }
        }
        return d[la][lb];
    }

    public static String normalize(String s) {
        String lower = s.toLowerCase(Locale.ROOT).replace('ё', 'е');
        return NON_WORD.matcher(lower).replaceAll(" ").strip();
    }

    static String[] tokens(String normalized, boolean dropStopwords) {
        if (normalized.isEmpty()) {
            return new String[0];
        }
        List<String> out = new ArrayList<>();
        for (String t : normalized.split(" ")) {
            if (!t.isEmpty() && (!dropStopwords || !STOPWORDS.contains(t))) {
                out.add(t);
            }
        }
        return out.toArray(String[]::new);
    }
}
