package com.bymatej.siege.ai;

import com.bymatej.siege.SiegePlugin;
import com.bymatej.siege.game.SiegeGame;
import com.bymatej.siege.game.WaveMath;
import com.destroystokyo.paper.entity.Pathfinder;
import io.papermc.paper.entity.LookAnchor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Openable;
import org.bukkit.block.data.Bisected;
import org.bukkit.entity.AbstractSkeleton;
import org.bukkit.entity.Blaze;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Pillager;
import org.bukkit.entity.Player;
import org.bukkit.entity.Zombie;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;

import java.util.*;

/**
 * Player-first, bounded AI controller.
 *
 * The mobs hunt the players; the anchor is only where they go when no player
 * is around, and where they spawn. A player who hides behind a wall or in a
 * box is found anyway: the mobs break their way in, jump gaps, bridge wider
 * ones and build themselves up when the player towered above them.
 */
public final class SiegeBrain {
    private static final int CONTROL_INTERVAL_TICKS = 10;
    /**
     * How much closer to the goal a mob has to get within one control tick to
     * count as progress. A mob that jitters against a wall still has to make no
     * progress at all, otherwise it never notices that it is stuck.
     */
    private static final double PROGRESS_EPSILON = 0.6;
    /** Control ticks without progress before the mob starts to look for a way in. */
    private static final int STUCK_TICKS = 8;
    /** The same for a hunting mob: it gives up on the walk sooner. */
    private static final int HUNT_STUCK_TICKS = 4;
    /** A hunting melee mob closer than this, with a clear approach, fights on its own. */
    private static final double MELEE_ENGAGE_DISTANCE = 2.0;
    /** A hunting ranged mob closer than this, with a line of sight, shoots on its own. */
    private static final double RANGED_ENGAGE_DISTANCE = 12.0;
    /** A goal this far below the mob makes it look for a ledge to jump down. */
    private static final double DROP_BELOW = 2.5;
    /** How far down a landing is searched; a deeper drop is never taken. */
    private static final int DROP_SCAN = 32;
    /** Extra blocks added to a fall: the push off the edge adds a little height. */
    private static final double DROP_PADDING = 0.5;
    /** Ticks a mob is pushed off its ledge before the attempt is given up. */
    private static final int DROP_TICKS = 70;
    /** Control ticks between two searches for a ledge that came up empty. */
    private static final int DROP_COOLDOWN = 4;
    /** The sideways speed that pushes a mob off its ledge. */
    private static final double DROP_PUSH = 0.22;
    private static final int ROUTE_RETRY_TICKS = 8;
    private static final int MAX_ROUTE_TICKS = 60;
    private static final int MAX_PATH_REQUESTS = 12;
    private static final int LADDER_RETRY_TICKS = 10;
    private static final int HUNT_LADDER_RANGE = 16;
    private static final int FAILED_LADDER_TICKS = 40;
    private record LadderAccess(Location base, int topY, Location exit, Location entry) { }
    private static final double FENCE_JUMP_VELOCITY = 0.65;
    private static final int FENCE_FLIGHT_TICKS = 30;
    /** Ticks a ladder climb may take before the mob gives up and walks on. */
    private static final int CLIMB_TIMEOUT_TICKS = 200;
    /** Ticks a mob may spend building itself up before it gives up. */
    private static final int PILLAR_TIMEOUT_TICKS = 200;
    /** The vertical speed of a normal vanilla jump. */
    private static final double JUMP_VELOCITY = 0.42;
    /** A stronger jump that clears a whole block. */
    private static final double PILLAR_JUMP_VELOCITY = 0.52;
    /** The fastest a mob may travel sideways, so a repeated jump cannot run away. */
    private static final double MAX_JUMP_SPEED = 0.45;
    /** Ticks a jump is kept alive, in case the mob's own AI cancels it. */
    private static final int JUMP_TICKS = 8;
    /** Ticks between two terrain actions, so the mob does not hop in circles. */
    private static final int TERRAIN_COOLDOWN_TICKS = 8;
    /** Ticks between two debug lines of the same mob. */
    private static final int DEBUG_INTERVAL_TICKS = 20;
    /** How far the ground in front of a mob may drop before it counts as a hole. */
    private static final int HOLE_DEPTH = 3;
    /** How far the gap in front of a stuck mob is measured. */
    private static final int GAP_SCAN = 3;
    /** The block the mobs use to bridge a gap and to pillar up. */
    private static final Material BUILD_BLOCK = Material.COBBLESTONE;
    private final SiegePlugin plugin;
    private final SiegeGame game;
    private final BreachPlanner planner;
    private final Map<UUID, Memory> memories = new HashMap<>();
    /** The claim plugin that already produced a warning, to log it only once. */
    private String warnedProtection;
    private int pathOffset;

    public SiegeBrain(SiegePlugin plugin, SiegeGame game) {
        this.plugin = plugin;
        this.game = game;
        this.planner = new BreachPlanner(game);
    }

