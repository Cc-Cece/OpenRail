package dev.openrail;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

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
    private final int maxSearchDepth;

    public SignIndexListener(Plugin plugin, JunctionRegistry junctions, StationRegistry stations,
                             SpeedSignRegistry speedSigns, int maxSearchDepth) {
        this(plugin, junctions, stations, speedSigns, null, maxSearchDepth);
    }

    public SignIndexListener(Plugin plugin, JunctionRegistry junctions, StationRegistry stations,
                             SpeedSignRegistry speedSigns, PortalRegistry portals, int maxSearchDepth) {
        this.plugin = plugin;
        this.junctions = junctions;
        this.stations = stations;
        this.speedSigns = speedSigns;
        this.portals = portals;
        this.maxSearchDepth = Math.max(1, maxSearchDepth);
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

        // Portal sign: search 1..maxSearchDepth blocks down for any rail (Overworld/Nether only)
        if (portals != null) {
            World.Environment env = block.getWorld().getEnvironment();
            Block portalRail = PortalRegistry.isSupportedEnvironment(env)
                ? findRailBelow(block, maxSearchDepth, false)
                : null;
            Optional<PortalSign> portal = portalRail == null ? Optional.empty() : PortalSign.read(block);
            BlockKey portalRailKey = portal.isPresent() ? BlockKey.of(portalRail) : null;
            portals.removeBySign(signKey, portalRailKey);
            if (portal.isPresent()) {
                portals.put(portalRailKey, signKey, portal.get(), env, System.currentTimeMillis());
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
                    Block rail = findRailBelow(block, maxSearchDepth, false);
                    if (rail != null) {
                        BlockKey railKey = BlockKey.of(rail);
                        PortalRegistry.PortalEndpoint ep = new PortalRegistry.PortalEndpoint(
                            railKey, BlockKey.of(block), portal.get().id(), portal.get().normalizedId(), env, now);
                        foundPortals.merge(railKey, ep, (a, b) -> a.sign().y() <= b.sign().y() ? a : b);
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
