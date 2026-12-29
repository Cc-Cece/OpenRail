package dev.openrail;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Powerable;
import org.bukkit.block.data.Rail;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.event.world.EntitiesUnloadEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

/**
 * Plugin-driven constant-speed controller for destination-bound minecarts ({@link SpeedMode#PLUGIN}).
 *
 * <p>Each controlled bound minecart maintains a scalar speed parameter (blocks/second) that smoothly
 * approaches its resolved target speed every tick using {@link SpeedSettings#accelerationBps2()} and
 * {@link SpeedSettings#decelerationBps2()}. Velocity is written directly along the rail direction every
 * server tick (before entity movement), pre-calibrated for vanilla's ridden/empty movement factor,
 * slope gravity, and unpowered powered-rail braking so flat, uphill, and downhill tracks run at the
 * exact same speed.
 *
 * <p>Normal (unbound) minecarts are never touched, and when {@link SpeedMode#VANILLA} is configured
 * this controller stays completely inactive.
 */
final class ConstantSpeedController implements Listener {

    private static final double EPSILON = 1e-6;
    /** Duration of one server tick in seconds (1 / 20). */
    static final double DT = 1.0 / SpeedSettings.TICKS_PER_SECOND;
    /** Vanilla movement multiplier applied to a ridden minecart's horizontal velocity per tick. */
    static final double RIDDEN_MOVE_FACTOR = 0.75;
    /** Vanilla movement multiplier applied to an empty (unridden) minecart's horizontal velocity per tick. */
    static final double EMPTY_MOVE_FACTOR = 1.0;
    /** Vanilla slope gravity impulse (1/128) applied along ascending rails before move(). */
    static final double SLOPE_GRAVITY = 0.0078125;
    /** Vanilla internal horizontal velocity ceiling inside OldMinecartBehavior#moveAlongTrack. */
    static final double VANILLA_VELOCITY_CAP = 2.0;
    /** Slightly above vanilla's 0.03 stop threshold on unpowered POWERED_RAIL blocks. */
    static final double UNPOWERED_RAIL_MIN_VEL = 0.031;
    /** Minimum final-approach speed (blocks/second) before entering the destination rail so carts never stall short. */
    static final double MIN_APPROACH_BPS = 1.0;
    /** Safety margin (blocks) ahead of the destination rail edge for kinematic braking envelope. */
    static final double BRAKE_SAFETY_MARGIN = 0.75;
    /** Safety margin (blocks) ahead of curves/junctions so carts reach curve speed before entering the turn. */
    static final double CURVE_SAFETY_MARGIN = 1.0;
    /** Hard upper bound on direct block-by-block forward rail tracing. */
    static final int MAX_LOOKAHEAD_BLOCKS = 160;

    record TrackDirection(Side entrySide, Side heading) {
    }

    private record LookaheadResult(int distToCurve, int distToDest) {
    }

    static final class CartState {
        final Minecart cart;
        double speedBps;
        Side heading;
        Side entrySide;
        BlockKey lastRail;
        Rail.Shape lastShape;
        double lastX;
        double lastZ;
        boolean hasLastPos;
        int stalledTicks;
        boolean allowEmpty;

        int cachedLookaheadBlocks;
        int distToCurve = -1;
        int distToDest = -1;
        String cachedDestKey;
        boolean hasLookahead;

        CartState(Minecart cart, double speedBps, Side entrySide, Side heading) {
            this.cart = cart;
            this.speedBps = speedBps;
            this.entrySide = entrySide;
            this.heading = heading;
        }
    }

    private final Plugin plugin;
    private final CopperSpeedSettings copper;
    private final SpeedSettings speedSettings;
    private final SpeedSignRegistry speedSigns;
    private final JunctionRegistry junctions;
    private final StationRegistry stations;
    private final CartDestination cartDestination;
    private final DestinationStore store;
    private final TripPlanner planner;
    private final ArrivalListener arrivalListener;
    private PortalTransferManager portalTransfer;

    private final NamespacedKey constSpeedKey;
    private final NamespacedKey constHeadingKey;
    private final NamespacedKey constEntryKey;
    private final Map<UUID, CartState> activeCarts = new HashMap<>();

    private BukkitTask task;

    ConstantSpeedController(Plugin plugin, CopperSpeedSettings copper, SpeedSettings speedSettings,
                            SpeedSignRegistry speedSigns, JunctionRegistry junctions, StationRegistry stations,
                            CartDestination cartDestination, DestinationStore store, TripPlanner planner,
                            ArrivalListener arrivalListener) {
        this.plugin = plugin;
        this.copper = copper;
        this.speedSettings = speedSettings;
        this.speedSigns = speedSigns;
        this.junctions = junctions;
        this.stations = stations;
        this.cartDestination = cartDestination;
        this.store = store;
        this.planner = planner;
        this.arrivalListener = arrivalListener;
        this.constSpeedKey = new NamespacedKey(plugin, "const_speed_bps");
        this.constHeadingKey = new NamespacedKey(plugin, "const_heading");
        this.constEntryKey = new NamespacedKey(plugin, "const_entry");
    }