    public void tick() {
        if (!game.combat()) {
            memories.clear();
            return;
        }
        Location anchor = game.anchor();
        if (anchor == null) return;
        Set<UUID> active = game.mobIds();
        memories.keySet().removeIf(id -> !active.contains(id));
        int miningSlots = Math.max(0, plugin.getConfig().getInt("mining.max-concurrent-miners", 8));
        double pathSpeed = Math.max(0.1, plugin.getConfig().getDouble("ai.path-speed", 1.25));
        // From the second wave on - and after a third of the first wave - the
        // mobs hunt: they go for a player anywhere in the arena, path to him
        // actively and use every way up without waiting to get stuck first.
        boolean hunting = game.hunting();
        double huntSpeed = Math.max(0.1, plugin.getConfig().getDouble("ai.hunt-speed", 1.4));
        int stuckLimit = hunting ? HUNT_STUCK_TICKS : STUCK_TICKS;
        int pathRequests = MAX_PATH_REQUESTS;
        int routeSearches = Math.max(1, plugin.getConfig().getInt("ai.max-route-searches-per-tick", 4));
        // Rotate the starting mob so the same mobs cannot consume every search slot.
        List<UUID> ordered = new ArrayList<>(active);
        ordered.sort(Comparator.naturalOrder());
        if (!ordered.isEmpty()) {
            Collections.rotate(ordered, -Math.floorMod(pathOffset++, ordered.size()));
        }
        for (UUID id : ordered) {
            Entity entity = Bukkit.getEntity(id);
            if (!(entity instanceof Mob mob) || !mob.isValid() || mob.isDead()) continue;
            if (mob.getWorld() != anchor.getWorld()) continue;
            Memory memory = memories.computeIfAbsent(id, unused -> new Memory());
            Player target = chooseTarget(mob, memory, hunting);
            // The mobs hunt the players. The anchor is the goal only when no
            // player is around - it marks the fortress and the spawn area.
            Location goal = target != null ? target.getLocation() : anchor;
            UUID goalPlayer = target == null ? null : target.getUniqueId();
            double distance = mob.getLocation().distance(goal);
            if (!Objects.equals(memory.goalPlayer, goalPlayer)) {
                // A new goal: the distance to the old one means nothing now.
                memory.goalPlayer = goalPlayer;
                memory.progress.resetGoal(distance);
                memory.breakTarget = null;
                memory.breakTicks = 0;
                memory.breaching = false;
                memory.route.clear();
                memory.routeTarget = null;
                memory.pendingLadder = null;
                memory.failedLadders.clear();
                memory.verticalSearchDone = false;
                memory.climbCooldown = 0;
                memory.fenceRecovery.observe(null);
                memory.fenceFlightTicks = 0;
                memory.lastPathPoint = null;
                memory.lastPathGoal = null;
                memory.lastPosition = null;
                memory.routeCooldown = 0;
                memory.engaged = false;
            } else if (hunting) {
                Location position = mob.getLocation();
                Pathfinder.PathResult path = mob.getPathfinder().getCurrentPath();
                Location next = path == null ? null : path.getNextPoint();
                boolean moving = memory.lastPosition != null
                        && position.distanceSquared(memory.lastPosition) >= 0.09;
                Location waypoint = memory.route.peekFirst();
                boolean waypointProgress = moving && waypoint != null
                        && position.distanceSquared(waypoint) + 0.04 < memory.lastPosition.distanceSquared(waypoint);
                if (waypointProgress && mob instanceof Zombie
                        && waypoint.getBlockY() == position.getBlockY()) {
                    waypointProgress = Math.hypot(position.getX() - waypoint.getX(), position.getZ() - waypoint.getZ()) + 0.05
                            < Math.hypot(memory.lastPosition.getX() - waypoint.getX(), memory.lastPosition.getZ() - waypoint.getZ());
                }
                // For a controlled zombie the stored waypoint is authoritative.
                // A competing native path or vertical hop does not count as route progress.
                boolean advancing = waypointProgress || (!(mob instanceof Zombie && waypoint != null)
                        && moving && next != null && memory.lastPathPoint != null
                        && (!next.equals(memory.lastPathPoint)
                            || position.distanceSquared(next) + 0.04 < memory.lastPosition.distanceSquared(next)));
                memory.progress.updateRoute(distance, PROGRESS_EPSILON, advancing);
            } else {
                memory.progress.update(distance, PROGRESS_EPSILON);
            }
            memory.lastPosition = mob.getLocation();
            Pathfinder.PathResult currentPath = mob.getPathfinder().getCurrentPath();
            memory.lastPathPoint = currentPath == null ? null : currentPath.getNextPoint();
            memory.fenceRecovery.tick();
            if (memory.routeCooldown > 0) memory.routeCooldown--;
            if (memory.climbCooldown > 0) memory.climbCooldown--;
            memory.failedLadders.replaceAll((base, remaining) -> remaining - 1);
            memory.failedLadders.values().removeIf(remaining -> remaining <= 0);
            if (goal.getY() <= mob.getLocation().getY() + 1.5) memory.verticalSearchDone = false;
            if (target != null) {
                if (controlsZombieNavigation(mob)) {
                    // Keep the logical player target but do not let the zombie's
                    // vanilla melee goal replace a deliberate detour.
                    if (mob.getTarget() != null) mob.setTarget(null);
                    raiseShield(mob, false, 0);
                } else {
                    if (!target.equals(mob.getTarget())) mob.setTarget(target);
                    raiseShield(mob, true, target.getLocation().distanceSquared(mob.getLocation()));
                }
            } else {
                if (mob.getTarget() != null) mob.setTarget(null);
                raiseShield(mob, false, 0);
            }
            if (plugin.getConfig().getBoolean("ai.debug-logging", false)) {
                debug(mob, memory, target, goal, distance);
            }
            // A closed door, a trapdoor or a fence gate in the way is opened.
            // This also runs while the mob climbs a ladder: a trapdoor over the
            // ladder hole would otherwise stop the climb for good, because the
            // mob cannot get its head through it.
            // A ladder leads to a floor, not to the player's exact X/Z.
            // Keep the chosen entrance when the player walks around upstairs.
            if (memory.pendingLadder != null && goal.getY() <= memory.pendingLadder.entry().getY() + 1.5) {
                memory.pendingLadder = null;
                memory.route.clear();
                memory.climbCooldown = 0;
                memory.verticalSearchDone = false;
                if (mob instanceof Zombie && target != null && !target.equals(mob.getTarget())) mob.setTarget(target);
            }
            if (memory.pendingLadder == null && !memory.route.isEmpty() && memory.routeTarget != null
                    && memory.routeTarget.distanceSquared(goal) > 16.0) {
                memory.route.clear();
                memory.routeTarget = null;
                memory.routeCooldown = 0;
                // The old controlled detour is gone; resume normal combat targeting.
                if (mob instanceof Zombie && target != null && !target.equals(mob.getTarget())) mob.setTarget(target);
            }
            Location routeGoal = memory.route.isEmpty() ? goal : memory.route.peekFirst();
            if (plugin.getConfig().getBoolean("ai.door-opening", true) && openNearbyDoor(mob, routeGoal)) {
                memory.progress.reset();
                continue;
            }
            // Fence flight has its own bounded lifetime; it cannot clear
            // route-search or stall state just by moving vertically.
            if (memory.fenceFlightTicks > 0) continue;
            // A mob on a ladder or on a pillar is steered by the fast tick, so
            // the pathfinder must not fight it. The same is true for a jump.
            if (memory.ladder != null || memory.pillar || memory.jumpTicks > 0 || memory.dropTicks > 0) {
                memory.progress.reset();
                continue;
            }
            // Let ranged mobs fight rather than interpreting a shooting position as a stall.
            Block fence = mob instanceof Zombie && target != null ? blockingFence(mob, goal) : null;
            if (mob instanceof Zombie) {
                memory.fenceRecovery.observe(fence == null ? null
                        : new FenceRecovery.Barrier(fence.getX(), fence.getY(), fence.getZ()));
            }
            memory.engaged = hunting && target != null && fence == null && engaged(mob, target, distance);
            if (memory.engaged) {
                memory.route.clear();
                memory.pendingLadder = null;
                memory.breakTarget = null;
                memory.breakTicks = 0;
                memory.breaching = false;
                memory.progress.resetGoal(distance);
                if (mob instanceof Zombie && target != null && !target.equals(mob.getTarget())) {
                    mob.setTarget(target);
                    raiseShield(mob, true, distance * distance);
                }
                continue;
            }
            // Follow an alternative route until it is completed, invalidated, or stalled.
            if (hunting && !memory.route.isEmpty()) {
                while (!memory.route.isEmpty()
                        && mob.getLocation().distanceSquared(memory.route.peekFirst())
                            < (mob instanceof Zombie ? 0.16
                                : memory.pendingLadder != null && memory.route.size() == 1 ? 0.36 : 0.64)) {
                    memory.route.removeFirst();
                    memory.progress.resetGoal(distance);
                    memory.pathTick = 2;
                    memory.routeTicks = 0;
                }
                if (memory.route.isEmpty()) {
                    memory.climbCooldown = 0;
                    memory.lastPathGoal = null;
                    if (memory.pendingLadder != null) {
                        LadderAccess access = memory.pendingLadder;
                        memory.pendingLadder = null;
                        if (activateHuntClimb(mob, access, memory)) {
                            memory.progress.resetGoal(distance);
                            continue;
                        }
                        memory.failedLadders.put(access.base(), FAILED_LADDER_TICKS);
                        memory.verticalSearchDone = false;
                    }
                }
                if (!memory.route.isEmpty() && ++memory.routeTicks < MAX_ROUTE_TICKS
                        && memory.progress.stuckTicks() < stuckLimit) {
                    if (pathRequests > 0 && (!mob.getPathfinder().hasPath() || ++memory.pathTick >= 2)) {
                        mob.getPathfinder().moveTo(memory.route.peekFirst(), huntSpeed);
                        pathRequests--;
                        memory.pathTick = 0;
                    }
                    continue;
                }
                if (!memory.route.isEmpty()) {
                    memory.routeCooldown = ROUTE_RETRY_TICKS;
                    if (memory.pendingLadder != null) {
                        memory.failedLadders.put(memory.pendingLadder.base(), FAILED_LADDER_TICKS);
                        memory.pendingLadder = null;
                        memory.climbCooldown = 0;
                        memory.verticalSearchDone = false;
                    }
                }
                memory.route.clear();
                if (mob instanceof Zombie && target != null && !target.equals(mob.getTarget())) mob.setTarget(target);
            }
            // A mob on a tree top or a ledge above its goal jumps down - but
            // only where the fall does not kill it.
            if (memory.dropCooldown > 0) {
                memory.dropCooldown--;
            } else if (hunting && shouldDescend(mob, goal, memory, stuckLimit)) {
                if (startDrop(mob, goal, memory)) {
                    memory.progress.reset();
                    continue;
                }
                memory.dropCooldown = DROP_COOLDOWN;
            }
            boolean stalled = memory.progress.stuckTicks() >= stuckLimit;
            // Do not discard a valid native path every second: only refresh when the
            // destination moved, the path ended, or progress actually stalled.
            Location finalPoint = currentPath == null ? null : currentPath.getFinalPoint();
            boolean goalMoved = memory.lastPathGoal == null
                    || memory.lastPathGoal.distanceSquared(goal) > 4.0;
            int retry = 2;
            if (!hunting) {
                // Preserve main's pre-hunt pursuit policy.
                if (target == null && (!mob.getPathfinder().hasPath() || ++memory.pathTick >= 4)) {
                    mob.getPathfinder().moveTo(goal, pathSpeed);
                    memory.pathTick = 0;
                } else if (target != null && stalled) {
                    mob.getPathfinder().moveTo(goal, pathSpeed);
                }
            } else if (pathRequests > 0 && ++memory.pathTick >= retry
                    && (finalPoint == null || goalMoved || stalled)) {
                mob.getPathfinder().moveTo(goal, hunting ? huntSpeed : pathSpeed);
                memory.lastPathGoal = goal.clone();
                memory.pathTick = 0;
                pathRequests--;
            }
            // A higher player is a different-floor routing problem. First use a
            // complete native path (e.g. stairs); otherwise search reachable
            // ladder entrances before any direct-to-player terrain fallback.
            boolean elevated = hunting && goal.getY() > mob.getLocation().getY() + 1.5
                    && plugin.getConfig().getBoolean("ai.ladder-climbing", true);
            if (elevated) {
                Pathfinder.PathResult path = mob.getPathfinder().getCurrentPath();
                Location end = path == null ? null : path.getFinalPoint();
                if (!stalled && path != null && path.canReachFinalPoint()
                        && end != null && end.distanceSquared(goal) <= 2.25) continue;
                if (memory.climbCooldown == 0) {
                    if (routeSearches == 0) continue;
                    routeSearches--;
                    memory.climbCooldown = LADDER_RETRY_TICKS;
                    memory.verticalSearchDone = true;
                    if (planHuntClimb(mob, goal, memory)) {
                        memory.progress.resetGoal(distance);
                        continue;
                    }
                    // No usable ladder found in this search: allow normal obstacle fallback.
                    memory.routeCooldown = ROUTE_RETRY_TICKS;
                } else if (!memory.verticalSearchDone) {
                    continue;
                }
            }
            // A zombie facing a fence requests a real entrance search even if
            // its native AI or a previous hop keeps the stall counter low.
            if (hunting && fence != null) {
                if (memory.fenceRecovery.searchDue()) {
                    if (routeSearches == 0) continue;
                    routeSearches--;
                    List<Location> route = planner.fenceRoute(mob, goal,
                            plugin.getConfig().getBoolean("ai.door-opening", true));
                    memory.fenceRecovery.searched(!route.isEmpty());
                    if (!route.isEmpty()) {
                        memory.route.addAll(route);
                        memory.routeTarget = goal.clone();
                        memory.routeTicks = 0;
                        memory.breaching = false;
                        memory.breakTarget = null;
                        memory.breakTicks = 0;
                        memory.progress.resetGoal(distance);
                        memory.pathTick = 2;
                        memory.terrainAction = "fence entrance";
                        mob.getPathfinder().stopPathfinding();
                        mob.setTarget(null);
                        raiseShield(mob, false, 0);
                        continue;
                    }
                }
                Pathfinder.PathResult nativePath = mob.getPathfinder().getCurrentPath();
                Location end = nativePath == null ? null : nativePath.getFinalPoint();
                if (!stalled && nativePath != null && nativePath.canReachFinalPoint()
                        && end != null && end.distanceSquared(goal) <= 2.25) continue;
                if (memory.fenceRecovery.mayJump()
                        && plugin.getConfig().getBoolean("ai.jump-over-gaps", true)
                        && startFenceFlight(mob, fence, memory)) continue;
                // Do not immediately launch another jump during the cooldown.
                // Existing mining/constructing rules remain available below.
            }
            // Search for a walkable detour before jumping, pillaring or mining.
            // Closed wooden doors/gates are traversable nodes in this search.
            if (hunting && fence == null && target != null && (stalled || pathBlocked(mob))
                    && memory.routeCooldown == 0
                    && Math.abs(goal.getY() - mob.getLocation().getY()) <= 1.0) {
                if (routeSearches == 0) continue; // wait for a fair search slot before breaching
                routeSearches--;
                memory.routeCooldown = ROUTE_RETRY_TICKS;
                List<Location> route = planner.walkRoute(mob, goal,
                        plugin.getConfig().getBoolean("ai.door-opening", true));
                if (!route.isEmpty()) {
                    memory.route.addAll(route);
                    memory.routeTarget = goal.clone();
                    memory.routeTicks = 0;
                    memory.breaching = false;
                    memory.breakTarget = null;
                    memory.breakTicks = 0;
                    memory.progress.resetGoal(distance);
                    mob.getPathfinder().stopPathfinding();
                    memory.pathTick = 2;
                    continue;
                }
            }
            // Paper's A* does not climb, so a ladder is the way up and the
            // plugin steers the mob up the ladder itself. A hunting mob takes
            // a ladder next to it as soon as its goal is above it.
            if (!hunting && plugin.getConfig().getBoolean("ai.ladder-climbing", true)
                    && memory.climbCooldown == 0 && (stalled || pathBlocked(mob))) {
                memory.climbCooldown = LADDER_RETRY_TICKS;
                if (startClimb(mob, goal, memory)) {
                    memory.progress.resetGoal(distance);
                    continue;
                }
            }
            // The ground in front of a stuck mob: a step up, a gap or a bridge.
            if (memory.progress.stuckTicks() >= stuckLimit && handleTerrain(mob, goal, memory)) {
                memory.progress.reset();
                continue;
            }
            if ((memory.breaching || memory.progress.stuckTicks() >= stuckLimit
                    || memory.breakTarget != null)
                    && plugin.getConfig().getBoolean("mining.enabled", false)) {
                // Bound planner work: only a few miners can search each control tick.
                if (miningSlots > 0 && ((hunting && fence != null) || !arrived(mob, goal, target))) {
                    // A long wave makes the mobs desperate: they dig through
                    // stone with their bare hands instead of giving up.
                    boolean desperate = game.desperateMining();
                    // Keep working on the same obstruction rather than running A*
                    // on every half-second block-breaking progress update.
                    if (memory.breakTarget != null
                            && memory.breakTarget.getWorld() == mob.getWorld()
                            && mob.getLocation().distanceSquared(memory.breakTarget.clone().add(.5, .5, .5)) <= 10.0) {
                        Block activeBlock = mob.getWorld().getBlockAt(memory.breakTarget);
                        if (MiningPolicy.mayBreak(mob, activeBlock, desperate)
                                && game.insideDestruction(activeBlock.getLocation())) {
                            tryMine(mob, goal, memory, activeBlock);
                            miningSlots--;
                            continue;
                        }
                        memory.breakTarget = null;
                        memory.breakTicks = 0;
                    }
                    // The search itself is the expensive part: it costs a slot.
                    miningSlots--;
                    BreachPlanner.Plan plan = planner.find(mob, goal, desperate);
                    if (plan != null && plan.breakThis() != null) {
                        Block targetBlock = plan.breakThis();
                        if (mob.getLocation().distanceSquared(targetBlock.getLocation().add(.5, .5, .5)) <= 10.0) {
                            tryMine(mob, goal, memory, targetBlock);
                        } else if (plan.standHere() != null
                                && plan.standHere().distanceSquared(mob.getLocation()) > 1) {
                            mob.getPathfinder().moveTo(plan.standHere(), 1.0);
                        }
                        // The mob is through the wall or into the next one: it
                        // keeps breaking without waiting for another stall.
                        memory.breaching = true;
                    } else if (plan != null && plan.standHere() != null
                            && plan.standHere().distanceSquared(mob.getLocation()) > 1) {
                        // A way around was found: no need to break anything.
                        memory.breaching = false;
                        if (target == null || hunting) {
                            mob.getPathfinder().moveTo(plan.standHere(), hunting ? huntSpeed : 1.0);
                            if (hunting) {
                                memory.route.add(plan.standHere());
                                memory.routeTarget = goal.clone();
                                memory.routeTicks = 0;
                                memory.progress.resetGoal(distance);
                            }
                        }
                    }
                }
            } else {
                memory.breakTarget = null;
                memory.breakTicks = 0;
                memory.breaching = false;
            }
        }
    }

