package com.bymatej.siege.ai;

/**
 * Independent fence recovery state. A jump is never evidence of a failed
 * entrance search, and its movement must not reset the retry timers.
 */
final class FenceRecovery {
    record Barrier(int x, int y, int z) { }

    private static final int SEARCH_INTERVAL = 8; // half-second control ticks
    private static final int JUMP_INTERVAL = 20;
    private Barrier barrier;
    private int searchWait;
    private int jumpWait;
    private boolean searchFailed;

    void tick() {
        if (searchWait > 0) searchWait--;
        if (jumpWait > 0) jumpWait--;
    }

    void observe(Barrier next) {
        if (!java.util.Objects.equals(barrier, next)) {
            barrier = next;
            searchWait = 0;
            searchFailed = false;
        }
    }

    boolean searchDue() {
        return barrier != null && searchWait == 0;
    }

    void searched(boolean foundRoute) {
        searchWait = SEARCH_INTERVAL;
        searchFailed = !foundRoute;
    }

    boolean mayJump() {
        return barrier != null && searchFailed && jumpWait == 0;
    }

    void jumpAttempted() {
        jumpWait = JUMP_INTERVAL;
        searchFailed = false;
    }
}
