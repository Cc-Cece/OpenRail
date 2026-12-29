package dev.openrail;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;

import org.bukkit.Location;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

/**
 * Every known [station] platform, keyed by its anchored platform rail block (1..maxDepth blocks below the sign).
 * Multiple [station] signs with the same name are merged as platforms of the same logical station
 * (e.g. double-track platforms). Saved to {@code plugins/OpenRail/stations.yml}.
 */
public final class StationRegistry {

    private final Plugin plugin;
    private final File file;
    private final ChunkedIndex<Station> index = new ChunkedIndex<>();
    /** lower-case name -> all platforms belonging to that station */
    private final Map<String, List<Station>> byName = new HashMap<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    private List<String> sortedNames = List.of();
    private boolean dirty;

    public StationRegistry(Plugin plugin, File dataFolder) {
        this.plugin = plugin;
        this.file = new File(dataFolder, "stations.yml");
    }

    public List<String> names() {
        return sortedNames;
    }

    /** Every registered station platform. */
    public List<Station> all() {
        return List.copyOf(index.view().values());
    }

    /** Platforms belonging to the station with this name (case-insensitive). */
    public List<Station> named(String name) {
        return List.copyOf(byName.getOrDefault(DestinationStore.normalize(name), List.of()));
    }

    /** Snapshot of all platforms grouped by normalized station name. */
    public Map<String, List<Station>> grouped() {
        Map<String, List<Station>> out = new LinkedHashMap<>();
        for (String name : sortedNames) {
            List<Station> list = byName.get(name);
            if (list != null && !list.isEmpty()) {
                out.put(name, List.copyOf(list));
            }
        }
        return out;
    }

    public int platformCount(String name) {
        return byName.getOrDefault(DestinationStore.normalize(name), List.of()).size();
    }

    public Station at(BlockKey rail) {
        return index.get(rail);
    }

    /**
     * Nearest registered station platform in the same world within {@code maxRadius} blocks (3D distance),
     * or null if none exist within range.
     */
    public Station findNearest(Location loc, double maxRadius) {
        if (loc == null || loc.getWorld() == null) {
            return null;
        }
        double bestDistSq = maxRadius * maxRadius;
        Station best = null;
        for (Station s : index.view().values()) {
            BlockKey k = s.rail();
            if (!k.isIn(loc.getWorld())) {
                continue;
            }
            double dx = k.x() + 0.5 - loc.getX();
            double dy = k.y() + 0.5 - loc.getY();
            double dz = k.z() + 0.5 - loc.getZ();
            double distSq = dx * dx + dy * dy + dz * dz;
            if (distSq <= bestDistSq) {
                bestDistSq = distSq;
                best = s;
            }
        }
        return best;
    }

    /**
     * Platforms sharing {@code anchor}'s station name in the same world within {@code maxClusterRadius} blocks
     * horizontally (used to identify sibling double-track platforms belonging to the same physical station).
     */
    public List<Station> clusterPlatforms(Station anchor, double maxClusterRadius) {
        List<Station> same = byName.getOrDefault(anchor.key(), List.of());
        if (same.size() <= 1) {
            return same.isEmpty() ? List.of(anchor) : List.copyOf(same);
        }
        double maxSq = maxClusterRadius * maxClusterRadius;
        List<Station> cluster = new ArrayList<>();
        BlockKey a = anchor.rail();
        for (Station s : same) {
            BlockKey k = s.rail();
            if (!k.world().equals(a.world())) {
                continue;
            }
            double dx = k.x() - a.x();
            double dz = k.z() - a.z();
            if (dx * dx + dz * dz <= maxSq) {
                cluster.add(s);
            }
        }
        return cluster.isEmpty() ? List.of(anchor) : cluster;
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public void put(BlockKey rail, BlockKey sign, StationSign stationSign) {
        put(new Station(rail, sign, stationSign.name(), stationSign.description()));
    }

    void put(Station station) {
        Station old = index.put(station.rail(), station);
        if (station.equals(old)) {
            return;
        }
        unname(old);
        name(station);
        changed();
    }

    public void remove(BlockKey rail) {
        Station old = index.remove(rail);
        if (old != null) {
            unname(old);
            changed();
        }
    }

    /** Removes any station platform bound to {@code signKey}, except at {@code keepRail} (if non-null). */
    public void removeBySign(BlockKey signKey, BlockKey keepRail) {
        for (BlockKey railKey : index.inChunk(signKey.chunk())) {
            if (railKey.equals(keepRail)) {
                continue;
            }
            Station existing = index.get(railKey);
            if (existing != null && existing.sign().equals(signKey)) {
                remove(railKey);
            }
        }
    }

    /** Replaces everything known for a chunk with what a scan of it found (rail -> station). */
    public void syncChunk(BlockKey.ChunkKey chunk, Map<BlockKey, Station> found) {
        for (BlockKey key : index.inChunk(chunk)) {
            if (!found.containsKey(key)) {
                remove(key);
            }
        }
        found.values().forEach(this::put);
    }

    private void name(Station s) {
        byName.computeIfAbsent(s.key(), k -> new ArrayList<>()).add(s);
    }

    private void unname(Station s) {
        if (s == null) {
            return;
        }
        List<Station> list = byName.get(s.key());
        if (list != null) {
            list.removeIf(x -> x.rail().equals(s.rail()));
            if (list.isEmpty()) {
                byName.remove(s.key());
            }
        }
    }

    private void changed() {
        dirty = true;
        sortedNames = List.copyOf(new TreeSet<>(byName.keySet()));
        listeners.forEach(Runnable::run);
    }

    // --- persistence -------------------------------------------------------------------------

    public void load() {
        if (!file.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection stations = yaml.getConfigurationSection("stations");
        if (stations == null) {
            return;
        }
        for (String id : stations.getKeys(false)) {
            BlockKey key = BlockKey.parse(id);
            ConfigurationSection entry = stations.getConfigurationSection(id);
            if (key == null || entry == null) {
                continue;
            }
            String name = entry.getString("name", "");
            if (StationSign.validate(name) != null) {
                continue;
            }
            String description = entry.getString("description", "");
            String signRaw = entry.getString("sign");
            BlockKey rail;
            BlockKey sign;
            if (signRaw != null && !signRaw.isEmpty()) {
                sign = BlockKey.parse(signRaw);
                if (sign == null) {
                    continue;
                }
                rail = key;
            } else {
                // Legacy stations.yml format: keyed by sign block, with the rail directly 1 block below.
                sign = key;
                rail = new BlockKey(key.world(), key.x(), key.y() - 1, key.z());
                dirty = true;
            }
            Station station = new Station(rail, sign, name, description);
            Station old = index.put(rail, station);
            if (old != null) {
                unname(old);
            }
            name(station);
        }
        sortedNames = List.copyOf(new TreeSet<>(byName.keySet()));
    }

    public void saveIfDirty() {
        if (!dirty) {
            return;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        index.view().forEach((rail, s) -> {
            yaml.set("stations." + rail + ".sign", s.sign().toString());
            yaml.set("stations." + rail + ".name", s.name());
            yaml.set("stations." + rail + ".description", s.description());
        });
        try {
            yaml.save(file);
            dirty = false;
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "Could not save " + file.getName(), e);
        }
    }
}
