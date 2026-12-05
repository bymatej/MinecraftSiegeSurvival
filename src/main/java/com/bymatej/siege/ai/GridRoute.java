package com.bymatej.siege.ai;

import java.util.*;
import java.util.function.ToDoubleFunction;

/** Bounded, deterministic, same-level A* shared by walking and breaching. */
final class GridRoute {
    record Cell(int x, int z) { }
    record Search(List<Cell> path, boolean reached) { }
    private record Candidate(Cell cell, double cost, double estimated) { }
    private static final int[][] DIRS = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};

    private GridRoute() { }

    /** Costs must be at least one for traversable cells, infinity for blocked cells.
     * Returns the best partial path if the destination cannot be reached. */
    static Search search(Cell start, Cell target, int range, int budget,
                         ToDoubleFunction<Cell> traverseCost) {
        PriorityQueue<Candidate> open = new PriorityQueue<>(Comparator.comparingDouble(Candidate::estimated));
        Map<Cell, Double> score = new HashMap<>();
        Map<Cell, Cell> previous = new HashMap<>();
        score.put(start, 0d);
        open.add(new Candidate(start, 0, heuristic(start, target)));
        Cell best = start;
        int visited = 0;
        while (!open.isEmpty() && visited++ < budget) {
            Candidate node = open.poll();
            if (node.cost() > score.getOrDefault(node.cell(), Double.POSITIVE_INFINITY)) continue;
            Cell here = node.cell();
            if (heuristic(here, target) < heuristic(best, target)) best = here;
            if (here.equals(target)) { best = here; break; }
            for (int[] direction : DIRS) {
                Cell next = new Cell(here.x() + direction[0], here.z() + direction[1]);
                if (Math.abs(next.x() - start.x()) > range
                        || Math.abs(next.z() - start.z()) > range) continue;
                double cost = traverseCost.applyAsDouble(next);
                if (!Double.isFinite(cost)) continue;
                double tentative = node.cost() + cost;
                if (tentative >= score.getOrDefault(next, Double.POSITIVE_INFINITY)) continue;
                score.put(next, tentative);
                previous.put(next, here);
                open.add(new Candidate(next, tentative, tentative + heuristic(next, target)));
            }
        }
        if (best.equals(start)) return null;
        List<Cell> path = new ArrayList<>();
        for (Cell cell = best; cell != null; cell = previous.get(cell)) {
            path.add(cell);
            if (cell.equals(start)) break;
        }
        Collections.reverse(path);
        return new Search(List.copyOf(path), best.equals(target));
    }

    private static double heuristic(Cell a, Cell b) {
        return Math.abs(a.x() - b.x()) + Math.abs(a.z() - b.z());
    }
}
