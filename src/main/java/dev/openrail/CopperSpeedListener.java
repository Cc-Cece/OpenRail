package dev.openrail;

import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Rail;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

/**
 * Unified minecart speed controller handling (in priority order, highest first):
 * <ol>
 *   <li>Safety layer: progressive braking when approaching the destination station, and automatic slowdown
 *       for curves and junctions</li>
 *   <li>Minecart bound speed (persisted in entity PDC via {@code /dest <station> <amount> <speed>})</li>
 *   <li>{@code [speed]} limit signs (persisted on the cart until the next sign or arrival)</li>
 *   <li>Global cruise speed and copper rail acceleration ({@link SpeedSettings})</li>
 * </ol>
 */
public final class CopperSpeedListener implements Listener {

    private static final double EPSILON = 1e-6;
    /** Fraction of its velocity a ridden minecart moves per tick in vanilla. */
    private static final double RIDDEN_MOVE_FACTOR = 0.75;
    /** Minimum coasting speed (blocks/tick) during final station approach so carts don't stall short. */
    private static final double MIN_APPROACH_BPT = 0.12;
    private static final int MIN_BRAKE_BLOCKS = 4;
    private static final int MAX_BRAKE_BLOCKS = 16;

    private final Plugin plugin;
    private final CopperSpeedSettings settings;
    private final SpeedSettings speedSettings;
    private final SpeedSignRegistry speedSigns;
    private final JunctionRegistry junctions;
    private final StationRegistry stations;
    private final CartDestination cartDestination;
    private final DestinationStore store;
    private final TripPlanner planner;
    private final ArrivalListener arrivalListener;
    private PortalTransferManager portalTransfer;
    private final NamespacedKey boostedKey;

    public CopperSpeedListener(Plugin plugin, CopperSpeedSettings settings, SpeedSettings speedSettings,
                               SpeedSignRegistry speedSigns, JunctionRegistry junctions, StationRegistry stations,
                               CartDestination cartDestination, DestinationStore store, TripPlanner planner,
                               ArrivalListener arrivalListener) {
        this.plugin = plugin;
        this.settings = settings;
        this.speedSettings = speedSettings;
        this.speedSigns = speedSigns;
        this.junctions = junctions;
        this.stations = stations;
        this.cartDestination = cartDestination;
        this.store = store;
        this.planner = planner;
        this.arrivalListener = arrivalListener;
        this.boostedKey = new NamespacedKey(plugin, "copper_boosted");
    }

    void setPortalTransfer(PortalTransferManager portalTransfer) {
        this.portalTransfer = portalTransfer;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onMove(VehicleMoveEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart)) {
            return;
        }
        if (portalTransfer != null && portalTransfer.isHeld(cart)) {
            return;
        }
        if (shouldBypassForConstantSpeed(speedSettings.speedMode(), cartDestination.hasDestination(cart))) {
            return;
        }
        Player rider = RailUtil.rider(cart);
        if (rider == null) {
            if (isBoosted(cart)) {
                reset(cart);
            }
            return;
        }
        Block rail = RailUtil.railAt(event.getTo());
        if (rail == null) {
            return; // airborne or derailed: keep the current speed rather than jolting it
        }
        // If ArrivalListener just brought this cart to a stop on its destination platform, don't interfere.
        if (arrivalListener.justStoppedOn(cart, rail)) {
            return;
        }

        // 1. Update active [speed] sign limit when passing under a speed sign
        SpeedSignRegistry.Entry signEntry = speedSigns.at(BlockKey.of(rail));
        if (signEntry != null) {
            cartDestination.setSpeedLimit(cart, signEntry.speedBps());
        }

        // 2. Base straight-track speed: bound speed > [speed] sign > max(cruise-speed, copper), capped by max-speed
        Double boundSpeed = cartDestination.getBoundSpeed(cart);
        Double activeLimit = cartDestination.getSpeedLimit(cart);
        double copperMult = settings.enabled() ? multiplierUnder(rail) : 1.0;
        double targetBps = speedSettings.effectiveSpeedBps(copperMult, activeLimit, boundSpeed);
        double targetBpt = SpeedSettings.clampBpt(targetBps / SpeedSettings.TICKS_PER_SECOND);

