package com.bymatej.siege.ai;

import com.bymatej.siege.game.SiegeGame;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Mob;
import org.bukkit.inventory.ItemStack;

import java.util.*;
import com.bymatej.siege.ai.GridRoute.Cell;
import com.bymatej.siege.ai.GridRoute.AccessCell;
import com.bymatej.siege.ai.GridRoute.Search;

/**
 * Bounded, ground-level A* route around simple walls and through tool-compatible
 * openings. Vanilla navigation handles open terrain, terrain elevation and stairs.
 * This fallback is deliberately limited to same-level siege breaches: it cannot
 * excavate tunnels through mountains, bridge voids or solve arbitrary 3D mazes.
 */
public final class BreachPlanner {
    private static final int MAX_STEPS = 16;
    /**
     * The search has to be able to look at the whole area around the mob:
     * with a smaller budget it explores the cheap way around a wall and
     * gives up before it ever tries to break through it.
     */
    private static final int MAX_VISITED = 800;

    public record Plan(Location standHere, Block breakThis) { }

    private final SiegeGame game;

    public BreachPlanner(SiegeGame game) { this.game = game; }

    public Plan find(Mob mob, Location anchor) {
        return find(mob, anchor, false);
    }

    /**
     * Plans a route to the goal.
     *
     * @param desperate true when the mob may dig through anything, so stone
     *                  counts as a way out as well
     */
    public Plan find(Mob mob, Location anchor, boolean desperate) {
        Search search = search(mob, anchor, desperate, true, true);
        if (search == null) return null;
        List<Cell> path = search.path();
        World world = mob.getWorld();
        int floorY = mob.getLocation().getBlockY();
        Cell start = path.getFirst();
        // Walk to the next reachable segment; stop at the first mined obstruction.
        Cell preceding = start;
        for (int i = 1; i < path.size(); i++) {
            Cell cell = path.get(i);
            Block obstacle = obstruction(world, cell, floorY);
            if (obstacle != null) {
                if (!MiningPolicy.mayBreak(mob, obstacle, desperate)
                        || !game.insideDestruction(obstacle.getLocation())) return null;
                return new Plan(new Location(world, preceding.x() + .5, floorY, preceding.z() + .5), obstacle);
            }
            preceding = cell;
            if (i >= 4) break;
        }
        return new Plan(new Location(world, preceding.x() + .5, floorY, preceding.z() + .5), null);
    }

    /** A complete same-height, non-destructive route, including closed openable gates. */
    public List<Location> walkRoute(Mob mob, Location goal, boolean openDoors) {
        Search search = search(mob, goal, false, false, openDoors);
        if (search == null || !search.reached()) return List.of();
        int y = mob.getLocation().getBlockY();
        List<Location> route = new ArrayList<>();
        for (int i = 1; i < search.path().size(); i++) {
            Cell cell = search.path().get(i);
            route.add(new Location(mob.getWorld(), cell.x() + .5, y, cell.z() + .5));
        }
        return route;
    }

    /**
     * Fence recovery uses the actual player's floor, not the projection of
     * their X/Z onto the mob's floor. Uneven ground and gates are legal.
     */
    List<Location> fenceRoute(Mob mob, Location goal, boolean openDoors) {
        if (goal.getWorld() != mob.getWorld()) return List.of();
        Location start = mob.getLocation();
        int dx = goal.getBlockX() - start.getBlockX();
        int dz = goal.getBlockZ() - start.getBlockZ();
        if (Math.abs(dx) > MAX_STEPS || Math.abs(dz) > MAX_STEPS
                || Math.abs(goal.getBlockY() - start.getBlockY()) > 2) return List.of();
        AccessCell target = new AccessCell(goal.getBlockX(), goal.getBlockY(), goal.getBlockZ());
        List<Location> route = walkRouteToAny(mob, Map.of(target, 0.0), openDoors);
        // The first cell is the mob's current position, not a detour.
        return route.size() > 1 ? new ArrayList<>(route.subList(1, route.size())) : List.of();
    }

    /** A single bounded search across all candidate ladder entrances. Includes
     * the start cell so standing at an entrance is a successful zero-step route. */
    List<Location> walkRouteToAny(Mob mob, Map<AccessCell, Double> entrances, boolean openDoors) {
        World world = mob.getWorld();
        AccessCell start = new AccessCell(mob.getLocation().getBlockX(), mob.getLocation().getBlockY(),
                mob.getLocation().getBlockZ());
        List<AccessCell> path = GridRoute.searchAccess(start, entrances, MAX_STEPS, 2, MAX_VISITED, (from, to) -> {
            if (to.y() <= world.getMinHeight() || to.y() + 2 >= world.getMaxHeight()
                    || !world.isChunkLoaded(to.x() >> 4, to.z() >> 4)) return Double.POSITIVE_INFINITY;
            if (!game.insideCombat(new Location(world, to.x() + .5, to.y(), to.z() + .5)))
                return Double.POSITIVE_INFINITY;
            // A one-block step needs room above the lower side throughout the move.
            if (to.y() > from.y() && !world.getBlockAt(from.x(), from.y() + 2, from.z()).isPassable())
                return Double.POSITIVE_INFINITY;
            if (to.y() < from.y() && !world.getBlockAt(to.x(), to.y() + 2, to.z()).isPassable())
                return Double.POSITIVE_INFINITY;
            double cost = traverseCost(mob, new Cell(to.x(), to.z()), to.y(), false, false, openDoors);
            return cost + Math.abs(to.y() - from.y()) * 0.5;
        });
        List<Location> route = new ArrayList<>();
        for (AccessCell cell : path) {
            route.add(new Location(world, cell.x() + .5, cell.y(), cell.z() + .5));
        }
        return route;
    }

