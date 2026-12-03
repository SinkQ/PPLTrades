package ru.sink_q.ppltrades.shop;

/**
 * Когда спрашивать сервер о покупках ({@code GET /v1/shop/events}). Чистая логика без Minecraft, время в мс.
 * <ul>
 *     <li>{@link Mode#UNKNOWN}: сервер не сообщает, сколько бочек отслеживается (старый бэкенд), —
 *     умеренный опрос 120 с, после серии пустых ответов постепенно до 300 с;</li>
 *     <li>{@link Mode#ACTIVE}: есть бочки или непрочитанные события — тот же адаптивный опрос;</li>
 *     <li>{@link Mode#IDLE}: бочек нет — периодический опрос выключен, остаётся страховочная проверка
 *     раз в 30 мин. Опрос возобновляют ответ на отчёты ({@code shop.tracked > 0}), открытие своей бочки
 *     и экран «Мои бочки» с бочками.</li>
 * </ul>
 * Новое событие сбрасывает интервал к 120 с; ошибка откладывает следующую проверку на 5 мин.
 */
public final class ShopPollPolicy {
    public enum Mode { UNKNOWN, ACTIVE, IDLE }

    static final long FIRST_DELAY_MS = 10_000L;
    static final long BASE_INTERVAL_MS = 120_000L;
    static final long MAX_INTERVAL_MS = 300_000L;
    static final long BACKOFF_STEP_MS = 60_000L;
    /** Сколько пустых проверок подряд до начала замедления. */
    static final int EMPTY_BEFORE_BACKOFF = 3;
    static final long IDLE_SAFETY_MS = 30 * 60_000L;
    static final long ERROR_BACKOFF_MS = 5 * 60_000L;
    /** Минимальный зазор между проверками, вызванными извне (отчёты, своя бочка). */
    static final long MIN_GAP_MS = 30_000L;
    /** После открытия своей бочки: успеть закрыть её и отправить отчёт (сброс очереди раз в 15 с). */
    static final long OWN_BARREL_DELAY_MS = 45_000L;

    private Mode mode = Mode.UNKNOWN;
    private long nextAtMs;
    private long lastCheckAtMs = Long.MIN_VALUE / 2;
    private long errorUntilMs;
    private int emptyStreak;
    /** Непрочитанные события, которые прошлая проверка не смогла подтвердить (неизвестный вид и т.п.). */
    private int leftoverUnread;

    public ShopPollPolicy(long nowMs) {
        reset(nowMs);
    }

    /** Вход на сервер: одна проверка вскоре (покупки, пока игрока не было), режим ещё не известен. */
    public void reset(long nowMs) {
        mode = Mode.UNKNOWN;
        nextAtMs = nowMs + FIRST_DELAY_MS;
        lastCheckAtMs = Long.MIN_VALUE / 2;
        errorUntilMs = 0;
        emptyStreak = 0;
        leftoverUnread = 0;
    }

    public Mode mode() {
        return mode;
    }

    public long nextAtMs() {
        return nextAtMs;
    }

    public boolean due(long nowMs) {
        return nowMs >= nextAtMs;
    }

    /** Запрос отправлен. Страховка на случай, если ответ так и не придёт. */
    public void onCheckStarted(long nowMs) {
        lastCheckAtMs = nowMs;
        nextAtMs = nowMs + ERROR_BACKOFF_MS;
    }

    /** 401/404/сеть: повтор через 5 мин, как раньше. */
    public void onCheckFailed(long nowMs) {
        errorUntilMs = nowMs + ERROR_BACKOFF_MS;
        nextAtMs = errorUntilMs;
    }

    /**
     * @param events  сколько событий пришло
     * @param acked   сколько из них подтверждено (остальные останутся непрочитанными на сервере)
     * @param tracked {@code tracked} из ответа или null (сервер без этого поля)
     * @param unread  {@code unread} из ответа (до подтверждения) или null
     */
    public void onCheckResult(long nowMs, int events, int acked, Integer tracked, Integer unread) {
        errorUntilMs = 0;
        emptyStreak = events > 0 ? 0 : emptyStreak + 1;
        leftoverUnread = unread == null ? 0 : Math.max(0, unread - Math.max(0, acked));
        if (tracked == null) {
            mode = Mode.UNKNOWN;
        } else if (tracked > 0 || leftoverUnread > 0 || events > 0) {
            mode = Mode.ACTIVE;
        } else {
            mode = Mode.IDLE;
        }
        nextAtMs = nowMs + (mode == Mode.IDLE ? IDLE_SAFETY_MS : interval(emptyStreak));
    }

    /** Интервал опроса после {@code emptyStreak} пустых проверок подряд. */
    static long interval(int emptyStreak) {
        if (emptyStreak < EMPTY_BEFORE_BACKOFF) {
            return BASE_INTERVAL_MS;
        }
        long steps = emptyStreak - EMPTY_BEFORE_BACKOFF + 1L;
        return Math.min(MAX_INTERVAL_MS, BASE_INTERVAL_MS + steps * BACKOFF_STEP_MS);
    }

    /** Поле {@code shop} из ответа на {@code POST /v1/reports}. */
    public void onReportState(long nowMs, int tracked, int unread) {
        if (unread > leftoverUnread) {
            // Новая покупка уже на сервере — забираем сразу, не дожидаясь таймера.
            mode = Mode.ACTIVE;
            emptyStreak = 0;
            requestBy(nowMs, nowMs);
        } else if (tracked > 0) {
            if (mode != Mode.ACTIVE) {
                mode = Mode.ACTIVE;
                emptyStreak = 0;
                requestBy(nowMs, nowMs + BASE_INTERVAL_MS);
            }
        } else if (unread == 0 && mode == Mode.ACTIVE) {
            mode = Mode.IDLE;
            leftoverUnread = 0;
            nextAtMs = Math.max(nextAtMs, lastCheckAtMs + IDLE_SAFETY_MS);
        }
    }

    /** Игрок открыл бочку со своим ником на табличке. */
    public void onOwnBarrel(long nowMs) {
        if (mode == Mode.IDLE) {
            requestBy(nowMs, nowMs + OWN_BARREL_DELAY_MS);
        }
    }

    /** Экран «Мои бочки» загрузил список. */
    public void onShopLoaded(long nowMs, int barrels, int unread) {
        if (unread > leftoverUnread) {
            mode = Mode.ACTIVE;
            emptyStreak = 0;
            requestBy(nowMs, nowMs);
        } else if (barrels > 0 && mode == Mode.IDLE) {
            mode = Mode.ACTIVE;
            emptyStreak = 0;
            requestBy(nowMs, nowMs + BASE_INTERVAL_MS);
        }
    }

    /** Проверить не позже {@code atMs}, но не раньше паузы после прошлой проверки и не во время отката после ошибки. */
    private void requestBy(long nowMs, long atMs) {
        long earliest = Math.max(Math.max(nowMs, lastCheckAtMs + MIN_GAP_MS), errorUntilMs);
        nextAtMs = Math.min(nextAtMs, Math.max(atMs, earliest));
    }
}
