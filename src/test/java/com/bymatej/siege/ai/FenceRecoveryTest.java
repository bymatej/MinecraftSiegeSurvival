package com.bymatej.siege.ai;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FenceRecoveryTest {
    private static final FenceRecovery.Barrier FENCE = new FenceRecovery.Barrier(1, 64, 0);

    @Test void detectingAFenceRequiresARealSearchBeforeJumping() {
        FenceRecovery recovery = new FenceRecovery();
        recovery.observe(FENCE);
        assertTrue(recovery.searchDue());
        assertFalse(recovery.mayJump());
        recovery.searched(true);
        assertFalse(recovery.mayJump(), "a reachable entrance wins over jumping");
    }

    @Test void failedSearchAllowsOneJumpNotAnEndlessHop() {
        FenceRecovery recovery = new FenceRecovery();
        recovery.observe(FENCE);
        recovery.searched(false);
        assertTrue(recovery.mayJump());
        recovery.jumpAttempted();
        assertFalse(recovery.mayJump());
        for (int i = 0; i < 8; i++) recovery.tick();
        assertTrue(recovery.searchDue(), "retry entrance search even after jumping");
        recovery.searched(false);
        assertFalse(recovery.mayJump(), "jump cooldown remains active");
        for (int i = 0; i < 12; i++) recovery.tick();
        assertTrue(recovery.mayJump());
    }

    @Test void aDifferentFenceNeedsItsOwnSearchAndCannotBypassJumpCooldown() {
        FenceRecovery recovery = new FenceRecovery();
        recovery.observe(FENCE);
        recovery.searched(false);
        recovery.jumpAttempted();
        recovery.observe(new FenceRecovery.Barrier(1, 64, 1));
        assertTrue(recovery.searchDue());
        assertFalse(recovery.mayJump());
        recovery.searched(false);
        assertFalse(recovery.mayJump());
        recovery.observe(null);
        assertFalse(recovery.searchDue());
        assertFalse(recovery.mayJump());
    }
}
