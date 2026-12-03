package ru.sink_q.ppltrades.price;

import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Пауза перед повторной отправкой отчётов после 429/5xx/ошибки связи: 15 с, 30, 60 … до 10 мин.
 * {@code Retry-After} сервера соблюдается (до часа). Полная пачка в очереди паузу не обходит;
 * успешная отправка её сбрасывает. Время в мс; методы потокобезопасны (игровой и сетевой потоки).
 */
public final class FlushBackoff {
    static final long FIRST_DELAY_MS = 15_000L;
    static final long MAX_DELAY_MS = 10 * 60_000L;
    static final long MAX_RETRY_AFTER_MS = 60 * 60_000L;

    private int failures;
    private long blockedUntilMs;

    public synchronized boolean ready(long nowMs) {
        return nowMs >= blockedUntilMs;
    }

    public synchronized long blockedUntilMs() {
        return blockedUntilMs;
    }

    public synchronized void onSuccess() {
        failures = 0;
        blockedUntilMs = 0;
    }

    /** @param retryAfterMs пауза из {@code Retry-After} или null */
    public synchronized long onFailure(long nowMs, Long retryAfterMs) {
        long delay = FIRST_DELAY_MS << Math.min(failures, 16);
        delay = Math.min(delay, MAX_DELAY_MS);
        if (retryAfterMs != null && retryAfterMs > 0) {
            delay = Math.max(delay, Math.min(retryAfterMs, MAX_RETRY_AFTER_MS));
        }
        if (failures < Integer.MAX_VALUE) {
            failures++;
        }
        blockedUntilMs = nowMs + delay;
        return delay;
    }

    /** {@code Retry-After}: секунды или HTTP-дата; null, если заголовка нет или он некорректен. */
    static Long parseRetryAfter(String value, long nowEpochMs) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String v = value.trim();
        if (v.chars().allMatch(Character::isDigit)) {
            try {
                return Math.multiplyExact(Long.parseLong(v), 1000L);
            } catch (ArithmeticException | NumberFormatException e) {
                return MAX_RETRY_AFTER_MS;
            }
        }
        try {
            long at = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
            return Math.max(0L, at - nowEpochMs);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
