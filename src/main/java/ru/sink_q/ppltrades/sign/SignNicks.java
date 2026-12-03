package ru.sink_q.ppltrades.sign;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Строка с владельцем таблички: один ник («Steve_01», «☀ Silphy08 ☀») или несколько через «&», «/», «,», «+»
 * («snrGID & GIDCORP»): так подписываются соавторы одной бочки. Чистая логика без Minecraft.
 */
public final class SignNicks {
    private static final Pattern ONE = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Pattern SEPARATOR = Pattern.compile("\\s*[&/,+]\\s*");
    private static final Pattern DECOR = Pattern.compile("^[^A-Za-z0-9_]+|[^A-Za-z0-9_]+$");

    private SignNicks() {
    }

    /** Ники из строки или пустой список, если это не строка владельцев («100 алм», «Арт за 5»). */
    public static List<String> parse(String line) {
        if (line == null) {
            return List.of();
        }
        String text = DECOR.matcher(line.strip()).replaceAll("");
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        boolean hasName = false;
        for (String part : SEPARATOR.split(text, -1)) {
            String nick = DECOR.matcher(part).replaceAll("");
            if (!ONE.matcher(nick).matches()) {
                return List.of();
            }
            hasName |= nick.chars().anyMatch(c -> !Character.isDigit(c));
            out.add(nick);
        }
        // «100» или «5 / 10» — цена или количество, а не ники
        return hasName ? List.copyOf(out) : List.of();
    }

    /** Владельцы строкой «ник1 &amp; ник2» или null, если в строке не ники. */
    public static String seller(String line) {
        List<String> nicks = parse(line);
        return nicks.isEmpty() ? null : String.join(" & ", nicks);
    }
}
