package dev.openrail;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.EndGateway;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPortalEnterEvent;
import org.bukkit.event.entity.EntityPortalEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerTeleportEvent;

/**
 * Manages interior block filling, cleanup on sign removal, and fluid/fire/vanilla-portal protection for
 * pedestrian ({@link PortalRegistry.PortalType#WALK}) portals:
 * <ul>
 *   <li>Fills only air blocks inside the scanned (or default) frame bounding box with the configured
 *       {@link PortalFill} material ({@code WATER}, {@code LAVA}, {@code COBWEB}, or {@code END_GATEWAY}).</li>
 *   <li>Tracks exact plugin-placed {@link BlockKey}s so breaking the {@code [portal]} sign restores ONLY
 *       plugin-filled blocks back to air without touching surrounding player builds.</li>
 *   <li>Suspends vertical {@code WATER} and {@code LAVA} curtains cleanly by cancelling fluid flow and
 *       liquid physics updates, prevents {@code LAVA} curtains from igniting nearby blocks, blocks bucket
 *       scooping / direct mining / pistons / explosions, and suppresses vanilla {@code END_GATEWAY} teleportation.</li>
 * </ul>
 */
final class PortalFillManager implements Listener {

    /** Age set on filled {@link EndGateway} tile entities (>= 200 suppresses the vertical beacon beam). */
    private static final long END_GATEWAY_QUIET_AGE = 240L;
    private static final int PORTAL_COOLDOWN_TICKS = 100;

    private final PortalRegistry portals;
    private volatile Map<BlockKey, PortalFill> trackedBlocks = Map.of();

    PortalFillManager(PortalRegistry portals) {
        this.portals = portals;
        if (this.portals != null) {
            this.portals.addListener(this::refreshTrackedBlocks);
            refreshTrackedBlocks();
        }
    }

    void refreshTrackedBlocks() {
        if (portals == null) {
            trackedBlocks = Map.of();
            return;
        }
        Map<BlockKey, PortalFill> next = new HashMap<>();
        for (PortalRegistry.PortalSide side : portals.allSides()) {
            if (!side.isWalkPortal() || !side.fill().fillsBlocks()) {
                continue;
            }
            PortalFill fill = side.fill();
            for (BlockKey bk : side.filledBlocks()) {
                next.put(bk, fill);
            }
        }
        trackedBlocks = Map.copyOf(next);
    }

    void shutdown() {
        trackedBlocks = Map.of();
    }

    /** Returns the tracked {@link PortalFill} at {@code key}, or {@code null} if not filled by this plugin. */
    PortalFill trackedFillAt(BlockKey key) {
        return key == null ? null : trackedBlocks.get(key);
    }

    /**
     * Synchronizes the filled interior blocks for a pedestrian {@code [portal]} sign: clears any stale blocks
     * previously filled by {@code previousSide}, fills eligible air blocks inside {@code newCurtain}, and returns
     * the exact list of plugin-filled {@link BlockKey}s.
     */
    List<BlockKey> syncFillForSign(Block signBlock, PortalRegistry.PortalSide previousSide,
                                   PortalCurtain newCurtain, PortalFill newFill) {
        if (signBlock == null) {
            return List.of();
        }
        World world = signBlock.getWorld();
        BlockKey signKey = BlockKey.of(signBlock);
        PortalFill effectiveFill = newFill == null ? PortalFill.PARTICLE : newFill;
        List<BlockKey> desired = (effectiveFill.fillsBlocks() && newCurtain != null)
            ? PortalCurtain.computeFillBlocks(world.getUID(), newCurtain, signKey)
            : List.of();
        Set<BlockKey> desiredSet = new HashSet<>(desired);

        PortalFill oldFill = (previousSide != null && previousSide.isWalkPortal()) ? previousSide.fill() : null;
        Set<BlockKey> previouslyFilled = new HashSet<>();
        if (previousSide != null && previousSide.isWalkPortal() && !previousSide.filledBlocks().isEmpty()) {
            previouslyFilled.addAll(previousSide.filledBlocks());
            boolean materialChanged = oldFill != effectiveFill;
            for (BlockKey oldKey : previousSide.filledBlocks()) {
                if (materialChanged || !desiredSet.contains(oldKey)) {
                    clearSingleBlock(oldKey, oldFill);
                }
            }
        }

        if (!effectiveFill.fillsBlocks() || desired.isEmpty()) {
            return List.of();
        }

        Material targetMat = effectiveFill.blockMaterial();
        List<BlockKey> filled = new ArrayList<>(desired.size());
        for (BlockKey key : desired) {
            if (!world.isChunkLoaded(key.x() >> 4, key.z() >> 4)) {
                if (oldFill == effectiveFill && previouslyFilled.contains(key)) {
                    filled.add(key);
                }
                continue;
            }
            Block block = world.getBlockAt(key.x(), key.y(), key.z());
            Material current = block.getType();
            if (oldFill == effectiveFill && previouslyFilled.contains(key) && current == targetMat) {
                filled.add(key);
                continue;
            }
            if (!isReplaceableAir(current)) {
                continue;
            }
            placeFillBlock(block, effectiveFill);
            filled.add(key);
        }
        return List.copyOf(filled);
    }

    /** Restores ONLY the plugin-filled blocks of {@code side} back to {@link Material#AIR}. */
    void clearSide(PortalRegistry.PortalSide side) {
        if (side == null || !side.isWalkPortal() || side.filledBlocks().isEmpty()) {
            return;
        }
        clearFilledBlocks(side.fill(), side.filledBlocks());
    }