    /**
     * Steers the mobs that climb a ladder and the mobs that build themselves
     * up. This runs every tick, because a mob needs a steady push to stay on
     * a ladder and to keep jumping.
     */
    public void movementTick() {
        if (!game.combat()) return;
        Location anchor = game.anchor();
        if (anchor == null) return;
        for (Map.Entry<UUID, Memory> entry : memories.entrySet()) {
            Memory memory = entry.getValue();
            Entity entity = Bukkit.getEntity(entry.getKey());
            if (!(entity instanceof Mob mob) || !mob.isValid() || mob.isDead()) {
                memory.ladder = null;
                memory.climbPhase = null;
                memory.pillar = false;
                memory.dropTicks = 0;
                continue;
            }
            Location goal = goal(mob, anchor);
            if (!memory.route.isEmpty()) goal = memory.route.peekFirst();
            if (controlsZombieNavigation(mob) && mob.getTarget() != null) mob.setTarget(null);
            if (memory.fenceFlightTicks > 0) {
                driveFenceFlight(mob, memory);
                continue;
            }
            if (memory.ladder != null) {
                driveClimb(mob, goal, memory);
                continue;
            }
            if (memory.pillar) {
                drivePillar(mob, goal, memory);
                continue;
            }
            if (memory.dropTicks > 0) {
                driveDrop(mob, memory);
                continue;
            }
            if (memory.jumpTicks > 0) {
                memory.jumpTicks--;
                if (mob.isOnGround()) {
                    // The mob's own AI cancelled the jump: try again.
                    mob.getPathfinder().stopPathfinding();
                    jump(mob, memory.jumpGoal == null ? goal : memory.jumpGoal,
                            memory.jumpVertical, memory.jumpHorizontal);
                }
                continue;
            }
            if (game.hunting() && mob instanceof Zombie && !memory.route.isEmpty()) {
                driveZombieWaypoint(mob, memory.route.peekFirst());
                continue;
            }
            // The ground in front of the mob: a hole has to be jumped or
            // bridged before the mob walks into it. This runs every tick,
            // because a mob walks several blocks between two control ticks.
            if (!memory.engaged && memory.route.isEmpty() && memory.pendingLadder == null) {
                // Don't let the per-tick jump override the initial floor/entrance search.
                boolean awaitingClimbSearch = game.hunting()
                        && plugin.getConfig().getBoolean("ai.ladder-climbing", true)
                        && goal.getY() > mob.getLocation().getY() + 1.5
                        && !memory.verticalSearchDone;
                if (!awaitingClimbSearch) handleGround(mob, goal, memory);
            }
        }
    }

    /** The point a mob moves towards: its target player, or the anchor. */
    private Location goal(Mob mob, Location anchor) {
        Player target = mob.getTarget() instanceof Player player ? player : null;
        Memory memory = memories.get(mob.getUniqueId());
        if (target == null && memory != null && controlsZombieNavigation(mob)
                && memory.goalPlayer != null) target = Bukkit.getPlayer(memory.goalPlayer);
        if (target != null && game.alive(target.getUniqueId())
                && target.getWorld() == mob.getWorld()) {
            return target.getLocation();
        }
        return anchor;
    }

    /**
     * Hunt a usable entrance to a higher floor rather than the player's X/Z.
     * All approaches share one bounded non-destructive search, including gates.
     * Intermediate landings are valid if they make vertical progress.
     */
    private boolean planHuntClimb(Mob mob, Location goal, Memory memory) {
        Location position = mob.getLocation();
        World world = mob.getWorld();
        int y = position.getBlockY(), mx = position.getBlockX(), mz = position.getBlockZ();
        if (y <= world.getMinHeight() || y + 2 >= world.getMaxHeight()) return false;
        int ceiling = Math.min(world.getMaxHeight() - 3, goal.getBlockY());
        Map<GridRoute.AccessCell, LadderAccess> accesses = new HashMap<>();
        Map<GridRoute.AccessCell, Double> penalties = new HashMap<>();
        BlockFace[] sides = {BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST};
        boolean openDoors = plugin.getConfig().getBoolean("ai.door-opening", true);
        for (int dx = -HUNT_LADDER_RANGE; dx <= HUNT_LADDER_RANGE; dx++) {
            for (int dz = -HUNT_LADDER_RANGE; dz <= HUNT_LADDER_RANGE; dz++) {
                if (Math.abs(dx) + Math.abs(dz) > HUNT_LADDER_RANGE) continue;
                int x = mx + dx, z = mz + dz;
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                // Allow the ladder entrance to be on slightly higher/lower ground.
                for (int entryY = Math.max(world.getMinHeight() + 1, y - 2);
                        entryY <= Math.min(y + 2, ceiling - 1); entryY++) {
                    Block base = world.getBlockAt(x, entryY, z);
                    if (base.getType() != Material.LADDER) base = world.getBlockAt(x, entryY + 1, z);
                    if (base.getType() != Material.LADDER) continue;
                    Location baseLocation = base.getLocation();
                    if (memory.failedLadders.containsKey(baseLocation) || !game.insideCombat(baseLocation)) continue;
                    // Keep the highest usable exit at or below the target floor,
                    // or an intermediate floor that can be used to continue upward.
                    Location exit = null;
                    int top = entryY;
                    for (int h = base.getY(); h <= ceiling; h++) {
                        if (world.getBlockAt(x, h, z).getType() != Material.LADDER) break;
                        if (h < Math.max(entryY + 1, y + 1)) continue;
                        if (!climbClear(world, x, h + 1, z, openDoors)
                                || !climbClear(world, x, h + 2, z, openDoors)) continue;
                        Location candidate = exitPoint(world, baseLocation, h, goal);
                        if (candidate == null || !game.insideCombat(candidate)) continue;
                        exit = candidate;
                        top = h;
                    }
                    if (exit == null) continue;
                    double penalty = (top - entryY + 1) * 0.35
                            + Math.abs(goal.getY() - exit.getY()) * 3.0
                            + Math.hypot(goal.getX() - exit.getX(), goal.getZ() - exit.getZ()) * 0.6;
                    for (BlockFace side : sides) {
                        int ex = x + side.getModX(), ez = z + side.getModZ();
                        if (Math.abs(ex - mx) > HUNT_LADDER_RANGE || Math.abs(ez - mz) > HUNT_LADDER_RANGE) continue;
                        if (!walkable(world, ex, entryY, ez)) continue;
                        Block floor = world.getBlockAt(ex, entryY - 1, ez);
                        if (!floor.getType().isSolid() || dangerous(floor.getType())
                                || floor.getType().name().endsWith("_FENCE")
                                || floor.getType().name().endsWith("_WALL")
                                || floor.getType().name().endsWith("_FENCE_GATE")) continue;
                        Location entry = new Location(world, ex + .5, entryY, ez + .5);
                        if (!game.insideCombat(entry)) continue;
                        GridRoute.AccessCell cell = new GridRoute.AccessCell(ex, entryY, ez);
                        if (penalty < penalties.getOrDefault(cell, Double.POSITIVE_INFINITY)) {
                            penalties.put(cell, penalty);
                            accesses.put(cell, new LadderAccess(baseLocation, top, exit, entry));
                        }
                    }
                    // If the mob already stands in the ladder column, don't require it to leave first.
                    if (x == mx && z == mz && entryY == y) {
                        GridRoute.AccessCell cell = new GridRoute.AccessCell(x, y, z);
                        if (penalty < penalties.getOrDefault(cell, Double.POSITIVE_INFINITY)) {
                            penalties.put(cell, penalty);
                            accesses.put(cell, new LadderAccess(baseLocation, top, exit,
                                    new Location(world, x + .5, y, z + .5)));
                        }
                    }
                }
            }
        }
        List<Location> route = planner.walkRouteToAny(mob, penalties, openDoors);
        if (route.isEmpty()) return false;
        Location end = route.getLast();
        LadderAccess chosen = accesses.get(new GridRoute.AccessCell(end.getBlockX(), end.getBlockY(), end.getBlockZ()));
        if (chosen == null) return false;
        memory.breakTarget = null;
        memory.breakTicks = 0;
        memory.breaching = false;
        memory.route.clear();
        // Keep the selected entrance, even if the player moves on the upper floor.
        memory.pendingLadder = chosen;
        memory.routeTarget = goal.clone();
        memory.routeTicks = 0;
        memory.pathTick = 2;
        memory.terrainAction = "ladder approach";
        mob.getPathfinder().stopPathfinding();
        if (position.distanceSquared(chosen.entry()) < 0.36) {
            memory.pendingLadder = null;
            if (activateHuntClimb(mob, chosen, memory)) return true;
            memory.failedLadders.put(chosen.base(), FAILED_LADDER_TICKS);
            return false;
        }
        for (Location point : route) {
            if (point.distanceSquared(position) >= 0.36) memory.route.add(point);
        }
        if (!memory.route.isEmpty()) return true;
        memory.pendingLadder = null;
        return false;
    }