        // Determine travel direction along the rail
        Rail.Shape shape = RailUtil.shapeOf(rail);
        Vector vel = cart.getVelocity();
        Side out = shape == null ? null : outgoing(shape, vel.getX(), vel.getZ());
        if (out == null && shape != null) {
            out = outgoing(shape, event.getTo().getX() - event.getFrom().getX(), event.getTo().getZ() - event.getFrom().getZ());
        }

        // 3. Curve and junction automatic slowdown (safety layer)
        boolean curveOrJunction = speedSettings.curveMaxSpeedBpt() < targetBpt
            && isCurveOrJunctionAhead(rail, shape, out, Math.max(targetBpt, cart.getMaxSpeed()));

        // 4. Destination station progressive braking (safety layer; non-destination stations are ignored)
        boolean braking = false;
        Double brakeCapBpt = null;
        double preBrakeBpt = curveOrJunction ? Math.min(targetBpt, speedSettings.curveMaxSpeedBpt()) : targetBpt;
        String destKey = cartDestination.effectiveDestination(cart, rider, store);
        if (speedSettings.autoBrake() && destKey != null && out != null) {
            int brakeDistance = clampInt((int) Math.ceil(Math.max(preBrakeBpt, cart.getMaxSpeed()) * 14.0),
                MIN_BRAKE_BLOCKS, MAX_BRAKE_BLOCKS);
            int distToDest = distanceToDestination(rider, destKey, rail, out, brakeDistance);
            if (distToDest > 0) {
                braking = true;
                double rem = remainingInBlock(event.getTo(), rail, out);
                double exactDist = (distToDest - 1) + rem; // 0.0 right as cart enters destination block
                double ratio = Math.max(0.0, Math.min(1.0, exactDist / brakeDistance));
                brakeCapBpt = MIN_APPROACH_BPT + Math.max(0.0, preBrakeBpt - MIN_APPROACH_BPT) * Math.sqrt(ratio);
            }
        }
        targetBpt = resolveTargetBpt(speedSettings, copperMult, activeLimit, boundSpeed, curveOrJunction, brakeCapBpt);

