package com.bymatej.siege.ai;

import java.util.List;

/**
 * Decides whether a mob may jump down a ledge - from a tree top, a roof or a
 * cliff - and which edge it takes. A mob jumps when the fall does not kill
 * it, and it prefers the landing that brings it closest to its goal. Pure
 * logic without Bukkit types so that it can be unit tested.
 */
public final class FallRisk {
    /** The health a mob must have left after the landing. */
    public static final double MIN_HEALTH_LEFT = 1.0;

    /**
     * A possible landing.
     *
     * @param fall the blocks the mob falls
     * @param soft true for a landing in water, which takes no damage
     * @param hazard true for lava, fire, cactus and the like: never taken
     * @param goalDistance how far the landing is from the goal
     */
    public record Landing(double fall, boolean soft, boolean hazard, double goalDistance) { }

    private FallRisk() { }

    /**
     * The fall damage a mob takes, like vanilla calculates it: the blocks
     * beyond the safe fall distance, times the damage multiplier.
     */
    public static double damage(double fall, double safeFallDistance, double multiplier) {
        if (fall <= safeFallDistance) return 0.0;
        return Math.ceil((fall - safeFallDistance) * Math.max(0.0, multiplier));
    }

    /** True when the mob survives the landing with health to spare. */
    public static boolean survivable(Landing landing, double health,
                                     double safeFallDistance, double multiplier) {
        if (landing.hazard()) return false;
        if (landing.soft()) return true;
        return health - damage(landing.fall(), safeFallDistance, multiplier) >= MIN_HEALTH_LEFT;
    }

    /**
     * Picks the landing the mob jumps to: a survivable one that brings it
     * closest to its goal; the damage taken breaks a tie.
     *
     * @return the index of the landing, or -1 when no landing is safe
     */
    public static int pick(List<Landing> landings, double health,
                           double safeFallDistance, double multiplier) {
        int best = -1;
        double bestScore = Double.MAX_VALUE;
        for (int i = 0; i < landings.size(); i++) {
            Landing landing = landings.get(i);
            if (!survivable(landing, health, safeFallDistance, multiplier)) continue;
            double hurt = landing.soft() ? 0.0 : damage(landing.fall(), safeFallDistance, multiplier);
            double score = landing.goalDistance() + hurt * 0.5;
            if (score < bestScore) {
                bestScore = score;
                best = i;
            }
        }
        return best;
    }
}