    void start() {
        if (speedSettings.speedMode() != SpeedMode.PLUGIN || task != null) {
            return;
        }
        scanLoadedBoundCarts();
        task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    void shutdown() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        for (CartState state : activeCarts.values()) {
            Minecart cart = state.cart;
            if (cart.isValid() && cartDestination.hasDestination(cart)) {
                saveStateToPdc(cart, state);
            }
        }
        activeCarts.clear();
    }

    void setPortalTransfer(PortalTransferManager portalTransfer) {
        this.portalTransfer = portalTransfer;
    }

    /**
     * Starts constant-speed control for a newly boarded bound cart from 0 blocks/second along {@code launchSide}.
     */
    void startFromZero(Minecart cart, Block rail, Side launchSide) {
        startWithSpeed(cart, rail, launchSide, 0.0, false);
    }

    /**
     * Resumes constant-speed control after a cross-dimension portal transfer at {@code speedBps} along
     * {@code heading}, optionally keeping control for an empty (unridden) bound cart.
     */
    void resumeAfterPortal(Minecart cart, Block rail, Side heading, double speedBps, boolean allowEmpty) {
        double clamped = (!Double.isFinite(speedBps) || speedBps < 0.0)
            ? 0.0
            : Math.min(SpeedSettings.MAX_BPT * SpeedSettings.TICKS_PER_SECOND, speedBps);
        startWithSpeed(cart, rail, heading, clamped, allowEmpty);
    }

    private void startWithSpeed(Minecart cart, Block rail, Side launchSide, double initialSpeedBps, boolean allowEmpty) {
        if (cart == null || !cart.isValid() || rail == null || launchSide == null) {
            return;
        }
        if (!shouldControl(speedSettings.speedMode(), cartDestination.hasDestination(cart))) {
            return;
        }
        Rail.Shape shape = RailUtil.shapeOf(rail);
        Side entry = shape == null ? launchSide.opposite() : inferredEntry(shape, launchSide);
        CartState state = new CartState(cart, initialSpeedBps, entry, launchSide);
        state.allowEmpty = allowEmpty;
        state.lastRail = BlockKey.of(rail);
        state.lastShape = shape;
        Location loc = cart.getLocation();
        state.lastX = loc.getX();
        state.lastZ = loc.getZ();
        state.hasLastPos = true;

        cart.setMaxSpeed(SpeedSettings.MAX_BPT);
        if (initialSpeedBps <= 0.0) {
            cart.setVelocity(new Vector(0.0, 0.0, 0.0));
        } else {
            double velMag = calibratedVelocityMagnitude(
                initialSpeedBps, !cart.getPassengers().isEmpty(), shape, launchSide, isUnpoweredPoweredRail(rail));
            cart.setVelocity(velocityVector(velMag, entry, launchSide));
        }
        activeCarts.put(cart.getUniqueId(), state);
        saveStateToPdc(cart, state);
    }

    /** Current constant-speed parameter (blocks/second) for a tracked cart, or null if not controlled. */
    Double currentSpeedBps(Minecart cart) {
        if (cart == null || speedSettings.speedMode() != SpeedMode.PLUGIN) {
            return null;
        }
        CartState state = activeCarts.get(cart.getUniqueId());
        return state == null ? null : state.speedBps;
    }

    /** Clears runtime state, PDC persistence, and restores vanilla maxSpeed for a cart. */
    void clearCart(Minecart cart) {
        if (cart == null) {
            return;
        }
        activeCarts.remove(cart.getUniqueId());
        clearPdcAndResetSpeed(cart);
    }

    private void clearPdcAndResetSpeed(Minecart cart) {
        if (!cart.isValid()) {
            return;
        }
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        pdc.remove(constSpeedKey);
        pdc.remove(constHeadingKey);
        pdc.remove(constEntryKey);
        cart.setMaxSpeed(copper.baseMaxSpeed());
        if (!arrivalListener.isPendingDisposal(cart)) {
            Vector v = cart.getVelocity();
            double horiz = Math.hypot(v.getX(), v.getZ());
            double limit = copper.baseMaxSpeed();
            if (horiz > limit && horiz > EPSILON) {
                double k = limit / horiz;
                cart.setVelocity(new Vector(v.getX() * k, v.getY(), v.getZ() * k));
            }
        }
    }

    private void scanLoadedBoundCarts() {
        for (World world : Bukkit.getWorlds()) {
            for (Minecart cart : world.getEntitiesByClass(Minecart.class)) {
                if (!cart.isValid()) {
                    continue;
                }
                if (cartDestination.hasDestination(cart) && RailUtil.rider(cart) != null) {
                    if (hasSavedState(cart)) {
                        restoreFromPdc(cart);
                    }
                } else if (hasSavedState(cart)) {
                    clearPdcAndResetSpeed(cart);
                }
            }
        }
    }