        // 5. Preserve vanilla untouched carts when target equals baseMaxSpeed and nothing modified them
        if (Math.abs(targetBpt - settings.baseMaxSpeed()) < EPSILON && !isBoosted(cart)) {
            return;
        }
        apply(cart, targetBpt, braking, shape, out);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExit(VehicleExitEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart) || !isBoosted(cart)) {
            return;
        }
        // Passengers are only updated after the event, so check on the next tick.
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (cart.isValid() && !hasPlayer(cart)) {
                reset(cart);
            }
        });
    }

    /**
     * In {@link SpeedMode#PLUGIN} mode, destination-bound minecarts are owned exclusively by
     * {@link ConstantSpeedController}; normal carts and all carts in {@link SpeedMode#VANILLA} mode
     * remain under {@link CopperSpeedListener}'s vanilla physics and momentum-trimming logic.
     */
    static boolean shouldBypassForConstantSpeed(SpeedMode mode, boolean isBoundCart) {
        return mode == SpeedMode.PLUGIN && isBoundCart;
    }

    /**
     * Pure speed priority resolver (blocks/tick):
     * safety layer (destination braking &amp; curve/junction cap) &gt; bound speed &gt; {@code [speed]} sign &gt;
     * {@code max(cruise-speed, copper)}.
     */
    static double resolveTargetBpt(SpeedSettings speedSettings, double copperMultiplier,
                                   Double activeSignLimitBps, Double boundSpeedBps,
                                   boolean curveOrJunctionAhead, Double brakeCapBpt) {
        double targetBps = speedSettings.effectiveSpeedBps(copperMultiplier, activeSignLimitBps, boundSpeedBps);
        double targetBpt = SpeedSettings.clampBpt(targetBps / SpeedSettings.TICKS_PER_SECOND);
        if (curveOrJunctionAhead) {
            double curveCapBpt = speedSettings.curveMaxSpeedBpt();
            if (curveCapBpt < targetBpt) {
                targetBpt = curveCapBpt;
            }
        }
        if (brakeCapBpt != null && Double.isFinite(brakeCapBpt)) {
            targetBpt = Math.min(targetBpt, SpeedSettings.clampBpt(brakeCapBpt));
        }
        return targetBpt;
    }

    /**
     * Pure target speed resolver (blocks/second) shared with {@link ConstantSpeedController},
     * reusing {@link SpeedSettings#effectiveSpeedBps} with priority:
     * safety layer (destination braking &amp; curve/junction cap) &gt; bound speed &gt; {@code [speed]} sign &gt;
     * {@code max(cruise-speed, copper)}. Allows {@code brakeCapBps == 0.0} for full station stops.
     */
    static double resolveTargetBps(SpeedSettings speedSettings, double copperMultiplier,
                                   Double activeSignLimitBps, Double boundSpeedBps,
                                   Double curveCapBps, Double brakeCapBps) {
        double targetBps = speedSettings.effectiveSpeedBps(copperMultiplier, activeSignLimitBps, boundSpeedBps);
        if (curveCapBps != null && Double.isFinite(curveCapBps) && curveCapBps >= 0.0) {
            targetBps = Math.min(targetBps, curveCapBps);
        }
        if (brakeCapBps != null && Double.isFinite(brakeCapBps)) {
            targetBps = Math.min(targetBps, Math.max(0.0, brakeCapBps));
        }
        return Math.max(0.0, Math.min(SpeedSettings.MAX_BPT * SpeedSettings.TICKS_PER_SECOND, targetBps));
    }

    /** Highest multiplier among the blocks 1..searchDepth beneath the rail, or 1.0. */
    double multiplierUnder(Block rail) {
        double best = 1.0;
        Block below = rail;
        for (int i = 0; i < settings.searchDepth(); i++) {
            below = below.getRelative(BlockFace.DOWN);
            Double m = settings.multiplierFor(below.getType());
            if (m != null && (best == 1.0 || m > best)) {
                best = m;
            }
        }
        return best;
    }

    private boolean isCurveOrJunctionAhead(Block rail, Rail.Shape shape, Side out, double currentBpt) {
        if ((shape != null && RailShapes.isCurve(shape)) || junctions.isJunctionRail(BlockKey.of(rail))) {
            return true;
        }
        if (out == null) {
            return false;
        }
        int lookahead = clampInt((int) Math.ceil(currentBpt * 4.0), 2, 6);
        Block cur = rail;
        Side dir = out;
        for (int k = 1; k <= lookahead; k++) {
            Block next = RailUtil.nextRail(cur, dir);
            if (next == null) {
                return false;
            }
            if (junctions.isJunctionRail(BlockKey.of(next))) {
                return true;
            }
            Rail.Shape nextShape = RailUtil.shapeOf(next);
            if (nextShape == null) {
                return false;
            }
            if (RailShapes.isCurve(nextShape)) {
                return true;
            }
            Side nextOut = RailShapes.exit(nextShape, dir.opposite());
            if (nextOut == null) {
                return false;
            }
            cur = next;
            dir = nextOut;
        }
        return false;
    }

    /**
     * Traces up to {@code maxBlocks} rail blocks ahead along the cart's path; returns the distance in blocks
     * to the cart's destination station platform rail, or -1 if not within range.
     */
    private int distanceToDestination(Player rider, String destKey, Block startRail, Side out, int maxBlocks) {
        Block cur = startRail;
        Side dir = out;
        for (int d = 1; d <= maxBlocks; d++) {
            Block next = RailUtil.nextRail(cur, dir);
            if (next == null) {
                return -1;
            }
            Station station = stations.at(BlockKey.of(next));
            if (station != null && station.key().equals(destKey)) {
                return d;
            }
            Side in = dir.opposite();
            Side nextOut = null;
            if (junctions.isJunctionRail(BlockKey.of(next))) {
                nextOut = planner.peekPlannedExit(rider, destKey, TrackNodes.junction(BlockKey.of(next)), in);
            }
            if (nextOut == null) {
                Rail.Shape nextShape = RailUtil.shapeOf(next);
                if (nextShape == null) {
                    return -1;
                }
                nextOut = RailShapes.exit(nextShape, in);
            }
            if (nextOut == null) {
                return -1;
            }
            cur = next;
            dir = nextOut;
        }
        return -1;
    }

    private static double remainingInBlock(Location pos, Block rail, Side out) {
        double rem = switch (out) {
            case EAST -> rail.getX() + 1.0 - pos.getX();
            case WEST -> pos.getX() - rail.getX();
            case SOUTH -> rail.getZ() + 1.0 - pos.getZ();
            case NORTH -> pos.getZ() - rail.getZ();
        };
        return Math.max(0.0, Math.min(1.0, rem));
    }

    /**
     * Whether moving along {@code out} on {@code shape} climbs a slope
     * (e.g. {@link Rail.Shape#ASCENDING_EAST} ascends toward {@link Side#EAST}).
     */
    static boolean isUphill(Rail.Shape shape, Side out) {
        return out != null && RailShapes.ascendingSide(shape) == out;
    }

    /**
     * Whether {@link #trimHiddenMomentum} should trim hidden cart velocity.
     * Skipped when climbing an ascending rail without active station braking so gravity pullback does not
     * starve powered-rail climbing momentum (while {@link Minecart#setMaxSpeed} still caps per-tick movement).
     * Enabled on flat rails, downhill slopes, and whenever destination braking is active.
     */
    static boolean shouldTrimMomentum(Rail.Shape shape, Side out, boolean braking) {
        return braking || !isUphill(shape, out);
    }

    private void apply(Minecart cart, double targetMaxSpeed, boolean braking, Rail.Shape shape, Side out) {
        double current = cart.getMaxSpeed();
        boolean allowTrim = shouldTrimMomentum(shape, out, braking);
        if (Math.abs(current - targetMaxSpeed) >= EPSILON) {
            if (allowTrim) {
                if (targetMaxSpeed > current) {
                    trimHiddenMomentum(cart, current);
                } else {
                    trimHiddenMomentum(cart, targetMaxSpeed);
                }
            }
            cart.setMaxSpeed(targetMaxSpeed);
            if (Math.abs(targetMaxSpeed - settings.baseMaxSpeed()) < EPSILON) {
                cart.getPersistentDataContainer().remove(boostedKey);
            } else {
                cart.getPersistentDataContainer().set(boostedKey, PersistentDataType.BOOLEAN, true);
            }
        } else if (braking && allowTrim) {
            trimHiddenMomentum(cart, targetMaxSpeed);
        }

        // Anti-stall assist during final station braking so friction doesn't stop the cart 1 block short.
        if (braking && out != null) {
            Vector v = cart.getVelocity();
            double horiz = Math.hypot(v.getX(), v.getZ());
            double minVel = MIN_APPROACH_BPT / RIDDEN_MOVE_FACTOR;
            if (horiz < minVel * 0.85) {
                cart.setVelocity(new Vector(out.dx * minVel, v.getY(), out.dz * minVel));
            }
        }
    }

    /**
     * Vanilla only caps how far a cart moves each tick (0.75 x velocity for a ridden cart, clamped to
     * the max speed); the velocity itself can keep building up to 2.0 on powered rails. Trimming to
     * {@code capSpeed / 0.75} ensures smooth acceleration and prompt braking/curve slowdown.
     */
    private static void trimHiddenMomentum(Minecart cart, double capSpeed) {
        Vector v = cart.getVelocity();
        double horizontal = Math.hypot(v.getX(), v.getZ());
        double limit = capSpeed / RIDDEN_MOVE_FACTOR;
        if (horizontal > limit && horizontal > EPSILON) {
            double k = limit / horizontal;
            cart.setVelocity(new Vector(v.getX() * k, v.getY(), v.getZ() * k));
        }
    }

    private void reset(Minecart cart) {
        cart.setMaxSpeed(settings.baseMaxSpeed());
        cart.getPersistentDataContainer().remove(boostedKey);
        if (!cartDestination.hasDestination(cart)) {
            cartDestination.clearSpeedLimit(cart);
        }
    }

    private boolean isBoosted(Minecart cart) {
        return cart.getPersistentDataContainer().has(boostedKey, PersistentDataType.BOOLEAN);
    }

    private static Side outgoing(Rail.Shape shape, double vx, double vz) {
        Side best = null;
        double bestDot = 1e-4;
        for (Side s : RailShapes.sides(shape)) {
            double dot = s.dx * vx + s.dz * vz;
            if (dot > bestDot) {
                best = s;
                bestDot = dot;
            }
        }
        return best;
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    private static boolean hasPlayer(Minecart cart) {
        for (Entity passenger : cart.getPassengers()) {
            if (passenger instanceof Player) {
                return true;
            }
        }
        return false;
    }
}
