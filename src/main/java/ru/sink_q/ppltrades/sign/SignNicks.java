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
    /** Украшения по краям: «☀», «[», «-». Буквы украшением не считаются: «Продавец Steve» — не ник. */
    private static final Pattern DECOR = Pattern.compile("^[^\\p{L}\\p{N}_]+|[^\\p{L}\\p{N}_]+$",
            Pattern.UNICODE_CHARACTER_CLASS);

    private SignNicks() {
    }

    /** Ники из строки или пустой список, если это не строка владельцев («100 алм», «Арт за 5»). */
    public static List<String> parse(String line) {
        if (line == null) {
            return List.of();
        }
        String text = stripDecor(line);
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        boolean hasName = false;
        for (String part : SEPARATOR.split(text, -1)) {
            String nick = nick(DECOR.matcher(part).replaceAll(""));
            if (nick == null) {
                return List.of();
            }
            hasName |= nick.chars().anyMatch(c -> !Character.isDigit(c));
            out.add(nick);
        }
        // «100» или «5 / 10» — цена или количество, а не ники
        return hasName ? List.copyOf(out) : List.of();
    }

    /** Игрок — один из владельцев: «Me/Friend» и «snrGID &amp; GIDCORP» принадлежат обоим. */
    public static boolean includes(String sellers, String player) {
        if (sellers == null || player == null) {
            return false;
        }
        for (String part : stripDecor(sellers).split("[&/,+\\s]+")) {
            if (part.equalsIgnoreCase(player)) {
                return true;
            }
        }
        return false;
    }

    /** A shop owner must be named on the seller line after the price. */
    public static boolean signedBy(List<String> lines, String player) {
        String sellers = null;
        for (int i = lines.size() - 1; i > 0; i--) {
            if (!lines.get(i).isBlank()) {
                sellers = seller(lines.get(i));
                break;
            }
        }
        if (!includes(sellers, player)) {
            return false;
        }
        var price = SignOfferParser.inspect(lines).first();
        return price != null && SignLint.parts(lines, price, null).nickLine() >= 0;
    }

    /**
     * Ник из части строки. Точки и прочие знаки иногда пишут прямо в ник («motherSatoru._»): тогда ником
     * считается единственное подходящее слово, а остальное должно быть одним «_».
     */
    private static String nick(String part) {
        if (ONE.matcher(part).matches()) {
            return part;
        }
        String found = null;
        for (String token : part.split("[^A-Za-z0-9_]+")) {
            if (token.isEmpty() || token.chars().allMatch(c -> c == '_')) {
                continue;
            }
            if (found != null || !ONE.matcher(token).matches()) {
                return null;
            }
            found = token;
        }
        return found;
    }

    /** Строка без украшений по краям. */
    public static String stripDecor(String line) {
        return DECOR.matcher(line.strip()).replaceAll("");
    }

    /** Владельцы строкой «ник1 &amp; ник2» или null, если в строке не ники. */
    public static String seller(String line) {
        List<String> nicks = parse(line);
        return nicks.isEmpty() ? null : String.join(" & ", nicks);
    }
}