    private boolean climbClear(World world, int x, int y, int z, boolean openDoors) {
        if (y < world.getMinHeight() || y >= world.getMaxHeight()
                || !world.isChunkLoaded(x >> 4, z >> 4)) return false;
        Block block = world.getBlockAt(x, y, z);
        if (dangerous(block.getType())) return false;
        return block.isPassable() || block.getType() == Material.LADDER
                || (openDoors && block.getType().name().endsWith("_TRAPDOOR")
                    && MiningPolicy.canOpen(block) && game.insideDestruction(block.getLocation()));
    }

    private boolean activateHuntClimb(Mob mob, LadderAccess access, Memory memory) {
        World world = mob.getWorld();
        if (mob.getLocation().distanceSquared(access.entry()) > 1.0
                || !game.insideCombat(access.base()) || !game.insideCombat(access.exit())) return false;
        int x = access.base().getBlockX(), z = access.base().getBlockZ();
        if (!world.isChunkLoaded(x >> 4, z >> 4)) return false;
        for (int y = access.base().getBlockY(); y <= access.topY(); y++) {
            if (world.getBlockAt(x, y, z).getType() != Material.LADDER) return false;
        }
        if (!walkable(world, access.exit().getBlockX(), access.exit().getBlockY(), access.exit().getBlockZ())
                || !world.getBlockAt(access.exit().getBlockX(), access.exit().getBlockY() - 1,
                    access.exit().getBlockZ()).getType().isSolid()) return false;
        memory.ladder = access.base();
        memory.ladderTopY = access.topY();
        memory.exit = access.exit();
        memory.climbPhase = LadderClimb.Phase.APPROACH;
        memory.climbTicks = 0;
        memory.climbBestY = mob.getLocation().getBlockY();
        memory.terrainAction = "ladder climb";
        mob.getPathfinder().stopPathfinding();
        return true;
    }

    /**
     * Normal (pre-hunt) nearby ladder behavior.
     */
    private boolean startClimb(Mob mob, Location anchor, Memory memory) {
        Location position = mob.getLocation();
        int feet = position.getBlockY();
        int anchorY = anchor.getBlockY();
        if (anchorY <= feet + 1) return false; // the goal is not above the mob
        World world = mob.getWorld();
        int mx = position.getBlockX(), mz = position.getBlockZ();
        Block best = null;
        int bestTop = 0;
        int bestScore = Integer.MAX_VALUE;
        int range = 2;
        for (int dx = -range; dx <= range; dx++) {
            for (int dz = -range; dz <= range; dz++) {
                int x = mx + dx, z = mz + dz;
                int horizontal = Math.abs(dx) + Math.abs(dz);
                if (horizontal > range) continue;
                int low = Integer.MAX_VALUE;
                int high = Integer.MIN_VALUE;
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                // A nearby base is necessary; avoid scanning tall columns that have no ladder.
                if (world.getBlockAt(x, feet, z).getType() != Material.LADDER
                        && world.getBlockAt(x, feet + 1, z).getType() != Material.LADDER) continue;
                for (int y = Math.max(world.getMinHeight(), feet - 2);
                        y <= Math.min(world.getMaxHeight() - 1, anchorY); y++) {
                    if (world.getBlockAt(x, y, z).getType() == Material.LADDER) {
                        if (low == Integer.MAX_VALUE) low = y;
                        high = y;
                    } else if (low != Integer.MAX_VALUE) {
                        break; // a disconnected ladder is not a continuous climb
                    }
                }
                if (low == Integer.MAX_VALUE) continue;
                if (low > feet + 1) continue; // the mob cannot reach the run
                if (high < anchorY - 2) continue; // the run does not lead to the goal
                if (!walkable(world, x, feet, z)) continue;
                Location platform = exitPoint(world, world.getBlockAt(x, low, z).getLocation(), high, anchor);
                if (platform == null || !game.insideCombat(platform)) continue;
                int score = horizontal * 16 + Math.abs(anchorY - high);
                if (score < bestScore) {
                    bestScore = score;
                    best = world.getBlockAt(x, low, z);
                    bestTop = high;
                }
            }
        }
        if (best == null) return false;
        Location column = best.getLocation().add(0.5, 0, 0.5);
        double approach = Math.hypot(column.getX() - position.getX(), column.getZ() - position.getZ());
        // Reject an obstructed direct approach instead of pushing into a wall.
        for (double d = 0.25; d < approach; d += 0.25) {
            double fraction = d / approach;
            int x = (int) Math.floor(position.getX() + (column.getX() - position.getX()) * fraction);
            int z = (int) Math.floor(position.getZ() + (column.getZ() - position.getZ()) * fraction);
            if (!walkable(world, x, feet, z)) return false;
        }
        if (!game.insideCombat(column)) return false; // a mob never leaves the combat arena
        memory.ladder = best.getLocation();
        memory.ladderTopY = bestTop;
        memory.climbPhase = LadderClimb.Phase.APPROACH;
        memory.climbTicks = 0;
        memory.climbBestY = feet;
        memory.exit = exitPoint(world, best.getLocation(), bestTop, anchor);
        // The pathfinder would pull the mob off the ladder.
        mob.getPathfinder().stopPathfinding();
        return true;
    }

    /**
     * The platform the mob steps onto when it reaches the top of the ladder:
     * a solid neighbour of the top ladder block with free space above it.
     */
    private Location exitPoint(World world, Location ladder, int topY, Location anchor) {
        Location best = null;
        double bestDistance = Double.MAX_VALUE;
        for (BlockFace face : new BlockFace[]{BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST}) {
            Block floor = world.getBlockAt(ladder.getBlockX() + face.getModX(), topY,
                    ladder.getBlockZ() + face.getModZ());
            Block above = floor.getRelative(BlockFace.UP);
            if (!floor.getType().isSolid() || dangerous(floor.getType())
                    || !walkable(world, above.getX(), above.getY(), above.getZ())) continue;
            Location candidate = above.getLocation().add(0.5, 0, 0.5);
            double distance = Math.hypot(candidate.getX() - anchor.getX(), candidate.getZ() - anchor.getZ());
            if (distance < bestDistance) {
                bestDistance = distance;
                best = candidate;
            }
        }
        // Do not step off into unsupported space.
        return best;
    }

    /** Drives one climbing mob: up the ladder and onto the platform at its top. */
    private void driveClimb(Mob mob, Location anchor, Memory memory) {
        Location position = mob.getLocation();
        if (position.getBlockY() > memory.climbBestY) {
            memory.climbBestY = position.getBlockY();
            memory.climbTicks = 0; // the mob is making progress
        }
        memory.climbTicks++;
        if (memory.climbTicks > CLIMB_TIMEOUT_TICKS) {
            if (game.hunting()) {
                memory.failedLadders.put(memory.ladder, FAILED_LADDER_TICKS);
                memory.verticalSearchDone = false;
            }
            memory.ladder = null;
            memory.climbPhase = null;
            memory.climbCooldown = game.hunting() ? 0 : LADDER_RETRY_TICKS * 2;
            return;
        }
        if (memory.climbPhase == null) memory.climbPhase = LadderClimb.Phase.APPROACH;
        Location exit = memory.exit != null ? memory.exit : anchor;
        LadderClimb.Move move = LadderClimb.move(memory.climbPhase,
                position.getX(), position.getY(), position.getZ(),
                memory.ladder.getX() + 0.5, memory.ladder.getZ() + 0.5, memory.ladderTopY,
                exit.getX(), exit.getZ());
        memory.climbPhase = move.phase();
        if (move.phase() == LadderClimb.Phase.DONE) {
            memory.ladder = null;
            memory.climbPhase = null;
            memory.climbCooldown = 0;
            memory.verticalSearchDone = false;
            memory.lastPathGoal = null;
            return;
        }
        mob.getPathfinder().stopPathfinding();
        mob.setVelocity(new Vector(move.vx(), move.vy(), move.vz()));
        mob.lookAt(anchor.getX(), anchor.getY(), anchor.getZ(), LookAnchor.EYES);
    }

    /**
     * Builds the mob up towards a goal that is above it: the mob jumps and
     * puts a block under its own feet, so it reaches a player who towered up.
     */
    private void drivePillar(Mob mob, Location goal, Memory memory) {
        memory.pillarTicks++;
        if (memory.pillarTicks > PILLAR_TIMEOUT_TICKS
                || goal.getY() <= mob.getLocation().getY() + 0.5) {
            memory.pillar = false;
            return;
        }
        if (mob.isOnGround()) {
            memory.pillarBaseY = mob.getLocation().getBlockY();
            // Straight up: the mob has to stay on its own pillar.
            jumpUp(mob, PILLAR_JUMP_VELOCITY);
        } else if (mob.getLocation().getY() >= memory.pillarBaseY + 1.0) {
            // The mob is clear of the block: it becomes the next step.
            if (!placeUnderneath(mob, memory.pillarBaseY)) {
                // The block could not be placed: no pillar, no endless jumping.
                memory.pillar = false;
            }
        }
    }

    /**
     * True when the mob should look for a ledge to jump down: its goal is
     * well below it and it stands on a tree (leaves or logs) or is stuck.
     */
    private boolean shouldDescend(Mob mob, Location goal, Memory memory, int stuckLimit) {
        if (!plugin.getConfig().getBoolean("ai.drop-down", true)) return false;
        if (!mob.isOnGround()) return false;
        Location position = mob.getLocation();
        if (goal.getY() >= position.getY() - DROP_BELOW) return false;
        Material floor = position.clone().subtract(0, 0.2, 0).getBlock().getType();
        boolean onTree = Tag.LEAVES.isTagged(floor) || Tag.LOGS.isTagged(floor);
        return onTree || memory.progress.stuckTicks() >= stuckLimit;
    }

