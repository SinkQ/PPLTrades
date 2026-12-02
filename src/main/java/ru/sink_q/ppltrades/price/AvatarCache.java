package ru.sink_q.ppltrades.price;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Политика кеша аватаров авторов комментариев (без Minecraft, чтобы проверялась отдельно): ограниченный LRU
 * готовых значений, отрицательный кеш для «своего скина нет» (404), повтор после ошибки/занятости и
 * общая пауза, если бэкенд не отвечает вовсе. Повторный запрос того же UUID, пока первый в пути, не
 * создаётся. Значения, которые надо освободить (вытесненные или опоздавшие), возвращаются вызывающему.
 * Не потокобезопасен: только из одного (игрового) потока.
 */
public final class AvatarCache<V> {
    /** Своего скина нет: стандартный скин, повторно спросить не раньше чем через 5 минут. */
    public static final long MISSING_TTL_MS = 5 * 60_000L;
    /** Ошибка, 503 или битая картинка у одного аватара: повтор через 30 секунд. */
    public static final long RETRY_MS = 30_000L;

    public enum Outcome {
        /** Картинка получена и принята (значение передаётся). */
        FOUND,
        /** 404: своего скина нет. */
        MISSING,
        /** 503, другой статус или картинка не прочиталась. */
        FAILED,
        /** Сервер не ответил ни одним маршрутом: пауза для всех аватаров. */
        UNREACHABLE
    }

    private enum State { LOADING, READY, MISSING, FAILED }

    private static final class Entry<V> {
        State state = State.LOADING;
        V value;
        long until;
    }

    private final int capacity;
    private final Map<UUID, Entry<V>> entries = new LinkedHashMap<>(16, 0.75f, true);
    private long pausedUntil;

    public AvatarCache(int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("capacity");
        }
        this.capacity = capacity;
    }

    /** Готовое значение или null (загрузка, нет скина, ошибка — рисовать стандартный скин). */
    public V get(UUID id) {
        Entry<V> entry = entries.get(id);
        return entry != null && entry.state == State.READY ? entry.value : null;
    }

    /**
     * Нужно ли сейчас запросить аватар. true — запрос отмечен как начатый, вызывающий обязан затем вызвать
     * {@link #complete}. false — уже есть, уже в пути, ещё действует отрицательный кеш или общая пауза.
     */
    public boolean claim(UUID id, long now) {
        Entry<V> entry = entries.get(id);
        if (entry != null && (entry.state == State.READY || entry.state == State.LOADING || now < entry.until)) {
            return false;
        }
        if (now < pausedUntil) {
            return false;
        }
        if (entry == null) {
            entry = new Entry<>();
            entries.put(id, entry);
        }
        entry.state = State.LOADING;
        entry.value = null;
        entry.until = 0;
        return true;
    }

    /**
     * Итог запроса, начатого {@link #claim}. Возвращает значения, которые больше не хранятся и должны быть
     * освобождены: вытесненные сверх ёмкости, а также само {@code value}, если запрос уже не ожидался
     * (запись вытеснили или кеш очищен).
     */
    public List<V> complete(UUID id, Outcome outcome, V value, long now) {
        List<V> released = new ArrayList<>();
        Entry<V> entry = entries.get(id);
        if (entry == null || entry.state != State.LOADING) {
            if (value != null) {
                released.add(value);
            }
            return released;
        }
        switch (outcome) {
            case FOUND -> {
                if (value == null) {
                    throw new IllegalArgumentException("FOUND without value");
                }
                entry.state = State.READY;
                entry.value = value;
            }
            case MISSING -> {
                entry.state = State.MISSING;
                entry.until = now + MISSING_TTL_MS;
            }
            case FAILED, UNREACHABLE -> {
                entry.state = State.FAILED;
                entry.until = now + RETRY_MS;
                if (outcome == Outcome.UNREACHABLE) {
                    pausedUntil = Math.max(pausedUntil, now + RETRY_MS);
                }
            }
        }
        if (outcome != Outcome.FOUND && value != null) {
            released.add(value);
        }
        evict(id, released);
        return released;
    }

    /** Сколько записей (включая загрузки и отрицательные). */
    public int size() {
        return entries.size();
    }

    /** Самые давно использованные записи сверх ёмкости, кроме загружающихся и только что завершённой. */
    private void evict(UUID keep, List<V> released) {
        Iterator<Map.Entry<UUID, Entry<V>>> oldest = entries.entrySet().iterator();
        int excess = entries.size() - capacity;
        while (excess > 0 && oldest.hasNext()) {
            Map.Entry<UUID, Entry<V>> next = oldest.next();
            if (next.getValue().state == State.LOADING || next.getKey().equals(keep)) {
                continue;
            }
            if (next.getValue().value != null) {
                released.add(next.getValue().value);
            }
            oldest.remove();
            excess--;
        }
    }
}
