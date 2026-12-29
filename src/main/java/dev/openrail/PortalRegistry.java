package dev.openrail;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;

import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

/**
 * Every known {@code [portal]} trigger rail, keyed by its rail block ({@code 1..maxDepth} below the sign).
 *
 * <p>Automatic pairing rules:
 * <ul>
 *   <li>Only {@link World.Environment#NORMAL} (Overworld) and {@link World.Environment#NETHER} (Nether)
 *       endpoints with matching case-insensitive pair IDs in distinct worlds form a pair.</li>
 *   <li>Two endpoints in the same world or same dimension never pair with each other.</li>
 *   <li>When more than one endpoint shares the same ID in the same dimension, the earliest-registered endpoint
 *       (ordered deterministically by {@code registeredAtMs ASC, rail.toString() ASC}) wins as the active
 *       endpoint for that dimension.</li>
 * </ul>
 * Persisted to {@code plugins/OpenRail/portals.yml} and kept in sync by {@link SignIndexListener}.
 */
public final class PortalRegistry {

    public record PortalEndpoint(BlockKey rail, BlockKey sign, String id, String normalizedId,
                                 World.Environment environment, long registeredAtMs) {
        public PortalEndpoint {
            normalizedId = PortalSign.normalizeId(id);
        }

        public String node() {
            return TrackNodes.portal(rail);
        }
    }

    public record PortalPair(String normalizedId, PortalEndpoint overworld, PortalEndpoint nether) {
        public String edgeId() {
            return "portal:" + normalizedId + ":" + overworld.rail() + "<->" + nether.rail();
        }

        public PortalEndpoint partnerOf(BlockKey rail) {
            if (overworld.rail().equals(rail)) {
                return nether;
            }
            if (nether.rail().equals(rail)) {
                return overworld;
            }
            return null;
        }
    }

    private static final Comparator<PortalEndpoint> EARLIEST_ORDER = Comparator
        .comparingLong(PortalEndpoint::registeredAtMs)
        .thenComparing(e -> e.rail().toString());

    private final Plugin plugin;
    private final File file;
    private final ChunkedIndex<PortalEndpoint> index = new ChunkedIndex<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    /** normalizedId -> active Overworld/Nether pair */
    private Map<String, PortalPair> activePairs = Map.of();
    /** active endpoint rail -> its active pair */
    private Map<BlockKey, PortalPair> activeByRail = Map.of();
    private boolean dirty;

    public PortalRegistry(Plugin plugin, File dataFolder) {
        this.plugin = plugin;
        this.file = dataFolder == null ? null : new File(dataFolder, "portals.yml");
    }