    /**
     * Looks for an open edge next to the mob and the landing below it, and
     * pushes the mob off the edge that is survivable and closest to the goal.
     * A drop that would kill the mob - too deep for its health, into lava,
     * into the void or out of the arena - is never taken.
     */
    private boolean startDrop(Mob mob, Location goal, Memory memory) {
        Location position = mob.getLocation();
        World world = mob.getWorld();
        int feet = position.getBlockY();
        int mx = position.getBlockX(), mz = position.getBlockZ();
        int minY = world.getMinHeight();
        List<FallRisk.Landing> landings = new ArrayList<>();
        List<int[]> cells = new ArrayList<>();
        for (int dx = -5; dx <= 5; dx++) {
            for (int dz = -5; dz <= 5; dz++) {
                if (Math.abs(dx) + Math.abs(dz) > 5) continue;
                if (dx == 0 && dz == 0) continue;
                int x = mx + dx, z = mz + dz;
                // The mob has to get to the edge: the cell and the one on the
                // way to it must be free at feet and head height.
                if (!world.isChunkLoaded(x >> 4, z >> 4) || !walkable(world, x, feet, z)) continue;
                // Validate the approach and require that the selected cell is the
                // first unsupported cell; otherwise we might fall before reaching it.
                double tx = x + 0.5 - position.getX(), tz = z + 0.5 - position.getZ();
                double length = Math.hypot(tx, tz);
                boolean clear = true;
                for (double d = 0.25; d < length; d += 0.25) {
                    int ax = (int) Math.floor(position.getX() + tx * d / length);
                    int az = (int) Math.floor(position.getZ() + tz * d / length);
                    if (!walkable(world, ax, feet, az)
                            || ((ax != x || az != z)
                                && world.getBlockAt(ax, feet - 1, az).isPassable())) {
                        clear = false;
                        break;
                    }
                }
                if (!clear || !world.getBlockAt(x, feet - 1, z).isPassable()) continue;
                FallRisk.Landing landing = landing(world, x, feet, z, minY, goal);
                if (landing == null || landing.goalDistance() >= goalDistance(mx, feet, mz, goal)) continue;
                if (!game.insideCombat(new Location(world, x + 0.5, feet, z + 0.5))) continue;
                landings.add(landing);
                cells.add(new int[]{x, z});
            }
        }
        int chosen = FallRisk.pick(landings, mob.getHealth(),
                attribute(mob, Attribute.SAFE_FALL_DISTANCE, 3.0),
                attribute(mob, Attribute.FALL_DAMAGE_MULTIPLIER, 1.0));
        if (chosen < 0) return false;
        memory.dropX = cells.get(chosen)[0];
        memory.dropZ = cells.get(chosen)[1];
        memory.dropStartY = position.getY();
        memory.dropTicks = DROP_TICKS;
        memory.dropCooldown = DROP_COOLDOWN;
        memory.terrainAction = "drop " + (int) Math.round(landings.get(chosen).fall());
        mob.getPathfinder().stopPathfinding();
        return true;
    }

    /** True when a mob fits into the cell: feet and head are free and not lava. */
    private boolean walkable(World world, int x, int feet, int z) {
        if (feet < world.getMinHeight() || feet + 1 >= world.getMaxHeight()
                || !world.isChunkLoaded(x >> 4, z >> 4)) return false;
        Block low = world.getBlockAt(x, feet, z);
        Block high = world.getBlockAt(x, feet + 1, z);
        return (low.isPassable() || low.getType() == Material.LADDER)
                && (high.isPassable() || high.getType() == Material.LADDER)
                && !dangerous(low.getType()) && !dangerous(high.getType());
    }

    /**
     * The landing below an open edge: the first block that stops the fall.
     * Returns null when nothing stops it within the scan (the void or a very
     * deep pit), so such a drop is never considered.
     */
    private FallRisk.Landing landing(World world, int x, int feet, int z, int minY, Location goal) {
        boolean hazard = false;
        for (int y = feet - 1; y >= Math.max(minY, feet - DROP_SCAN); y--) {
            Block block = world.getBlockAt(x, y, z);
            Material type = block.getType();
            if (dangerous(type)) hazard = true;
            if (type == Material.WATER) {
                return new FallRisk.Landing(feet - (y + 1), true, hazard, goalDistance(x, y + 1, z, goal));
            }
            if (!block.isPassable()) {
                double fall = feet - (y + 1) + DROP_PADDING;
                return new FallRisk.Landing(fall, false, hazard, goalDistance(x, y + 1, z, goal));
            }
        }
        return null;
    }

    /** Blocks that hurt a mob that falls into them or lands on them. */
    private static boolean dangerous(Material type) {
        return switch (type) {
            case LAVA, FIRE, SOUL_FIRE, MAGMA_BLOCK, CACTUS, CAMPFIRE, SOUL_CAMPFIRE,
                 SWEET_BERRY_BUSH, POWDER_SNOW, POINTED_DRIPSTONE, WITHER_ROSE, COBWEB -> true;
            default -> false;
        };
    }

    private static double goalDistance(int x, int y, int z, Location goal) {
        return Math.hypot(x + 0.5 - goal.getX(), z + 0.5 - goal.getZ()) + Math.abs(y - goal.getY());
    }

    private static double attribute(Mob mob, Attribute attribute, double fallback) {
        AttributeInstance instance = mob.getAttribute(attribute);
        return instance == null ? fallback : instance.getValue();
    }

    /** Pushes the mob off its ledge until it falls. */
    private void driveDrop(Mob mob, Memory memory) {
        memory.dropTicks--;
        Location position = mob.getLocation();
        if (position.getY() < memory.dropStartY - 0.5) {
            // Brake horizontal drift over the checked landing column, rather
            // than letting momentum carry the mob beyond it.
            if (mob.isOnGround()) {
                memory.dropTicks = 0;
                return;
            }
            mob.getPathfinder().stopPathfinding();
            double dx = memory.dropX + 0.5 - position.getX();
            double dz = memory.dropZ + 0.5 - position.getZ();
            mob.setVelocity(new Vector(Math.max(-DROP_PUSH, Math.min(DROP_PUSH, dx * 0.35)),
                    mob.getVelocity().getY(), Math.max(-DROP_PUSH, Math.min(DROP_PUSH, dz * 0.35))));
            return;
        }
        double dx = memory.dropX + 0.5 - position.getX();
        double dz = memory.dropZ + 0.5 - position.getZ();
        double length = Math.hypot(dx, dz);
        if (length < 0.05) return;
        mob.getPathfinder().stopPathfinding();
        Vector velocity = mob.getVelocity();
        mob.setVelocity(new Vector(dx / length * DROP_PUSH, velocity.getY(), dz / length * DROP_PUSH));
    }

    /**
     * Gets a stuck mob up to a goal that is above it: the mob builds itself a
     * staircase of blocks. A step in front of the mob is jumped over.
     */
    private boolean handleTerrain(Mob mob, Location goal, Memory memory) {
        if (buildingAllowed() && goal.getY() > mob.getLocation().getY() + 1.5) {
            // The goal is above the mob: it builds itself up.
            memory.pillar = true;
            memory.pillarTicks = 0;
            memory.pillarBaseY = mob.getLocation().getBlockY();
            // The pathfinder would pull the mob off its own pillar.
            mob.getPathfinder().stopPathfinding();
            return true;
        }
        if (!plugin.getConfig().getBoolean("ai.jump-over-gaps", true)) return false;
        Location position = mob.getLocation();
        double dx = goal.getX() - position.getX();
        double dz = goal.getZ() - position.getZ();
        int stepX = Math.abs(dx) > 0.5 ? (dx > 0 ? 1 : -1) : 0;
        int stepZ = Math.abs(dz) > 0.5 ? (dz > 0 ? 1 : -1) : 0;
        if (stepX == 0 && stepZ == 0) return false;
        World world = mob.getWorld();
        int feet = position.getBlockY();
        int fx = position.getBlockX() + stepX;
        int fz = position.getBlockZ() + stepZ;
        // A wall in front of the mob: the miner breaks it.
        if (!world.getBlockAt(fx, feet, fz).isPassable()
                && !world.getBlockAt(fx, feet + 1, fz).isPassable()) return false;
        // A step up in front of the mob: the mob jumps over it.
        if (!world.getBlockAt(fx, feet, fz).isPassable()) {
            Block front = world.getBlockAt(fx, feet, fz);
            // Zombies must never treat a fence as an ordinary one-block step.
            if (mob instanceof Zombie && fenceBarrier(front)) return false;
            if (game.hunting() && Tag.FENCES.isTagged(front.getType())) {
                if (memory.routeCooldown > 0 && fenceLandingClear(world, fx, feet, fz, stepX, stepZ)) {
                    startJump(mob, new Location(world, fx + stepX + 0.5, feet, fz + stepZ + 0.5),
                            memory, FENCE_JUMP_VELOCITY, 0.30);
                    memory.terrainAction = "fence jump";
                    return true;
                }
                return false;
            }
            if (game.hunting() && MiningPolicy.canOpen(front)) return false;
            startJump(mob, goal, memory, JUMP_VELOCITY, 0.15);
            return true;
        }
        return false;
    }

    /**
     * Looks at the ground in front of a mob: a hole has to be jumped or
     * bridged before the mob walks into it. A trench around the player is no
     * protection - the mob either jumps over it or builds a floor across it.
     */
    private void handleGround(Mob mob, Location goal, Memory memory) {
        if (memory.terrainCooldown > 0) {
            memory.terrainCooldown--;
            return;
        }
        Location position = mob.getLocation();
        // The direction the mob walks: where it moves to, or where its goal is.
        Vector velocity = mob.getVelocity();
        double dx = velocity.getX();
        double dz = velocity.getZ();
        if (dx * dx + dz * dz < 0.01) {
            dx = goal.getX() - position.getX();
            dz = goal.getZ() - position.getZ();
        }
        double length = Math.hypot(dx, dz);
        if (length < 0.001) return;
        int stepX = (int) Math.round(dx / length);
        int stepZ = (int) Math.round(dz / length);
        if (stepX == 0 && stepZ == 0) return;
        // A falling mob is not on any ground: it must not build anything.
        if (!mob.isOnGround()) return;
        World world = mob.getWorld();
        int feet = position.getBlockY();
        int fx = position.getBlockX() + stepX;
        int fz = position.getBlockZ() + stepZ;
        Block front = world.getBlockAt(fx, feet, fz);
        Block above = world.getBlockAt(fx, feet + 1, fz);
        // A wall in front of the mob: the miner breaks it.
        if (!front.isPassable() && !above.isPassable()) return;
        // A zombie fence is handled only by the control tick's dedicated
        // search/flight state, including in the pre-hunt phase (no generic hop).
        if (mob instanceof Zombie && fenceBarrier(front)) return;
        // Prefer an existing route/entrance before jumping a fence. A closed
        // gate is opened by the control tick, not treated as a fence to jump.
        if (game.hunting() && Tag.FENCES.isTagged(front.getType())) {
            if (memory.route.isEmpty() && memory.routeCooldown > 0
                    && memory.progress.stuckTicks() >= HUNT_STUCK_TICKS
                    && plugin.getConfig().getBoolean("ai.jump-over-gaps", true)
                    && fenceLandingClear(world, fx, feet, fz, stepX, stepZ)) {
                startJump(mob, new Location(world, fx + stepX + 0.5, feet, fz + stepZ + 0.5),
                        memory, FENCE_JUMP_VELOCITY, 0.30);
                memory.terrainAction = "fence jump";
                memory.terrainCooldown = TERRAIN_COOLDOWN_TICKS;
            }
            return;
        }
        if (game.hunting() && MiningPolicy.canOpen(front) && !front.isPassable()) return;
        // A step up in front of the mob: the mob jumps over it.
        if (!front.isPassable() && above.isPassable()) {
            if (!plugin.getConfig().getBoolean("ai.jump-over-gaps", true)) return;
            startJump(mob, new Location(world, fx + 0.5, feet + 1, fz + 0.5), memory, JUMP_VELOCITY, 0.2);
            memory.terrainAction = "step";
            memory.terrainCooldown = TERRAIN_COOLDOWN_TICKS;
            return;
        }
        int drop = dropDepth(world, fx, fz, feet);
        if (drop == 0) return; // the ground continues on the same level
        int width = gapWidth(world, feet, fx, fz, stepX, stepZ);
        TerrainTools.Action action = TerrainTools.decide(width, drop);
        if (action == TerrainTools.Action.NONE) return;
        // Every attempt costs a cooldown - also a failed one. A mob that may
        // not build must not try it again on every single tick.
        memory.terrainCooldown = TERRAIN_COOLDOWN_TICKS;
        switch (action) {
            case GAP -> {
                if (!plugin.getConfig().getBoolean("ai.jump-over-gaps", true)) return;
                startJump(mob, new Location(world, fx + stepX + 0.5, feet, fz + stepZ + 0.5),
                        memory, JUMP_VELOCITY, 0.3);
                memory.terrainAction = "jump " + width + "/" + drop;
            }
            case BRIDGE -> {
                if (!bridgingAllowed()) return;
                // A goal far below is reached by jumping down, not by a bridge
                // out of a tree top: the drop logic takes the ledge instead.
                if (game.hunting() && plugin.getConfig().getBoolean("ai.drop-down", true)
                        && goal.getY() < position.getY() - DROP_BELOW
                        && (Tag.LEAVES.isTagged(position.clone().subtract(0, 0.2, 0).getBlock().getType())
                            || Tag.LOGS.isTagged(position.clone().subtract(0, 0.2, 0).getBlock().getType()))) return;
                if (!buildBridge(mob, goal, world, feet, fx, fz)) return;
                memory.terrainAction = "bridge " + width + "/" + drop;
            }
            default -> { }
        }
    }

