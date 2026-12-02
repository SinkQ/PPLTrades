package ru.sink_q.ppltrades;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;
import ru.sink_q.ppltrades.price.AvatarCache;
import ru.sink_q.ppltrades.price.AvatarCache.Outcome;
import ru.sink_q.ppltrades.price.PriceApi;

import java.util.UUID;

/**
 * Головы авторов комментариев: готовое лицо 8x8 (со слоем шляпы) с нашего бэкенда
 * ({@code /v1/comments/avatar/{uuid}}), как на сайте. Кеш общий для всех окон и живёт до выхода из игры.
 * <p>
 * Только бэкенд, без отката на сессионный сервер Mojang: Mojang медленный и ограничивает частоту, а если
 * недоступен наш бэкенд, то не загрузились и сами комментарии. В любой неудаче рисуется стандартный скин.
 * Только из игрового потока.
 */
final class CommentHeads {
    /** Текстура лица: квадрат {@code size}x{@code size} целиком. */
    record Head(Identifier texture, int size) {}

    private static final int CAPACITY = 256;
    private static final int MIN_SIZE = 8;
    private static final int MAX_SIZE = 64;
    private static final AvatarCache<Head> CACHE = new AvatarCache<>(CAPACITY);
    private static int serial;

    private CommentHeads() {
    }

    /**
     * Лицо автора или null (ещё грузится, своего скина нет, ошибка) — тогда рисовать стандартный скин.
     * При необходимости запускает загрузку; {@code source} — адрес бэкенда, отдавшего комментарий.
     */
    static Head get(UUID author, String source) {
        Head head = CACHE.get(author);
        if (head == null && CACHE.claim(author, System.currentTimeMillis())) {
            Minecraft mc = Minecraft.getInstance();
            PriceApi.fetchAvatar(author, source).whenComplete((avatar, error) -> mc.execute(() ->
                    finish(author, error != null || avatar == null ? new PriceApi.Avatar(0, null) : avatar)));
        }
        return head;
    }

    private static void finish(UUID author, PriceApi.Avatar avatar) {
        Head head = null;
        Outcome outcome = switch (avatar.status()) {
            case 200 -> {
                head = register(author, avatar.png());
                yield head == null ? Outcome.FAILED : Outcome.FOUND;
            }
            case 404 -> Outcome.MISSING;
            case 0 -> Outcome.UNREACHABLE;
            default -> Outcome.FAILED; // 503 (занят) и прочее
        };
        var manager = Minecraft.getInstance().getTextureManager();
        for (Head released : CACHE.complete(author, outcome, head, System.currentTimeMillis())) {
            manager.release(released.texture());
        }
    }

    private static Head register(UUID author, byte[] png) {
        if (png == null || png.length == 0) {
            return null;
        }
        NativeImage pixels = null;
        try {
            pixels = NativeImage.read(png);
            int size = pixels.getWidth();
            if (size != pixels.getHeight() || size < MIN_SIZE || size > MAX_SIZE) {
                pixels.close();
                return null;
            }
            Identifier id = Identifier.fromNamespaceAndPath(Ppltrades.MOD_ID,
                    "comment_head/" + author.toString().replace("-", "") + "_" + serial++);
            DynamicTexture texture = new DynamicTexture(() -> "PPLTrades comment head " + id, pixels);
            pixels = null; // теперь изображением владеет текстура
            Minecraft.getInstance().getTextureManager().register(id, texture);
            return new Head(id, size);
        } catch (Exception failure) {
            if (pixels != null) {
                pixels.close();
            }
            Ppltrades.LOGGER.debug("Не удалось прочитать аватар {}: {}", author, failure.toString());
            return null;
        }
    }
}
