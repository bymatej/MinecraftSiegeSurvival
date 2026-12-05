package com.bymatej.siege.ai;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GridRouteTest {
    @Test void takesAnOffsetGateRatherThanCrossingTheFence() {
        var gate = new GridRoute.Cell(0, 3);
        var start = new GridRoute.Cell(-2, 0);
        var goal = new GridRoute.Cell(2, 0);
        var route = GridRoute.search(start, goal, 8, 800,
                c -> c.x() == 0 ? (c.equals(gate) ? 1.5 : Double.POSITIVE_INFINITY) : 1);
        assertNotNull(route);
        assertTrue(route.reached());
        assertTrue(route.path().contains(gate));
        assertEquals(goal, route.path().getLast());
    }

    @Test void leavesAUShapedEnclosureEvenWhenTheDetourInitiallyMovesAway() {
        var start = new GridRoute.Cell(0, 0);
        var goal = new GridRoute.Cell(0, -4);
        var route = GridRoute.search(start, goal, 8, 800, c -> {
            boolean wall = (c.z() == -1 && Math.abs(c.x()) <= 1)
                    || (Math.abs(c.x()) == 1 && c.z() >= -1 && c.z() <= 2);
            return wall ? Double.POSITIVE_INFINITY : 1;
        });
        assertNotNull(route);
        assertTrue(route.reached());
        assertTrue(route.path().contains(new GridRoute.Cell(0, 3)));
    }

    @Test void aCompletelyClosedFenceDoesNotProduceACompleteWalkRoute() {
        var route = GridRoute.search(new GridRoute.Cell(-2, 0), new GridRoute.Cell(2, 0), 8, 800,
                c -> c.x() == 0 ? Double.POSITIVE_INFINITY : 1);
        assertNotNull(route);
        assertFalse(route.reached());
    }

    @Test void selectsReachableLadderThroughOffsetGateInsteadOfCloserBlockedLadder() {
        var start = new GridRoute.Cell(-4, 0);
        var blocked = new GridRoute.Cell(-2, 0);
        var reachable = new GridRoute.Cell(3, 5);
        var gate = new GridRoute.Cell(0, 5);
        var route = GridRoute.searchAny(start, java.util.Map.of(blocked, 0.0, reachable, 1.0), 16, 800,
                c -> {
                    if (c.equals(blocked)) return Double.POSITIVE_INFINITY;
                    if (c.x() == 0) return c.equals(gate) ? 1.5 : Double.POSITIVE_INFINITY;
                    return 1;
                });
        assertNotNull(route);
        assertEquals(reachable, route.path().getLast());
        assertTrue(route.path().contains(gate));
    }

    @Test void choosesAnEntranceThatMovesAwayFromThePlayersHorizontalPosition() {
        var start = new GridRoute.Cell(0, 0);
        var entrance = new GridRoute.Cell(-10, 4);
        var route = GridRoute.searchAny(start, java.util.Map.of(entrance, 3.0), 16, 800, c -> 1);
        assertNotNull(route);
        assertEquals(entrance, route.path().getLast());
    }

    @Test void standingAtTheLadderEntranceIsAValidRoute() {
        var start = new GridRoute.Cell(0, 0);
        var route = GridRoute.searchAny(start, java.util.Map.of(start, 1.0), 16, 800, c -> 1);
        assertNotNull(route);
        assertEquals(java.util.List.of(start), route.path());
    }

    @Test void inaccessibleLadderDoesNotReturnAPartialRoute() {
        var route = GridRoute.searchAny(new GridRoute.Cell(-2, 0),
                java.util.Map.of(new GridRoute.Cell(2, 0), 0.0), 16, 800,
                c -> c.x() == 0 ? Double.POSITIVE_INFINITY : 1);
        assertNull(route);
    }

    @Test void reachesAnElevatedLadderEntranceThroughAGateAndAOneBlockStep() {
        var start = new GridRoute.AccessCell(-3, 0, 0);
        var gate = new GridRoute.AccessCell(0, 0, 2);
        var entrance = new GridRoute.AccessCell(3, 1, 2);
        var route = GridRoute.searchAccess(start, java.util.Map.of(entrance, 0.0), 16, 2, 800,
                (from, to) -> {
                    int ground = to.x() >= 2 ? 1 : 0;
                    if (to.y() != ground) return Double.POSITIVE_INFINITY;
                    if (to.x() == 0) return to.equals(gate) ? 1.5 : Double.POSITIVE_INFINITY;
                    return 1 + Math.abs(to.y() - from.y()) * 0.5;
                });
        assertFalse(route.isEmpty());
        assertTrue(route.contains(gate));
        assertEquals(entrance, route.getLast());
    }

    @Test void sameFloorFenceDetourCanUseAGateOnRaisedGround() {
        var start = new GridRoute.AccessCell(-2, 0, 0);
        var gate = new GridRoute.AccessCell(0, 1, 4);
        var target = new GridRoute.AccessCell(2, 0, 0);
        var route = GridRoute.searchAccess(start, java.util.Map.of(target, 0.0), 16, 2, 800,
                (from, to) -> {
                    int ground = to.z() >= 3 ? 1 : 0;
                    if (to.y() != ground) return Double.POSITIVE_INFINITY;
                    if (to.x() == 0) return to.equals(gate) ? 1.5 : Double.POSITIVE_INFINITY;
                    return 1 + Math.abs(to.y() - from.y()) * 0.5;
                });
        assertFalse(route.isEmpty());
        assertTrue(route.contains(gate));
        assertEquals(target, route.getLast());
    }

    @Test void cannotInventATwoBlockStepToReachALadder() {
        var start = new GridRoute.AccessCell(0, 0, 0);
        var entrance = new GridRoute.AccessCell(1, 2, 0);
        var route = GridRoute.searchAccess(start, java.util.Map.of(entrance, 0.0), 16, 2, 800,
                (from, to) -> to.equals(entrance) ? 1 : Double.POSITIVE_INFINITY);
        assertTrue(route.isEmpty());
    }

    @Test void aSearchBudgetCannotReportAnUnvisitedGoalAsReached() {
        var route = GridRoute.search(new GridRoute.Cell(0, 0), new GridRoute.Cell(8, 0), 8, 2, c -> 1);
        assertNotNull(route);
        assertFalse(route.reached());
    }
}
