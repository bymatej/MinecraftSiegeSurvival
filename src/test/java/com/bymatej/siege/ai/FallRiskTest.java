package com.bymatej.siege.ai;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class FallRiskTest {
    private static FallRisk.Landing ground(double fall, double goalDistance) {
        return new FallRisk.Landing(fall, false, false, goalDistance);
    }

    @Test void aShortFallDoesNoDamage() {
        assertEquals(0.0, FallRisk.damage(3.0, 3.0, 1.0));
        assertEquals(0.0, FallRisk.damage(1.5, 3.0, 1.0));
    }

    @Test void theDamageGrowsWithTheBlocksBeyondTheSafeDistance() {
        assertEquals(1.0, FallRisk.damage(3.5, 3.0, 1.0));
        assertEquals(5.0, FallRisk.damage(8.0, 3.0, 1.0));
        assertEquals(10.0, FallRisk.damage(8.0, 3.0, 2.0));
    }

    @Test void aMobJumpsOffATreeWhenItSurvives() {
        // A zombie with 20 health falls 8 blocks: 5 damage.
        assertTrue(FallRisk.survivable(ground(8, 0), 20, 3, 1));
    }

    @Test void aMobDoesNotJumpToItsDeath() {
        // 25 blocks: 22 damage kills a 20 health zombie.
        assertFalse(FallRisk.survivable(ground(25, 0), 20, 3, 1));
        // A hurt mob is careful: 4 health, 8 blocks = 5 damage.
        assertFalse(FallRisk.survivable(ground(8, 0), 4, 3, 1));
        // Exactly one health point has to be left.
        assertTrue(FallRisk.survivable(ground(8, 0), 6, 3, 1));
    }

    @Test void waterIsASoftLandingAndLavaIsNeverTaken() {
        assertTrue(FallRisk.survivable(new FallRisk.Landing(40, true, false, 0), 1, 3, 1));
        assertFalse(FallRisk.survivable(new FallRisk.Landing(2, false, true, 0), 20, 3, 1));
    }

    @Test void theLandingClosestToTheGoalIsTaken() {
        List<FallRisk.Landing> landings = List.of(ground(4, 10), ground(4, 3), ground(4, 6));
        assertEquals(1, FallRisk.pick(landings, 20, 3, 1));
    }

    @Test void aDeadlyLandingIsSkippedEvenWhenItIsCloser() {
        List<FallRisk.Landing> landings = List.of(ground(30, 1), ground(6, 5));
        assertEquals(1, FallRisk.pick(landings, 20, 3, 1));
    }

    @Test void noSafeLandingMeansTheMobStays() {
        List<FallRisk.Landing> landings = List.of(ground(30, 1),
                new FallRisk.Landing(2, false, true, 1));
        assertEquals(-1, FallRisk.pick(landings, 20, 3, 1));
        assertEquals(-1, FallRisk.pick(List.of(), 20, 3, 1));
    }
}
