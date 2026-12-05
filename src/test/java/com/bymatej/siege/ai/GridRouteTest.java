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

    @Test void aSearchBudgetCannotReportAnUnvisitedGoalAsReached() {
        var route = GridRoute.search(new GridRoute.Cell(0, 0), new GridRoute.Cell(8, 0), 8, 2, c -> 1);
        assertNotNull(route);
        assertFalse(route.reached());
    }
}
