package dev.openrail;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
import org.bukkit.block.data.Waterlogged;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

/**
 * Handles pedestrian teleportation for paired {@code [portal]} signs in two ways:
 * <ul>
 *   <li><b>Right-click sign</b> (both vehicle/rail and pedestrian portals): player stands still for 1 second
 *       ({@value #HOLD_TICKS} ticks) with swirling purple particles, then lands safely in front of the opposite
 *       portal (moving away or taking damage cancels).</li>
 *   <li><b>Walk-in trigger</b> (pedestrian {@link PortalRegistry.PortalType#WALK} portals): player steps into
 *       the portal's filled interior / curtain region and stays inside for 1 second with swirling purple particles,
 *       then teleports safely in front of the opposite portal.
 *       <ul>
 *         <li>{@link PortalFill#LAVA}: fire/lava damage immune and never catches fire while inside or right after exit.</li>
 *         <li>{@link PortalFill#COBWEB}: slowness/sinking inside the web does NOT interrupt the 1-second timer.</li>
 *         <li>{@link PortalFill#WATER}: air stays topped up and drowning is prevented while inside.</li>
 *       </ul>
 *   </li>
 * </ul>
 * Both triggers share {@code portal.walk.use} permission, {@code portal.walk-cooldown-seconds} anti-spam cooldown,
 * and {@code portal.walk-fare} optional Vault charge.
 */
public final class PortalWalkManager implements Listener {

    /** Hold duration before walking teleport fires (1.0 second = 20 ticks). */
    static final long HOLD_TICKS = 20L;
    /** Maximum extra ticks to wait past hold duration for async chunk loading. */
    private static final int MAX_CHUNK_WAIT_TICKS = 60;
    /** Maximum distance (blocks) a player may drift during a sign-click hold before canceling. */
    static final double MOVE_CANCEL_DISTANCE = 0.35;
    private static final double MOVE_CANCEL_DIST_SQ = MOVE_CANCEL_DISTANCE * MOVE_CANCEL_DISTANCE;
    private static final int PORTAL_COOLDOWN_TICKS = 100;
    /** Brief post-exit fire/lava immunity window after teleporting out of a lava-filled walk portal. */
    private static final long LAVA_EXIT_GRACE_MS = 2_500L;
    private static final Particle.DustOptions WALK_RING_DUST =
        new Particle.DustOptions(Color.fromRGB(0xB24BF3), 1.15f);

    /** How a pedestrian hold was initiated. */
    enum TriggerSource {
        SIGN_CLICK,
        WALK_IN
    }

    /** Result of evaluating a player's walking-teleport cooldown. */
    public record CooldownResult(boolean allowed, long remainingMs) {
    }

    /** Pure evaluation result for walking-teleport fare checks. */
    public record FareDecision(boolean allowed, boolean shouldCharge, double chargeAmount, String failureMessage) {
    }

    private record ActiveWalkPortal(PortalRegistry.PortalSide side, PortalCurtain curtain) {
    }

    private static final class PendingWalk {
        final UUID playerId;
        final TriggerSource triggerSource;
        final String portalId;
        final BlockKey sourceSign;
        final PortalCurtain sourceCurtain;
        final PortalFill sourceFill;
        final BlockKey destinationSign;
        final UUID startWorldId;
        final double startX;
        final double startY;
        final double startZ;
        final CompletableFuture<Chunk> chunkFuture;
        long ticksRemaining;
        int extraChunkWaitTicks;
        BukkitTask task;

        PendingWalk(UUID playerId, TriggerSource triggerSource, String portalId,
                    BlockKey sourceSign, PortalCurtain sourceCurtain, PortalFill sourceFill,
                    BlockKey destinationSign, Location startLoc,
                    CompletableFuture<Chunk> chunkFuture) {
            this.playerId = playerId;
            this.triggerSource = triggerSource;
            this.portalId = portalId;
            this.sourceSign = sourceSign;
            this.sourceCurtain = sourceCurtain;
            this.sourceFill = sourceFill == null ? PortalFill.PARTICLE : sourceFill;
            this.destinationSign = destinationSign;
            this.startWorldId = startLoc.getWorld().getUID();
            this.startX = startLoc.getX();
            this.startY = startLoc.getY();
            this.startZ = startLoc.getZ();
            this.chunkFuture = chunkFuture;
            this.ticksRemaining = HOLD_TICKS;
        }
    }

    private final Plugin plugin;
    private final PortalRegistry portals;
    private final PortalSettings portalSettings;
    private final EconomyService economy;
    private final TrafficSide trafficSide;

