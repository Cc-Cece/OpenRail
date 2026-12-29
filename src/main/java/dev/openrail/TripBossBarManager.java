package dev.openrail;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

/**
 * Displays an independent per-passenger BossBar showing destination station name, remaining track distance
 * (integer blocks), estimated remaining travel time, current minecart horizontal speed (blocks/second),
 * and remaining-distance progress for riders in destination-bound minecarts.
 *
 * <p>Runs on the main server thread once per second (20 ticks) and responds immediately to boarding,
 * dismounting, cart destruction, death, world change, player quit, and plugin shutdown.
 */
final class TripBossBarManager implements Listener {

    /** Update cadence: once per second (20 ticks). */
    static final long UPDATE_PERIOD_TICKS = 20L;
    /** Minimum elapsed time (seconds) required before refreshing the displacement-based speed sample. */
    static final double MIN_SPEED_SAMPLE_SECONDS = 0.2;
    /** Nanoseconds per second used to convert {@link System#nanoTime()} intervals to seconds. */
    static final double NANOS_PER_SECOND = 1_000_000_000.0;
    /** Minimum interval between fallback unindexed-rail probes (5 seconds = 100 ticks). */
    static final long PROBE_INTERVAL_TICKS = 100L;
    /** ETA threshold (displayed seconds, inclusive) below which the BossBar turns yellow. */
    static final long WARNING_THRESHOLD_SECONDS = 10L;
    /** Minimum valid speed (blocks/second); speeds below this fall back to cruise speed to avoid div-by-zero. */
    static final double MIN_VALID_SPEED_BPS = 0.5;
    /** Hard fallback speed (vanilla 8 blocks/second) if speed settings are somehow unavailable. */
    static final double DEFAULT_FALLBACK_SPEED_BPS = 8.0;

    static final class Session {
        final BossBar bar;
        UUID cartId;
        String destinationKey;
        double totalBlocks;
        double lastRemainingBlocks;
        double lastPortalSeconds;
        boolean hasEstimate;
        boolean lastWasExactRoute;
        double lastX;
        double lastZ;
        UUID lastWorldId;
        boolean hasLastPos;
        double speedSampleX;
        double speedSampleZ;
        UUID speedSampleWorldId;
        long speedSampleNanos;
        boolean hasSpeedSample;
        double lastDisplayedSpeedBps;
        long lastProbeTick = Long.MIN_VALUE / 4;

        Session(BossBar bar, UUID cartId, String destinationKey) {
            this.bar = bar;
            this.cartId = cartId;
            this.destinationKey = destinationKey;
        }

        void resetTrip(UUID newCartId, String newDestKey) {
            this.cartId = newCartId;
            this.destinationKey = newDestKey;
            this.totalBlocks = 0.0;
            this.lastRemainingBlocks = 0.0;
            this.lastPortalSeconds = 0.0;
            this.hasEstimate = false;
            this.lastWasExactRoute = false;
            this.lastWorldId = null;
            this.hasLastPos = false;
            resetSpeedSample();
            this.lastProbeTick = Long.MIN_VALUE / 4;
        }

        /** Updates cart identity after a cross-dimension portal hop without resetting total trip distance. */
        void continueAcrossPortal(UUID newCartId) {
            this.cartId = newCartId;
            this.lastWorldId = null;
            this.hasLastPos = false;
            resetSpeedSample();
            this.lastProbeTick = Long.MIN_VALUE / 4;
        }

        void resetSpeedSample() {
            this.speedSampleX = 0.0;
            this.speedSampleZ = 0.0;
            this.speedSampleWorldId = null;
            this.speedSampleNanos = 0L;
            this.hasSpeedSample = false;
            this.lastDisplayedSpeedBps = 0.0;
        }

