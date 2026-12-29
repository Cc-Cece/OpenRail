package dev.openrail;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Rail;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.entity.minecart.RideableMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityPortalEnterEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

/**
 * Manages cross-dimension Nether Express teleportation for destination-bound minecarts passing through
 * paired fake-curtain {@code [portal]} trigger rails:
 * <ul>
 *   <li>Triggers purely from registered {@code [portal]} trigger rails on {@link VehicleMoveEvent} (no real
 *       vanilla {@code NETHER_PORTAL} block required), while keeping vanilla portal preemption defense via
 *       {@link EntityPortalEvent}, {@link PlayerPortalEvent}, and {@link EntityPortalEnterEvent} so stray
 *       vanilla portals cannot hijack bound carts or their passengers. Ordinary carts and walking players remain
 *       completely unaffected.</li>
 *   <li>Holds the bound cart stationary on the trigger rail for {@code portal.transfer-delay} seconds
 *       (preventing {@link ConstantSpeedController} from pushing it) with swirling purple ring particles and
 *       portal trigger sound, preloading the destination chunk asynchronously in parallel.</li>
 *   <li>Validates the paired destination rail, chunk, and headroom before destroying the old cart;
 *       on any anomaly stops safely on the trigger rail and notifies passengers in Chinese.</li>
 *   <li>Transfers all passengers (players prioritized for the cart seat, any overflow/non-player entities
 *       safely placed nearby without losing entities) and empty bound carts alike, plays the portal arrival
 *       sound &amp; particle burst, restores full PDC state, updates {@link TripPlanner} and
 *       {@link TripBossBarManager} seamlessly, and resumes travel along the planned outgoing track direction.</li>
 *   <li>Prevents reverse bounce on arrival via PDC-persisted armed/cooldown state until the cart leaves
 *       the arrival rail and re-enters after the cooldown.</li>
 * </ul>
 */
final class PortalTransferManager implements Listener {

    /** Maximum extra ticks to wait past transfer-delay for an async destination chunk load. */
    private static final int MAX_CHUNK_WAIT_TICKS = 60;
    /** Portal cooldown ticks applied to bound carts & passengers to suppress vanilla swirl triggers. */
    private static final int PORTAL_COOLDOWN_TICKS = 100;
    /** Fallback vanilla launch velocity (b/t) when resuming an empty/slow cart in vanilla speed mode. */
    private static final double MIN_VANILLA_RESUME_VEL = 0.5;
    private static final Particle.DustOptions HOLD_RING_DUST =
        new Particle.DustOptions(Color.fromRGB(0xB24BF3), 1.15f);

    private static final class PendingTransfer {
        final Minecart cart;
        final UUID cartId;
        final BlockKey sourceRail;
        final PortalRegistry.PortalEndpoint sourceEndpoint;
        final PortalRegistry.PortalPair pair;
        final PortalRegistry.PortalEndpoint destination;
        final String destKey;
        final String destDisplay;
        final RouteMode routeMode;
        final double savedSpeedBps;
        final double savedVelMag;
        final Side savedHeading;
        final boolean hadPlayerPassenger;
        final CompletableFuture<Chunk> chunkFuture;
        final long totalDelayTicks;
        long ticksRemaining;
        int extraChunkWaitTicks;
        BukkitTask task;

        PendingTransfer(Minecart cart, BlockKey sourceRail, PortalRegistry.PortalEndpoint sourceEndpoint,
                        PortalRegistry.PortalPair pair,
                        PortalRegistry.PortalEndpoint destination, String destKey, String destDisplay,
                        RouteMode routeMode, double savedSpeedBps, double savedVelMag, Side savedHeading,
                        boolean hadPlayerPassenger, CompletableFuture<Chunk> chunkFuture, long ticksRemaining) {
            this.cart = cart;
            this.cartId = cart.getUniqueId();
            this.sourceRail = sourceRail;
            this.sourceEndpoint = sourceEndpoint;
            this.pair = pair;
            this.destination = destination;
            this.destKey = destKey;
            this.destDisplay = destDisplay;
            this.routeMode = routeMode;
            this.savedSpeedBps = savedSpeedBps;
            this.savedVelMag = savedVelMag;
            this.savedHeading = savedHeading;
            this.hadPlayerPassenger = hadPlayerPassenger;
            this.chunkFuture = chunkFuture;
            this.totalDelayTicks = Math.max(1L, ticksRemaining);
            this.ticksRemaining = ticksRemaining;
        }
    }

    private final Plugin plugin;
    private final PortalRegistry portals;
    private final PortalSettings portalSettings;
    private final CartDestination cartDestination;
    private final StationRegistry stations;
    private final TripPlanner planner;
    private final SpeedSettings speedSettings;
    private final TrafficSide trafficSide;
    private ConstantSpeedController constantSpeed;
    private TripBossBarManager bossBarManager;

    private final Map<UUID, PendingTransfer> pendingByCart = new HashMap<>();
    private final Set<UUID> executingCartIds = new HashSet<>();
    private final Set<UUID> remountingCartIds = new HashSet<>();
    private final Set<UUID> inTransferPlayers = new HashSet<>();
    /** Prevents spamming the "overworld mode does not cross portals" message while sitting on a portal rail. */
    private final Map<UUID, BlockKey> overworldWarnedRail = new HashMap<>();

