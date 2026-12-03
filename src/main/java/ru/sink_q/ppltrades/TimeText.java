package ru.sink_q.ppltrades;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;

/** Время для игрока — одни ключи перевода и одни пороги во всех окнах мода. */
public final class TimeText {
    private static final long MINUTE = 60;
    private static final long HOUR = 3600;
    private static final long DAY = 86_400;

    private TimeText() {
    }

    /** «только что», «5 мин назад», «3 ч назад», «2 дн назад». */
    public static MutableComponent ago(long seconds) {
        seconds = Math.max(0, seconds);
        if (seconds < MINUTE) {
            return Component.translatable("ppltrades.time.ago.now");
        }
        return Component.translatable("ppltrades.time.ago", duration(seconds));
    }

    /** {@link #ago(long)} для момента в секундах Unix. */
    public static MutableComponent agoSince(long epochSeconds) {
        return ago(System.currentTimeMillis() / 1000 - epochSeconds);
    }

    /** Коротко, для таблиц: «5 мин», «3 ч», «2 дн» (меньше минуты — «1 мин»). */
    public static MutableComponent duration(long seconds) {
        seconds = Math.max(0, seconds);
        if (seconds < HOUR) {
            return Component.translatable("ppltrades.time.min", Math.max(1, seconds / MINUTE));
        }
        if (seconds < DAY) {
            return Component.translatable("ppltrades.time.hour", seconds / HOUR);
        }
        return Component.translatable("ppltrades.time.day", seconds / DAY);
    }
}