    /** The event listener suppresses vanilla retargeting only during a zombie's
     * controlled detour or fence flight. The remembered player is still the goal. */
    public boolean controlsZombieNavigation(Mob mob) {
        if (!(mob instanceof Zombie) || !game.combat() || !game.hunting()) return false;
        Memory memory = memories.get(mob.getUniqueId());
        return memory != null && (!memory.route.isEmpty() || memory.fenceFlightTicks > 0
                || memory.ladder != null);
    }

    private static boolean fenceBarrier(Block block) {
        return Tag.FENCES.isTagged(block.getType())
                || (block.getType().name().endsWith("_FENCE_GATE")
                    && block.getBlockData() instanceof Openable gate && !gate.isOpen());
    }

    /** A short horizontal probe catches fences even before the mob stalls. */
    private Block blockingFence(Mob mob, Location goal) {
        Location position = mob.getLocation();
        World world = mob.getWorld();
        double dx = goal.getX() - position.getX(), dz = goal.getZ() - position.getZ();
        double length = Math.hypot(dx, dz);
        if (length < 0.01) return null;
        int feet = position.getBlockY();
        for (double d = 0.25; d <= Math.min(length, 2.25); d += 0.25) {
            int x = (int) Math.floor(position.getX() + dx * d / length);
            int z = (int) Math.floor(position.getZ() + dz * d / length);
            if (!world.isChunkLoaded(x >> 4, z >> 4)) return null;
            Block block = world.getBlockAt(x, feet, z);
            if (fenceBarrier(block)) return block;
            // Feet may be inside the upper half of the 1.5-block fence collision.
            if (feet > world.getMinHeight() && position.getY() - feet < 0.5) {
                Block below = world.getBlockAt(x, feet - 1, z);
                if (fenceBarrier(below)) return below;
            }
            if (!block.isPassable() && !MiningPolicy.canOpen(block)) return null;
        }
        return null;
    }

    /** Reinforce short, level, validated waypoints without fighting a live melee
     * target. Native navigation remains responsible for elevation changes. */
    private void driveZombieWaypoint(Mob mob, Location waypoint) {
        Location position = mob.getLocation();
        if (!mob.isOnGround() || position.getBlockY() != waypoint.getBlockY()
                || position.getBlockY() <= mob.getWorld().getMinHeight()) return;
        double dx = waypoint.getX() - position.getX(), dz = waypoint.getZ() - position.getZ();
        double length = Math.hypot(dx, dz);
        if (length < 0.05 || length > 1.5 || !game.insideCombat(waypoint)) return;
        World world = mob.getWorld();
        if (!walkable(world, waypoint.getBlockX(), waypoint.getBlockY(), waypoint.getBlockZ())) return;
        Block floor = world.getBlockAt(waypoint.getBlockX(), waypoint.getBlockY() - 1, waypoint.getBlockZ());
        if (!floor.getType().isSolid() || dangerous(floor.getType()) || fenceBarrier(floor)) return;
        for (double d = 0.2; d < length; d += 0.2) {
            int x = (int) Math.floor(position.getX() + dx * d / length);
            int z = (int) Math.floor(position.getZ() + dz * d / length);
            if (!walkable(world, x, position.getBlockY(), z)) return;
        }
        mob.getPathfinder().stopPathfinding();
        double speed = Math.min(0.20, length);
        mob.setVelocity(new Vector(dx / length * speed, mob.getVelocity().getY(), dz / length * speed));
        mob.lookAt(waypoint.getX(), waypoint.getY() + 1, waypoint.getZ(), LookAnchor.EYES);
    }

    /** One deliberate crossing, after an unsuccessful entrance search. */
    private boolean startFenceFlight(Mob mob, Block fence, Memory memory) {
        if (!Tag.FENCES.isTagged(fence.getType()) || !mob.isOnGround()) return false;
        Location position = mob.getLocation();
        int feet = position.getBlockY();
        int dx = fence.getX() - position.getBlockX(), dz = fence.getZ() - position.getBlockZ();
        if (fence.getY() != feet || Math.abs(dx) + Math.abs(dz) != 1) return false;
        if (Math.hypot(fence.getX() + .5 - position.getX(), fence.getZ() + .5 - position.getZ()) > 1.4) return false;
        World world = mob.getWorld();
        if (!fenceLandingClear(world, fence.getX(), feet, fence.getZ(), dx, dz)) return false;
        if (!walkable(world, position.getBlockX(), feet + 2, position.getBlockZ())) return false;
        memory.fenceRecovery.jumpAttempted();
        memory.fenceFlightTicks = FENCE_FLIGHT_TICKS;
        memory.fenceFlightGoal = new Location(world, fence.getX() + dx + .5, feet, fence.getZ() + dz + .5);
        memory.fenceFlightY = feet;
        memory.fenceFlightCrossing = false;
        memory.terrainAction = "fence flight";
        memory.breakTarget = null;
        memory.breakTicks = 0;
        memory.breaching = false;
        mob.getPathfinder().stopPathfinding();
        mob.setTarget(null);
        raiseShield(mob, false, 0);
        // Rise before pushing forward so the rail doesn't absorb the impulse.
        mob.setVelocity(new Vector(0, FENCE_JUMP_VELOCITY, 0));
        return true;
    }

    private void driveFenceFlight(Mob mob, Memory memory) {
        Location position = mob.getLocation();
        if (--memory.fenceFlightTicks <= 0
                || (memory.fenceFlightTicks < FENCE_FLIGHT_TICKS - 2 && mob.isOnGround())) {
            memory.fenceFlightTicks = 0;
            memory.fenceFlightGoal = null;
            memory.lastPathGoal = null;
            memory.terrainAction = "fence recovery";
            return;
        }
        Location landing = memory.fenceFlightGoal;
        if (landing == null || !game.insideCombat(landing)) {
            memory.fenceFlightTicks = 0;
            return;
        }
        mob.getPathfinder().stopPathfinding();
        if (position.getY() >= memory.fenceFlightY + 1.55) memory.fenceFlightCrossing = true;
        double dx = landing.getX() - position.getX(), dz = landing.getZ() - position.getZ();
        double length = Math.hypot(dx, dz);
        double speed = memory.fenceFlightCrossing && length > 0.05 ? Math.min(0.32, length) : 0;
        mob.setVelocity(new Vector(length > 0.001 ? dx / length * speed : 0,
                mob.getVelocity().getY(), length > 0.001 ? dz / length * speed : 0));
    }

    /** A fence jump needs headroom over the rail and a supported landing. */
    private boolean fenceLandingClear(World world, int x, int feet, int z, int dx, int dz) {
        if (dx != 0 && dz != 0) return false;
        if (feet + 3 >= world.getMaxHeight() || feet - 1 < world.getMinHeight()) return false;
        int lx = x + dx, lz = z + dz;
        if (!world.isChunkLoaded(lx >> 4, lz >> 4)) return false;
        if (!game.insideCombat(new Location(world, lx + 0.5, feet, lz + 0.5))) return false;
        Block floor = world.getBlockAt(lx, feet - 1, lz);
        return floor.getType().isSolid() && !dangerous(floor.getType())
                && walkable(world, lx, feet, lz)
                && walkable(world, x, feet + 2, z)
                && world.getBlockAt(x, feet + 1, z).isPassable()
                && world.getBlockAt(lx, feet + 2, lz).isPassable();
    }

    /** How far the ground in front of the mob drops: 0 is the same level. */
    private int dropDepth(World world, int x, int z, int feet) {
        for (int d = 1; d <= HOLE_DEPTH; d++) {
            if (hasFloor(world.getBlockAt(x, feet - d, z))) return d - 1;
        }
        return HOLE_DEPTH;
    }

    /** The number of missing floor cells in front of the mob. */
    private int gapWidth(World world, int feet, int fx, int fz, int stepX, int stepZ) {
        boolean[] floors = new boolean[GAP_SCAN];
        for (int i = 0; i < GAP_SCAN; i++) {
            Block floor = world.getBlockAt(fx + stepX * i, feet - 1, fz + stepZ * i);
            floors[i] = hasFloor(floor);
        }
        return TerrainTools.gapWidth(floors, GAP_SCAN);
    }

    /**
     * True when a block carries the mob: a full block, a stair or a slab all
     * count, water and lava count as well, because the mob swims in them.
     */
    private boolean hasFloor(Block block) {
        if (!block.isPassable()) return true;
        Material type = block.getType();
        return type == Material.WATER || type == Material.LAVA;
    }

    /**
     * Builds a floor over a gap so the mob can walk across it. The block is
     * journaled, so it is removed again when the match ends.
     */
    private boolean buildBridge(Mob mob, Location goal, World world, int feet, int fx, int fz) {
        if (!buildingAllowed()) return false;
        Block block = world.getBlockAt(fx, feet - 1, fz);
        if (!block.getType().isAir()) return false;
        if (!game.insideDestruction(block.getLocation())) return false;
        if (occupiedByPlayer(world, block.getLocation())) return false;
        if (!game.journalMobPlace(block, BUILD_BLOCK)) return false;
        block.setType(BUILD_BLOCK, false);
        return true;
    }