    private final Map<UUID, PendingWalk> pendingByPlayer = new HashMap<>();
    private final Map<UUID, Long> lastTeleportMs = new HashMap<>();
    private final Map<UUID, BlockKey> lastInsideAlertedSign = new HashMap<>();
    private final Map<UUID, Long> lavaGraceUntilMs = new HashMap<>();
    private volatile Map<UUID, List<ActiveWalkPortal>> walkPortalsByWorld = Map.of();

    public PortalWalkManager(Plugin plugin, PortalRegistry portals, PortalSettings portalSettings,
                             EconomyService economy, TrafficSide trafficSide) {
        this.plugin = plugin;
        this.portals = portals;
        this.portalSettings = portalSettings == null ? PortalSettings.defaults() : portalSettings;
        this.economy = economy;
        this.trafficSide = trafficSide == null ? TrafficSide.RIGHT : trafficSide;
        if (this.portals != null) {
            this.portals.addListener(this::refreshWalkPortals);
            refreshWalkPortals();
        }
    }

    void refreshWalkPortals() {
        if (portals == null) {
            walkPortalsByWorld = Map.of();
            return;
        }
        Map<UUID, List<ActiveWalkPortal>> grouped = new HashMap<>();
        for (PortalRegistry.PortalSide side : portals.allSides()) {
            if (!side.isWalkPortal()) {
                continue;
            }
            PortalCurtain curtain = side.effectiveCurtain();
            if (curtain == null) {
                continue;
            }
            grouped.computeIfAbsent(side.world(), k -> new ArrayList<>()).add(new ActiveWalkPortal(side, curtain));
        }
        Map<UUID, List<ActiveWalkPortal>> immutable = new HashMap<>(grouped.size());
        for (Map.Entry<UUID, List<ActiveWalkPortal>> entry : grouped.entrySet()) {
            immutable.put(entry.getKey(), List.copyOf(entry.getValue()));
        }
        walkPortalsByWorld = Map.copyOf(immutable);
    }

    void shutdown() {
        for (PendingWalk pending : List.copyOf(pendingByPlayer.values())) {
            if (pending.task != null) {
                pending.task.cancel();
            }
        }
        pendingByPlayer.clear();
        lastTeleportMs.clear();
        lastInsideAlertedSign.clear();
        lavaGraceUntilMs.clear();
        walkPortalsByWorld = Map.of();
    }

    // --- Right-click [portal] sign (both RAIL and WALK portals) ------------------------------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Block clicked = event.getClickedBlock();
        if (clicked == null || !Tag.ALL_SIGNS.isTagged(clicked.getType())) {
            return;
        }
        Optional<PortalSign> parsed = PortalSign.read(clicked);
        if (parsed.isEmpty()) {
            return;
        }
        // Always prevent the vanilla sign-edit GUI from opening on [portal] signs.
        event.setCancelled(true);

        Player player = event.getPlayer();
        if (player.isInsideVehicle()) {
            player.sendMessage(Component.text("请先下车再右键 [portal] 牌进行步行传送。", NamedTextColor.YELLOW));
            return;
        }
        if (!portalSettings.permissions().canWalkUse(player)) {
            player.sendMessage(Component.text("你没有权限使用传送门步行传送。", NamedTextColor.RED));
            return;
        }
        UUID playerId = player.getUniqueId();
        if (pendingByPlayer.containsKey(playerId)) {
            player.sendMessage(Component.text("正在蓄力传送中，请原地稍候（移动或受伤将取消）。", NamedTextColor.YELLOW));
            return;
        }

        PortalSign sign = parsed.get();
        BlockKey signKey = BlockKey.of(clicked);
        PortalRegistry.PortalSide sourceSide = portals.sideForSign(signKey);
        if (sourceSide == null) {
            player.sendMessage(Component.text("此 [portal] 牌尚未登记生效，暂时无法传送。", NamedTextColor.RED));
            return;
        }

        PortalRegistry.PortalPair pair = portals.activePairForSign(signKey);
        PortalRegistry.PortalSide partnerSide = pair == null ? null : pair.partnerSideOf(signKey);
        if (pair == null || partnerSide == null) {
            player.sendMessage(Component.text("传送门「" + sign.id() + "」尚未配对，暂时无法传送。",
                NamedTextColor.YELLOW));
            return;
        }

        World destWorld = Bukkit.getWorld(partnerSide.world());
        if (destWorld == null) {
            player.sendMessage(Component.text("传送门「" + sign.id() + "」目标世界未加载，暂时无法传送。",
                NamedTextColor.RED));
            return;
        }

