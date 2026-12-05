package com.bymatej.siege.ai;

import java.util.*;
import java.util.function.ToDoubleFunction;

/** Bounded, deterministic, same-level A* shared by walking and breaching. */
final class GridRoute {
    record Cell(int x, int z) { }
    record AccessCell(int x, int y, int z) { }
    private record AccessCandidate<T>(T cell, double cost) { }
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

    /**
     * Find a reachable entrance, not merely the geometrically nearest one.
     * Terminal penalties express the cost of the climb and remaining distance
     * from its exit. A closed gate can have a finite traversal cost.
     */
    static Search searchAny(Cell start, Map<Cell, Double> entrances, int range, int budget,
                            ToDoubleFunction<Cell> traverseCost) {
        List<Cell> path = accessSearch(start, entrances, budget, here -> {
            List<Cell> neighbors = new ArrayList<>(4);
            for (int[] direction : DIRS) {
                Cell next = new Cell(here.x() + direction[0], here.z() + direction[1]);
                if (Math.abs(next.x() - start.x()) <= range
                        && Math.abs(next.z() - start.z()) <= range) neighbors.add(next);
            }
            return neighbors;
        }, (from, to) -> traverseCost.applyAsDouble(to));
        return path.isEmpty() ? null : new Search(path, true);
    }

    /** A bounded approach to any ladder entrance, allowing one-block steps up/down.
     * The caller validates support, collision and doors for each transition. */
    static List<AccessCell> searchAccess(AccessCell start, Map<AccessCell, Double> entrances,
                                         int horizontalRange, int verticalRange, int budget,
                                         java.util.function.ToDoubleBiFunction<AccessCell, AccessCell> traverseCost) {
        return accessSearch(start, entrances, budget, here -> {
            List<AccessCell> neighbors = new ArrayList<>(12);
            for (int[] direction : DIRS) {
                for (int dy : new int[]{0, 1, -1}) {
                    AccessCell next = new AccessCell(here.x() + direction[0], here.y() + dy,
                            here.z() + direction[1]);
                    if (Math.abs(next.x() - start.x()) <= horizontalRange
                            && Math.abs(next.z() - start.z()) <= horizontalRange
                            && Math.abs(next.y() - start.y()) <= verticalRange) neighbors.add(next);
                }
            }
            return neighbors;
        }, traverseCost);
    }

    private static <T> List<T> accessSearch(T start, Map<T, Double> entrances, int budget,
                                            java.util.function.Function<T, List<T>> neighbors,
                                            java.util.function.ToDoubleBiFunction<T, T> traverseCost) {
        if (entrances.isEmpty()) return List.of();
        PriorityQueue<AccessCandidate<T>> open = new PriorityQueue<>(Comparator.comparingDouble(AccessCandidate::cost));
        Map<T, Double> score = new HashMap<>();
        Map<T, T> previous = new HashMap<>();
        score.put(start, 0d);
        open.add(new AccessCandidate<>(start, 0));
        T best = null;
        double bestScore = Double.POSITIVE_INFINITY;
        int visited = 0;
        while (!open.isEmpty() && visited++ < budget) {
            AccessCandidate<T> node = open.poll();
            if (node.cost() > score.getOrDefault(node.cell(), Double.POSITIVE_INFINITY)) continue;
            if (node.cost() >= bestScore) break;
            T here = node.cell();
            double penalty = entrances.getOrDefault(here, Double.POSITIVE_INFINITY);
            double total = node.cost() + penalty;
            if (total < bestScore) {
                best = here;
                bestScore = total;
            }
            for (T next : neighbors.apply(here)) {
                double cost = traverseCost.applyAsDouble(here, next);
                if (!Double.isFinite(cost)) continue;
                double tentative = node.cost() + cost;
                if (tentative >= score.getOrDefault(next, Double.POSITIVE_INFINITY)) continue;
                score.put(next, tentative);
                previous.put(next, here);
                open.add(new AccessCandidate<>(next, tentative));
            }
        }
        if (best == null) return List.of();
        List<T> path = new ArrayList<>();
        for (T cell = best; cell != null; cell = previous.get(cell)) path.add(cell);
        Collections.reverse(path);
        return List.copyOf(path);
    }

    private static double heuristic(Cell a, Cell b) {
        return Math.abs(a.x() - b.x()) + Math.abs(a.z() - b.z());
    }
}
