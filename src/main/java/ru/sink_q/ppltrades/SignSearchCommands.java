package ru.sink_q.ppltrades;

import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.command.v2.FabricClientCommandSource;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.price.PriceApi;
import ru.sink_q.ppltrades.PpltradesConfig.SearchCommandHandler;
import ru.sink_q.ppltrades.sign.SignSearchWorld;

import java.util.function.Consumer;
import java.util.function.Predicate;

public final class SignSearchCommands {
    private static final String COMMAND = "signsearch";

    private SignSearchCommands() {}

    static void register() {
        if (!pochatokLoaded()) {
            ClientCommandRegistrationCallback.EVENT.register((dispatcher, access) -> dispatcher.register(
                    ClientCommands.literal(COMMAND)
                            .executes(ctx -> SignSearch.searchText(""))
                            .then(ClientCommands.argument("query", StringArgumentType.greedyString())
                                    .executes(ctx -> SignSearch.searchText(StringArgumentType.getString(ctx, "query"))))));
        }
    }

    public static boolean handle(ClientPacketListener connection, String input) {
        SearchCommandHandler handler = PpltradesConfig.get().searchCommandHandler;
        boolean tradingWorld = handler != SearchCommandHandler.AUTO || (PepeLand.isConnected()
                && PriceApi.isTradingWorld(PepeLand.worldId()));
        return route(input, handler, tradingWorld,
                command -> pochatokLoaded() && runPochatok(connection, command), SignSearch::searchText);
    }

    static boolean route(String input, SearchCommandHandler handler, boolean tradingWorld,
                         Predicate<String> delegate, Consumer<String> own) {
        if (!input.startsWith(COMMAND)) {
            return false;
        }
        int end = COMMAND.length();
        if (input.length() > end && !Character.isWhitespace(input.charAt(end))) {
            return false;
        }
        String query = input.substring(end).strip();
        String command = query.isEmpty() ? COMMAND : COMMAND + " " + query;
        boolean preferPochatok = handler == SearchCommandHandler.POCHATOK
                || handler == SearchCommandHandler.AUTO && !tradingWorld;
        if (!preferPochatok || !delegate.test(command)) {
            own.accept(query);
        }
        return true;
    }

    private static boolean runPochatok(ClientPacketListener connection, String command) {
        var dispatcher = ClientCommands.getActiveDispatcher();
        FabricClientCommandSource source = (FabricClientCommandSource) connection.getSuggestionsProvider();
        return executeRegistered(dispatcher, source, command, SignSearchWorld::clear,
                ex -> source.sendError(Component.literal(ex.getMessage())));
    }

    static <S> boolean executeRegistered(CommandDispatcher<S> dispatcher, S source, String command, Runnable beforeRun,
                                         Consumer<CommandSyntaxException> reportError) {
        if (dispatcher == null || dispatcher.getRoot().getChild(COMMAND) == null) {
            return false;
        }
        var parsed = dispatcher.parse(command, source);
        if (parsed.getReader().canRead() || parsed.getContext().getLastChild().getCommand() == null) {
            return false;
        }
        beforeRun.run();
        try {
            dispatcher.execute(parsed);
        } catch (CommandSyntaxException ex) {
            reportError.accept(ex);
        }
        return true;
    }

    private static boolean pochatokLoaded() {
        return FabricLoader.getInstance().isModLoaded("pochatok");
    }
}
