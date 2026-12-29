package dev.openrail;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.bukkit.Chunk;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.Plugin;

/**
 * Keeps {@link JunctionRegistry}, {@link StationRegistry}, {@link SpeedSignRegistry}, and {@link PortalRegistry}
 * in step with the world across chunk loads, sign edits, breaks, explosions, and pistons.
 */
public final class SignIndexListener implements Listener {

    private static final BlockFace[] CARDINAL_AND_UP = {
        BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST, BlockFace.UP
    };

    private final Plugin plugin;
    private final JunctionRegistry junctions;
    private final StationRegistry stations;
    private final SpeedSignRegistry speedSigns;
    private final PortalRegistry portals;
    private final PortalFillManager portalFillManager;
    private final int maxSearchDepth;
    private final int frameScanRadius;

    public SignIndexListener(Plugin plugin, JunctionRegistry junctions, StationRegistry stations,
                             SpeedSignRegistry speedSigns, int maxSearchDepth) {
        this(plugin, junctions, stations, speedSigns, null, null, maxSearchDepth, PortalCurtain.DEFAULT_FRAME_SCAN_RADIUS);
    }

    public SignIndexListener(Plugin plugin, JunctionRegistry junctions, StationRegistry stations,
                             SpeedSignRegistry speedSigns, PortalRegistry portals, int maxSearchDepth) {
        this(plugin, junctions, stations, speedSigns, portals, null, maxSearchDepth, PortalCurtain.DEFAULT_FRAME_SCAN_RADIUS);
    }

    public SignIndexListener(Plugin plugin, JunctionRegistry junctions, StationRegistry stations,
                             SpeedSignRegistry speedSigns, PortalRegistry portals, int maxSearchDepth,
                             int frameScanRadius) {
        this(plugin, junctions, stations, speedSigns, portals, null, maxSearchDepth, frameScanRadius);
    }

    public SignIndexListener(Plugin plugin, JunctionRegistry junctions, StationRegistry stations,
                             SpeedSignRegistry speedSigns, PortalRegistry portals, PortalFillManager portalFillManager,
                             int maxSearchDepth, int frameScanRadius) {
        this.plugin = plugin;
        this.junctions = junctions;
        this.stations = stations;
        this.speedSigns = speedSigns;
        this.portals = portals;
        this.portalFillManager = portalFillManager;
        this.maxSearchDepth = Math.max(1, maxSearchDepth);
        this.frameScanRadius = Math.max(1, frameScanRadius);
    }

    /** A junction rail is a plain rail (powered/detector/activator rails can't curve). */
    static boolean isJunctionRail(Block rail) {
        return OxidationState.blockId(rail.getType()).equals("rail"); // by vanilla ID, like copper
    }

    /**
     * Searches downwards {@code 1..maxDepth} blocks beneath {@code signBlock} for a rail, stopping early at any
     * occluding block or incompatible rail so a sign never binds through a solid floor.
     */
    static Block findRailBelow(Block signBlock, int maxDepth, boolean plainRailOnly) {
        int depth = Math.max(1, maxDepth);
        for (int dy = 1; dy <= depth; dy++) {
            Block candidate = signBlock.getRelative(0, -dy, 0);
            if (Tag.RAILS.isTagged(candidate.getType())) {
                return (!plainRailOnly || isJunctionRail(candidate)) ? candidate : null;
            }
            if (candidate.getType().isOccluding()) {
                return null;
            }
        }
        return null;
    }