        /**
         * Updates displacement-based horizontal speed sampling for this session and returns the speed
         * (blocks/second) to display on the BossBar.
         *
         * <ul>
         *   <li>First sample or world change anchors the baseline to the current position/time and returns {@code 0.0}.</li>
         *   <li>Intervals shorter than {@link #MIN_SPEED_SAMPLE_SECONDS} keep the previous displayed speed and
         *       baseline so event-driven refreshes neither jitter nor drop accumulated displacement.</li>
         *   <li>Intervals {@code >= MIN_SPEED_SAMPLE_SECONDS} compute horizontal displacement / dt and advance
         *       the baseline to the current position/time.</li>
         * </ul>
         */
        double sampleSpeedBps(UUID worldId, double x, double z, long nowNanos) {
            if (worldId == null || !Double.isFinite(x) || !Double.isFinite(z)) {
                resetSpeedSample();
                return 0.0;
            }
            if (!hasSpeedSample || !worldId.equals(speedSampleWorldId)) {
                speedSampleX = x;
                speedSampleZ = z;
                speedSampleWorldId = worldId;
                speedSampleNanos = nowNanos;
                hasSpeedSample = true;
                lastDisplayedSpeedBps = 0.0;
                return 0.0;
            }
            double dtSeconds = (nowNanos - speedSampleNanos) / NANOS_PER_SECOND;
            if (dtSeconds < 0.0) {
                speedSampleX = x;
                speedSampleZ = z;
                speedSampleNanos = nowNanos;
                lastDisplayedSpeedBps = 0.0;
                return 0.0;
            }
            if (dtSeconds < MIN_SPEED_SAMPLE_SECONDS) {
                return lastDisplayedSpeedBps;
            }
            double speed = displacementSpeedBps(x - speedSampleX, z - speedSampleZ, dtSeconds);
            speedSampleX = x;
            speedSampleZ = z;
            speedSampleNanos = nowNanos;
            lastDisplayedSpeedBps = speed;
            return speed;
        }
    }

    private final Plugin plugin;
    private final CartDestination cartDestination;
    private final StationRegistry stations;
    private final TripPlanner planner;
    private final SpeedSettings speedSettings;
    private final ConstantSpeedController constantSpeed;
    private final Map<UUID, Session> sessions = new HashMap<>();
    private final Set<UUID> transferringPlayers = new HashSet<>();

    private BukkitTask task;
    private long tickCounter;

    TripBossBarManager(Plugin plugin, CartDestination cartDestination, StationRegistry stations,
                       TripPlanner planner, SpeedSettings speedSettings) {
        this(plugin, cartDestination, stations, planner, speedSettings, null);
    }

    TripBossBarManager(Plugin plugin, CartDestination cartDestination, StationRegistry stations,
                       TripPlanner planner, SpeedSettings speedSettings, ConstantSpeedController constantSpeed) {
        this.plugin = plugin;
        this.cartDestination = cartDestination;
        this.stations = stations;
        this.planner = planner;
        this.speedSettings = speedSettings;
        this.constantSpeed = constantSpeed;
    }