    public static boolean isSupportedEnvironment(World.Environment env) {
        return env == World.Environment.NORMAL || env == World.Environment.NETHER;
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public PortalEndpoint at(BlockKey rail) {
        return index.get(rail);
    }

    public List<PortalEndpoint> all() {
        return List.copyOf(index.view().values());
    }

    public List<PortalPair> activePairs() {
        return List.copyOf(activePairs.values());
    }

    public PortalPair activePairById(String rawId) {
        return activePairs.get(PortalSign.normalizeId(rawId));
    }

    /** Returns the active pair if {@code rail} is one of its two active endpoints, or {@code null}. */
    public PortalPair activePairForRail(BlockKey rail) {
        return activeByRail.get(rail);
    }

    /**
     * Returns the earliest existing endpoint with the same normalized ID and same dimension, excluding
     * {@code excludeRail} and {@code excludeSign} (used to warn builders about duplicate IDs).
     */
    public PortalEndpoint findDuplicateInDimension(String rawId, World.Environment env,
                                                   BlockKey excludeRail, BlockKey excludeSign) {
        if (!isSupportedEnvironment(env)) {
            return null;
        }
        String norm = PortalSign.normalizeId(rawId);
        if (norm.isEmpty()) {
            return null;
        }
        PortalEndpoint best = null;
        for (PortalEndpoint ep : index.view().values()) {
            if (ep.environment() != env || !ep.normalizedId().equals(norm)) {
                continue;
            }
            if (excludeRail != null && ep.rail().equals(excludeRail)) {
                continue;
            }
            if (excludeSign != null && ep.sign().equals(excludeSign)) {
                continue;
            }
            if (best == null || EARLIEST_ORDER.compare(ep, best) < 0) {
                best = ep;
            }
        }
        return best;
    }

    /** Returns the earliest existing endpoint in the opposite dimension with matching normalized ID, or {@code null}. */
    public PortalEndpoint findOppositePartner(String rawId, World.Environment env, BlockKey selfRail) {
        if (!isSupportedEnvironment(env)) {
            return null;
        }
        World.Environment targetEnv = env == World.Environment.NORMAL
            ? World.Environment.NETHER
            : World.Environment.NORMAL;
        String norm = PortalSign.normalizeId(rawId);
        if (norm.isEmpty()) {
            return null;
        }
        PortalEndpoint best = null;
        for (PortalEndpoint ep : index.view().values()) {
            if (ep.environment() != targetEnv || !ep.normalizedId().equals(norm)) {
                continue;
            }
            if (selfRail != null && ep.rail().world().equals(selfRail.world())) {
                continue;
            }
            if (best == null || EARLIEST_ORDER.compare(ep, best) < 0) {
                best = ep;
            }
        }
        return best;
    }

    public void put(BlockKey rail, BlockKey sign, PortalSign portalSign,
                    World.Environment env, long nowMs) {
        if (rail == null || sign == null || portalSign == null || !isSupportedEnvironment(env)) {
            return;
        }
        PortalEndpoint existing = index.get(rail);
        long timestamp = (existing != null
            && existing.sign().equals(sign)
            && existing.normalizedId().equals(portalSign.normalizedId())
            && existing.environment() == env)
            ? existing.registeredAtMs()
            : nowMs;
        put(new PortalEndpoint(rail, sign, portalSign.id(), portalSign.normalizedId(), env, timestamp));
    }

    void put(PortalEndpoint endpoint) {
        if (endpoint == null || !isSupportedEnvironment(endpoint.environment())) {
            return;
        }
        PortalEndpoint old = index.put(endpoint.rail(), endpoint);
        if (endpoint.equals(old)) {
            return;
        }
        changed();
    }

    public void remove(BlockKey rail) {
        if (rail != null && index.remove(rail) != null) {
            changed();
        }
    }

    /** Removes any portal endpoint bound to {@code signKey}, except at {@code keepRail} (if non-null). */
    public void removeBySign(BlockKey signKey, BlockKey keepRail) {
        if (signKey == null) {
            return;
        }
        for (BlockKey railKey : index.inChunk(signKey.chunk())) {
            if (railKey.equals(keepRail)) {
                continue;
            }
            PortalEndpoint existing = index.get(railKey);
            if (existing != null && existing.sign().equals(signKey)) {
                remove(railKey);
            }
        }
    }

    /** Replaces everything known for a chunk with what a scan of it found (rail -> endpoint). */
    public void syncChunk(BlockKey.ChunkKey chunk, Map<BlockKey, PortalEndpoint> found) {
        boolean modified = false;
        for (BlockKey key : index.inChunk(chunk)) {
            if (!found.containsKey(key)) {
                if (index.remove(key) != null) {
                    modified = true;
                }
            }
        }
        for (PortalEndpoint ep : found.values()) {
            if (!isSupportedEnvironment(ep.environment())) {
                continue;
            }
            PortalEndpoint existing = index.get(ep.rail());
            PortalEndpoint toStore = (existing != null
                && existing.sign().equals(ep.sign())
                && existing.normalizedId().equals(ep.normalizedId())
                && existing.environment() == ep.environment())
                ? new PortalEndpoint(ep.rail(), ep.sign(), ep.id(), ep.normalizedId(),
                    ep.environment(), existing.registeredAtMs())
                : ep;
            PortalEndpoint old = index.put(toStore.rail(), toStore);
            if (!toStore.equals(old)) {
                modified = true;
            }
        }
        if (modified) {
            changed();
        }
    }

    /** Builds cross-dimension {@link TrackEdge}s for all currently active portal pairs. */
    List<TrackEdge> buildPortalEdges(double portalEdgeCostSeconds) {
        if (activePairs.isEmpty()) {
            return List.of();
        }
        List<TrackEdge> edges = new ArrayList<>(activePairs.size());
        for (PortalPair pair : activePairs.values()) {
            String nodeA = pair.overworld().node();
            String nodeB = pair.nether().node();
            if (nodeA.compareTo(nodeB) <= 0) {
                edges.add(TrackEdge.portal(pair.edgeId(), nodeA, nodeB, portalEdgeCostSeconds));
            } else {
                edges.add(TrackEdge.portal(pair.edgeId(), nodeB, nodeA, portalEdgeCostSeconds));
            }
        }
        return List.copyOf(edges);
    }

    private void changed() {
        dirty = true;
        recomputePairs();
        listeners.forEach(Runnable::run);
    }

    /** Recomputes deterministic active pairs using earliest-registered endpoint per (normalizedId, environment). */
    private void recomputePairs() {
        Map<String, PortalEndpoint> bestOverworld = new HashMap<>();
        Map<String, PortalEndpoint> bestNether = new HashMap<>();
        for (PortalEndpoint ep : index.view().values()) {
            if (ep.environment() == World.Environment.NORMAL) {
                PortalEndpoint cur = bestOverworld.get(ep.normalizedId());
                if (cur == null || EARLIEST_ORDER.compare(ep, cur) < 0) {
                    bestOverworld.put(ep.normalizedId(), ep);
                }
            } else if (ep.environment() == World.Environment.NETHER) {
                PortalEndpoint cur = bestNether.get(ep.normalizedId());
                if (cur == null || EARLIEST_ORDER.compare(ep, cur) < 0) {
                    bestNether.put(ep.normalizedId(), ep);
                }
            }
        }
        Map<String, PortalPair> pairs = new LinkedHashMap<>();
        Map<BlockKey, PortalPair> byRail = new HashMap<>();
        for (Map.Entry<String, PortalEndpoint> entry : bestOverworld.entrySet()) {
            String id = entry.getKey();
            PortalEndpoint ow = entry.getValue();
            PortalEndpoint ne = bestNether.get(id);
            if (ne == null || ow.rail().world().equals(ne.rail().world())) {
                continue;
            }
            PortalPair pair = new PortalPair(id, ow, ne);
            pairs.put(id, pair);
            byRail.put(ow.rail(), pair);
            byRail.put(ne.rail(), pair);
        }
        this.activePairs = Map.copyOf(pairs);
        this.activeByRail = Map.copyOf(byRail);
    }

    // --- persistence -------------------------------------------------------------------------

    public void load() {
        if (file == null || !file.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection section = yaml.getConfigurationSection("portals");
        if (section == null) {
            return;
        }
        for (String keyStr : section.getKeys(false)) {
            BlockKey rail = BlockKey.parse(keyStr);
            ConfigurationSection entry = section.getConfigurationSection(keyStr);
            if (rail == null || entry == null) {
                continue;
            }
            BlockKey sign = BlockKey.parse(entry.getString("sign", ""));
            String id = entry.getString("id", "").trim();
            String envRaw = entry.getString("env", "");
            long registeredAt = entry.getLong("registered-at", 0L);
            if (sign == null || id.isEmpty() || envRaw.isEmpty()) {
                continue;
            }
            World.Environment env;
            try {
                env = World.Environment.valueOf(envRaw);
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (!isSupportedEnvironment(env)) {
                continue;
            }
            index.put(rail, new PortalEndpoint(rail, sign, id, PortalSign.normalizeId(id), env, registeredAt));
        }
        recomputePairs();
    }

    public void saveIfDirty() {
        if (!dirty || file == null) {
            return;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        index.view().forEach((rail, ep) -> {
            yaml.set("portals." + rail + ".sign", ep.sign().toString());
            yaml.set("portals." + rail + ".id", ep.id());
            yaml.set("portals." + rail + ".env", ep.environment().name());
            yaml.set("portals." + rail + ".registered-at", ep.registeredAtMs());
        });
        try {
            yaml.save(file);
            dirty = false;
        } catch (IOException ex) {
            if (plugin != null) {
                plugin.getLogger().log(Level.WARNING, "Could not save " + file.getName(), ex);
            }
        }
    }
}