        CooldownResult cd = evaluateCooldown(
            lastTeleportMs.get(playerId), System.currentTimeMillis(), portalSettings.walkCooldownMs());
        if (!cd.allowed()) {
            player.sendMessage(Component.text("步行传送冷却中，请等待 "
                + formatCooldownSeconds(cd.remainingMs()) + " 秒后再试。", NamedTextColor.YELLOW));
            return;
        }

        double walkFare = portalSettings.walkFare();
        if (walkFare > 0.0 && economy != null) {
            EconomyService.ChargeResult preCheck = economy.checkBalance(player, walkFare, "步行传送");
            if (!preCheck.success()) {
                player.sendMessage(Component.text(preCheck.failureMessage(), NamedTextColor.RED));
                return;
            }
        }

        startHold(player, sourceSide, partnerSide, destWorld, TriggerSource.SIGN_CLICK);
    }

    // --- Walk-in trigger & movement handling -------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        Player player = event.getPlayer();
        UUID playerId = player.getUniqueId();
        Location to = event.getTo();
        if (to == null || to.getWorld() == null) {
            return;
        }

        PendingWalk pending = pendingByPlayer.get(playerId);
        if (pending != null && pending.triggerSource == TriggerSource.SIGN_CLICK) {
            if (!to.getWorld().getUID().equals(pending.startWorldId)
                || hasMovedTooFar(pending.startX, pending.startY, pending.startZ, to.getX(), to.getY(), to.getZ())) {
                cancelPending(pending, "检测到移动，步行传送已取消。");
            }
            return;
        }

        ActiveWalkPortal hit = findIntersectingWalkPortal(to);
        if (hit == null) {
            lastInsideAlertedSign.remove(playerId);
            if (pending != null && pending.triggerSource == TriggerSource.WALK_IN) {
                cancelPending(pending, "已离开传送门区域，传送已取消。");
            }
            return;
        }

        // Maintain hazard protection while touching lava / water fill blocks.
        PortalFill hitFill = hit.side().fill();
        if (hitFill == PortalFill.LAVA) {
            player.setFireTicks(0);
        } else if (hitFill == PortalFill.WATER) {
            player.setRemainingAir(player.getMaximumAir());
        }

        if (pending != null) {
            // Already holding inside a walk-in portal: allow bobbing/cobweb sinking inside the curtain.
            if (pending.triggerSource == TriggerSource.WALK_IN
                && (!to.getWorld().getUID().equals(pending.startWorldId)
                    || pending.sourceCurtain == null
                    || !pending.sourceCurtain.intersectsPlayerBox(to.getX(), to.getY(), to.getZ()))) {
                cancelPending(pending, "已离开传送门区域，传送已取消。");
            }
            return;
        }

        if (player.isInsideVehicle()) {
            return;
        }

        BlockKey signKey = hit.side().sign();
        if (!portalSettings.permissions().canWalkUse(player)) {
            alertOncePerEntry(player, signKey, Component.text("你没有权限使用传送门步行传送。", NamedTextColor.RED));
            return;
        }

        PortalRegistry.PortalPair pair = portals.activePairForSign(signKey);
        PortalRegistry.PortalSide partnerSide = pair == null ? null : pair.partnerSideOf(signKey);
        if (pair == null || partnerSide == null) {
            alertOncePerEntry(player, signKey, Component.text(
                "传送门「" + hit.side().id() + "」尚未配对，暂时无法传送。", NamedTextColor.YELLOW));
            return;
        }

        World destWorld = Bukkit.getWorld(partnerSide.world());
        if (destWorld == null) {
            alertOncePerEntry(player, signKey, Component.text(
                "传送门「" + hit.side().id() + "」目标世界未加载，暂时无法传送。", NamedTextColor.RED));
            return;
        }

        CooldownResult cd = evaluateCooldown(
            lastTeleportMs.get(playerId), System.currentTimeMillis(), portalSettings.walkCooldownMs());
        if (!cd.allowed()) {
            alertOncePerEntry(player, signKey, Component.text("步行传送冷却中，请等待 "
                + formatCooldownSeconds(cd.remainingMs()) + " 秒后再试。", NamedTextColor.YELLOW));
            return;
        }

        double walkFare = portalSettings.walkFare();
        if (walkFare > 0.0 && economy != null) {
            EconomyService.ChargeResult preCheck = economy.checkBalance(player, walkFare, "步行传送");
            if (!preCheck.success()) {
                alertOncePerEntry(player, signKey, Component.text(preCheck.failureMessage(), NamedTextColor.RED));
                return;
            }
        }

        lastInsideAlertedSign.remove(playerId);
        startHold(player, hit.side(), partnerSide, destWorld, TriggerSource.WALK_IN);
    }

    // --- Lava/fire & water breath protection + real damage cancellation ----------------------

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = false)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) {
            return;
        }
        UUID playerId = player.getUniqueId();
        EntityDamageEvent.DamageCause cause = event.getCause();

        if (isLavaOrFireCause(cause)) {
            long graceUntil = lavaGraceUntilMs.getOrDefault(playerId, 0L);
            boolean inLavaGrace = System.currentTimeMillis() < graceUntil;
            ActiveWalkPortal hit = inLavaGrace ? null : findIntersectingWalkPortal(player.getLocation());
            if (inLavaGrace || (hit != null && hit.side().fill() == PortalFill.LAVA)) {
                event.setCancelled(true);
                player.setFireTicks(0);
                return;
            }
        }

        if (cause == EntityDamageEvent.DamageCause.DROWNING) {
            ActiveWalkPortal hit = findIntersectingWalkPortal(player.getLocation());
            if (hit != null && hit.side().fill() == PortalFill.WATER) {
                event.setCancelled(true);
                player.setRemainingAir(player.getMaximumAir());
                return;
            }
        }

        if (event.isCancelled() || event.getFinalDamage() <= 0.0) {
            return;
        }
        PendingWalk pending = pendingByPlayer.get(playerId);
        if (pending != null) {
            cancelPending(pending, "受到伤害，步行传送已取消。");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        lastInsideAlertedSign.remove(playerId);
        lavaGraceUntilMs.remove(playerId);
        PendingWalk pending = pendingByPlayer.get(playerId);
        if (pending != null) {
            cancelPending(pending, null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent event) {
        UUID playerId = event.getEntity().getUniqueId();
        lastInsideAlertedSign.remove(playerId);
        lavaGraceUntilMs.remove(playerId);
        PendingWalk pending = pendingByPlayer.get(playerId);
        if (pending != null) {
            cancelPending(pending, null);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        lastInsideAlertedSign.remove(playerId);
        PendingWalk pending = pendingByPlayer.get(playerId);
        if (pending != null) {
            cancelPending(pending, null);
        }
    }

    // --- Hold & teleport execution -----------------------------------------------------------

    private void startHold(Player player, PortalRegistry.PortalSide sourceSide,
                           PortalRegistry.PortalSide partnerSide, World destWorld, TriggerSource source) {
        BlockKey destAnchor = partnerSide.anchor();
        CompletableFuture<Chunk> chunkFuture = destWorld.getChunkAtAsync(
            destAnchor.x() >> 4, destAnchor.z() >> 4, false).handle((chunk, ex) -> {
                if (ex != null) {
                    plugin.getLogger().log(Level.WARNING,
                        "Failed to async-load walking portal destination chunk for " + destAnchor, ex);
                    return null;
                }
                return chunk;
            });

        Location startLoc = player.getLocation();
        PortalCurtain sourceCurtain = sourceSide.effectiveCurtain();
        PortalFill sourceFill = sourceSide.isWalkPortal() ? sourceSide.fill() : PortalFill.PARTICLE;
        PendingWalk pending = new PendingWalk(
            player.getUniqueId(), source, sourceSide.id(),
            sourceSide.sign(), sourceCurtain, sourceFill,
            partnerSide.sign(), startLoc, chunkFuture);
        pendingByPlayer.put(player.getUniqueId(), pending);

        if (sourceFill == PortalFill.LAVA) {
            player.setFireTicks(0);
        } else if (sourceFill == PortalFill.WATER) {
            player.setRemainingAir(player.getMaximumAir());
        }

        if (startLoc.getWorld() != null) {
            startLoc.getWorld().playSound(startLoc, Sound.BLOCK_PORTAL_TRIGGER, 0.55f, 1.0f);
            spawnWalkRingParticles(startLoc, 0.0);
        }
        String hint = source == TriggerSource.WALK_IN
            ? "正在启动传送门「" + sourceSide.id() + "」，请在门内停留 1 秒..."
            : "正在启动传送门「" + sourceSide.id() + "」，请原地停留 1 秒（移动或受伤将取消）...";
        player.sendMessage(Component.text(hint, NamedTextColor.AQUA));

        pending.task = plugin.getServer().getScheduler().runTaskTimer(plugin, () -> tickPending(pending), 1L, 1L);
    }

    private void tickPending(PendingWalk pending) {
        if (pendingByPlayer.get(pending.playerId) != pending) {
            if (pending.task != null) {
                pending.task.cancel();
            }
            return;
        }
        Player player = Bukkit.getPlayer(pending.playerId);
        if (player == null || !player.isOnline() || player.isDead()) {
            cancelPending(pending, null);
            return;
        }
        if (player.isInsideVehicle()) {
            cancelPending(pending, "已上车，步行传送已取消。");
            return;
        }
        Location cur = player.getLocation();
        if (cur.getWorld() == null || !cur.getWorld().getUID().equals(pending.startWorldId)) {
            cancelPending(pending, "检测到切换世界，步行传送已取消。");
            return;
        }

        if (pending.triggerSource == TriggerSource.SIGN_CLICK) {
            if (hasMovedTooFar(pending.startX, pending.startY, pending.startZ, cur.getX(), cur.getY(), cur.getZ())) {
                cancelPending(pending, "检测到移动，步行传送已取消。");
                return;
            }
        } else {
            if (pending.sourceCurtain == null
                || !pending.sourceCurtain.intersectsPlayerBox(cur.getX(), cur.getY(), cur.getZ())) {
                cancelPending(pending, "已离开传送门区域，传送已取消。");
                return;
            }
            if (pending.sourceFill == PortalFill.LAVA) {
                player.setFireTicks(0);
            } else if (pending.sourceFill == PortalFill.WATER) {
                player.setRemainingAir(player.getMaximumAir());
            }
        }

        if (pending.ticksRemaining % 2L == 0L) {
            long elapsed = Math.max(0L, HOLD_TICKS - pending.ticksRemaining);
            spawnWalkRingParticles(cur, elapsed * 0.45);
        }

        if (pending.ticksRemaining > 0L) {
            pending.ticksRemaining--;
            return;
        }

        if (!pending.chunkFuture.isDone()) {
            pending.extraChunkWaitTicks++;
            if (pending.extraChunkWaitTicks > MAX_CHUNK_WAIT_TICKS) {
                cancelPending(pending, "目标传送门区块加载超时，步行传送已取消。");
            }
            return;
        }

        pendingByPlayer.remove(pending.playerId);
        if (pending.task != null) {
            pending.task.cancel();
            pending.task = null;
        }
        executeWalkTeleport(player, pending);
    }

    private void executeWalkTeleport(Player player, PendingWalk pending) {
        // Re-verify active pairing after the 1-second hold.
        PortalRegistry.PortalPair livePair = portals.activePairForSign(pending.sourceSign);
        PortalRegistry.PortalSide liveTargetSide = livePair == null ? null : livePair.partnerSideOf(pending.sourceSign);
        if (livePair == null || liveTargetSide == null || !liveTargetSide.sign().equals(pending.destinationSign)) {
            player.sendMessage(Component.text("传送门「" + pending.portalId + "」配对已失效，步行传送已取消。",
                NamedTextColor.RED));
            return;
        }

        Chunk chunk = pending.chunkFuture.getNow(null);
        BlockKey destAnchor = liveTargetSide.anchor();
        World destWorld = Bukkit.getWorld(liveTargetSide.world());
        if (chunk == null || destWorld == null) {
            player.sendMessage(Component.text("目标传送门区块无法加载，步行传送已取消。", NamedTextColor.RED));
            return;
        }

        int cx = destAnchor.x() >> 4;
        int cz = destAnchor.z() >> 4;
        boolean addedTicket = destWorld.addPluginChunkTicket(cx, cz, plugin);
        try {
            Location landing;
            if (liveTargetSide.isWalkPortal()) {
                landing = findWalkPortalLandingLocation(destWorld, liveTargetSide);
            } else {
                Block destRail = destWorld.getBlockAt(destAnchor.x(), destAnchor.y(), destAnchor.z());
                landing = findWalkLandingLocation(destRail, liveTargetSide.exitDir(), trafficSide);
            }
            landing.setYaw(yawForDirection(liveTargetSide.exitDir(), player.getLocation().getYaw()));
            landing.setPitch(0.0f);

            // Re-check & charge walk fare atomically right before teleporting.
            double walkFare = portalSettings.walkFare();
            EconomyService.ChargeResult charge = EconomyService.ChargeResult.free();
            if (walkFare > 0.0 && economy != null) {
                EconomyService.ChargeResult preCheck = economy.checkBalance(player, walkFare, "步行传送");
                if (!preCheck.success()) {
                    player.sendMessage(Component.text(preCheck.failureMessage(), NamedTextColor.RED));
                    return;
                }
                charge = economy.charge(player, false, 1L, walkFare);
                if (!charge.success()) {
                    player.sendMessage(Component.text(charge.failureMessage(), NamedTextColor.RED));
                    return;
                }
            }

            player.setFallDistance(0f);
            player.setVelocity(new Vector(0.0, 0.0, 0.0));
            player.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
            if (pending.sourceFill == PortalFill.LAVA) {
                player.setFireTicks(0);
                lavaGraceUntilMs.put(player.getUniqueId(), System.currentTimeMillis() + LAVA_EXIT_GRACE_MS);
            } else if (pending.sourceFill == PortalFill.WATER) {
                player.setRemainingAir(player.getMaximumAir());
            }

            if (!player.teleport(landing)) {
                if (charge.amount() > 0.0 && economy != null) {
                    economy.refund(player, charge.amount());
                }
                player.sendMessage(Component.text("步行传送被拦截，未能完成传送（已退还费用）。",
                    NamedTextColor.RED));
                return;
            }

            if (pending.sourceFill == PortalFill.LAVA) {
                player.setFireTicks(0);
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (player.isOnline()) {
                        player.setFireTicks(0);
                    }
                });
            }

            lastTeleportMs.put(player.getUniqueId(), System.currentTimeMillis());
            destWorld.playSound(landing, Sound.BLOCK_PORTAL_TRAVEL, 0.45f, 1.0f);
            destWorld.spawnParticle(Particle.PORTAL,
                landing.getX(), landing.getY() + 0.9, landing.getZ(), 24, 0.45, 0.6, 0.45, 0.15);

            String fareNote = charge.amount() > 0.0 ? "（已扣费 " + charge.formattedAmount() + "）" : "";
            boolean sameWorld = destWorld.getUID().equals(pending.startWorldId);
            String arrivalText = sameWorld
                ? "已通过传送门「" + liveTargetSide.id() + "」传送至目标位置" + fareNote + "。"
                : "已通过传送门「" + liveTargetSide.id() + "」抵达"
                    + dimensionName(liveTargetSide.environment()) + fareNote + "。";
            player.sendMessage(Component.text(arrivalText, NamedTextColor.GREEN));
        } finally {
            if (addedTicket) {
                plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                    World w = Bukkit.getWorld(liveTargetSide.world());
                    if (w != null) {
                        w.removePluginChunkTicket(cx, cz, plugin);
                    }
                }, 5L);
            }
        }
    }

    private void cancelPending(PendingWalk pending, String reason) {
        pendingByPlayer.remove(pending.playerId);
        if (pending.task != null) {
            pending.task.cancel();
            pending.task = null;
        }
        if (reason != null) {
            Player player = Bukkit.getPlayer(pending.playerId);
            if (player != null && player.isOnline()) {
                player.sendMessage(Component.text(reason, NamedTextColor.YELLOW));
            }
        }
    }

    private void alertOncePerEntry(Player player, BlockKey signKey, Component message) {
        BlockKey prev = lastInsideAlertedSign.put(player.getUniqueId(), signKey);
        if (!signKey.equals(prev)) {
            player.sendMessage(message);
        }
    }

    private ActiveWalkPortal findIntersectingWalkPortal(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return null;
        }
        List<ActiveWalkPortal> list = walkPortalsByWorld.get(loc.getWorld().getUID());
        if (list == null || list.isEmpty()) {
            return null;
        }
        double px = loc.getX();
        double py = loc.getY();
        double pz = loc.getZ();
        for (ActiveWalkPortal wp : list) {
            if (wp.curtain().intersectsPlayerBox(px, py, pz)) {
                return wp;
            }
        }
        return null;
    }

    private static boolean isLavaOrFireCause(EntityDamageEvent.DamageCause cause) {
        return cause == EntityDamageEvent.DamageCause.LAVA
            || cause == EntityDamageEvent.DamageCause.FIRE
            || cause == EntityDamageEvent.DamageCause.FIRE_TICK;
    }

    /**
     * Finds a safe standing spot 1–2 blocks laterally beside the destination rail (first checking 1 block in front
     * of the portal frame along {@code exitDir}, then beside {@code destRail} itself), falling back to standing
     * directly on {@code destRail} if no safe adjacent spot exists.
     */
    static Location findWalkLandingLocation(Block destRail, Side exitDir, TrafficSide trafficSide) {
        if (exitDir != null) {
            Block front = destRail.getRelative(exitDir.dx, 0, exitDir.dz);
            if (front.getWorld().isChunkLoaded(front.getX() >> 4, front.getZ() >> 4)) {
                Location besideFront = PlatformDismount.findSafeLocation(front, null, null, exitDir, trafficSide);
                if (besideFront != null) {
                    return besideFront;
                }
            }
        }
        Location besideRail = PlatformDismount.findSafeLocation(destRail, null, null, exitDir, trafficSide);
        if (besideRail != null) {
            return besideRail;
        }
        return new Location(destRail.getWorld(),
            destRail.getX() + 0.5, destRail.getY() + 0.1, destRail.getZ() + 0.5);
    }

    /**
     * Finds a safe standing spot directly in front of a pedestrian ({@link PortalRegistry.PortalType#WALK}) portal
     * frame — strictly outside its {@link PortalCurtain} interior so the player never spawns inside lava/cobweb/water
     * or immediately re-triggers the portal.
     */
    static Location findWalkPortalLandingLocation(World world, PortalRegistry.PortalSide targetSide) {
        PortalCurtain curtain = targetSide.effectiveCurtain();
        Side exitDir = targetSide.exitDir();
        if (exitDir == null) {
            exitDir = (curtain != null && curtain.axis() == PortalCurtain.PlaneAxis.Z) ? Side.EAST : Side.SOUTH;
        }
        int centerX = curtain != null ? (curtain.minX() + curtain.maxX()) / 2 : targetSide.sign().x();
        int baseY = curtain != null ? curtain.minY() : targetSide.sign().y();
        int centerZ = curtain != null ? (curtain.minZ() + curtain.maxZ()) / 2 : targetSide.sign().z();

        Side[] tryDirs = {exitDir, exitDir.opposite(), exitDir.right(), exitDir.left()};
        int[] yOffsets = {0, -1, 1, -2};

        // 1. Check 1 block then 2 blocks in front (and fallback directions) centered on the frame.
        for (Side dir : tryDirs) {
            for (int dist = 1; dist <= 2; dist++) {
                for (int lateral : new int[] {0, 1, -1}) {
                    Side latSide = dir.right();
                    int x = centerX + dir.dx * dist + latSide.dx * lateral;
                    int z = centerZ + dir.dz * dist + latSide.dz * lateral;
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    for (int dy : yOffsets) {
                        int y = baseY + dy;
                        if (curtain != null && curtain.containsBlock(x, y, z)) {
                            continue;
                        }
                        if (isSafeStandingSpot(world, x, y, z)) {
                            return new Location(world, x + 0.5, y, z + 0.5);
                        }
                    }
                }
            }
        }

        // 2. Fallback: 1 block in front of frame center (outside curtain) even if air below.
        int fx = centerX + exitDir.dx;
        int fz = centerZ + exitDir.dz;
        return new Location(world, fx + 0.5, baseY, fz + 0.5);
    }

    private static boolean isSafeStandingSpot(World world, int x, int y, int z) {
        if (y - 1 < world.getMinHeight() || y + 1 >= world.getMaxHeight()) {
            return false;
        }
        Block floor = world.getBlockAt(x, y - 1, z);
        Block feet = world.getBlockAt(x, y, z);
        Block head = world.getBlockAt(x, y + 1, z);
        return isSolidSafeFloor(floor) && isClearStandSpace(feet) && isClearStandSpace(head);
    }

    private static boolean isSolidSafeFloor(Block block) {
        Material type = block.getType();
        if (block.isLiquid() || block.isPassable() || isHazardousMaterial(type)) {
            return false;
        }
        if (block.getBlockData() instanceof Waterlogged w && w.isWaterlogged()) {
            return false;
        }
        Collection<BoundingBox> boxes = block.getCollisionShape().getBoundingBoxes();
        if (boxes.isEmpty()) {
            return false;
        }
        for (BoundingBox box : boxes) {
            if (box.getMaxY() > 1.001) {
                return false;
            }
        }
        return true;
    }

    private static boolean isClearStandSpace(Block block) {
        Material type = block.getType();
        if (block.isLiquid() || isHazardousMaterial(type)) {
            return false;
        }
        if (block.getBlockData() instanceof Waterlogged w && w.isWaterlogged()) {
            return false;
        }
        return block.isPassable();
    }

    private static boolean isHazardousMaterial(Material type) {
        return switch (type) {
            case LAVA, WATER, FIRE, SOUL_FIRE, CAMPFIRE, SOUL_CAMPFIRE,
                 CACTUS, MAGMA_BLOCK, SWEET_BERRY_BUSH, WITHER_ROSE,
                 POWDER_SNOW, POINTED_DRIPSTONE, COBWEB,
                 NETHER_PORTAL, END_PORTAL, END_GATEWAY -> true;
            default -> false;
        };
    }

    private static void spawnWalkRingParticles(Location playerLoc, double phaseRadians) {
        if (playerLoc == null || playerLoc.getWorld() == null) {
            return;
        }
        World world = playerLoc.getWorld();
        List<PortalCurtain.Point3D> ring = PortalCurtain.generateHoldRingPoints(
            playerLoc.getX(), playerLoc.getY() + 1.0, playerLoc.getZ(), phaseRadians, 0.75, 8);
        for (int i = 0; i < ring.size(); i++) {
            PortalCurtain.Point3D pt = ring.get(i);
            if (i % 2 == 0) {
                world.spawnParticle(Particle.DUST, pt.x(), pt.y(), pt.z(), 1, 0.0, 0.0, 0.0, 0.0, WALK_RING_DUST);
            } else {
                world.spawnParticle(Particle.PORTAL, pt.x(), pt.y(), pt.z(), 1, 0.05, 0.05, 0.05, 0.05);
            }
        }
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

    /** Evaluates whether a player may walk-teleport now given their last teleport timestamp and cooldown duration. */
    public static CooldownResult evaluateCooldown(Long lastTeleportAtMs, long nowMs, long cooldownMs) {
        if (cooldownMs <= 0L || lastTeleportAtMs == null) {
            return new CooldownResult(true, 0L);
        }
        long elapsed = nowMs - lastTeleportAtMs;
        if (elapsed < 0L || elapsed >= cooldownMs) {
            return new CooldownResult(true, 0L);
        }
        return new CooldownResult(false, cooldownMs - elapsed);
    }

    /** Formats remaining cooldown milliseconds cleanly as seconds (e.g. {@code 4.2}, {@code 5}). */
    public static String formatCooldownSeconds(long remainingMs) {
        if (remainingMs <= 0L) {
            return "0";
        }
        long tenths = Math.max(1L, (remainingMs + 99L) / 100L);
        if (tenths % 10L == 0L) {
            return Long.toString(tenths / 10L);
        }
        return (tenths / 10L) + "." + (tenths % 10L);
    }

    /**
     * Pure walking-teleport fare evaluation:
     * <ul>
     *   <li>Free when {@code configuredFare <= 0}, economy is unavailable, or player has {@code openrail.fare.free}.</li>
     *   <li>Rejects with a Chinese message when {@code playerBalance < configuredFare}.</li>
     *   <li>Approves charging {@code configuredFare} otherwise.</li>
     * </ul>
     */
    public static FareDecision evaluateWalkFare(double configuredFare, boolean economyAvailable,
                                                boolean hasFreePerm, double playerBalance) {
        if (!Double.isFinite(configuredFare) || configuredFare <= 0.0 || !economyAvailable || hasFreePerm) {
            return new FareDecision(true, false, 0.0, null);
        }
        if (!Double.isFinite(playerBalance) || playerBalance + 1e-9 < configuredFare) {
            double safeBal = Double.isFinite(playerBalance) ? Math.max(0.0, playerBalance) : 0.0;
            String msg = "余额不足！步行传送需要 " + EconomyService.formatPlainAmount(configuredFare)
                + "，当前余额 " + EconomyService.formatPlainAmount(safeBal) + "。";
            return new FareDecision(false, false, configuredFare, msg);
        }
        return new FareDecision(true, true, configuredFare, null);
    }

    /** Whether a player has drifted farther than {@value #MOVE_CANCEL_DISTANCE} blocks from their hold origin. */
    public static boolean hasMovedTooFar(double startX, double startY, double startZ,
                                         double curX, double curY, double curZ) {
        double dx = curX - startX;
        double dy = curY - startY;
        double dz = curZ - startZ;
        return (dx * dx + dy * dy + dz * dz) > MOVE_CANCEL_DIST_SQ;
    }

    /** Converts a cardinal exit {@link Side} into a player yaw angle (degrees), or {@code fallbackYaw} if null. */
    public static float yawForDirection(Side exitDir, float fallbackYaw) {
        if (exitDir == null) {
            return fallbackYaw;
        }
        return switch (exitDir) {
            case SOUTH -> 0.0f;
            case WEST -> 90.0f;
            case NORTH -> 180.0f;
            case EAST -> -90.0f;
        };
    }
}
