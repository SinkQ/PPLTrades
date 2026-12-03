package ru.sink_q.ppltrades.sign;

import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.core.UUIDUtil;
import net.minecraft.resources.Identifier;
import net.minecraft.util.Util;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/** Reuse the server's player info when available and bound offline profile requests. */
final class SignSearchSkins {
    private static final int CAPACITY = 256;
    private static final int MAX_PENDING = 4;
    private static final LinkedHashMap<String, CompletableFuture<Identifier>> SKINS =
            new LinkedHashMap<>(16, 0.75f, true);

    private SignSearchSkins() {}

    static Identifier texture(Minecraft client, String seller) {
        var connection = client.getConnection();
        var player = connection == null ? null : connection.getPlayerInfoIgnoreCase(seller);
        if (player != null) {
            return player.getSkin().body().texturePath();
        }

        String key = seller.toLowerCase(Locale.ROOT);
        Identifier fallback = DefaultPlayerSkin.get(UUIDUtil.createOfflinePlayerUUID(key)).body().texturePath();
        var cached = SKINS.get(key);
        if (cached != null) {
            return cached.getNow(fallback);
        }
        if (SKINS.values().stream().filter(request -> !request.isDone()).limit(MAX_PENDING).count() >= MAX_PENDING) {
            return fallback;
        }
        var request = CompletableFuture
                .supplyAsync(() -> client.services().profileResolver().fetchByName(seller), Util.backgroundExecutor())
                .thenCompose(profile -> profile.map(client.getSkinManager()::get)
                        .orElseGet(() -> CompletableFuture.completedFuture(Optional.empty())))
                .thenApply(skin -> skin.map(value -> value.body().texturePath()).orElse(fallback))
                .exceptionally(error -> fallback);
        SKINS.put(key, request);
        if (SKINS.size() > CAPACITY) {
            // Keep pending requests in the cache so the limit also applies to a rapid sweep across many signs.
            var oldestFinished = SKINS.entrySet().iterator();
            while (oldestFinished.hasNext()) {
                if (oldestFinished.next().getValue().isDone()) {
                    oldestFinished.remove();
                    break;
                }
            }
        }
        return request.getNow(fallback);
    }
}