    private void tick() {
        if (speedSettings.speedMode() != SpeedMode.PLUGIN) {
            return;
        }
        // 1. Discover any ridden bound carts not yet tracked (e.g. post-reload, relog, or manual push).
        for (Player player : Bukkit.getOnlinePlayers()) {
            if (!player.isOnline() || !player.isValid() || player.isDead()) {
                continue;
            }
            if (!(player.getVehicle() instanceof Minecart cart) || !cart.isValid()) {
                continue;
            }
            if (!cartDestination.hasDestination(cart) || arrivalListener.isPendingDisposal(cart)) {
                continue;
            }
            if (portalTransfer != null && portalTransfer.isHeld(cart)) {
                continue;
            }
            if (!activeCarts.containsKey(cart.getUniqueId())) {
                adoptRiddenCart(cart, player);
            }
        }

        // 2. Step every actively controlled bound cart.
        Iterator<Map.Entry<UUID, CartState>> it = activeCarts.entrySet().iterator();
        while (it.hasNext()) {
            CartState state = it.next().getValue();
            Minecart cart = state.cart;
            if (!cart.isValid()) {
                it.remove();
                continue;
            }
            if (!cartDestination.hasDestination(cart) || arrivalListener.isPendingDisposal(cart)) {
                it.remove();
                clearPdcAndResetSpeed(cart);
                continue;
            }
            if (portalTransfer != null && portalTransfer.isHeld(cart)) {
                cart.setVelocity(new Vector(0.0, 0.0, 0.0));
                continue;
            }
            Player rider = RailUtil.rider(cart);
            if (rider != null) {
                state.allowEmpty = false;
            } else if (!state.allowEmpty) {
                it.remove();
                clearPdcAndResetSpeed(cart);
                continue;
            }
            if (!stepCart(cart, rider, state)) {
                it.remove();
                clearPdcAndResetSpeed(cart);
            }
        }
    }

    private void adoptRiddenCart(Minecart cart, Player rider) {
        if (hasSavedState(cart)) {
            restoreFromPdc(cart);
            return;
        }
        // If stationary without saved state, let BoardingListener's 1-tick route plan invoke startFromZero.
        Vector vel = cart.getVelocity();
        if (vel.getX() * vel.getX() + vel.getZ() * vel.getZ() < 1e-4) {
            return;
        }
        Block rail = RailUtil.railAt(cart.getLocation());
        if (rail == null) {
            return;
        }
        Rail.Shape shape = RailUtil.shapeOf(rail);
        Side heading = shape == null ? null : outgoingFromVector(shape, vel.getX(), vel.getZ());
        if (heading == null) {
            return;
        }
        double initialBps = Math.min(SpeedSettings.MAX_BPT * SpeedSettings.TICKS_PER_SECOND,
            Math.hypot(vel.getX(), vel.getZ()) * moveFactor(!cart.getPassengers().isEmpty())
                * SpeedSettings.TICKS_PER_SECOND);
        CartState state = new CartState(cart, initialBps, inferredEntry(shape, heading), heading);
        state.lastRail = BlockKey.of(rail);
        state.lastShape = shape;
        Location loc = cart.getLocation();
        state.lastX = loc.getX();
        state.lastZ = loc.getZ();
        state.hasLastPos = true;
        cart.setMaxSpeed(SpeedSettings.MAX_BPT);
        activeCarts.put(cart.getUniqueId(), state);
        saveStateToPdc(cart, state);
    }