    /** Re-reads a sign block and records (or forgets) it. */
    public void refresh(Block block) {
        BlockKey signKey = BlockKey.of(block);

        // Station sign: search 1..maxSearchDepth blocks down for any rail
        Block stationRail = findRailBelow(block, maxSearchDepth, false);
        Optional<StationSign> station = stationRail == null ? Optional.empty() : StationSign.read(block);
        BlockKey stationRailKey = station.isPresent() ? BlockKey.of(stationRail) : null;
        stations.removeBySign(signKey, stationRailKey);
        if (station.isPresent()) {
            stations.put(stationRailKey, signKey, station.get());
        }

        // Junction sign: search 1..maxSearchDepth blocks down for a plain rail
        Block junctionRail = findRailBelow(block, maxSearchDepth, true);
        Optional<JunctionSign> junction = junctionRail == null ? Optional.empty() : JunctionSign.read(block);
        BlockKey junctionRailKey = junction.isPresent() ? BlockKey.of(junctionRail) : null;
        for (int dy = 1; dy <= maxSearchDepth; dy++) {
            BlockKey belowKey = BlockKey.of(block.getRelative(0, -dy, 0));
            if (belowKey.equals(junctionRailKey)) {
                continue;
            }
            JunctionRegistry.Junction existing = junctions.at(belowKey);
            if (existing != null && existing.sign().equals(signKey)) {
                junctions.remove(belowKey);
            }
        }
        if (junction.isPresent()) {
            junctions.put(junctionRailKey, new JunctionRegistry.Junction(signKey, junction.get().label()));
        }

        // Speed sign: search 1..maxSearchDepth blocks down for any rail
        Block speedRail = findRailBelow(block, maxSearchDepth, false);
        Optional<SpeedSign> speed = speedRail == null ? Optional.empty() : SpeedSign.read(block);
        BlockKey speedRailKey = speed.isPresent() ? BlockKey.of(speedRail) : null;
        for (int dy = 1; dy <= maxSearchDepth; dy++) {
            BlockKey belowKey = BlockKey.of(block.getRelative(0, -dy, 0));
            if (belowKey.equals(speedRailKey)) {
                continue;
            }
            SpeedSignRegistry.Entry existing = speedSigns.at(belowKey);
            if (existing != null && existing.sign().equals(signKey)) {
                speedSigns.remove(belowKey);
            }
        }
        if (speed.isPresent()) {
            speedSigns.put(speedRailKey, new SpeedSignRegistry.Entry(signKey, speed.get().speedBps()));
        }

        // Portal sign: auto-detect RAIL (tracks nearby) vs WALK (no tracks), any dimension
        if (portals != null) {
            World.Environment env = block.getWorld().getEnvironment();
            PortalRegistry.PortalSide previousSide = portals.sideForSign(signKey);
            Optional<PortalSign> portal = PortalRegistry.isSupportedEnvironment(env)
                ? PortalSign.read(block)
                : Optional.empty();
            if (portal.isEmpty()) {
                if (portalFillManager != null && previousSide != null) {
                    portalFillManager.clearSide(previousSide);
                }
                portals.removeBySignKeeping(signKey, Set.of());
            } else {
                PortalValidation.Result val = PortalValidation.validateInWorld(
                    block, portal.get(), env, portals, maxSearchDepth, frameScanRadius);
                if (!val.valid()) {
                    if (portalFillManager != null && previousSide != null) {
                        portalFillManager.clearSide(previousSide);
                    }
                    portals.removeBySignKeeping(signKey, Set.of());
                } else if (val.isWalkPortal()) {
                    List<BlockKey> filled = portalFillManager != null
                        ? portalFillManager.syncFillForSign(block, previousSide, val.curtain(), val.fillMaterial())
                        : List.of();
                    portals.putWalk(signKey, portal.get(), env, val.exitDir(),
                        val.curtain(), val.fillMaterial(), filled, System.currentTimeMillis());
                } else {
                    if (portalFillManager != null && previousSide != null && previousSide.isWalkPortal()) {
                        portalFillManager.clearSide(previousSide);
                    }
                    portals.putGroup(signKey, portal.get(), env, val.exitDir(),
                        val.rails(), val.curtain(), System.currentTimeMillis());
                }
            }
        }
    }

    public void scanLoadedChunks() {
        for (World world : plugin.getServer().getWorlds()) {
            for (Chunk chunk : world.getLoadedChunks()) {
                scan(chunk);
            }
        }
    }

