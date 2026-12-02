package ru.sink_q.ppltrades.price;

import ru.sink_q.ppltrades.price.AvatarCache.Outcome;

import java.util.List;
import java.util.UUID;

/** Политика кеша аватаров комментариев и адрес запроса (запускается из ApiTransportTest). */
final class AvatarCacheTest {
    private AvatarCacheTest() {
    }

    static void run() {
        UUID id = UUID.fromString("069A79F4-44E9-4726-A5BE-FCA90E38AAF5");
        check("/v1/comments/avatar/069a79f444e94726a5befca90e38aaf5".equals(PriceApi.avatarPath(id)),
                "avatar path must be lowercase hex without dashes");

        long t = 1_000_000L;
        var cache = new AvatarCache<String>(2);
        check(cache.claim(id, t), "first lookup starts a request");
        check(!cache.claim(id, t), "in-flight request is not duplicated");
        check(cache.get(id) == null, "nothing to draw while loading");
        check(cache.complete(id, Outcome.FOUND, "a", t).isEmpty(), "nothing released on first success");
        check("a".equals(cache.get(id)) && !cache.claim(id, t + 10 * AvatarCache.MISSING_TTL_MS),
                "a loaded face stays cached");

        UUID missing = new UUID(1, 1);
        check(cache.claim(missing, t), "missing: first request");
        cache.complete(missing, Outcome.MISSING, null, t);
        check(!cache.claim(missing, t + AvatarCache.MISSING_TTL_MS - 1), "404 is cached negatively");
        check(cache.claim(missing, t + AvatarCache.MISSING_TTL_MS), "404 expires");
        cache.complete(missing, Outcome.FAILED, null, t);
        check(!cache.claim(missing, t + AvatarCache.RETRY_MS - 1) && cache.claim(missing, t + AvatarCache.RETRY_MS),
                "errors retry after the short delay");
        cache.complete(missing, Outcome.MISSING, null, t + AvatarCache.RETRY_MS);

        // ёмкость 2: третья запись вытесняет самую давнюю (missing — к id обращались позже)
        cache.get(id);
        UUID third = new UUID(3, 3);
        check(cache.claim(third, t), "third: request");
        List<String> released = cache.complete(third, Outcome.FOUND, "c", t);
        check(released.isEmpty() && cache.size() == 2 && "a".equals(cache.get(id)),
                "negative entry evicted first, nothing to release: " + released);
        UUID fourth = new UUID(4, 4);
        check(cache.claim(fourth, t), "fourth: request");
        released = cache.complete(fourth, Outcome.FOUND, "d", t);
        // id показывали (get) позже, чем third: вытесняется third
        check(released.equals(List.of("c")) && cache.get(third) == null && "a".equals(cache.get(id))
                        && cache.size() == 2, "least recently drawn texture must be released: " + released);

        // опоздавший ответ после очистки записи освобождается сразу
        check(cache.complete(new UUID(9, 9), Outcome.FOUND, "late", t).equals(List.of("late")),
                "unexpected result must be released");

        // сервер недоступен: пауза для всех аватаров, затем повтор
        var down = new AvatarCache<String>(8);
        UUID a = new UUID(5, 5), b = new UUID(6, 6);
        check(down.claim(a, t), "down: request");
        down.complete(a, Outcome.UNREACHABLE, null, t);
        check(!down.claim(b, t + 1), "unreachable backend pauses other heads");
        check(down.claim(b, t + AvatarCache.RETRY_MS) && down.claim(a, t + AvatarCache.RETRY_MS),
                "requests resume after the pause");
        System.out.println("AvatarCacheTest: OK");
    }

    private static void check(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