    /**
     * Advances a single bound cart by one tick. Returns {@code false} if the cart should be removed
     * from active control (e.g. already stopped on its destination station rail).
     */
    private boolean stepCart(Minecart cart, Player rider, CartState state) {
        Location loc = cart.getLocation();
        Block rail = RailUtil.railAt(loc);
        if (rail == null) {
            // Airborne or derailed: do not inject synthetic velocity until back on a rail.
            state.lastX = loc.getX();
            state.lastZ = loc.getZ();
            state.hasLastPos = true;
            return true;
        }
        if (arrivalListener.justStoppedOn(cart, rail)) {
            return false;
        }

        BlockKey railKey = BlockKey.of(rail);
        // 1. Update active [speed] sign limit when passing under a speed sign.
        SpeedSignRegistry.Entry signEntry = speedSigns.at(railKey);
        if (signEntry != null) {
            cartDestination.setSpeedLimit(cart, signEntry.speedBps());
        }

        double dispDx = state.hasLastPos ? (loc.getX() - state.lastX) : 0.0;
        double dispDz = state.hasLastPos ? (loc.getZ() - state.lastZ) : 0.0;
        double moved = Math.hypot(dispDx, dispDz);

        // 2. Resolve track travel direction along the current rail shape.
        Rail.Shape shape = RailUtil.shapeOf(rail);
        boolean sameRail = railKey.equals(state.lastRail);
        Vector vel = cart.getVelocity();
        TrackDirection dir = resolveDirectionOnRail(
            shape, sameRail, state.lastShape, state.entrySide, state.heading,
            vel.getX(), vel.getZ(), dispDx, dispDz);
        if (dir == null) {
            state.speedBps = 0.0;
            cart.setVelocity(new Vector(0.0, 0.0, 0.0));
            state.lastX = loc.getX();
            state.lastZ = loc.getZ();
            state.hasLastPos = true;
            return true;
        }
        Side entrySide = dir.entrySide();
        Side heading = dir.heading();

        // 3. Stop immediately if already on the destination station platform rail.
        String destKey = cartDestination.effectiveDestination(cart, rider, store);
        Station hereStation = stations.at(railKey);
        if (destKey != null && hereStation != null && hereStation.key().equals(destKey)) {
            state.speedBps = 0.0;
            cart.setVelocity(new Vector(0.0, 0.0, 0.0));
            state.lastX = loc.getX();
            state.lastZ = loc.getZ();
            state.hasLastPos = true;
            return true;
        }

        // 4. Dead-end bumper detection so carts blocked at end of track don't report phantom cruise speed.
        if (state.speedBps >= 0.5 && state.hasLastPos && moved < 0.005) {
            state.stalledTicks++;
            if (state.stalledTicks >= 3 && RailUtil.nextRail(rail, heading) == null) {
                state.speedBps = 0.0;
                cart.setVelocity(new Vector(0.0, 0.0, 0.0));
                state.lastX = loc.getX();
                state.lastZ = loc.getZ();
                return true;
            }
        } else {
            state.stalledTicks = 0;
        }

        // 5. Base straight-track target speed (reusing SpeedSettings & CopperSpeedSettings).
        Double boundSpeed = cartDestination.getBoundSpeed(cart);
        Double activeLimit = cartDestination.getSpeedLimit(cart);
        double copperMult = 1.0;
        if (copper.enabled()) {
            OxidationState copperState = copper.copperUnder(rail);
            if (copperState != null) {
                copperMult = copper.multiplier(copperState);
            }
        }
        double baseTargetBps = speedSettings.effectiveSpeedBps(copperMult, activeLimit, boundSpeed);

        double accel = speedSettings.accelerationBps2();
        double decel = speedSettings.decelerationBps2();
        double curveMaxBps = speedSettings.curveMaxSpeedBps();
        double refSpeed = Math.max(state.speedBps, baseTargetBps);
        int neededLookahead = requiredLookaheadBlocks(refSpeed, curveMaxBps, decel, speedSettings.autoBrake());

        // 6. Refresh forward lookahead for curves/junctions and destination station when needed.
        boolean destChanged = destKey == null ? state.cachedDestKey != null : !destKey.equals(state.cachedDestKey);
        boolean nearEvent = (state.distToCurve >= 0 && state.distToCurve <= 6)
            || (state.distToDest >= 0 && state.distToDest <= 6);
        if (!state.hasLookahead || !sameRail || shape != state.lastShape || heading != state.heading
            || destChanged || neededLookahead > state.cachedLookaheadBlocks || nearEvent) {
            LookaheadResult ahead = scanTrackAhead(
                rail, shape, heading, rider, destKey, neededLookahead,
                curveMaxBps > 0.0, speedSettings.autoBrake() && destKey != null);
            state.distToCurve = ahead.distToCurve();
            state.distToDest = ahead.distToDest();
            state.cachedLookaheadBlocks = neededLookahead;
            state.cachedDestKey = destKey;
            state.hasLookahead = true;
        }

        // 7. Resolve target speed with priority: safety (braking & curve/junction) > bound > [speed] > cruise/copper.
        double rem = remainingInBlock(loc, rail, heading);
        Double curveCapBps = computeCurveCapBps(state.distToCurve, rem, curveMaxBps, decel);
        Double brakeCapBps = null;
        if (speedSettings.autoBrake() && destKey != null) {
            if (state.distToDest >= 0) {
                brakeCapBps = computeDestinationBrakeCapBps(state.distToDest, rem, decel);
            } else if (stoppingDistance(refSpeed, decel) > MAX_LOOKAHEAD_BLOCKS) {
                // Very low configured deceleration where stopping distance exceeds direct trace limit:
                // fall back to O(1) graph distance for early braking.
                RouteMode effMode = cartDestination.effectiveRouteMode(cart, planner);
                double routeRem = planner.estimateRemainingTrip(
                    rail, heading.dx, heading.dz, destKey, effMode, false).remainingBlocks();
                if (Double.isFinite(routeRem) && routeRem >= 0.0) {
                    double effDist = Math.max(0.0, routeRem - BRAKE_SAFETY_MARGIN);
                    brakeCapBps = Math.max(MIN_APPROACH_BPS, brakingEnvelopeSpeedBps(effDist, 0.0, decel));
                }
            }
        }
        double targetBps = CopperSpeedListener.resolveTargetBps(
            speedSettings, copperMult, activeLimit, boundSpeed, curveCapBps, brakeCapBps);

        // 8. Smoothly approach target speed using configured acceleration / deceleration.
        state.speedBps = stepSpeedBps(state.speedBps, targetBps, accel, decel);

        // 9. Keep maxSpeed uncapped up to 30 b/s (1.5 b/t) and apply calibrated track-aligned velocity.
        if (Math.abs(cart.getMaxSpeed() - SpeedSettings.MAX_BPT) > EPSILON) {
            cart.setMaxSpeed(SpeedSettings.MAX_BPT);
        }
        boolean hasPassenger = !cart.getPassengers().isEmpty();
        boolean unpoweredPoweredRail = isUnpoweredPoweredRail(rail);
        double velMag = calibratedVelocityMagnitude(state.speedBps, hasPassenger, shape, heading, unpoweredPoweredRail);
        cart.setVelocity(velocityVector(velMag, entrySide, heading));

        state.entrySide = entrySide;
        state.heading = heading;
        state.lastRail = railKey;
        state.lastShape = shape;
        state.lastX = loc.getX();
        state.lastZ = loc.getZ();
        state.hasLastPos = true;
        if (!sameRail) {
            saveStateToPdc(cart, state);
        }
        return true;
    }