    private void scan(Chunk chunk) {
        Map<BlockKey, JunctionRegistry.Junction> foundJunctions = new HashMap<>();
        Map<BlockKey, Station> foundStations = new HashMap<>();
        Map<BlockKey, SpeedSignRegistry.Entry> foundSpeeds = new HashMap<>();
        Map<BlockKey, PortalRegistry.PortalEndpoint> foundPortals = new HashMap<>();
        World.Environment env = chunk.getWorld().getEnvironment();
        long now = System.currentTimeMillis();

        for (BlockState state : chunk.getTileEntities()) {
            if (!(state instanceof Sign)) {
                continue;
            }
            Block block = state.getBlock();
            Optional<StationSign> station = StationSign.read(block);
            if (station.isPresent()) {
                Block rail = findRailBelow(block, maxSearchDepth, false);
                if (rail != null) {
                    BlockKey railKey = BlockKey.of(rail);
                    Station entry = new Station(railKey, BlockKey.of(block), station.get().name(), station.get().description());
                    foundStations.merge(railKey, entry, (a, b) -> a.sign().y() <= b.sign().y() ? a : b);
                }
                continue;
            }
            Optional<JunctionSign> junction = JunctionSign.read(block);
            if (junction.isPresent()) {
                Block rail = findRailBelow(block, maxSearchDepth, true);
                if (rail != null) {
                    foundJunctions.put(BlockKey.of(rail), new JunctionRegistry.Junction(BlockKey.of(block), junction.get().label()));
                }
                continue;
            }
            Optional<SpeedSign> speed = SpeedSign.read(block);
            if (speed.isPresent()) {
                Block rail = findRailBelow(block, maxSearchDepth, false);
                if (rail != null) {
                    foundSpeeds.put(BlockKey.of(rail), new SpeedSignRegistry.Entry(BlockKey.of(block), speed.get().speedBps()));
                }
                continue;
            }
            if (portals != null && PortalRegistry.isSupportedEnvironment(env)) {
                Optional<PortalSign> portal = PortalSign.read(block);
                if (portal.isPresent()) {
                    BlockKey signKey = BlockKey.of(block);
                    List<PortalRegistry.PortalEndpoint> existing = portals.endpointsForSign(signKey);
                    boolean preservedExisting = false;
                    if (!existing.isEmpty()
                        && existing.getFirst().normalizedId().equals(portal.get().normalizedId())
                        && existing.getFirst().environment() == env) {
                        PortalRegistry.PortalEndpoint firstExisting = existing.getFirst();
                        if (firstExisting.isWalkPortal()) {
                            PortalFill expectedFill = portal.get().effectiveWalkFill();
                            if (firstExisting.fill() == expectedFill) {
                                foundPortals.put(firstExisting.rail(), firstExisting);
                                preservedExisting = true;
                            }
                        } else if (!PortalValidation.isNeighborhoodLoaded(block, maxSearchDepth)) {
                            World world = chunk.getWorld();
                            List<PortalRegistry.PortalEndpoint> validExisting = new java.util.ArrayList<>(existing.size());
                            for (PortalRegistry.PortalEndpoint ep : existing) {
                                BlockKey rk = ep.rail();
                                if (!world.isChunkLoaded(rk.x() >> 4, rk.z() >> 4)
                                    || Tag.RAILS.isTagged(world.getBlockAt(rk.x(), rk.y(), rk.z()).getType())) {
                                    validExisting.add(ep);
                                }
                            }
                            if (!validExisting.isEmpty()) {
                                for (PortalRegistry.PortalEndpoint ep : validExisting) {
                                    PortalRegistry.PortalEndpoint toKeep = validExisting.size() == 1
                                        ? ep.asSingleTrack()
                                        : ep;
                                    foundPortals.merge(toKeep.rail(), toKeep,
                                        (a, b) -> a.sign().y() <= b.sign().y() ? a : b);
                                }
                                preservedExisting = true;
                            }
                        }
                    }
                    if (!preservedExisting && PortalValidation.isNeighborhoodLoaded(block, maxSearchDepth)) {
                        PortalValidation.Result val = PortalValidation.validateInWorld(
                            block, portal.get(), env, portals, maxSearchDepth, frameScanRadius);
                        if (!val.valid() && !existing.isEmpty()
                            && existing.getFirst().normalizedId().equals(portal.get().normalizedId())
                            && existing.getFirst().environment() == env) {
                            // Keep the previous registration rather than dropping the portal
                            // because a re-scan could not re-validate it right now.
                            for (PortalRegistry.PortalEndpoint ep : existing) {
                                foundPortals.merge(ep.rail(), ep,
                                    (a, b) -> a.sign().y() <= b.sign().y() ? a : b);
                            }
                        } else if (val.valid()) {
                            if (val.isWalkPortal()) {
                                PortalRegistry.PortalSide prevSide = portals.sideForSign(signKey);
                                List<BlockKey> filled = portalFillManager != null
                                    ? portalFillManager.syncFillForSign(block, prevSide, val.curtain(), val.fillMaterial())
                                    : List.of();
                                PortalRegistry.PortalEndpoint ep = new PortalRegistry.PortalEndpoint(
                                    signKey, signKey, portal.get().id(), portal.get().normalizedId(),
                                    env, now, val.exitDir(), PortalRegistry.Lane.SINGLE, null, null,
                                    val.curtain(), PortalRegistry.PortalType.WALK, val.fillMaterial(), filled);
                                foundPortals.put(signKey, ep);
                            } else {
                                List<BlockKey> rails = val.rails();
                                // Left-to-right facing exitDir for legacy lane labels.
                                List<BlockKey> ordered = new java.util.ArrayList<>(rails);
                                if (val.exitDir() != null) {
                                    Side right = val.exitDir().right();
                                    ordered.sort(java.util.Comparator
                                        .comparingInt((BlockKey k) -> k.x() * right.dx + k.z() * right.dz)
                                        .thenComparingInt(BlockKey::x)
                                        .thenComparingInt(BlockKey::z));
                                }
                                for (int i = 0; i < ordered.size(); i++) {
                                    BlockKey railKey = ordered.get(i);
                                    PortalRegistry.Lane lane = val.exitDir() == null
                                        ? PortalRegistry.Lane.SINGLE
                                        : PortalRegistry.laneForIndex(i, ordered.size());
                                    BlockKey twin = ordered.size() == 2 ? ordered.get(1 - i)
                                        : (ordered.size() > 2 && !railKey.equals(val.primaryRail())
                                            ? val.primaryRail() : null);
                                    PortalRegistry.PortalEndpoint ep = new PortalRegistry.PortalEndpoint(
                                        railKey, signKey, portal.get().id(), portal.get().normalizedId(),
                                        env, now, val.exitDir(), lane, twin, null, val.curtain());
                                    foundPortals.merge(railKey, ep,
                                        (a, b) -> a.sign().y() <= b.sign().y() ? a : b);
                                }
                            }
                        }
                    }
                }
            }
        }
        BlockKey.ChunkKey key = new BlockKey.ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        junctions.syncChunk(key, foundJunctions);
        stations.syncChunk(key, foundStations);
        speedSigns.syncChunk(key, foundSpeeds);
        if (portals != null) {
            portals.syncChunk(key, foundPortals);
        }
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent event) {
        if (!event.isNewChunk()) {
            scan(event.getChunk());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onSignChange(SignChangeEvent event) {
        // The edit is applied after the event; read the finished sign (both sides) a tick later.
        Block block = event.getBlock();
        plugin.getServer().getScheduler().runTask(plugin, () -> refresh(block));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) {
        forget(event.getBlock());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) {
        // A rail put back under a [station], [junction], [speed], or [portal] sign (up to maxSearchDepth blocks below),
        // or a solid block placed between them, updates the sign's binding.
        Block placed = event.getBlock();
        for (int dy = 1; dy <= maxSearchDepth; dy++) {
            Block above = placed.getRelative(0, dy, 0);
            if (Tag.ALL_SIGNS.isTagged(above.getType())) {
                refresh(above);
            }
        }
        // Placing a rail near an existing [portal] sign (including side-mounted or lintel-mounted signs)
        // may form or repair a trigger rail or parallel dual-track twin.
        if (portals != null && Tag.RAILS.isTagged(placed.getType())) {
            World world = placed.getWorld();
            int px = placed.getX();
            int py = placed.getY();
            int pz = placed.getZ();
            int maxWorldY = world.getMaxHeight();
            int verticalUp = maxSearchDepth + 1;
            for (int dx = -maxSearchDepth; dx <= maxSearchDepth; dx++) {
                int nx = px + dx;
                for (int dz = -maxSearchDepth; dz <= maxSearchDepth; dz++) {
                    int nz = pz + dz;
                    if (!world.isChunkLoaded(nx >> 4, nz >> 4)) {
                        continue;
                    }
                    for (int dy = 0; dy <= verticalUp; dy++) {
                        if (dx == 0 && dz == 0 && dy >= 1 && dy <= maxSearchDepth) {
                            continue; // already refreshed above
                        }
                        int ny = py + dy;
                        if (ny >= maxWorldY) {
                            continue;
                        }
                        Block nearby = world.getBlockAt(nx, ny, nz);
                        if (Tag.ALL_SIGNS.isTagged(nearby.getType()) && PortalSign.read(nearby).isPresent()) {
                            PortalRegistry.PortalSide existingSide = portals.sideForSign(BlockKey.of(nearby));
                            if (existingSide == null || existingSide.isRailPortal()) {
                                refresh(nearby);
                            }
                        }
                    }
                }
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        event.blockList().forEach(this::forget);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        event.blockList().forEach(this::forget);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonExtend(BlockPistonExtendEvent event) {
        for (Block b : event.getBlocks()) {
            forget(b);
            forget(b.getRelative(event.getDirection()));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPistonRetract(BlockPistonRetractEvent event) {
        for (Block b : event.getBlocks()) {
            forget(b);
            forget(b.getRelative(event.getDirection()));
        }
    }

    /** A broken/moved block may be a sign, a bound rail, a wall supporting an attached sign, or an obstruction. */
    private void forget(Block block) {
        forgetKey(block);

        // If any adjacent wall/standing/hanging sign was attached to this block, verify it on the next tick.
        for (BlockFace face : CARDINAL_AND_UP) {
            Block adj = block.getRelative(face);
            if (Tag.ALL_SIGNS.isTagged(adj.getType())) {
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (Tag.ALL_SIGNS.isTagged(adj.getType())) {
                        refresh(adj);
                    } else {
                        forgetKey(adj);
                    }
                });
            }
        }

        // If an occluding block or rail between a hanging sign and a lower rail was broken, refresh signs above next tick.
        if (block.getType().isOccluding() || Tag.RAILS.isTagged(block.getType())) {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                for (int dy = 1; dy <= maxSearchDepth; dy++) {
                    Block above = block.getRelative(0, dy, 0);
                    if (Tag.ALL_SIGNS.isTagged(above.getType())) {
                        refresh(above);
                    }
                }
            });
        }
    }

    private void forgetKey(Block block) {
        BlockKey blockKey = BlockKey.of(block);
        stations.remove(blockKey);
        stations.removeBySign(blockKey, null);
        junctions.remove(blockKey);
        speedSigns.remove(blockKey);
        if (portals != null) {
            PortalRegistry.PortalSide brokenSignSide = portals.sideForSign(blockKey);
            if (portalFillManager != null && brokenSignSide != null && brokenSignSide.isWalkPortal()) {
                portalFillManager.clearSide(brokenSignSide);
            }
            portals.remove(blockKey);
            portals.removeBySign(blockKey, null);
        }
        for (int dy = 1; dy <= maxSearchDepth; dy++) {
            BlockKey below = BlockKey.of(block.getRelative(0, -dy, 0));
            JunctionRegistry.Junction j = junctions.at(below);
            if (j != null && j.sign().equals(blockKey)) {
                junctions.remove(below);
            }
            SpeedSignRegistry.Entry s = speedSigns.at(below);
            if (s != null && s.sign().equals(blockKey)) {
                speedSigns.remove(below);
            }
            if (portals != null) {
                PortalRegistry.PortalEndpoint ep = portals.at(below);
                if (ep != null && ep.sign().equals(blockKey)) {
                    portals.remove(below);
                }
            }
        }
    }
}
