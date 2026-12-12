package ru.sink_q.ppltrades;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.price.PriceApi;

import java.util.Locale;

/** This command is consumed by Fabric's client command dispatcher, not sent to the game server. */
final class SiteLoginCommand {
    private static boolean lookingUp;

    private SiteLoginCommand() {}

    static void register() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            var login = ClientCommands.literal("login");
            login.then(ClientCommands.argument("code", StringArgumentType.word())
                    .executes(context -> begin(StringArgumentType.getString(context, "code"))));
            var barrels = ClientCommands.literal("barrels").executes(context -> {
                ru.sink_q.ppltrades.shop.ShopScreen.requestOpen();
                return 1;
            });
            dispatcher.register(ClientCommands.literal("ppltrades").then(login).then(barrels));
        });
    }

    private static int begin(String rawCode) {
        Minecraft mc = Minecraft.getInstance();
        var player = mc.player;
        var connection = mc.getConnection();
        if (player == null || connection == null) {
            return 0;
        }
        String code = rawCode.toUpperCase(Locale.ROOT);
        if (!PriceApi.isSiteLoginCode(code)) {
            player.sendSystemMessage(label("invalid_code"));
            return 0;
        }
        if (lookingUp) {
            player.sendSystemMessage(label("checking"));
            return 0;
        }
        lookingUp = true;
        var previousScreen = mc.gui.screen();
        player.sendSystemMessage(label("checking"));
        java.util.function.BiConsumer<Integer, PriceApi.SiteLoginApproval> showApproval = (status, approval) -> {
            lookingUp = false;
            if (mc.player != player || mc.getConnection() != connection) {
                return;
            }
            if (status != 200 || approval == null) {
                player.sendSystemMessage(failure(status));
                return;
            }
            // The chat normally closes after submitting a command; don't replace an unrelated screen the player opened.
            if (mc.gui.screen() != null && mc.gui.screen() != previousScreen) {
                player.sendSystemMessage(label("screen_changed"));
                return;
            }
            var confirmation = new ConfirmScreen(yes -> {
                mc.gui.setScreen(null);
                if (mc.player != player || mc.getConnection() != connection) {
                    return;
                }
                if (!yes) {
                    player.sendSystemMessage(label("cancelled"));
                    return;
                }
                approval.approve(codeStatus -> {
                    if (mc.player == player && mc.getConnection() == connection) {
                        player.sendSystemMessage(codeStatus == 200 ? label("approved") : failure(codeStatus));
                    }
                });
            }, label("title"),
                    Component.translatable("ppltrades.login.confirm_body",
                            approval.nickname(), approval.origin(), approval.codeSuffix()),
                    label("confirm"), Component.translatable("gui.cancel")) {
                @Override
                public boolean isPauseScreen() {
                    return false;
                }
            };
            mc.gui.setScreen(confirmation);
        };
        PriceApi.inspectSiteLogin(code, showApproval);
        return 1;
    }

    private static Component failure(int status) {
        if (status == 404 || status == 410) {
            return Component.translatable("ppltrades.login.not_found", Minecraft.getInstance().getUser().getName());
        }
        return label(switch (status) {
            case 400 -> "invalid_code";
            case 401 -> "auth";
            case 403 -> "forbidden";
            case 409 -> "wrong_backend";
            case 429 -> "retry_later";
            case 501 -> "backend_unavailable";
            case 502 -> "backend_connection";
            case 503 -> "mojang_from_server";
            case 504 -> "mojang_connection";
            default -> "failed";
        });
    }

    private static Component label(String key) {
        return Component.translatable("ppltrades.login." + key);
    }
}