    PortalTransferManager(Plugin plugin, PortalRegistry portals, PortalSettings portalSettings,
                          CartDestination cartDestination, StationRegistry stations, TripPlanner planner,
                          SpeedSettings speedSettings, TrafficSide trafficSide) {
        this.plugin = plugin;
        this.portals = portals;
        this.portalSettings = portalSettings == null ? PortalSettings.defaults() : portalSettings;
        this.cartDestination = cartDestination;
        this.stations = stations;
        this.planner = planner;
        this.speedSettings = speedSettings;
        this.trafficSide = trafficSide == null ? TrafficSide.RIGHT : trafficSide;
    }

    void setConstantSpeed(ConstantSpeedController constantSpeed) {
        this.constantSpeed = constantSpeed;
    }

    void setBossBarManager(TripBossBarManager bossBarManager) {
        this.bossBarManager = bossBarManager;
    }

    void shutdown() {
        for (PendingTransfer pending : List.copyOf(pendingByCart.values())) {
            if (pending.task != null) {
                pending.task.cancel();
            }
        }
        pendingByCart.clear();
        executingCartIds.clear();
        remountingCartIds.clear();
        inTransferPlayers.clear();
        overworldWarnedRail.clear();
    }

    /** Whether {@code cart} is currently held on a portal trigger rail awaiting teleportation. */
    boolean isHeld(Minecart cart) {
        return cart != null && (pendingByCart.containsKey(cart.getUniqueId())
            || executingCartIds.contains(cart.getUniqueId()));
    }

    /** Whether {@code cart} is in the middle of programmatic teleport teardown (suppresses exit/destroy cleanup). */
    boolean isExecutingTransfer(Minecart cart) {
        return cart != null && executingCartIds.contains(cart.getUniqueId());
    }

    /** Whether {@code cart} was just spawned at a portal destination and is remounting passengers. */
    boolean isPortalRemount(Minecart cart) {
        return cart != null && remountingCartIds.contains(cart.getUniqueId());
    }

