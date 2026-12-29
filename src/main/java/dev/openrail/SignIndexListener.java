package dev.openrail;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import org.bukkit.Chunk;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.SignChangeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.plugin.Plugin;

/** Keeps {@link JunctionRegistry}, {@link StationRegistry} and {@link SpeedSignRegistry} in step with the world. */
public final class SignIndexListener implements Listener {

    private final Plugin plugin;
    private final JunctionRegistry junctions;
    private final StationRegistry stations;
    private final SpeedSignRegistry speedSigns;
    private final int maxSearchDepth;

    public SignIndexListener(Plugin plugin, JunctionRegistry junctions, StationRegistry stations,
                             SpeedSignRegistry speedSigns, int maxSearchDepth) {
        this.plugin = plugin;
        this.junctions = junctions;
        this.stations = stations;
        this.speedSigns = speedSigns;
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
            }
        }
        BlockKey.ChunkKey key = new BlockKey.ChunkKey(chunk.getWorld().getUID(), chunk.getX(), chunk.getZ());
        junctions.syncChunk(key, foundJunctions);
        stations.syncChunk(key, foundStations);
        speedSigns.syncChunk(key, foundSpeeds);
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
        // A rail put back under a [station], [junction] or [speed] sign (up to maxSearchDepth blocks below),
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

    /** A broken block may be a station/junction/speed sign, a station/junction/speed rail, or an obstruction between them. */
    private void forget(Block block) {
        BlockKey blockKey = BlockKey.of(block);
        stations.remove(blockKey);
        stations.removeBySign(blockKey, null);
        junctions.remove(blockKey);
        speedSigns.remove(blockKey);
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
}