    void start() {
        if (task != null) {
            return;
        }
        task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1L, UPDATE_PERIOD_TICKS);
    }

    void shutdown() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        for (Session session : sessions.values()) {
            session.bar.setVisible(false);
            session.bar.removeAll();
        }
        sessions.clear();
        transferringPlayers.clear();
    }

    /** Preserves {@code playerId}'s BossBar session across a cross-dimension portal cart replacement. */
    void beginPortalTransfer(UUID playerId, UUID oldCartId) {
        if (playerId != null) {
            transferringPlayers.add(playerId);
        }
    }

    /** Rebinds {@code playerId}'s preserved BossBar session to the newly spawned post-portal cart. */
    void completePortalTransfer(UUID playerId, UUID newCartId) {
        if (playerId == null) {
            return;
        }
        transferringPlayers.remove(playerId);
        Session session = sessions.get(playerId);
        if (session != null && newCartId != null) {
            session.continueAcrossPortal(newCartId);
        }
        Player player = Bukkit.getPlayer(playerId);
        if (player != null && player.isOnline()) {
            plugin.getServer().getScheduler().runTask(plugin, () -> refreshPlayer(player));
        }
    }

    /** Releases portal transfer protection if the player could not be remounted after teleportation. */
    void abortPortalTransfer(UUID playerId) {
        if (playerId != null) {
            transferringPlayers.remove(playerId);
            clearPlayer(playerId);
        }
    }

    private void tick() {
        tickCounter += UPDATE_PERIOD_TICKS;
        Set<UUID> active = new HashSet<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID pid = player.getUniqueId();
            if (transferringPlayers.contains(pid)) {
                active.add(pid);
                continue;
            }
            Minecart cart = boundCartOf(player);
            if (cart != null) {
                if (updatePlayer(player, cart)) {
                    active.add(pid);
                } else {
                    clearPlayer(pid);
                }
            } else {
                clearPlayer(pid);
            }
        }
        if (sessions.size() > active.size()) {
            Iterator<Map.Entry<UUID, Session>> it = sessions.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<UUID, Session> entry = it.next();
                if (!active.contains(entry.getKey()) && !transferringPlayers.contains(entry.getKey())) {
                    entry.getValue().bar.setVisible(false);
                    entry.getValue().bar.removeAll();
                    it.remove();
                }
            }
        }
    }

    private void refreshPlayer(Player player) {
        if (player == null || !player.isOnline()) {
            return;
        }
        Minecart cart = boundCartOf(player);
        if (cart == null || !updatePlayer(player, cart)) {
            clearPlayer(player.getUniqueId());
        }
    }

    private Minecart boundCartOf(Player player) {
        if (player == null || !player.isOnline() || !player.isValid() || player.isDead()) {
            return null;
        }
        Entity vehicle = player.getVehicle();
        if (!(vehicle instanceof Minecart cart) || !cart.isValid()) {
            return null;
        }
        return cartDestination.hasDestination(cart) ? cart : null;
    }

    private boolean updatePlayer(Player player, Minecart cart) {
        String destKey = cartDestination.getDestination(cart);
        if (destKey == null) {
            return false;
        }
        List<Station> destStations = stations.named(destKey);
        String destDisplay = destStations.isEmpty()
            ? cartDestination.getDestinationName(cart)
            : destStations.getFirst().name();

        UUID playerId = player.getUniqueId();
        UUID cartId = cart.getUniqueId();
        Session session = sessions.get(playerId);
        if (session == null) {
            BossBar bar = Bukkit.createBossBar("", BarColor.BLUE, BarStyle.SOLID);
            bar.setVisible(false);
            session = new Session(bar, cartId, destKey);
            sessions.put(playerId, session);
        } else if (!cartId.equals(session.cartId) || !destKey.equals(session.destinationKey)) {
            session.resetTrip(cartId, destKey);
        }

        Location loc = cart.getLocation();
        UUID worldId = loc.getWorld() == null ? null : loc.getWorld().getUID();
        double moved = 0.0;
        double dispDx = 0.0;
        double dispDz = 0.0;
        if (session.hasLastPos && worldId != null && worldId.equals(session.lastWorldId)) {
            dispDx = loc.getX() - session.lastX;
            dispDz = loc.getZ() - session.lastZ;
            moved = Math.hypot(dispDx, dispDz);
        }

        double sampledSpeedBps = session.sampleSpeedBps(worldId, loc.getX(), loc.getZ(), System.nanoTime());
        Double controlledSpeedBps = constantSpeed == null ? null : constantSpeed.currentSpeedBps(cart);
        SpeedMode mode = speedSettings == null ? SpeedMode.VANILLA : speedSettings.speedMode();
        double currentSpeedBps = selectDisplayedSpeedBps(mode, controlledSpeedBps, sampledSpeedBps);

        Vector vel = cart.getVelocity();
        double dx = vel.getX();
        double dz = vel.getZ();
        if (dx * dx + dz * dz < 1e-4 && dispDx * dispDx + dispDz * dispDz >= 1e-4) {
            dx = dispDx;
            dz = dispDz;
        }

        Block rail = RailUtil.railAt(loc);
        boolean allowProbe = !session.hasEstimate || (tickCounter - session.lastProbeTick) >= PROBE_INTERVAL_TICKS;
        RouteMode effectiveMode = cartDestination.effectiveRouteMode(cart, planner);
        TripPlanner.TripEstimate estimate = TripPlanner.TripEstimate.UNKNOWN;
        if (rail != null) {
            estimate = planner.estimateRemainingTrip(rail, dx, dz, destKey, effectiveMode, allowProbe);
            if (allowProbe && !estimate.valid()) {
                session.lastProbeTick = tickCounter;
            }
        }

        double remaining;
        double remainingPortalSeconds;
        if (estimate.valid()) {
            remaining = Math.max(0.0, estimate.remainingBlocks());
            remainingPortalSeconds = Math.max(0.0, estimate.remainingPortalSeconds());
            session.lastRemainingBlocks = remaining;
            session.lastPortalSeconds = remainingPortalSeconds;
            session.hasEstimate = true;
            session.lastWasExactRoute = true;
        } else {
            double straight = nearestHorizontalDistance(loc, destStations);
            if (session.hasEstimate && session.lastWasExactRoute) {
                // Temporarily off-rail or on an unindexed/unloaded segment: decrement smoothly without jumping.
                remaining = decrementRemaining(session.lastRemainingBlocks, moved);
                remainingPortalSeconds = session.lastPortalSeconds;
                session.lastRemainingBlocks = remaining;
            } else if (Double.isFinite(straight)) {
                remaining = Math.max(0.0, straight);
                remainingPortalSeconds = 0.0;
                session.lastRemainingBlocks = remaining;
                session.lastPortalSeconds = 0.0;
                session.hasEstimate = true;
                session.lastWasExactRoute = false;
            } else if (session.hasEstimate) {
                remaining = decrementRemaining(session.lastRemainingBlocks, moved);
                remainingPortalSeconds = session.lastPortalSeconds;
                session.lastRemainingBlocks = remaining;
            } else {
                // Destination station does not exist in this world and no route is known.
                return false;
            }
        }

        session.lastX = loc.getX();
        session.lastZ = loc.getZ();
        session.lastWorldId = worldId;
        session.hasLastPos = worldId != null;

        if (session.totalBlocks <= 0.0 && remaining > 0.0) {
            session.totalBlocks = remaining;
        }

        Double activeLimit = cartDestination.getSpeedLimit(cart);
        Double boundSpeed = cartDestination.getBoundSpeed(cart);
        double effectiveSpeed = resolveEffectiveSpeedBps(speedSettings, activeLimit, boundSpeed);
        double cruiseFallback = resolveEffectiveSpeedBps(speedSettings, null, null);
        double etaSeconds = estimateTotalSeconds(remaining, remainingPortalSeconds, effectiveSpeed, cruiseFallback);

        String title = formatTitle(destDisplay, remaining, etaSeconds, currentSpeedBps);
        double progress = computeProgress(remaining, session.totalBlocks);
        BarColor color = selectColor(etaSeconds);

        BossBar bar = session.bar;
        if (!title.equals(bar.getTitle())) {
            bar.setTitle(title);
        }
        if (Math.abs(bar.getProgress() - progress) > 1e-4) {
            bar.setProgress(progress);
        }
        if (bar.getColor() != color) {
            bar.setColor(color);
        }
        if (!bar.getPlayers().contains(player)) {
            bar.addPlayer(player);
        }
        if (!bar.isVisible()) {
            bar.setVisible(true);
        }
        return true;
    }

    private void clearPlayer(UUID playerId) {
        Session session = sessions.remove(playerId);
        if (session != null) {
            session.bar.setVisible(false);
            session.bar.removeAll();
        }
    }

    private static double nearestHorizontalDistance(Location loc, List<Station> destStations) {
        if (loc == null || loc.getWorld() == null || destStations == null || destStations.isEmpty()) {
            return Double.NaN;
        }
        UUID worldId = loc.getWorld().getUID();
        double best = Double.POSITIVE_INFINITY;
        for (Station s : destStations) {
            BlockKey k = s.rail();
            if (!k.world().equals(worldId)) {
                continue;
            }
            double dist = Math.hypot(k.x() + 0.5 - loc.getX(), k.z() + 0.5 - loc.getZ());
            if (dist < best) {
                best = dist;
            }
        }
        return Double.isFinite(best) ? best : Double.NaN;
    }

    // --- Event listeners for instant display & cleanup ---------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEnter(VehicleEnterEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart) || !(event.getEntered() instanceof Player player)) {
            return;
        }
        if (!cartDestination.hasDestination(cart)) {
            return;
        }
        plugin.getServer().getScheduler().runTask(plugin, () -> refreshPlayer(player));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExit(VehicleExitEvent event) {
        if (event.getExited() instanceof Player player && !transferringPlayers.contains(player.getUniqueId())) {
            clearPlayer(player.getUniqueId());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDestroy(VehicleDestroyEvent event) {
        for (Entity passenger : event.getVehicle().getPassengers()) {
            if (passenger instanceof Player player && !transferringPlayers.contains(player.getUniqueId())) {
                clearPlayer(player.getUniqueId());
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID pid = event.getPlayer().getUniqueId();
        transferringPlayers.remove(pid);
        clearPlayer(pid);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        UUID pid = event.getEntity().getUniqueId();
        transferringPlayers.remove(pid);
        clearPlayer(pid);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        if (transferringPlayers.contains(player.getUniqueId())) {
            return;
        }
        refreshPlayer(player);
    }

    // --- Pure calculation & formatting helpers (unit-tested) ---------------------------------

    /**
     * Resolves the effective travel speed (blocks/second) from {@link SpeedSettings} and the cart's active
     * {@code [speed]} sign limit. Falls back to cruise speed when no valid limit is active or speed is too low.
     */
    static double resolveEffectiveSpeedBps(SpeedSettings speedSettings, Double activeSignLimitBps) {
        return resolveEffectiveSpeedBps(speedSettings, activeSignLimitBps, null);
    }

    /**
     * Resolves the effective travel speed (blocks/second) with priority:
     * cart bound speed &gt; active {@code [speed]} sign limit &gt; global cruise speed.
     * Falls back cleanly to cruise speed when inputs are null, non-finite, or below {@value #MIN_VALID_SPEED_BPS}.
     */
    static double resolveEffectiveSpeedBps(SpeedSettings speedSettings, Double activeSignLimitBps,
                                           Double boundSpeedBps) {
        double cruise = speedSettings == null
            ? DEFAULT_FALLBACK_SPEED_BPS
            : speedSettings.effectiveSpeedBps((OxidationState) null, null, null);
        if (!Double.isFinite(cruise) || cruise < MIN_VALID_SPEED_BPS) {
            cruise = DEFAULT_FALLBACK_SPEED_BPS;
        }
        if (SpeedSettings.isValidBoundSpeed(boundSpeedBps)) {
            if (speedSettings == null) {
                return SpeedSettings.clampBps(boundSpeedBps);
            }
            double bound = speedSettings.effectiveSpeedBps((OxidationState) null, activeSignLimitBps, boundSpeedBps);
            if (Double.isFinite(bound) && bound >= MIN_VALID_SPEED_BPS) {
                return bound;
            }
        }
        if (activeSignLimitBps == null || !Double.isFinite(activeSignLimitBps)
            || activeSignLimitBps < MIN_VALID_SPEED_BPS) {
            return cruise;
        }
        if (speedSettings == null) {
            return SpeedSettings.clampBps(activeSignLimitBps);
        }
        double limited = speedSettings.effectiveSpeedBps((OxidationState) null, activeSignLimitBps, null);
        if (!Double.isFinite(limited) || limited < MIN_VALID_SPEED_BPS) {
            return cruise;
        }
        return limited;
    }

    /** Estimates remaining travel time in seconds, safely avoiding division by zero or near-zero speeds. */
    static double estimateSeconds(double remainingBlocks, double effectiveSpeedBps, double fallbackCruiseBps) {
        if (!Double.isFinite(remainingBlocks) || remainingBlocks <= 0.0) {
            return 0.0;
        }
        double speed;
        if (Double.isFinite(effectiveSpeedBps) && effectiveSpeedBps >= MIN_VALID_SPEED_BPS) {
            speed = effectiveSpeedBps;
        } else if (Double.isFinite(fallbackCruiseBps) && fallbackCruiseBps >= MIN_VALID_SPEED_BPS) {
            speed = fallbackCruiseBps;
        } else {
            speed = DEFAULT_FALLBACK_SPEED_BPS;
        }
        return remainingBlocks / speed;
    }

    /** Estimates total remaining travel time including any cross-dimension portal transfer cost seconds. */
    static double estimateTotalSeconds(double remainingBlocks, double remainingPortalSeconds,
                                       double effectiveSpeedBps, double fallbackCruiseBps) {
        double railSec = estimateSeconds(remainingBlocks, effectiveSpeedBps, fallbackCruiseBps);
        double portalSec = (!Double.isFinite(remainingPortalSeconds) || remainingPortalSeconds <= 0.0)
            ? 0.0
            : remainingPortalSeconds;
        return railSec + portalSec;
    }

    /**
     * Computes remaining-ratio progress for the BossBar: {@code 1.0} at departure, {@code 0.0} at arrival,
     * clamped to {@code [0.0, 1.0]}.
     */
    static double computeProgress(double remainingBlocks, double totalBlocks) {
        if (!Double.isFinite(remainingBlocks) || remainingBlocks <= 0.0) {
            return 0.0;
        }
        if (!Double.isFinite(totalBlocks) || totalBlocks <= 0.0) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, remainingBlocks / totalBlocks));
    }

    /** Decrements cached remaining distance by observed movement, never going negative. */
    static double decrementRemaining(double cachedRemaining, double movedBlocks) {
        double base = (!Double.isFinite(cachedRemaining) || cachedRemaining <= 0.0) ? 0.0 : cachedRemaining;
        double step = (!Double.isFinite(movedBlocks) || movedBlocks <= 0.0) ? 0.0 : movedBlocks;
        return Math.max(0.0, base - step);
    }

    /** Yellow when displayed ETA is {@code <= 10} seconds, blue otherwise. */
    static BarColor selectColor(double etaSeconds) {
        if (!Double.isFinite(etaSeconds)) {
            return BarColor.BLUE;
        }
        long displayedSeconds = etaSeconds <= 0.0 ? 0L : Math.round(etaSeconds);
        return displayedSeconds <= WARNING_THRESHOLD_SECONDS ? BarColor.YELLOW : BarColor.BLUE;
    }

    /** Formats a duration in seconds: seconds only under 1 minute, "M 分 S 秒" (or "M 分") under 1 hour. */
    static String formatDuration(double etaSeconds) {
        long totalSeconds = (!Double.isFinite(etaSeconds) || etaSeconds <= 0.0)
            ? 0L
            : Math.round(etaSeconds);
        if (totalSeconds < 60L) {
            return totalSeconds + " 秒";
        }
        long hours = totalSeconds / 3600L;
        long minutes = (totalSeconds % 3600L) / 60L;
        long seconds = totalSeconds % 60L;
        if (hours > 0L) {
            if (seconds == 0L) {
                return minutes == 0L ? hours + " 小时" : hours + " 小时 " + minutes + " 分";
            }
            return hours + " 小时 " + minutes + " 分 " + seconds + " 秒";
        }
        return seconds == 0L ? minutes + " 分" : minutes + " 分 " + seconds + " 秒";
    }

    /**
     * Computes actual horizontal speed in blocks/second from horizontal displacement and elapsed time.
     * Stationary movement, non-positive intervals, or non-finite inputs yield {@code 0.0}.
     */
    static double displacementSpeedBps(double dx, double dz, double dtSeconds) {
        if (!Double.isFinite(dx) || !Double.isFinite(dz)
            || !Double.isFinite(dtSeconds) || dtSeconds <= 0.0) {
            return 0.0;
        }
        double distance = Math.hypot(dx, dz);
        if (!Double.isFinite(distance) || distance <= 0.0) {
            return 0.0;
        }
        double speed = distance / dtSeconds;
        return Double.isFinite(speed) && speed > 0.0 ? speed : 0.0;
    }

    /**
     * Selects the speed (blocks/second) to display on the BossBar:
     * in {@link SpeedMode#PLUGIN} mode, uses the constant-speed model's scalar speed parameter when
     * available (exact actual speed); otherwise falls back to displacement-based speed sampling.
     */
    static double selectDisplayedSpeedBps(SpeedMode mode, Double controlledSpeedBps, double sampledSpeedBps) {
        if (mode == SpeedMode.PLUGIN && controlledSpeedBps != null && Double.isFinite(controlledSpeedBps)) {
            return Math.max(0.0, controlledSpeedBps);
        }
        return (!Double.isFinite(sampledSpeedBps) || sampledSpeedBps <= 0.0) ? 0.0 : sampledSpeedBps;
    }

    /** Formats a horizontal speed in blocks/second with one decimal place, e.g. {@code 8.0 格/秒}. */
    static String formatSpeed(double speedBps) {
        double safe = (!Double.isFinite(speedBps) || speedBps <= 0.0) ? 0.0 : speedBps;
        return String.format(Locale.ROOT, "%.1f 格/秒", safe);
    }

    /** Formats the BossBar title, e.g. {@code mulingyehua · 剩余 1240 格 · 约 2 分 30 秒 · 8.0 格/秒}. */
    static String formatTitle(String destinationName, double remainingBlocks, double etaSeconds,
                              double currentSpeedBps) {
        String name = (destinationName == null || destinationName.isBlank()) ? "未知站点" : destinationName.trim();
        long blocks = (!Double.isFinite(remainingBlocks) || remainingBlocks <= 0.0)
            ? 0L
            : Math.round(remainingBlocks);
        return name + " · 剩余 " + blocks + " 格 · 约 " + formatDuration(etaSeconds)
            + " · " + formatSpeed(currentSpeedBps);
    }
}
