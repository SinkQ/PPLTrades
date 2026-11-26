package ru.sink_q.ppltrades.compat.litematica;

/** Estimated PPLTrades price and reported supply for one material requirement. */
public record MaterialQuote(long needed, Double unitPrice, Long stock) {
    /** Estimated cost in diamonds; unavailable prices contribute no estimated cost. */
    public double cost() {
        return unitPrice == null ? 0.0 : needed * unitPrice;
    }

    /**
     * Whether reported supply is known to be insufficient. A missing stock value means unknown,
     * not sold out; zero means that the reports contained no observed listings.
     */
    public boolean shortage(long totalDemand) {
        return needed > 0 && stock != null && stock >= 0 && stock < totalDemand;
    }

    /**
     * Computes Litematica's requirement after inventory: multiplier 1 means the missing count
     * (placed items are already excluded), while larger multipliers scale the total requirement.
     */
    public static long needed(int total, int missing, int available, int multiplier) {
        long requirement = multiplier == 1 ? missing : (long) total * multiplier;
        return Math.max(0L, requirement - Math.max(0L, available));
    }
}