    private LookaheadResult scanTrackAhead(Block rail, Rail.Shape shape, Side heading, Player rider, String destKey,
                                           int maxBlocks, boolean checkCurves, boolean checkDest) {
        int distToCurve = -1;
        int distToDest = -1;
        BlockKey startKey = BlockKey.of(rail);

        if (checkCurves && ((shape != null && RailShapes.isCurve(shape)) || junctions.isJunctionRail(startKey))) {
            distToCurve = 0;
        }
        if (checkDest) {
            Station here = stations.at(startKey);
            if (here != null && here.key().equals(destKey)) {
                return new LookaheadResult(distToCurve, 0);
            }
        }
        if ((!checkCurves || distToCurve >= 0) && !checkDest) {
            return new LookaheadResult(distToCurve, distToDest);
        }

        Block cur = rail;
        Side dir = heading;
        for (int d = 1; d <= maxBlocks; d++) {
            Block next = RailUtil.nextRail(cur, dir);
            if (next == null) {
                break;
            }
            BlockKey nextKey = BlockKey.of(next);
            if (checkDest && distToDest < 0) {
                Station station = stations.at(nextKey);
                if (station != null && station.key().equals(destKey)) {
                    distToDest = d;
                    break;
                }
            }
            Rail.Shape nextShape = RailUtil.shapeOf(next);
            boolean isJunction = junctions.isJunctionRail(nextKey);
            if (checkCurves && distToCurve < 0
                && (isJunction || (nextShape != null && RailShapes.isCurve(nextShape)))) {
                distToCurve = d;
            }
            if ((!checkDest || distToDest >= 0) && (!checkCurves || distToCurve >= 0)) {
                break;
            }
            Side in = dir.opposite();
            Side nextOut = null;
            if (isJunction && rider != null && destKey != null) {
                nextOut = planner.peekPlannedExit(rider, destKey, TrackNodes.junction(nextKey), in);
            }
            if (nextOut == null) {
                if (nextShape == null) {
                    break;
                }
                nextOut = RailShapes.exit(nextShape, in);
            }
            if (nextOut == null) {
                break;
            }
            cur = next;
            dir = nextOut;
        }
        return new LookaheadResult(distToCurve, distToDest);
    }

    private void saveStateToPdc(Minecart cart, CartState state) {
        if (!cart.isValid()) {
            return;
        }
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        pdc.set(constSpeedKey, PersistentDataType.DOUBLE, Math.max(0.0, state.speedBps));
        if (state.heading != null) {
            pdc.set(constHeadingKey, PersistentDataType.STRING, state.heading.name());
        } else {
            pdc.remove(constHeadingKey);
        }
        if (state.entrySide != null) {
            pdc.set(constEntryKey, PersistentDataType.STRING, state.entrySide.name());
        } else {
            pdc.remove(constEntryKey);
        }
    }

    private boolean hasSavedState(Minecart cart) {
        return cart.getPersistentDataContainer().has(constSpeedKey, PersistentDataType.DOUBLE);
    }

    private void restoreFromPdc(Minecart cart) {
        if (!cart.isValid() || !cartDestination.hasDestination(cart)) {
            return;
        }
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        Double savedSpeed = pdc.get(constSpeedKey, PersistentDataType.DOUBLE);
        Side savedHeading = Side.parse(pdc.get(constHeadingKey, PersistentDataType.STRING));
        Side savedEntry = Side.parse(pdc.get(constEntryKey, PersistentDataType.STRING));
        double speed = (savedSpeed == null || !Double.isFinite(savedSpeed) || savedSpeed < 0.0)
            ? 0.0
            : Math.min(SpeedSettings.MAX_BPT * SpeedSettings.TICKS_PER_SECOND, savedSpeed);

        Location loc = cart.getLocation();
        Block rail = RailUtil.railAt(loc);
        Rail.Shape shape = rail == null ? null : RailUtil.shapeOf(rail);
        if (savedHeading == null && shape != null) {
            Vector vel = cart.getVelocity();
            savedHeading = outgoingFromVector(shape, vel.getX(), vel.getZ());
        }
        if (savedHeading == null) {
            return;
        }
        if (savedEntry == null) {
            savedEntry = shape == null ? savedHeading.opposite() : inferredEntry(shape, savedHeading);
        }
        CartState state = new CartState(cart, speed, savedEntry, savedHeading);
        if (rail != null) {
            state.lastRail = BlockKey.of(rail);
            state.lastShape = shape;
        }
        state.lastX = loc.getX();
        state.lastZ = loc.getZ();
        state.hasLastPos = true;
        cart.setMaxSpeed(SpeedSettings.MAX_BPT);
        activeCarts.put(cart.getUniqueId(), state);
    }