    private Search search(Mob mob, Location anchor, boolean desperate, boolean allowMining, boolean openDoors) {
        if (mob.getWorld() != anchor.getWorld()) return null;
        World world = mob.getWorld();
        int floorY = mob.getLocation().getBlockY();
        Cell start = new Cell(mob.getLocation().getBlockX(), mob.getLocation().getBlockZ());
        int targetX = anchor.getBlockX(), targetZ = anchor.getBlockZ();
        Cell target = new Cell(
                start.x() + Math.max(-MAX_STEPS, Math.min(MAX_STEPS, targetX - start.x())),
                start.z() + Math.max(-MAX_STEPS, Math.min(MAX_STEPS, targetZ - start.z())));
        return GridRoute.search(start, target, MAX_STEPS, MAX_VISITED, next -> {
            if (!world.isChunkLoaded(next.x() >> 4, next.z() >> 4)) return Double.POSITIVE_INFINITY;
            if (!allowMining && !game.insideCombat(new Location(world, next.x() + .5, floorY, next.z() + .5)))
                return Double.POSITIVE_INFINITY;
            return traverseCost(mob, next, floorY, desperate, allowMining, openDoors);
        });
    }

    private double traverseCost(Mob mob, Cell cell, int feetY, boolean desperate,
                                boolean allowMining, boolean openDoors) {
        World world = mob.getWorld();
        Block floor = world.getBlockAt(cell.x(), feetY - 1, cell.z());
        if (!floor.getType().isSolid() || floor.getType() == Material.MAGMA_BLOCK
                || floor.getType() == Material.CACTUS
                || (allowMining && floor.getType() == Material.BEDROCK)
                || (!allowMining && hazardous(floor.getType()))) return Double.POSITIVE_INFINITY;
        Block feet = world.getBlockAt(cell.x(), feetY, cell.z());
        Block head = world.getBlockAt(cell.x(), feetY + 1, cell.z());
        if (!allowMining) {
            String support = floor.getType().name();
            if (support.endsWith("_FENCE") || support.endsWith("_FENCE_GATE") || support.endsWith("_WALL")
                    || hazardous(feet.getType()) || hazardous(head.getType())) return Double.POSITIVE_INFINITY;
        }
        ItemStack tool = Objects.requireNonNull(mob.getEquipment()).getItemInMainHand();
        double cost = 1;
        if (!feet.isPassable()) {
            // A closed door is opened, not broken - even a mob without a tool
            // walks through it.
            if (MiningPolicy.canOpen(feet) && (allowMining || (openDoors && game.insideDestruction(feet.getLocation())))) {
                cost += 0.5;
            } else {
                if (!allowMining || !MiningPolicy.mayBreak(mob, feet, desperate) || !game.insideDestruction(feet.getLocation()))
                    return Double.POSITIVE_INFINITY;
                cost += breakCost(mob, feet, tool, desperate);
            }
        }
        if (!head.isPassable()) {
            if (MiningPolicy.canOpen(head) && (allowMining || (openDoors && game.insideDestruction(head.getLocation())))) {
                cost += 0.5;
            } else {
                if (!allowMining || !MiningPolicy.mayBreak(mob, head, desperate) || !game.insideDestruction(head.getLocation()))
                    return Double.POSITIVE_INFINITY;
                cost += breakCost(mob, head, tool, desperate);
            }
        }
        return cost;
    }

    /**
     * The price of breaking a block on the way. The price is capped: the
     * search only picks the place to dig, the digging itself is timed when
     * the mob breaks the block. A high price would make the planner walk
     * around a wall instead of digging through it.
     */
    private double breakCost(Mob mob, Block block, ItemStack tool, boolean desperate) {
        double ticks = MiningPolicy.estimatedTicks(block, tool, desperate);
        return MiningTimes.searchCost(ticks);
    }

    private static boolean hazardous(Material type) {
        return switch (type) {
            case LAVA, FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, CAMPFIRE, SOUL_CAMPFIRE,
                 SWEET_BERRY_BUSH, POWDER_SNOW, POINTED_DRIPSTONE, WITHER_ROSE, COBWEB -> true;
            default -> false;
        };
    }

    /** The block that has to be mined to continue, or null when the way is open. */
    private static Block obstruction(World world, Cell cell, int y) {
        Block feet = world.getBlockAt(cell.x(), y, cell.z());
        if (!feet.isPassable() && !MiningPolicy.canOpen(feet)) return feet;
        Block head = world.getBlockAt(cell.x(), y + 1, cell.z());
        return head.isPassable() || MiningPolicy.canOpen(head) ? null : head;
    }

}