    /** Restores ONLY the blocks in {@code filledBlocks} whose current type still matches {@code fill}. */
    void clearFilledBlocks(PortalFill fill, List<BlockKey> filledBlocks) {
        if (fill == null || !fill.fillsBlocks() || filledBlocks == null || filledBlocks.isEmpty()) {
            return;
        }
        for (BlockKey key : filledBlocks) {
            clearSingleBlock(key, fill);
        }
    }

    private static void clearSingleBlock(BlockKey key, PortalFill expectedFill) {
        if (key == null || expectedFill == null || !expectedFill.fillsBlocks()) {
            return;
        }
        World world = Bukkit.getWorld(key.world());
        if (world == null || !world.isChunkLoaded(key.x() >> 4, key.z() >> 4)) {
            return;
        }
        Block block = world.getBlockAt(key.x(), key.y(), key.z());
        if (block.getType() == expectedFill.blockMaterial()) {
            block.setType(Material.AIR, false);
        }
    }

    private static void placeFillBlock(Block block, PortalFill fill) {
        Material target = fill.blockMaterial();
        if (target == null) {
            return;
        }
        block.setType(target, false);
        if (target == Material.END_GATEWAY) {
            BlockState state = block.getState();
            if (state instanceof EndGateway gateway) {
                gateway.setAge(END_GATEWAY_QUIET_AGE);
                gateway.setExitLocation(null);
                gateway.setExactTeleport(false);
                gateway.update(true, false);
            }
        }
    }

    static boolean isReplaceableAir(Material type) {
        return type == Material.AIR || type == Material.CAVE_AIR || type == Material.VOID_AIR;
    }

    // --- Fluid, fire, block & vanilla End-Gateway protections --------------------------------

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onFluidFlow(BlockFromToEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        BlockKey fromKey = BlockKey.of(event.getBlock());
        if (trackedBlocks.containsKey(fromKey)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockPhysics(BlockPhysicsEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        PortalFill fill = trackedBlocks.get(BlockKey.of(event.getBlock()));
        if (fill == PortalFill.WATER || fill == PortalFill.LAVA) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockIgnite(BlockIgniteEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        Block igniting = event.getIgnitingBlock();
        if (igniting != null && trackedBlocks.get(BlockKey.of(igniting)) == PortalFill.LAVA) {
            event.setCancelled(true);
            return;
        }
        if (event.getCause() == BlockIgniteEvent.IgniteCause.LAVA
            && isNearTrackedFill(event.getBlock(), PortalFill.LAVA, 3)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockSpread(BlockSpreadEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        Material newType = event.getNewState().getType();
        if ((newType == Material.FIRE || newType == Material.SOUL_FIRE)
            && isNearTrackedFill(event.getSource(), PortalFill.LAVA, 3)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        if (trackedBlocks.containsKey(BlockKey.of(event.getBlock()))
            || trackedBlocks.containsKey(BlockKey.of(event.getBlockClicked()))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        if (trackedBlocks.containsKey(BlockKey.of(event.getBlock()))) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(Component.text(
                "此方块由 [portal] 人用门自动填充，如需清除请直接拆除对应的 [portal] 牌。",
                NamedTextColor.YELLOW));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        for (Block b : event.getBlocks()) {
            if (trackedBlocks.containsKey(BlockKey.of(b))) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        for (Block b : event.getBlocks()) {
            if (trackedBlocks.containsKey(BlockKey.of(b))) {
                event.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (!trackedBlocks.isEmpty()) {
            event.blockList().removeIf(b -> trackedBlocks.containsKey(BlockKey.of(b)));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (!trackedBlocks.isEmpty()) {
            event.blockList().removeIf(b -> trackedBlocks.containsKey(BlockKey.of(b)));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerTeleport(PlayerTeleportEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        PlayerTeleportEvent.TeleportCause cause = event.getCause();
        if (cause != PlayerTeleportEvent.TeleportCause.END_GATEWAY
            && cause != PlayerTeleportEvent.TeleportCause.END_PORTAL) {
            return;
        }
        if (isEntityTouchingTrackedEnd(event.getFrom())) {
            event.setCancelled(true);
            event.getPlayer().setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onPlayerPortal(PlayerPortalEvent event) {
        if (!trackedBlocks.isEmpty() && isEntityTouchingTrackedEnd(event.getFrom())) {
            event.setCancelled(true);
            event.getPlayer().setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onEntityPortal(EntityPortalEvent event) {
        if (!trackedBlocks.isEmpty() && isEntityTouchingTrackedEnd(event.getFrom())) {
            event.setCancelled(true);
            event.getEntity().setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onEntityPortalEnter(EntityPortalEnterEvent event) {
        if (trackedBlocks.isEmpty()) {
            return;
        }
        Location loc = event.getLocation();
        Entity entity = event.getEntity();
        if (isEntityTouchingTrackedEnd(loc) || isEntityTouchingTrackedEnd(entity.getLocation())) {
            event.setCancelled(true);
            entity.setPortalCooldown(PORTAL_COOLDOWN_TICKS);
        }
    }

    private boolean isEntityTouchingTrackedEnd(Location loc) {
        if (loc == null || loc.getWorld() == null) {
            return false;
        }
        UUID worldId = loc.getWorld().getUID();
        int bx = loc.getBlockX();
        int by = loc.getBlockY();
        int bz = loc.getBlockZ();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 2; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (trackedBlocks.get(new BlockKey(worldId, bx + dx, by + dy, bz + dz)) == PortalFill.END) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private boolean isNearTrackedFill(Block block, PortalFill targetFill, int radius) {
        if (block == null || targetFill == null) {
            return false;
        }
        UUID worldId = block.getWorld().getUID();
        int bx = block.getX();
        int by = block.getY();
        int bz = block.getZ();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (trackedBlocks.get(new BlockKey(worldId, bx + dx, by + dy, bz + dz)) == targetFill) {
                        return true;
                    }
                }
            }
        }
        return false;
    }
}
