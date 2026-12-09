package ru.sink_q.ppltrades.exchange;

import java.util.ArrayList;
import java.util.List;

/** Pixel-aware contiguous OHLC buckets: zooming out must never lose a wick or volume. */
public final class ExchangeChart {
    private ExchangeChart() {}

    public record Window(List<PaperData.Candle> candles, int firstTick, int sourceCount,
                         double low, double high, long maxVolume) {
        public int index(double x, int plotX, int plotWidth) {
            return Math.clamp((int) ((x - plotX) * candles.size() / Math.max(1, plotWidth)), 0, candles.size() - 1);
        }
        public int tick(int bucket) {
            return firstTick + (bucket + 1) * sourceCount / candles.size();
        }
    }

    public static Window window(List<PaperData.Candle> source, int range, int pixels) {
        if (source.isEmpty()) throw new IllegalArgumentException("Empty candle series");
        int length = Math.min(Math.max(1, range), source.size());
        int count = Math.min(length, Math.max(1, pixels / 5));
        int start = source.size() - length;
        List<PaperData.Candle> result = new ArrayList<>(count);
        long min = Long.MAX_VALUE, max = 0, maxVolume = 0;
        for (int i = 0; i < count; i++) {
            int first = start + i * length / count, end = start + (i + 1) * length / count;
            long high = 0, low = Long.MAX_VALUE, volume = 0;
            for (int j = first; j < end; j++) {
                var c = source.get(j);
                high = Math.max(high, c.high());
                low = Math.min(low, c.low());
                volume += c.volume();
            }
            var candle = new PaperData.Candle(source.get(first).open(), high, low, source.get(end - 1).close(), volume);
            result.add(candle);
            min = Math.min(min, low);
            max = Math.max(max, high);
            maxVolume = Math.max(maxVolume, volume);
        }
        double padding = Math.max(2, (max - min) * .14);
        return new Window(List.copyOf(result), start, length, Math.max(0, min - padding), max + padding, maxVolume);
    }
}