    // --- Event listeners for cleanup & chunk unload/reload recovery --------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExit(VehicleExitEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart)) {
            return;
        }
        if (portalTransfer != null && portalTransfer.isExecutingTransfer(cart)) {
            return;
        }
        // Check if any other player remains seated; if not, immediately clear constant-speed state.
        for (Entity passenger : cart.getPassengers()) {
            if (passenger instanceof Player && passenger != event.getExited()) {
                return;
            }
        }
        clearCart(cart);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDestroy(VehicleDestroyEvent event) {
        if (event.getVehicle() instanceof Minecart cart) {
            clearCart(cart);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        if (event.getEntity().getVehicle() instanceof Minecart cart) {
            clearCart(cart);
        }
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onQuit(PlayerQuitEvent event) {
        if (event.getPlayer().getVehicle() instanceof Minecart cart) {
            CartState state = activeCarts.remove(cart.getUniqueId());
            if (state != null && cart.isValid() && cartDestination.hasDestination(cart)) {
                // Persist before Minecraft serializes the mounted cart into the player's NBT.
                saveStateToPdc(cart, state);
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (speedSettings.speedMode() != SpeedMode.PLUGIN) {
            return;
        }
        Player player = event.getPlayer();
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!player.isOnline() || !player.isValid() || player.isDead()) {
                return;
            }
            if (player.getVehicle() instanceof Minecart cart && cart.isValid()
                && cartDestination.hasDestination(cart) && !activeCarts.containsKey(cart.getUniqueId())) {
                adoptRiddenCart(cart, player);
            }
        });
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesUnload(EntitiesUnloadEvent event) {
        for (Entity entity : event.getEntities()) {
            if (entity instanceof Minecart cart) {
                CartState state = activeCarts.remove(cart.getUniqueId());
                if (state != null && cartDestination.hasDestination(cart)) {
                    saveStateToPdc(cart, state);
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEntitiesLoad(EntitiesLoadEvent event) {
        if (speedSettings.speedMode() != SpeedMode.PLUGIN) {
            return;
        }
        for (Entity entity : event.getEntities()) {
            if (!(entity instanceof Minecart cart) || !hasSavedState(cart)) {
                continue;
            }
            if (cartDestination.hasDestination(cart) && RailUtil.rider(cart) != null) {
                restoreFromPdc(cart);
            } else {
                // Passengers may attach a tick after EntitiesLoadEvent; verify next tick before clearing stale PDC.
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (!cart.isValid()) {
                        return;
                    }
                    if (cartDestination.hasDestination(cart) && RailUtil.rider(cart) != null) {
                        if (!activeCarts.containsKey(cart.getUniqueId())) {
                            restoreFromPdc(cart);
                        }
                    } else if (!activeCarts.containsKey(cart.getUniqueId())) {
                        clearPdcAndResetSpeed(cart);
                    }
                });
            }
        }
    }

    // --- Pure math, calibration, and direction helpers (unit-tested) -------------------------

    /** Only bound carts in {@link SpeedMode#PLUGIN} mode are controlled by the constant-speed model. */
    static boolean shouldControl(SpeedMode mode, boolean isBoundCart) {
        return mode == SpeedMode.PLUGIN && isBoundCart;
    }

    /**
     * Advances {@code currentSpeedBps} toward {@code targetSpeedBps} by one server tick (0.05 s)
     * without overshooting or going below 0.
     */
    static double stepSpeedBps(double currentSpeedBps, double targetSpeedBps,
                               double accelerationBps2, double decelerationBps2) {
        double cur = (!Double.isFinite(currentSpeedBps) || currentSpeedBps < 0.0) ? 0.0 : currentSpeedBps;
        double maxBps = SpeedSettings.MAX_BPT * SpeedSettings.TICKS_PER_SECOND;
        double target = (!Double.isFinite(targetSpeedBps) || targetSpeedBps < 0.0)
            ? 0.0
            : Math.min(maxBps, targetSpeedBps);
        if (cur < target) {
            double gain = (Double.isFinite(accelerationBps2) && accelerationBps2 > 0.0)
                ? accelerationBps2 * DT
                : 0.0;
            return Math.min(target, cur + gain);
        }
        if (cur > target) {
            double drop = (Double.isFinite(decelerationBps2) && decelerationBps2 > 0.0)
                ? decelerationBps2 * DT
                : 0.0;
            return Math.max(target, cur - drop);
        }
        return target;
    }

    /**
     * Kinematic braking distance (blocks) to slow from {@code fromSpeedBps} to {@code toSpeedBps}
     * at {@code decelerationBps2}: {@code (v^2 - v_end^2) / (2 * a)}.
     */
    static double brakingDistance(double fromSpeedBps, double toSpeedBps, double decelerationBps2) {
        if (!Double.isFinite(fromSpeedBps) || !Double.isFinite(decelerationBps2) || decelerationBps2 <= 0.0) {
            return 0.0;
        }
        double v = Math.max(0.0, fromSpeedBps);
        double vEnd = (!Double.isFinite(toSpeedBps) || toSpeedBps <= 0.0) ? 0.0 : toSpeedBps;
        if (v <= vEnd) {
            return 0.0;
        }
        return (v * v - vEnd * vEnd) / (2.0 * decelerationBps2);
    }

    /** Kinematic stopping distance (blocks) from {@code speedBps} to 0: {@code v^2 / (2 * a)}. */
    static double stoppingDistance(double speedBps, double decelerationBps2) {
        return brakingDistance(speedBps, 0.0, decelerationBps2);
    }

    /**
     * Maximum speed (blocks/second) permitted at {@code distanceBlocks} before a point requiring
     * speed {@code <= endSpeedBps} at {@code decelerationBps2}: {@code sqrt(endSpeedBps^2 + 2 * a * d)}.
     */
    static double brakingEnvelopeSpeedBps(double distanceBlocks, double endSpeedBps, double decelerationBps2) {
        double vEnd = (!Double.isFinite(endSpeedBps) || endSpeedBps <= 0.0) ? 0.0 : endSpeedBps;
        if (!Double.isFinite(distanceBlocks) || distanceBlocks <= 0.0
            || !Double.isFinite(decelerationBps2) || decelerationBps2 <= 0.0) {
            return vEnd;
        }
        return Math.sqrt(vEnd * vEnd + 2.0 * decelerationBps2 * distanceBlocks);
    }

    /**
     * Computes the destination-station braking speed cap (blocks/second), or {@code null} if no
     * destination is within lookahead. Returns {@code 0.0} when already on the destination rail ({@code distToDest == 0}).
     */
    static Double computeDestinationBrakeCapBps(int distToDest, double remainingInBlock, double decelerationBps2) {
        if (distToDest < 0) {
            return null;
        }
        if (distToDest == 0) {
            return 0.0;
        }
        double rem = (!Double.isFinite(remainingInBlock)) ? 0.0 : Math.max(0.0, Math.min(1.0, remainingInBlock));
        double exactDist = (distToDest - 1) + rem;
        double effectiveDist = Math.max(0.0, exactDist - BRAKE_SAFETY_MARGIN);
        double env = brakingEnvelopeSpeedBps(effectiveDist, 0.0, decelerationBps2);
        return Math.max(MIN_APPROACH_BPS, env);
    }

    /**
     * Computes the curve/junction slowdown speed cap (blocks/second), or {@code null} when curve slowdown
     * is disabled or no curve/junction is within lookahead.
     */
    static Double computeCurveCapBps(int distToCurve, double remainingInBlock,
                                     double curveMaxSpeedBps, double decelerationBps2) {
        if (distToCurve < 0 || !Double.isFinite(curveMaxSpeedBps) || curveMaxSpeedBps <= 0.0) {
            return null;
        }
        if (distToCurve == 0) {
            return curveMaxSpeedBps;
        }
        double rem = (!Double.isFinite(remainingInBlock)) ? 0.0 : Math.max(0.0, Math.min(1.0, remainingInBlock));
        double exactDist = (distToCurve - 1) + rem;
        double effectiveDist = Math.max(0.0, exactDist - CURVE_SAFETY_MARGIN);
        return brakingEnvelopeSpeedBps(effectiveDist, curveMaxSpeedBps, decelerationBps2);
    }

    /** Computes how many rail blocks ahead must be traced for station braking and curve slowdown. */
    static int requiredLookaheadBlocks(double referenceSpeedBps, double curveMaxSpeedBps,
                                       double decelerationBps2, boolean autoBrake) {
        double v = (!Double.isFinite(referenceSpeedBps) || referenceSpeedBps < 0.0) ? 0.0 : referenceSpeedBps;
        double needed = 0.0;
        if (autoBrake) {
            needed = Math.max(needed, stoppingDistance(v, decelerationBps2) + v * DT + 2.0);
        }
        if (Double.isFinite(curveMaxSpeedBps) && curveMaxSpeedBps > 0.0 && v > curveMaxSpeedBps) {
            needed = Math.max(needed, brakingDistance(v, curveMaxSpeedBps, decelerationBps2) + v * DT + 2.0);
        }
        int blocks = (int) Math.ceil(needed);
        return Math.max(2, Math.min(MAX_LOOKAHEAD_BLOCKS, blocks));
    }

    /** Vanilla movement multiplier applied to a minecart's velocity per tick (0.75 ridden, 1.0 empty). */
    static double moveFactor(boolean hasPassenger) {
        return hasPassenger ? RIDDEN_MOVE_FACTOR : EMPTY_MOVE_FACTOR;
    }

    /**
     * Converts a desired constant speed (blocks/second) into the Bukkit velocity magnitude required
     * so vanilla's {@code OldMinecartBehavior#moveAlongTrack} produces exact per-tick displacement equal
     * to {@code speedBps / 20}, compensating for:
     * <ul>
     *   <li>ridden ({@code 0.75}) vs empty ({@code 1.0}) movement factor</li>
     *   <li>unpowered {@code POWERED_RAIL} braking ({@code 0.5x} / {@code < 0.03} stop)</li>
     *   <li>ascending/descending slope gravity ({@code ±0.0078125})</li>
     * </ul>
     */
    static double calibratedVelocityMagnitude(double speedBps, boolean hasPassenger,
                                              Rail.Shape shape, Side heading,
                                              boolean unpoweredPoweredRail) {
        if (!Double.isFinite(speedBps) || speedBps <= 0.0) {
            return 0.0;
        }
        double maxBps = SpeedSettings.MAX_BPT * SpeedSettings.TICKS_PER_SECOND;
        double clampedBps = Math.min(maxBps, speedBps);
        double speedBpt = clampedBps / SpeedSettings.TICKS_PER_SECOND;
        double velMag = speedBpt / moveFactor(hasPassenger);
        if (unpoweredPoweredRail) {
            // Unpowered POWERED_RAIL zeroes velocity < 0.03 and halves velocity >= 0.03 after vanilla's 2.0 cap.
            velMag = Math.min(VANILLA_VELOCITY_CAP, Math.max(UNPOWERED_RAIL_MIN_VEL, velMag * 2.0));
        } else {
            velMag = Math.min(VANILLA_VELOCITY_CAP, velMag);
        }
        if (shape != null && heading != null) {
            Side asc = RailShapes.ascendingSide(shape);
            if (asc == heading) {
                // Uphill: vanilla subtracts SLOPE_GRAVITY before the 2.0 cap and move().
                velMag += SLOPE_GRAVITY;
            } else if (asc == heading.opposite()) {
                // Downhill: vanilla adds SLOPE_GRAVITY before move().
                velMag = Math.max(0.0, velMag - SLOPE_GRAVITY);
            }
        }
        return velMag;
    }

    /**
     * Builds the horizontal velocity vector along the track direction from {@code entrySide} to {@code heading}
     * (straight axis vector on straights/slopes, 45-degree unit chord on curves) with magnitude {@code velMag}.
     */
    static Vector velocityVector(double velMag, Side entrySide, Side heading) {
        if (!Double.isFinite(velMag) || velMag <= 0.0 || heading == null) {
            return new Vector(0.0, 0.0, 0.0);
        }
        double dirX;
        double dirZ;
        if (entrySide != null && entrySide != heading) {
            dirX = heading.dx - entrySide.dx;
            dirZ = heading.dz - entrySide.dz;
        } else {
            dirX = heading.dx;
            dirZ = heading.dz;
        }
        double len = Math.hypot(dirX, dirZ);
        if (len < EPSILON) {
            return new Vector(heading.dx * velMag, 0.0, heading.dz * velMag);
        }
        return new Vector(velMag * (dirX / len), 0.0, velMag * (dirZ / len));
    }

    /**
     * Resolves the cart's {@link TrackDirection} (entry side and outgoing heading) on the current rail block,
     * preserving direction across multi-tick curves and adapting cleanly when a junction switches shape.
     */
    static TrackDirection resolveDirectionOnRail(Rail.Shape shape, boolean sameRail, Rail.Shape prevShape,
                                                 Side prevEntry, Side prevHeading,
                                                 double vx, double vz, double dispDx, double dispDz) {
        if (shape == null) {
            return prevHeading == null ? null : new TrackDirection(prevEntry, prevHeading);
        }
        if (sameRail && prevHeading != null) {
            if (prevShape == shape) {
                Side entry = prevEntry != null ? prevEntry : inferredEntry(shape, prevHeading);
                return new TrackDirection(entry, prevHeading);
            }
            // Rail shape changed underneath the cart (e.g. junction switched).
            if (prevEntry != null) {
                Side switchedOut = RailShapes.exit(shape, prevEntry);
                if (switchedOut != null) {
                    return new TrackDirection(prevEntry, switchedOut);
                }
            }
        }
        if (prevHeading != null) {
            Side entry = prevHeading.opposite();
            Side out = RailShapes.exit(shape, entry);
            if (out != null) {
                return new TrackDirection(entry, out);
            }
            if (RailShapes.joins(shape, prevHeading)) {
                return new TrackDirection(inferredEntry(shape, prevHeading), prevHeading);
            }
        }
        Side inferred = outgoingFromVector(shape, vx, vz);
        if (inferred == null) {
            inferred = outgoingFromVector(shape, dispDx, dispDz);
        }
        if (inferred == null) {
            return null;
        }
        return new TrackDirection(inferredEntry(shape, inferred), inferred);
    }

    private static Side inferredEntry(Rail.Shape shape, Side heading) {
        Side other = RailShapes.otherEnd(shape, heading);
        return other != null ? other : heading.opposite();
    }

    private static Side outgoingFromVector(Rail.Shape shape, double vx, double vz) {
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

    private static boolean isUnpoweredPoweredRail(Block rail) {
        return rail.getType() == Material.POWERED_RAIL
            && rail.getBlockData() instanceof Powerable powerable
            && !powerable.isPowered();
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
}
