package ru.sink_q.ppltrades;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import ru.sink_q.ppltrades.PpltradesConfig.SearchCommandHandler;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public final class SignSearchCommandsTest {
    public static void main(String[] args) throws Exception {
        if (new PpltradesConfig().searchCommandHandler != SearchCommandHandler.AUTO) {
            throw new AssertionError("AUTO must own the command by default");
        }
        for (var handler : SearchCommandHandler.values()) {
            for (boolean tradingWorld : List.of(false, true)) {
                for (boolean installed : List.of(false, true)) {
                    for (boolean registered : List.of(false, true)) {
                        if (registered && !installed) {
                            continue;
                        }
                        for (String query : List.of("", "Камень [1+]", "слово другое")) {
                            checkCommand(handler, tradingWorld, installed, registered, query);
                        }
                    }
                }
            }
        }
        var partial = new CommandDispatcher<Object>();
        partial.register(LiteralArgumentBuilder.<Object>literal("signsearch").executes(ctx -> 1));
        if (SignSearchCommands.executeRegistered(partial, new Object(), "signsearch stone",
                () -> { throw new AssertionError("Executed an unavailable argument handler"); },
                error -> { throw new AssertionError(error); })) {
            throw new AssertionError("An unavailable argument handler must fall back locally");
        }
        itemEntryPoints();
    }

    private static void itemEntryPoints() {
        PpltradesConfig config = PpltradesConfig.get();
        config.searchCommandHandler = SearchCommandHandler.POCHATOK;
        AtomicInteger started = new AtomicInteger();
        AtomicInteger screenClosed = new AtomicInteger();
        String mask = SignSearchMask.build("dried_ghast", null, "Dried Ghast", List.of("особый гаст"));
        boolean accepted = SignSearch.launchItemSearch(mask, query -> {
            if (!java.util.regex.Pattern.compile(query).matcher("особый\nгаст").find()) {
                throw new AssertionError("Item entry points did not forward the existing search mask");
            }
            started.incrementAndGet();
            return true; // Search launched, the scanner has not produced any results yet.
        }, screenClosed::incrementAndGet);
        if (!accepted || started.get() != 1 || screenClosed.get() != 1
                || SignSearch.launchItemSearch(mask, query -> false, screenClosed::incrementAndGet)
                || screenClosed.get() != 1) {
            throw new AssertionError("Item actions must use the local search and close only after a successful launch");
        }
    }

    private static void checkCommand(SearchCommandHandler handler, boolean tradingWorld, boolean installed,
                                     boolean registered, String query) throws Exception {
        CommandDispatcher<Object> dispatcher = new CommandDispatcher<>();
        List<String> own = new ArrayList<>();
        List<String> pochatok = new ArrayList<>();
        AtomicInteger masks = new AtomicInteger();
        AtomicInteger delegated = new AtomicInteger();
        Object source = new Object();
        if (registered) {
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("signsearch")
                    .executes(ctx -> record(pochatok, ""))
                    .then(RequiredArgumentBuilder.<Object, String>argument("query", StringArgumentType.greedyString())
                            .executes(ctx -> record(pochatok, StringArgumentType.getString(ctx, "query")))));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("signsearchmask")
                    .then(RequiredArgumentBuilder.<Object, String>argument("mask", StringArgumentType.greedyString())
                            .executes(ctx -> masks.incrementAndGet())));
        }
        java.util.function.Predicate<String> delegate = command -> installed && SignSearchCommands.executeRegistered(
                dispatcher, source, command, delegated::incrementAndGet, error -> { throw new AssertionError(error); });
        String input = "signsearch" + (query.isEmpty() ? "  " : "   " + query + " ");
        boolean consumed = SignSearchCommands.route(input, handler, tradingWorld, delegate, own::add);
        boolean expectedPochatok = registered && (handler == SearchCommandHandler.POCHATOK
                || handler == SearchCommandHandler.AUTO && !tradingWorld);
        if (!consumed || !own.equals(expectedPochatok ? List.of() : List.of(query))
                || !pochatok.equals(expectedPochatok ? List.of(query) : List.of())
                || delegated.get() != (expectedPochatok ? 1 : 0)) {
            throw new AssertionError("Expected exactly one local handler for " + input + " / " + handler
                    + " / " + installed + " / " + registered);
        }
        String mask = "signsearchmask (?iu)камен";
        if (SignSearchCommands.route(mask, handler, tradingWorld, delegate, own::add)
                || SignSearchCommands.route("signsearch-other", handler, tradingWorld, delegate, own::add)) {
            throw new AssertionError("Intercepted a different command");
        }
        if (registered && (dispatcher.execute(mask, source) != 1 || masks.get() != 1)) {
            throw new AssertionError("Pochatok's mask handler was changed");
        }
    }

    private static int record(List<String> queries, String value) {
        queries.add(value);
        return 1;
    }
}