    /** Puts a block under the feet of a mob that is building itself up. */
    private boolean placeUnderneath(Mob mob, int baseY) {
        if (!buildingAllowed()) return false;
        Location position = mob.getLocation();
        Block block = mob.getWorld().getBlockAt(position.getBlockX(), baseY, position.getBlockZ());
        if (!block.getType().isAir()) return false;
        if (!game.insideDestruction(block.getLocation())) return false;
        if (occupiedByPlayer(mob.getWorld(), block.getLocation())) return false;
        if (!game.journalMobPlace(block, BUILD_BLOCK)) return false;
        block.setType(BUILD_BLOCK, false);
        return true;
    }

    /** True when a player stands in the cell, so no block is placed in them. */
    private boolean occupiedByPlayer(World world, Location cell) {
        for (Player player : world.getPlayers()) {
            Location at = player.getLocation();
            if (at.getWorld() != world) continue;
            if (at.getBlockX() == cell.getBlockX()
                    && at.getBlockY() == cell.getBlockY()
                    && at.getBlockZ() == cell.getBlockZ()) return true;
        }
        return false;
    }

    /**
     * True when the mobs may build themselves up towards a higher goal.
     * Building is a late game ability: it keeps the early waves fair and stops
     * a player from towering up. A wave that runs long unlocks it as well: a
     * player who hides on a roof is reached anyway, after the same time the
     * enemies start glowing.
     */
    private boolean buildingAllowed() {
        if (!plugin.getConfig().getBoolean("ai.building-enabled", true)) return false;
        return AbilityGate.percentOrTime(game.wave(), game.totalWaves(),
                plugin.getConfig().getInt("ai.building-from-wave-percent", 75),
                game.waveSeconds(),
                plugin.getConfig().getInt("ai.building-after-seconds", 300));
    }

    /**
     * True when the mobs may bridge a gap. Bridging works from the first wave:
     * a mob that cannot cross a trench would just stand in front of it.
     */
    private boolean bridgingAllowed() {
        if (!plugin.getConfig().getBoolean("ai.building-enabled", true)) return false;
        return waveGate("ai.bridging-from-wave-percent", 0);
    }

    /** True when the current wave is far enough for a percentage gated ability. */
    private boolean waveGate(String key, int defaultPercent) {
        return AbilityGate.percent(game.wave(), game.totalWaves(),
                plugin.getConfig().getInt(key, defaultPercent));
    }

    /**
     * Jumps the mob towards the goal. Paper has no jump call for mobs, so the
     * velocity does the work. The forward speed of the mob is kept, so the
     * jump covers more ground than a walk - but it never runs away, no matter
     * how often the jump is repeated.
     */
    private void jump(Mob mob, Location goal, double vertical, double horizontal) {
        Location position = mob.getLocation();
        double dx = goal.getX() - position.getX();
        double dz = goal.getZ() - position.getZ();
        double length = Math.hypot(dx, dz);
        Vector velocity = mob.getVelocity();
        double vx = velocity.getX();
        double vz = velocity.getZ();
        if (length > 0.001) {
            vx += dx / length * horizontal;
            vz += dz / length * horizontal;
        }
        double speed = Math.hypot(vx, vz);
        if (speed > MAX_JUMP_SPEED) {
            vx = vx / speed * MAX_JUMP_SPEED;
            vz = vz / speed * MAX_JUMP_SPEED;
        }
        mob.setVelocity(new Vector(vx, vertical, vz));
    }

    /** Jumps straight up, without drifting sideways. */
    private void jumpUp(Mob mob, double vertical) {
        mob.setVelocity(new Vector(0, vertical, 0));
    }

    /**
     * Starts a jump. The jump is kept alive for a few ticks, because the
     * mob's own AI cancels the velocity right away otherwise.
     */
    private void startJump(Mob mob, Location goal, Memory memory, double vertical, double horizontal) {
        memory.jumpTicks = JUMP_TICKS;
        memory.jumpGoal = goal.clone();
        memory.jumpVertical = vertical;
        memory.jumpHorizontal = horizontal;
        // The pathfinder would pull the mob back down.
        mob.getPathfinder().stopPathfinding();
        jump(mob, goal, vertical, horizontal);
    }

    /** True when the current path exists but does not reach its end. */
    private boolean pathBlocked(Mob mob) {
        Pathfinder.PathResult path = mob.getPathfinder().getCurrentPath();
        return path != null && !path.canReachFinalPoint();
    }

    /**
     * Raises the shield of a mob that is fighting and lowers it again when the
     * fight is over or when the mob is close enough to strike. A mob that
     * holds a shield uses it, it does not just carry it around.
     *
     * @param fighting true while the mob has a target
     * @param distanceSquared the squared distance to that target
     */
    private void raiseShield(Mob mob, boolean fighting, double distanceSquared) {
        EntityEquipment equipment = mob.getEquipment();
        if (equipment == null) return;
        boolean raised = mob.hasActiveItem() && mob.getActiveItemHand() == EquipmentSlot.OFF_HAND;
        boolean hasShield = equipment.getItemInOffHand().getType() == Material.SHIELD;
        // The shield goes up while the mob closes in and comes down again when
        // it can hit, so it never blocks its own attack.
        boolean close = fighting && distanceSquared < 9.0;
        boolean want = hasShield && fighting && !close;
        if (want && !raised) {
            mob.startUsingItem(EquipmentSlot.OFF_HAND);
        } else if (!want && raised) {
            mob.clearActiveItem();
        }
    }

    /**
     * Logs what a mob is doing. The log is throttled, so it stays readable
     * when many mobs are on the field.
     */
    private void debug(Mob mob, Memory memory, Player target, Location goal, double distance) {
        if (++memory.debugTicks < DEBUG_INTERVAL_TICKS) return;
        memory.debugTicks = 0;
        plugin.getLogger().info("AI " + mob.getType().name().toLowerCase(Locale.ROOT)
                + " goal=" + (target == null ? "anchor" : target.getName())
                + " dist=" + String.format(Locale.ROOT, "%.1f", distance)
                + " stuck=" + memory.progress.stuckTicks()
                + " mining=" + (memory.breakTarget == null ? "no"
                        : memory.breakTarget.getBlockX() + "," + memory.breakTarget.getBlockY()
                        + "," + memory.breakTarget.getBlockZ())
                + " terrain=" + memory.terrainAction
                + " ladder=" + (memory.ladder != null)
                + " ladderApproach=" + (memory.pendingLadder == null ? "no"
                    : memory.pendingLadder.base().getBlockX() + "," + memory.pendingLadder.base().getBlockY()
                        + "," + memory.pendingLadder.base().getBlockZ())
                + " waypoints=" + memory.route.size()
                + " hunting=" + game.hunting()
                + " fenceSearchDue=" + memory.fenceRecovery.searchDue()
                + " fenceFlight=" + memory.fenceFlightTicks
                + " pillar=" + memory.pillar);
    }

    /**
     * Picks the player the mob hunts. The mobs do not need a line of sight:
     * a player who hides in a box has to be found and dug out anyway.
     */
    private Player chooseTarget(Mob mob, Memory memory, boolean hunting) {
        double pursuit = plugin.getConfig().getDouble("ai.pursuit-radius", 32);
        double detection = plugin.getConfig().getDouble("ai.detection-radius", 24);
        if (hunting) {
            // A hunting mob knows where every player in the arena is.
            double arena = 2.0 * plugin.getConfig().getInt("arena.combat-radius", 80);
            detection = Math.max(detection, arena);
            pursuit = Math.max(pursuit, arena);
        }
        boolean requireLineOfSight = plugin.getConfig().getBoolean("ai.require-line-of-sight", false);
        Player current = mob.getTarget() instanceof Player player ? player : null;
        if (current == null && controlsZombieNavigation(mob) && memory.goalPlayer != null)
            current = Bukkit.getPlayer(memory.goalPlayer);
        String currentId = current != null ? current.getUniqueId().toString() : null;
        Location mobLocation = mob.getLocation();
        double currentDistance = Double.MAX_VALUE;
        if (current != null && current.getWorld() == mob.getWorld()) {
            currentDistance = mobLocation.distanceSquared(current.getLocation());
        }
        Map<String, Player> byId = new LinkedHashMap<>();
        List<TargetPicker.Candidate> candidates = new ArrayList<>();
        for (Player player : game.livingOnline()) {
            String id = player.getUniqueId().toString();
            byId.put(id, player);
            // A player in another world is never a candidate: the distance
            // between two worlds cannot even be measured.
            boolean sameWorld = player.getWorld() == mob.getWorld();
            double distance = sameWorld
                    ? mobLocation.distanceSquared(player.getLocation())
                    : Double.MAX_VALUE;
            candidates.add(new TargetPicker.Candidate(id, distance,
                    sameWorld && mob.hasLineOfSight(player),
                    game.alive(player.getUniqueId()), sameWorld));
        }
        // A player that got out of reach is followed for a moment.
        if (currentId != null && current != null && current.getWorld() == mob.getWorld()
                && currentDistance > pursuit * pursuit) {
            int maxLost = Math.max(1, plugin.getConfig().getInt("ai.lost-target-seconds", 6)) * 2;
            if (++memory.lostTargetTicks < maxLost
                    && (!requireLineOfSight || mob.hasLineOfSight(current))) {
                return current;
            }
        } else {
            memory.lostTargetTicks = 0;
        }
        String chosen = TargetPicker.pick(currentId, currentDistance, candidates,
                detection, pursuit, requireLineOfSight);
        return chosen == null ? null : byId.get(chosen);
    }

    /**
     * True when a hunting mob is close enough to its target to fight on its
     * own: a melee mob next to the player, a ranged mob within shooting
     * distance - both with a line of sight. Further away the plugin paths it.
     */
    private boolean engaged(Mob mob, Player target, double distance) {
        // Wither skeletons are melee; AbstractSkeleton also includes them.
        boolean ranged = (mob instanceof AbstractSkeleton && !(mob instanceof org.bukkit.entity.WitherSkeleton))
                || mob instanceof Pillager || mob instanceof Blaze;
        if (!mob.hasLineOfSight(target)) return false;
        if (ranged) return distance <= RANGED_ENGAGE_DISTANCE;
        if (distance > MELEE_ENGAGE_DISTANCE) return false;
        // A fence can be transparent to line of sight but still block a melee attack.
        Location from = mob.getLocation(), to = target.getLocation();
        if (Math.abs(from.getY() - to.getY()) > 1.0) return false;
        double dx = to.getX() - from.getX(), dz = to.getZ() - from.getZ();
        double length = Math.hypot(dx, dz);
        for (double d = 0.25; d < length; d += 0.25) {
            int x = (int) Math.floor(from.getX() + dx * d / length);
            int z = (int) Math.floor(from.getZ() + dz * d / length);
            if (!walkable(mob.getWorld(), x, from.getBlockY(), z)) return false;
        }
        return true;
    }

