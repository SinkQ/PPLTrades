package ru.sink_q.ppltrades;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.command.v2.ClientCommands;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.network.chat.Component;
import ru.sink_q.ppltrades.price.PriceApi;

import java.util.Locale;

/** This command is consumed by Fabric's client command dispatcher, not sent to the game server. */
final class SiteLoginCommand {
    private static boolean lookingUp;
    private static Runnable pendingFriendConfirmation;

    private SiteLoginCommand() {}

    static void register() {
        // Let the command close chat before opening the sharing confirmation.
        ClientTickEvents.END_CLIENT_TICK.register(mc -> {
            Runnable pending = pendingFriendConfirmation;
            pendingFriendConfirmation = null;
            if (pending != null && mc.gui.screen() == null) pending.run();
        });
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            var login = ClientCommands.literal("login");
            login.then(ClientCommands.argument("code", StringArgumentType.word())
                    .executes(context -> begin(StringArgumentType.getString(context, "code"))));
            var barrels = ClientCommands.literal("barrels").executes(context -> {
                ru.sink_q.ppltrades.shop.ShopScreen.requestOpen();
                return 1;
            });
            var friend = ClientCommands.literal("friend")
                    .executes(context -> friends("list", null))
                    .then(ClientCommands.literal("list").executes(context -> friends("list", null)))
                    .then(ClientCommands.literal("add").then(ClientCommands.argument("nick", StringArgumentType.word())
                            .executes(context -> friends("add", StringArgumentType.getString(context, "nick")))))
                    .then(ClientCommands.literal("remove").then(ClientCommands.argument("nick", StringArgumentType.word())
                            .executes(context -> friends("remove", StringArgumentType.getString(context, "nick")))));
            dispatcher.register(ClientCommands.literal("ppltrades").then(login).then(barrels).then(friend));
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

    private static final java.util.regex.Pattern NICK = java.util.regex.Pattern.compile("[A-Za-z0-9_]{3,16}");

    /**
     * «/ppltrades friend add Ник»: когда оба аккаунта добавили друг друга, «Мои бочки» каждого показывают и
     * бочки другого (второй аккаунт, совладелец). Запрос без ответа другой стороне ничего не открывает.
     */
    private static int friends(String action, String target) {
        Minecraft mc = Minecraft.getInstance();
        var player = mc.player;
        if (player == null) {
            return 0;
        }
        if (target != null && !NICK.matcher(target).matches()) {
            player.sendSystemMessage(friendLabel("invalid"));
            return 0;
        }
        if ("add".equals(action)) {
            if (target.equalsIgnoreCase(mc.getUser().getName())) {
                player.sendSystemMessage(friendLabel("self"));
                return 0;
            }
            var connection = mc.getConnection();
            pendingFriendConfirmation = () -> {
                if (mc.player != player || mc.getConnection() != connection) return;
                mc.gui.setScreen(new ConfirmScreen(yes -> {
                    mc.gui.setScreen(null);
                    if (yes && mc.player == player && mc.getConnection() == connection) sendFriendRequest(action, target);
                }, Component.translatable("ppltrades.friend.confirm", target), friendLabel("sharing"),
                        friendLabel("add"), Component.translatable("gui.cancel")));
            };
        } else {
            sendFriendRequest(action, target);
        }
        return 1;
    }

    private static void sendFriendRequest(String action, String target) {
        Minecraft mc = Minecraft.getInstance();
        var player = mc.player;
        com.google.gson.JsonObject body = null;
        if (target != null) {
            body = new com.google.gson.JsonObject();
            body.addProperty("name", target);
        }
        String path = target == null ? "/v1/shop/friends" : "/v1/shop/friends/" + action;
        PriceApi.shopRequest(path, body, (status, json) -> {
            if (mc.player != player) {
                return;
            }
            if (status != 200 || json == null) {
                player.sendSystemMessage(friendLabel(switch (status) {
                    case 401 -> "auth";
                    case 404 -> "unsupported";
                    case 429 -> "retry_later";
                    default -> "failed";
                }));
                return;
            }
            String result = ru.sink_q.ppltrades.util.Json.stringOrEmpty(json, "status");
            if (action.equals("add")) {
                player.sendSystemMessage(Component.translatable("ppltrades.friend." + switch (result) {
                    case "linked" -> "linked";
                    case "self" -> "self";
                    case "limit" -> "limit";
                    default -> "pending";
                }, target, mc.getUser().getName()));
            } else if (action.equals("remove")) {
                player.sendSystemMessage(Component.translatable(
                        ru.sink_q.ppltrades.util.Json.bool(json, "removed") ? "ppltrades.friend.removed"
                                : "ppltrades.friend.not_found", target));
            }
            player.sendSystemMessage(Component.translatable("ppltrades.friend.list",
                    names(json, "friends"), names(json, "pending")));
        });
    }

    private static String names(com.google.gson.JsonObject json, String field) {
        var array = ru.sink_q.ppltrades.util.Json.array(json, field);
        java.util.List<String> out = new java.util.ArrayList<>();
        if (array != null) {
            for (var element : array) {
                if (element.isJsonPrimitive() && NICK.matcher(element.getAsString()).matches()) {
                    out.add(element.getAsString());
                }
            }
        }
        return out.isEmpty() ? "—" : String.join(", ", out);
    }

    private static Component friendLabel(String key) {
        return Component.translatable("ppltrades.friend." + key);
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