    // --- Vanilla portal preemption -----------------------------------------------------------

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent event) {
        Entity entity = event.getEntity();
        boolean isBound = isBoundMinecart(entity);
        boolean ridingBound = isBoundMinecart(entity.getVehicle());
        boolean inTransfer = entity instanceof Player p && inTransferPlayers.contains(p.getUniqueId());
        if (shouldCancelVanillaPortal(isBound, ridingBound, inTransfer)) {
            event.setCancelled(true);
            entity.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerPortal(PlayerPortalEvent event) {
        Player player = event.getPlayer();
        boolean ridingBound = isBoundMinecart(player.getVehicle());
        boolean inTransfer = inTransferPlayers.contains(player.getUniqueId());
        if (shouldCancelVanillaPortal(false, ridingBound, inTransfer)) {
            event.setCancelled(true);
            player.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityPortalEnter(EntityPortalEnterEvent event) {
        Entity entity = event.getEntity();
        Minecart boundCart = null;
        if (entity instanceof Minecart cart && cartDestination.hasDestination(cart)) {
            boundCart = cart;
        } else if (entity.getVehicle() instanceof Minecart cart && cartDestination.hasDestination(cart)) {
            boundCart = cart;
        }
        if (boundCart != null) {
            // Defense only: suppress accidental vanilla portal teleportation without triggering OpenRail transfer.
            event.setCancelled(true);
            entity.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
            boundCart.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
            for (Entity passenger : boundCart.getPassengers()) {
                passenger.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
            }
        } else if (entity instanceof Player p && inTransferPlayers.contains(p.getUniqueId())) {
            event.setCancelled(true);
            p.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        }
    }

    // --- Trigger detection & lifecycle listeners ---------------------------------------------

    @EventHandler(priority = EventPriority.NORMAL)
    public void onMove(VehicleMoveEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart) || !cart.isValid()) {
            return;
        }
        if (!cartDestination.hasDestination(cart)) {
            return;
        }
        UUID cartId = cart.getUniqueId();
        if (pendingByCart.containsKey(cartId) || executingCartIds.contains(cartId)) {
            cart.setVelocity(new Vector(0.0, 0.0, 0.0));
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        Block triggeredRail = findPortalRailAlongMove(from, to);
        Block currentRail = triggeredRail != null ? triggeredRail : RailUtil.railAt(to);
        if (currentRail == null) {
            return;
        }
        checkPortalTrigger(cart, currentRail, from, to);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExit(VehicleExitEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart)) {
            return;
        }
        UUID cartId = cart.getUniqueId();
        if (executingCartIds.contains(cartId)) {
            return;
        }
        PendingTransfer pending = pendingByCart.get(cartId);
        if (pending != null && pending.hadPlayerPassenger && event.getExited() instanceof Player exited) {
            cancelPendingTransfer(pending, false);
            // Arm anti-bounce on the trigger rail so the stationary cart doesn't re-trigger immediately.
            cartDestination.setPortalArrival(cart, pending.sourceRail, System.currentTimeMillis());
            exited.sendMessage(Component.text("已下车，跨维度传送已取消。", NamedTextColor.YELLOW));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDestroy(VehicleDestroyEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart)) {
            return;
        }
        UUID cartId = cart.getUniqueId();
        overworldWarnedRail.remove(cartId);
        if (executingCartIds.contains(cartId)) {
            return;
        }
        PendingTransfer pending = pendingByCart.get(cartId);
        if (pending != null) {
            cancelPendingTransfer(pending, true);
        }
    }

    /**
     * Checks intermediate blocks between {@code from} and {@code to} so high-speed carts (up to 30 b/s = 1.5 b/t)
     * cannot step across a 1-block portal trigger rail without triggering.
     */
    private Block findPortalRailAlongMove(Location from, Location to) {
        if (from == null || to == null || from.getWorld() == null || !from.getWorld().equals(to.getWorld())) {
            return null;
        }
        double dx = to.getX() - from.getX();
        double dy = to.getY() - from.getY();
        double dz = to.getZ() - from.getZ();
        double distSq = dx * dx + dz * dz;
        if (distSq > 0.25) {
            for (double t : new double[] {0.25, 0.5, 0.75}) {
                Location sample = new Location(to.getWorld(),
                    from.getX() + dx * t, from.getY() + dy * t, from.getZ() + dz * t);
                Block rail = RailUtil.railAt(sample);
                PortalRegistry.PortalEndpoint ep = rail == null ? null : portals.at(BlockKey.of(rail));
                if (ep != null && ep.isRailPortal()) {
                    return rail;
                }
            }
        }
        Block destRail = RailUtil.railAt(to);
        PortalRegistry.PortalEndpoint destEp = destRail == null ? null : portals.at(BlockKey.of(destRail));
        if (destEp != null && destEp.isRailPortal()) {
            return destRail;
        }
        return null;
    }

    private void checkPortalTrigger(Minecart cart, Block currentRail, Location from, Location to) {
        BlockKey railKey = BlockKey.of(currentRail);
        long now = System.currentTimeMillis();
        long cooldownMs = portalSettings.retriggerCooldownMs();

        // Update anti-bounce state when the cart leaves its arrival trigger rail.
        BlockKey arrivedRail = cartDestination.getPortalArrivalRail(cart);
        boolean leftArrived = cartDestination.hasLeftPortalArrivalRail(cart);
        long arrivedAt = cartDestination.getPortalArrivalTimeMs(cart);
        if (shouldMarkLeftArrivalRail(railKey, arrivedRail, leftArrived)) {
            cartDestination.markLeftPortalArrivalRail(cart);
            leftArrived = true;
        }
        if (arrivedRail != null && leftArrived && !railKey.equals(arrivedRail)
            && (now - arrivedAt) >= cooldownMs) {
            cartDestination.clearPortalArrival(cart);
            arrivedRail = null;
        }

        PortalRegistry.PortalEndpoint endpoint = portals.at(railKey);
        if (endpoint == null || !endpoint.isRailPortal()) {
            overworldWarnedRail.remove(cart.getUniqueId());
            return;
        }

        // Anti-bounce check: cannot re-trigger while still on arrival rail or within cooldown.
        if (!canTriggerPortal(railKey, arrivedRail, leftArrived, arrivedAt, now, cooldownMs)) {
            return;
        }

        RouteMode configuredMode = cartDestination.getRouteMode(cart);
        RouteMode effectiveMode = cartDestination.effectiveRouteMode(cart, planner);
        if (effectiveMode == RouteMode.NORMAL) {
            // Normal tier (or a portal trip that already crossed into the destination's world)
            // never teleports.
            if (configuredMode == RouteMode.NORMAL
                && !railKey.equals(overworldWarnedRail.put(cart.getUniqueId(), railKey))) {
                notifyPassengers(cart, Component.text(
                    "当前矿车路线为「普通路线（normal）」，不经传送门传送；如需走传送门请使用 p / p-direct / p-nether / auto 路线。",
                    NamedTextColor.YELLOW));
            }
            return;
        }

        // Check active pair.
        PortalRegistry.PortalPair pair = portals.activePairForRail(railKey);
        PortalRegistry.PortalEndpoint target = pair == null ? null : pair.partnerOf(railKey);

        // Portal-kind gate: p-direct never enters a nether (cross-dimension) portal and
        // p-nether never uses a direct (same-dimension) portal.
        if (pair != null && target != null) {
            PortalKind kind = PortalKind.of(target.rail().world().equals(railKey.world()));
            if (!effectiveMode.allowsPortalKind(kind)) {
                if (!railKey.equals(overworldWarnedRail.put(cart.getUniqueId(), railKey))) {
                    notifyPassengers(cart, Component.text(
                        "当前矿车路线为「" + effectiveMode.displayName() + "（" + effectiveMode.id()
                            + "）」，不经" + kind.displayName() + "传送，已直行通过。",
                        NamedTextColor.YELLOW));
                }
                return;
            }
        }

        // Route gate: only trigger when the planned route for this tier actually chooses this
        // portal; otherwise pass through (prefer-mode carts may stay on plain track, and a cart
        // bound for a different portal must not teleport here).
        if (pair == null || target == null) {
            if (effectiveMode == RouteMode.AUTO || !planner.routingSettings().isForce()) {
                return;
            }
        } else {
            String destKey = cartDestination.getDestination(cart);
            if (destKey != null && !planner.shouldTakePortal(
                    RailUtil.rider(cart), destKey, effectiveMode, railKey, pair.portalGroup(), null)) {
                return;
            }
        }

        if (pair == null || target == null) {
            stopWithFailure(cart, currentRail,
                "传送门「" + endpoint.id() + "」尚未配对，无法传送（请完成配对后离开并重新进入触发格）。");
            return;
        }

        World destWorld = Bukkit.getWorld(target.rail().world());
        if (destWorld == null) {
            stopWithFailure(cart, currentRail,
                "传送门「" + endpoint.id() + "」目标世界未加载，无法传送（请恢复后离开并重新进入触发格）。");
            return;
        }

        startPendingTransfer(cart, currentRail, railKey, endpoint, pair, target, destWorld, configuredMode, from, to);
    }

    private void startPendingTransfer(Minecart cart, Block sourceRail, BlockKey sourceRailKey,
                                      PortalRegistry.PortalEndpoint sourceEndpoint,
                                      PortalRegistry.PortalPair pair, PortalRegistry.PortalEndpoint target,
                                      World destWorld, RouteMode routeMode, Location from, Location to) {
        String destKey = cartDestination.getDestination(cart);
        String destDisplay = cartDestination.getDestinationName(cart);
        if (destKey == null) {
            return;
        }
        List<Station> destStations = stations.named(destKey);
        if (!destStations.isEmpty()) {
            destDisplay = destStations.getFirst().name();
        }

        // Capture speed and direction intent BEFORE stopping the cart.
        Vector vel = cart.getVelocity();
        double velMag = Math.hypot(vel.getX(), vel.getZ());
        Double controlledBps = constantSpeed == null ? null : constantSpeed.currentSpeedBps(cart);
        double moveFactor = ConstantSpeedController.moveFactor(!cart.getPassengers().isEmpty());
        double savedSpeedBps = (controlledBps != null && Double.isFinite(controlledBps) && controlledBps > 0.0)
            ? controlledBps
            : velMag * moveFactor * SpeedSettings.TICKS_PER_SECOND;
        Side heading = determineHeading(sourceRail, vel, from, to);
        boolean hadPlayers = RailUtil.rider(cart) != null;

        // Preload destination chunk asynchronously without generating new chunks.
        BlockKey targetRailKey = target.rail();
        CompletableFuture<Chunk> chunkFuture = destWorld.getChunkAtAsync(
            targetRailKey.x() >> 4, targetRailKey.z() >> 4, false).handle((chunk, ex) -> {
                if (ex != null) {
                    plugin.getLogger().log(Level.WARNING,
                        "Failed to async-load portal destination chunk for " + targetRailKey, ex);
                    return null;
                }
                return chunk;
            });

        // Hold cart on trigger rail with zero velocity and suppress vanilla portal.
        cart.setVelocity(new Vector(0.0, 0.0, 0.0));
        cart.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        for (Entity passenger : cart.getPassengers()) {
            passenger.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        }

        long delayTicks = portalSettings.transferDelayTicks();
        PendingTransfer pending = new PendingTransfer(
            cart, sourceRailKey, sourceEndpoint, pair, target, destKey, destDisplay, routeMode,
            savedSpeedBps, velMag, heading, hadPlayers, chunkFuture, delayTicks);
        pendingByCart.put(cart.getUniqueId(), pending);

        // Play portal charge sound & initial swirling ring particles while holding the cart.
        Location cartLoc = cart.getLocation();
        if (cartLoc.getWorld() != null) {
            cartLoc.getWorld().playSound(cartLoc, Sound.BLOCK_PORTAL_TRIGGER, 0.55f, 1.0f);
            spawnHoldRingParticles(cartLoc, 0.0);
        }

        pending.task = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> tickPending(pending), 1L, 1L);
    }

    private void tickPending(PendingTransfer pending) {
        if (pendingByCart.get(pending.cartId) != pending) {
            if (pending.task != null) {
                pending.task.cancel();
            }
            return;
        }
        Minecart cart = pending.cart;
        if (!cart.isValid() || !cartDestination.hasDestination(cart)) {
            cancelPendingTransfer(pending, true);
            return;
        }
        if (pending.hadPlayerPassenger && RailUtil.rider(cart) == null) {
            cancelPendingTransfer(pending, false);
            cartDestination.setPortalArrival(cart, pending.sourceRail, System.currentTimeMillis());
            return;
        }

        // Keep cart stopped at the trigger rail and suppress vanilla portal triggers during the hold.
        cart.setVelocity(new Vector(0.0, 0.0, 0.0));
        cart.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        for (Entity passenger : cart.getPassengers()) {
            passenger.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        }

        if (pending.ticksRemaining % 2L == 0L) {
            long elapsed = Math.max(0L, pending.totalDelayTicks - pending.ticksRemaining);
            double phase = elapsed * 0.45;
            spawnHoldRingParticles(cart.getLocation(), phase);
        }

        if (pending.ticksRemaining > 0L) {
            pending.ticksRemaining--;
            return;
        }
        if (!pending.chunkFuture.isDone()) {
            pending.extraChunkWaitTicks++;
            if (pending.extraChunkWaitTicks > MAX_CHUNK_WAIT_TICKS) {
                Block sourceBlock = blockAt(pending.sourceRail);
                cancelPendingTransfer(pending, false);
                stopWithFailure(cart, sourceBlock,
                    "目标传送门区块加载超时，传送已中止（请恢复后离开并重新进入触发格）。");
            }
            return;
        }

        // Delay finished and chunk future settled: stop ticker and validate + execute transfer.
        pendingByCart.remove(pending.cartId);
        if (pending.task != null) {
            pending.task.cancel();
            pending.task = null;
        }
        validateAndExecute(pending);
    }

    private void validateAndExecute(PendingTransfer pending) {
        Minecart oldCart = pending.cart;
        if (!oldCart.isValid() || !cartDestination.hasDestination(oldCart)) {
            return;
        }
        Block sourceBlock = blockAt(pending.sourceRail);
        // Re-verify the pair still exists after the delay.
        PortalRegistry.PortalPair livePair = portals.activePairForRail(pending.sourceRail);
        PortalRegistry.PortalEndpoint liveTarget = livePair == null ? null : livePair.partnerOf(pending.sourceRail);
        if (livePair == null || liveTarget == null || !liveTarget.rail().equals(pending.destination.rail())) {
            stopWithFailure(oldCart, sourceBlock,
                "传送门配对状态已失效，传送已中止（请修复后离开并重新进入触发格）。");
            return;
        }

        Chunk destChunk = pending.chunkFuture.getNow(null);
        BlockKey destRailKey = liveTarget.rail();
        World destWorld = Bukkit.getWorld(destRailKey.world());
        if (destChunk == null || destWorld == null) {
            stopWithFailure(oldCart, sourceBlock,
                "目标传送门区块无法加载，传送已中止（请恢复后离开并重新进入触发格）。");
            return;
        }

        int cx = destRailKey.x() >> 4;
        int cz = destRailKey.z() >> 4;
        boolean addedTicket = destWorld.addPluginChunkTicket(cx, cz, plugin);
        Block destRail = destWorld.getBlockAt(destRailKey.x(), destRailKey.y(), destRailKey.z());
        if (!Tag.RAILS.isTagged(destRail.getType())) {
            if (addedTicket) {
                destWorld.removePluginChunkTicket(cx, cz, plugin);
            }
            stopWithFailure(oldCart, sourceBlock,
                "目标传送门落点轨道已被破坏，传送已中止（修复轨道后离开并重新进入触发格即可重试）。");
            return;
        }

        Block headroom = destRail.getRelative(0, 1, 0);
        if (!isPortalClearSpace(headroom)) {
            if (addedTicket) {
                destWorld.removePluginChunkTicket(cx, cz, plugin);
            }
            stopWithFailure(oldCart, sourceBlock,
                "目标传送门落点被方块阻挡，传送已中止（清理落点后离开并重新进入触发格即可重试）。");
            return;
        }

        executeTransfer(pending, livePair, liveTarget, destWorld, destRail, cx, cz, addedTicket);
    }

    private void executeTransfer(PendingTransfer pending, PortalRegistry.PortalPair pair,
                                 PortalRegistry.PortalEndpoint target, World destWorld, Block destRail,
                                 int cx, int cz, boolean addedTicket) {
        Minecart oldCart = pending.cart;
        UUID oldCartId = oldCart.getUniqueId();
        BlockKey destRailKey = target.rail();

        // Capture full cart attributes & passenger list before destroying oldCart.
        UUID buyer = cartDestination.getBuyer(oldCart);
        Double boundSpeed = cartDestination.getBoundSpeed(oldCart);
        Double speedLimit = cartDestination.getSpeedLimit(oldCart);
        List<Entity> rawPassengers = List.copyOf(oldCart.getPassengers());
        List<Player> players = new ArrayList<>();
        List<Entity> otherEntities = new ArrayList<>();
        for (Entity e : rawPassengers) {
            if (!e.isValid()) {
                continue;
            }
            if (e instanceof Player p) {
                if (p.isOnline() && !p.isDead()) {
                    players.add(p);
                }
            } else {
                otherEntities.add(e);
            }
        }

        // Determine outgoing route & exit direction on the lane-matched arrival rail.
        TripPlanner.PortalExit portalExit = planner.selectPortalExit(
            target.node(), pending.destKey, pending.routeMode, pair.portalGroup());
        Rail.Shape destShape = RailUtil.shapeOf(destRail);
        boolean has0 = false;
        boolean has1 = false;
        if (destShape != null) {
            Side[] shapeSides = RailShapes.sides(destShape);
            has0 = RailUtil.hasRail(destRail, shapeSides[0]);
            has1 = RailUtil.hasRail(destRail, shapeSides[1]);
        }
        Side exitSide = resolvePortalExitSide(
            portalExit.launchSide(), pending.sourceEndpoint, target, pending.savedHeading, destShape, has0, has1);

        // Guard BossBar & event listeners against teardown/remount side effects.
        executingCartIds.add(oldCartId);
        for (Player p : players) {
            inTransferPlayers.add(p.getUniqueId());
            if (bossBarManager != null) {
                bossBarManager.beginPortalTransfer(p.getUniqueId(), oldCartId);
            }
        }

        RideableMinecart newCart = null;
        try {
            if (constantSpeed != null) {
                constantSpeed.clearCart(oldCart);
            }
            for (Entity e : rawPassengers) {
                oldCart.removePassenger(e);
            }
            oldCart.remove();

            Location destLoc = new Location(destWorld,
                destRailKey.x() + 0.5, destRailKey.y() + 0.0625, destRailKey.z() + 0.5);
            newCart = destWorld.spawn(destLoc, RideableMinecart.class);
            UUID newCartId = newCart.getUniqueId();
            remountingCartIds.add(newCartId);

            // Restore all persistent cart attributes + anti-bounce marker.
            newCart.setVelocity(new Vector(0.0, 0.0, 0.0));
            newCart.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
            cartDestination.setDestination(newCart, pending.destKey, pending.destDisplay);
            if (buyer != null) {
                cartDestination.setBuyer(newCart, buyer);
            }
            if (boundSpeed != null) {
                cartDestination.setBoundSpeed(newCart, boundSpeed);
            }
            cartDestination.setRouteMode(newCart, pending.routeMode);
            cartDestination.setPortalTraversed(newCart, true);
            cartDestination.setPortalArrival(newCart, destRailKey, System.currentTimeMillis());
            if (speedLimit != null) {
                cartDestination.setSpeedLimit(newCart, speedLimit);
            }

            // Teleport and mount passengers (players prioritized for the minecart seat).
            Location safeOverflow = PlatformDismount.findSafeLocation(destRail, null, stations, exitSide, trafficSide);
            Location overflowSpot = safeOverflow != null ? safeOverflow : destLoc;
            List<Player> seatedPlayers = new ArrayList<>();

            for (Player p : players) {
                Location targetPlayerLoc = destLoc.clone();
                targetPlayerLoc.setYaw(p.getLocation().getYaw());
                targetPlayerLoc.setPitch(p.getLocation().getPitch());
                p.setFallDistance(0f);
                p.setVelocity(new Vector(0.0, 0.0, 0.0));
                p.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
                if (!p.teleport(targetPlayerLoc)) {
                    if (bossBarManager != null) {
                        bossBarManager.abortPortalTransfer(p.getUniqueId());
                    }
                    p.sendMessage(Component.text("跨维度传送被拦截，未能随矿车进入目标维度。", NamedTextColor.RED));
                    continue;
                }
                if (newCart.addPassenger(p)) {
                    seatedPlayers.add(p);
                } else {
                    Location sideLoc = overflowSpot.clone();
                    sideLoc.setYaw(p.getLocation().getYaw());
                    sideLoc.setPitch(p.getLocation().getPitch());
                    p.teleport(sideLoc);
                    if (bossBarManager != null) {
                        bossBarManager.abortPortalTransfer(p.getUniqueId());
                    }
                    p.sendMessage(Component.text("目标矿车座位已满，已将你安全传送至传送门旁。", NamedTextColor.YELLOW));
                }
            }

            for (Entity entity : otherEntities) {
                if (!entity.isValid()) {
                    continue;
                }
                entity.setFallDistance(0f);
                entity.setVelocity(new Vector(0.0, 0.0, 0.0));
                entity.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
                if (!entity.teleport(destLoc)) {
                    continue;
                }
                if (!newCart.addPassenger(entity)) {
                    entity.teleport(overflowSpot);
                }
            }

            // Update TripPlanner & BossBar for mounted player(s).
            RouteMode postMode = cartDestination.effectiveRouteMode(newCart, planner);
            for (Player p : seatedPlayers) {
                if (portalExit.route() != null) {
                    planner.setPlan(p, pending.destKey, postMode, portalExit.route(), 0);
                } else {
                    planner.setPendingTrackPlan(p, pending.destKey, postMode);
                }
                if (bossBarManager != null) {
                    bossBarManager.completePortalTransfer(p.getUniqueId(), newCartId);
                }
                boolean sameWorld = destWorld.getUID().equals(pending.sourceRail.world());
                String arrivalMsg = sameWorld
                    ? "已通过传送门「" + target.id() + "」传送至目标位置，继续前往「" + pending.destDisplay + "」。"
                    : "已通过传送门「" + target.id() + "」抵达"
                        + dimensionName(target.environment()) + "，继续前往「" + pending.destDisplay + "」。";
                p.sendMessage(Component.text(arrivalMsg, NamedTextColor.AQUA));
            }

            // Arrival sound & purple portal burst at destination.
            destWorld.playSound(destLoc, Sound.BLOCK_PORTAL_TRAVEL, 0.45f, 1.0f);
            destWorld.spawnParticle(Particle.PORTAL,
                destLoc.getX(), destLoc.getY() + 0.8, destLoc.getZ(), 24, 0.45, 0.6, 0.45, 0.15);

            // Schedule 1-tick post-teleport remount verification and speed resumption.
            RideableMinecart launchedCart = newCart;
            Side finalExit = exitSide;
            double resumeBps = resolveResumeSpeedBps(pending.savedSpeedBps, speedSettings, speedLimit, boundSpeed);
            double resumeVel = Math.max(MIN_VANILLA_RESUME_VEL, pending.savedVelMag);
            boolean emptyCart = seatedPlayers.isEmpty() && otherEntities.isEmpty();

            plugin.getServer().getScheduler().runTask(plugin, () -> {
                try {
                    if (!launchedCart.isValid()) {
                        return;
                    }
                    // Ensure seated players stayed mounted across the cross-world client sync tick.
                    for (Player p : seatedPlayers) {
                        if (p.isOnline() && p.isValid() && !p.isDead()
                            && p.getWorld().equals(launchedCart.getWorld())
                            && p.getVehicle() != launchedCart
                            && launchedCart.getPassengers().isEmpty()) {
                            p.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
                            launchedCart.addPassenger(p);
                        }
                    }
                    launchedCart.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
                    if (finalExit != null) {
                        if (speedSettings != null && speedSettings.speedMode() == SpeedMode.PLUGIN
                            && constantSpeed != null) {
                            constantSpeed.resumeAfterPortal(launchedCart, destRail, finalExit, resumeBps, emptyCart);
                        } else {
                            launchedCart.setVelocity(new Vector(finalExit.dx * resumeVel, 0.0, finalExit.dz * resumeVel));
                        }
                    }
                } finally {
                    remountingCartIds.remove(launchedCart.getUniqueId());
                    for (Player p : players) {
                        inTransferPlayers.remove(p.getUniqueId());
                    }
                }
            });
        } finally {
            executingCartIds.remove(oldCartId);
            if (newCart == null) {
                for (Player p : players) {
                    inTransferPlayers.remove(p.getUniqueId());
                    if (bossBarManager != null) {
                        bossBarManager.abortPortalTransfer(p.getUniqueId());
                    }
                }
            }
            if (addedTicket) {
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                    World w = Bukkit.getWorld(destRailKey.world());
                    if (w != null) {
                        w.removePluginChunkTicket(cx, cz, plugin);
                    }
                }, 5L);
            }
        }
    }

    private void cancelPendingTransfer(PendingTransfer pending, boolean destroyed) {
        pendingByCart.remove(pending.cartId);
        if (pending.task != null) {
            pending.task.cancel();
            pending.task = null;
        }
        if (!destroyed && pending.cart.isValid()) {
            pending.cart.setVelocity(new Vector(0.0, 0.0, 0.0));
            if (constantSpeed != null) {
                constantSpeed.clearCart(pending.cart);
            }
        }
    }

    private void stopWithFailure(Minecart cart, Block triggerRail, String reason) {
        if (cart != null && cart.isValid()) {
            cart.setVelocity(new Vector(0.0, 0.0, 0.0));
            if (constantSpeed != null) {
                constantSpeed.clearCart(cart);
            }
            if (triggerRail != null) {
                cartDestination.setPortalArrival(cart, BlockKey.of(triggerRail), System.currentTimeMillis());
            }
            notifyPassengers(cart, Component.text(reason, NamedTextColor.RED));
        }
    }

    private boolean isBoundMinecart(Entity entity) {
        return entity instanceof Minecart cart && cartDestination.hasDestination(cart);
    }

    private static void notifyPassengers(Minecart cart, Component message) {
        for (Entity e : cart.getPassengers()) {
            if (e instanceof Player p && p.isOnline()) {
                p.sendMessage(message);
            }
        }
    }

    private static Block blockAt(BlockKey key) {
        if (key == null) {
            return null;
        }
        World w = Bukkit.getWorld(key.world());
        return (w == null || !w.isChunkLoaded(key.x() >> 4, key.z() >> 4))
            ? null
            : w.getBlockAt(key.x(), key.y(), key.z());
    }

    private static Side determineHeading(Block rail, Vector vel, Location from, Location to) {
        Rail.Shape shape = RailUtil.shapeOf(rail);
        if (shape != null) {
            Side byVel = bestRailSide(shape, vel.getX(), vel.getZ());
            if (byVel != null) {
                return byVel;
            }
            if (from != null && to != null) {
                Side byMove = bestRailSide(shape, to.getX() - from.getX(), to.getZ() - from.getZ());
                if (byMove != null) {
                    return byMove;
                }
            }
        }
        Side dom = Side.dominant(vel.getX(), vel.getZ());
        if (dom != null) {
            return dom;
        }
        return (from != null && to != null) ? Side.dominant(to.getX() - from.getX(), to.getZ() - from.getZ()) : null;
    }

    private static Side bestRailSide(Rail.Shape shape, double vx, double vz) {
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

    private static void spawnHoldRingParticles(Location cartLoc, double phaseRadians) {
        if (cartLoc == null || cartLoc.getWorld() == null) {
            return;
        }
        World world = cartLoc.getWorld();
        List<PortalCurtain.Point3D> ring = PortalCurtain.generateHoldRingPoints(
            cartLoc.getX(), cartLoc.getY() + 0.75, cartLoc.getZ(), phaseRadians, 0.85, 8);
        for (int i = 0; i < ring.size(); i++) {
            PortalCurtain.Point3D pt = ring.get(i);
            if (i % 2 == 0) {
                world.spawnParticle(Particle.DUST, pt.x(), pt.y(), pt.z(), 1, 0.0, 0.0, 0.0, 0.0, HOLD_RING_DUST);
            } else {
                world.spawnParticle(Particle.PORTAL, pt.x(), pt.y(), pt.z(), 1, 0.05, 0.05, 0.05, 0.05);
            }
        }
    }

    private static boolean isPortalClearSpace(Block block) {
        if (block == null) {
            return false;
        }
        Material type = block.getType();
        if (Tag.ALL_SIGNS.isTagged(type)) {
            return true;
        }
        if (!block.isPassable() || block.isLiquid()) {
            return false;
        }
        if (block.getBlockData() instanceof Waterlogged w && w.isWaterlogged()) {
            return false;
        }
        return switch (type) {
            case LAVA, WATER, FIRE, SOUL_FIRE, CAMPFIRE, SOUL_CAMPFIRE,
                 CACTUS, MAGMA_BLOCK, SWEET_BERRY_BUSH, WITHER_ROSE,
                 POWDER_SNOW, POINTED_DRIPSTONE, COBWEB -> false;
            default -> true;
        };
    }

    private static String dimensionName(World.Environment env) {
        if (env == null) {
            return "目标维度";
        }
        return switch (env) {
            case NORMAL -> "主世界";
            case NETHER -> "地狱";
            case THE_END -> "末地";
            default -> "目标维度";
        };
    }

    // --- Pure static helpers (unit-tested) ---------------------------------------------------

    /**
     * Pure anti-bounce predicate: a cart that just arrived at (or failed on) {@code arrivedRail} cannot
     * re-trigger {@code arrivedRail} until it has left that block ({@code leftArrivedRail == true}) AND at
     * least {@code cooldownMs} has elapsed since arrival.
     */
    static boolean canTriggerPortal(BlockKey currentRail, BlockKey arrivedRail,
                                    boolean leftArrivedRail, long arrivedAtMs,
                                    long nowMs, long cooldownMs) {
        if (currentRail == null) {
            return false;
        }
        if (arrivedRail != null && currentRail.equals(arrivedRail)) {
            if (!leftArrivedRail) {
                return false;
            }
            long elapsed = nowMs - arrivedAtMs;
            if (elapsed >= 0L && elapsed < Math.max(0L, cooldownMs)) {
                return false;
            }
        }
        return true;
    }

    /** Whether observing the cart on {@code currentRail} transitions its anti-bounce state to "left arrival rail". */
    static boolean shouldMarkLeftArrivalRail(BlockKey currentRail, BlockKey arrivedRail, boolean alreadyLeft) {
        return currentRail != null && arrivedRail != null && !alreadyLeft && !currentRail.equals(arrivedRail);
    }

    /**
     * Pure vanilla portal preemption predicate: cancels vanilla portal events only for destination-bound
     * minecarts, passengers riding them, or players mid-transfer; normal carts and walking players are untouched.
     */
    static boolean shouldCancelVanillaPortal(boolean entityIsBoundCart, boolean ridingBoundCart,
                                             boolean playerInTransfer) {
        return entityIsBoundCart || ridingBoundCart || playerInTransfer;
    }

    /**
     * Resolves the post-portal exit direction on {@code target}, preferring the routed launch side, then
     * the target endpoint's registered {@code exitDir} (accounting for reverse traversal on through-portals),
     * and finally falling back to rail connectivity / preserved heading for legacy single-track portals.
     */
    static Side resolvePortalExitSide(Side plannedLaunchSide,
                                      PortalRegistry.PortalEndpoint source,
                                      PortalRegistry.PortalEndpoint target,
                                      Side savedHeading,
                                      Rail.Shape destShape,
                                      boolean firstHasRail,
                                      boolean secondHasRail) {
        if (plannedLaunchSide != null) {
            return plannedLaunchSide;
        }
        Side targetExit = target == null ? null : target.exitDir();
        if (targetExit != null) {
            // If cart entered a through-portal in the reverse direction relative to source.entryDir(),
            // continue in target.entryDir() when track exists on that side.
            if (source != null && source.exitDir() != null && savedHeading == source.exitDir()) {
                Side reverseExit = target.entryDir();
                if (reverseExit != null && hasRailOnSide(destShape, firstHasRail, secondHasRail, reverseExit)) {
                    return reverseExit;
                }
            }
            if (destShape == null || hasRailOnSide(destShape, firstHasRail, secondHasRail, targetExit)) {
                return targetExit;
            }
        }
        Side preferred = targetExit != null ? targetExit : savedHeading;
        return resolveFallbackExitSide(destShape, firstHasRail, secondHasRail, preferred);
    }

    private static boolean hasRailOnSide(Rail.Shape shape, boolean firstHasRail, boolean secondHasRail, Side side) {
        if (shape == null || side == null) {
            return false;
        }
        Side[] sides = RailShapes.sides(shape);
        if (sides[0] == side) {
            return firstHasRail;
        }
        if (sides[1] == side) {
            return secondHasRail;
        }
        return false;
    }

    /** Fallback exit direction on a destination portal rail when no traced graph edge leaves the portal yet. */
    static Side resolveFallbackExitSide(Rail.Shape destShape, boolean firstHasRail, boolean secondHasRail,
                                        Side preferredHeading) {
        if (destShape == null) {
            return preferredHeading;
        }
        Side[] sides = RailShapes.sides(destShape);
        if (firstHasRail && !secondHasRail) {
            return sides[0];
        }
        if (!firstHasRail && secondHasRail) {
            return sides[1];
        }
        if (preferredHeading != null && (sides[0] == preferredHeading || sides[1] == preferredHeading)) {
            return preferredHeading;
        }
        return sides[0];
    }

    /** Resolves post-portal initial speed (blocks/second), clamping to configured limits. */
    static double resolveResumeSpeedBps(double savedSpeedBps, SpeedSettings speedSettings,
                                        Double activeLimit, Double boundSpeed) {
        double maxBps = SpeedSettings.MAX_BPT * SpeedSettings.TICKS_PER_SECOND;
        if (Double.isFinite(savedSpeedBps) && savedSpeedBps > 0.5) {
            return Math.min(maxBps, savedSpeedBps);
        }
        if (speedSettings != null) {
            return Math.min(maxBps, speedSettings.effectiveSpeedBps(1.0, activeLimit, boundSpeed));
        }
        return SpeedSettings.DEFAULT_CRUISE_SPEED_BPS;
    }
}