    /**
     * True when the mob already stands at its goal and nothing has to be
     * breached. A player behind a wall is not "arrived": the mob has to break
     * in, even when it can already see the player.
     */
    private boolean arrived(Mob mob, Location goal, Player target) {
        double reach = target == null ? 2.5 : 2.0;
        if (mob.getLocation().distance(goal) > reach) return false;
        return target == null || mob.hasLineOfSight(target);
    }

    /**
     * Opens a closed door or gate that stands between the mob and the goal.
     * The search covers the two blocks in front of the mob, the three columns
     * next to them and the four blocks around the mob itself, so a door is
     * found no matter from which side the mob approaches it.
     */
    private boolean openNearbyDoor(Mob mob, Location anchor) {
        Location location = mob.getLocation();
        World world = mob.getWorld();
        int y = location.getBlockY();
        List<int[]> cells = new ArrayList<>();
        double dx = anchor.getX() - location.getX();
        double dz = anchor.getZ() - location.getZ();
        double length = Math.hypot(dx, dz);
        if (length > 0.001) {
            double ux = dx / length, uz = dz / length;
            for (int step = 1; step <= 2; step++) {
                for (int side = -1; side <= 1; side++) {
                    cells.add(new int[]{
                            (int) Math.floor(location.getX() + ux * step - uz * side),
                            (int) Math.floor(location.getZ() + uz * step + ux * side)});
                }
            }
        }
        int bx = location.getBlockX(), bz = location.getBlockZ();
        cells.add(new int[]{bx, bz});
        cells.add(new int[]{bx + 1, bz});
        cells.add(new int[]{bx - 1, bz});
        cells.add(new int[]{bx, bz + 1});
        cells.add(new int[]{bx, bz - 1});
        for (int[] cell : cells) {
            for (int dy = -1; dy <= 2; dy++) {
                Block block = world.getBlockAt(cell[0], y + dy, cell[1]);
                // A block above the head or below the feet is only in reach if
                // it lies flat: a trapdoor in a roof or a floor, a fence gate
                // in a fence. A door stands upright and is always at the level
                // of the mob or right above its head.
                if ((dy < 0 || dy > 1) && !liesFlat(block)) continue;
                // Opening a door changes a block, so it obeys the same radius
                // as the mining: nothing outside the destruction zone is touched.
                if (!game.insideDestruction(block.getLocation())) continue;
                if (MiningPolicy.canOpen(block) && openDoor(block)) return true;
            }
        }
        return false;
    }

    /** True for a block that lies flat: a trapdoor or a fence gate. */
    private boolean liesFlat(Block block) {
        String type = block.getType().name();
        return type.endsWith("_TRAPDOOR") || type.endsWith("_FENCE_GATE");
    }

    /**
     * Opens a door. A door is two blocks tall, so both halves have to be
     * updated - otherwise tall mobs still collide with the upper half.
     */
    private boolean openDoor(Block block) {
        String type = block.getType().name();
        // Treat wooden doors, trapdoors and fence gates; never open iron/redstone doors.
        if (type.equals("IRON_DOOR") || type.equals("IRON_TRAPDOOR")
                || type.contains("COPPER")) return false;
        BlockData data = block.getBlockData();
        if (!(data instanceof Openable openable)) return false;
        // A trapdoor is a single block, even though its data is "bisected": the
        // top half lies flat on the floor, the bottom half hangs from the
        // ceiling. Treating it like a two block door would look for a second
        // half that does not exist and give up.
        if (!type.endsWith("_DOOR")) {
            if (openable.isOpen()) return false;
            openable.setOpen(true);
            block.setBlockData(data, false);
            return true;
        }
        if (data instanceof Bisected bisected) {
            Block bottom = bisected.getHalf() == Bisected.Half.TOP
                    ? block.getRelative(BlockFace.DOWN) : block;
            Block top = bisected.getHalf() == Bisected.Half.TOP
                    ? block : block.getRelative(BlockFace.UP);
            BlockData bottomData = bottom.getBlockData();
            BlockData topData = top.getBlockData();
            if (!(bottomData instanceof Openable bottomOpen)
                    || !(topData instanceof Openable topOpen)) return false;
            if (bottomOpen.isOpen() && topOpen.isOpen()) return false;
            bottomOpen.setOpen(true);
            topOpen.setOpen(true);
            bottom.setBlockData(bottomData, false);
            top.setBlockData(topData, false);
            return true;
        }
        if (openable.isOpen()) return false;
        openable.setOpen(true);
        block.setBlockData(data, false);
        return true;
    }

    private boolean tryMine(Mob mob, Location goal, Memory memory, Block block) {
        if (block == null || !game.insideDestruction(block.getLocation())) return false;
        boolean desperate = game.desperateMining();
        if (!MiningPolicy.mayBreak(mob, block, desperate)) return false;
        Location target = block.getLocation();
        if (memory.breakTarget == null || !memory.breakTarget.equals(target)) {
            memory.breakTarget = target.clone();
            memory.breakTicks = 0;
            memory.breakBlockData = block.getBlockData().getAsString();
        }
        if (!block.getBlockData().getAsString().equals(memory.breakBlockData)) {
            memory.breakTarget = null;
            memory.breakTicks = 0;
            return false;
        }
        // The mob is breaking its way in: it keeps doing that until it reaches
        // the player, without waiting for another stall.
        memory.breaching = true;
        ItemStack tool = Objects.requireNonNull(mob.getEquipment()).getItemInMainHand();
        // A block that the mob may not break with its tool takes longer: the
        // desperate break with bare hands is slow, but it gets through.
        double factor = breakTimeFactor();
        if (desperate && !MiningPolicy.mayBreak(mob, block)) {
            factor *= game.desperateBreakFactor();
        }
        int requiredTicks = Math.max(CONTROL_INTERVAL_TICKS,
                (int) Math.ceil(MiningPolicy.estimatedTicks(block, tool, desperate) * factor));
        memory.breakTicks += CONTROL_INTERVAL_TICKS;
        float progress = Math.min(1f, (float) memory.breakTicks / requiredTicks);
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (player.getWorld() == block.getWorld()
                    && player.getLocation().distanceSquared(target) < 48 * 48)
                player.sendBlockDamage(target, progress, mob);
        }
        if (memory.breakTicks >= requiredTicks) {
            // Revalidate against player modifications and fire our custom veto hook.
            if (!game.insideDestruction(target) || !MiningPolicy.mayBreak(mob, block, desperate)) {
                memory.breakTarget = null;
                return true;
            }
            if (!regionProtectionDetected() && canBreakEntireStructure(mob, block)) {
                SiegeBlockBreakEvent event = new SiegeBlockBreakEvent(mob, block);
                Bukkit.getPluginManager().callEvent(event);
                if (!event.isCancelled() && game.journalMobBreak(block)) {
                    Block other = matchingDoorHalf(block);
                    if (other == null || game.journalMobBreak(other)) {
                        // Multi-block doors must be journaled and broken as a unit.
                        block.setType(Material.AIR, false);
                        if (other != null) other.setType(Material.AIR, false);
                    }
                }
            }
            memory.breakTarget = null;
            memory.breakTicks = 0;
            memory.progress.reset();
            mob.getPathfinder().moveTo(goal, 1.0);
        }
        return true;
    }

    /**
     * How long a mob needs to break a block, as a factor of the normal time.
     * The early waves keep the fair, slow breaching; from the last quarter of
     * the waves the mobs break through their walls faster.
     */
    private double breakTimeFactor() {
        double speed = plugin.getConfig().getDouble("mining.late-breach-speed", 2.0);
        return WaveMath.breakTimeFactor(game.wave(), game.totalWaves(), speed);
    }

    private boolean regionProtectionDetected() {
        if (!plugin.getConfig().getBoolean("mining.deny-if-protection-plugin-present", true))
            return false;
        // Never bypass claims by assuming a plugin-issued BlockBreakEvent is a player break.
        String protection = plugin.protectionPlugin();
        if (protection == null) return false;
        if (!protection.equals(warnedProtection)) {
            warnedProtection = protection;
            plugin.getLogger().warning("Siege: " + protection + " is installed, so a siege mob may not "
                    + "break blocks. Set mining.deny-if-protection-plugin-present to false if you "
                    + "accept that siege mobs breach protected blocks.");
        }
        return true;
    }

    private boolean canBreakEntireStructure(Mob mob, Block block) {
        Block other = matchingDoorHalf(block);
        return other == null || (game.insideDestruction(other.getLocation())
                && MiningPolicy.mayBreak(mob, other));
    }

    private Block matchingDoorHalf(Block block) {
        BlockData data = block.getBlockData();
        if (!(data instanceof org.bukkit.block.data.type.Door door)) return null;
        Block other = block.getRelative(door.getHalf() == Bisected.Half.TOP
                ? BlockFace.DOWN : BlockFace.UP);
        if (other.getType() != block.getType()) return null;
        return other;
    }

    private static final class Memory {
        /** How close the mob has come to its goal so far. */
        final ProgressTracker progress = new ProgressTracker();
        /** The player the mob hunts, null when it goes for the anchor. */
        UUID goalPlayer;
        Location breakTarget;
        String breakBlockData;
        /** True while the mob is breaking its way towards the player. */
        boolean breaching;
        int pathTick;
        Location lastPosition;
        Location lastPathPoint;
        Location lastPathGoal;
        final Deque<Location> route = new ArrayDeque<>();
        Location routeTarget;
        LadderAccess pendingLadder;
        final Map<Location, Integer> failedLadders = new HashMap<>();
        boolean verticalSearchDone;
        int routeTicks;
        int routeCooldown;
        int climbCooldown;
        boolean engaged;
        Location jumpGoal;
        final FenceRecovery fenceRecovery = new FenceRecovery();
        int fenceFlightTicks;
        Location fenceFlightGoal;
        int fenceFlightY;
        boolean fenceFlightCrossing;
        int breakTicks;
        int lostTargetTicks;
        /** The ladder the mob climbs, null while it walks. */
        Location ladder;
        /** The Y of the highest ladder block of the run. */
        int ladderTopY;
        /** The platform the mob steps onto at the top of the ladder. */
        Location exit;
        LadderClimb.Phase climbPhase;
        int climbTicks;
        int climbBestY;
        /** True while the mob builds itself up towards a higher goal. */
        boolean pillar;
        /** The block level the mob puts its next step under. */
        int pillarBaseY;
        int pillarTicks;
        /** Ticks a jump is still running. */
        int jumpTicks;
        /** The vertical speed of the running jump. */
        double jumpVertical;
        /** The forward speed of the running jump. */
        double jumpHorizontal;
        /** Ticks the mob is still pushed off its ledge. */
        int dropTicks;
        /** The edge cell the mob jumps down from. */
        int dropX;
        int dropZ;
        /** The height the mob jumped down from. */
        double dropStartY;
        /** Control ticks until the mob looks for a ledge again. */
        int dropCooldown;
        /** Ticks until the mob may jump or bridge again. */
        int terrainCooldown;
        /** The last terrain action of the mob, for the debug log. */
        String terrainAction = "none";
        /** Ticks until the next debug line of this mob. */
        int debugTicks;
    }
}
