package dev.openrail;

import java.io.File;
import java.io.IOException;
import java.util.Map;
import java.util.logging.Level;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

/**
 * Every known {@code [speed]} sign, keyed by the rail block beneath it (1..maxDepth blocks down).
 * Saved to {@code plugins/OpenRail/speed_signs.yml}.
 */
public final class SpeedSignRegistry {

    public record Entry(BlockKey sign, double speedBps) {
    }

    private final Plugin plugin;
    private final File file;
    private final ChunkedIndex<Entry> index = new ChunkedIndex<>();
    private boolean dirty;

    public SpeedSignRegistry(Plugin plugin, File dataFolder) {
        this.plugin = plugin;
        this.file = dataFolder == null ? null : new File(dataFolder, "speed_signs.yml");
    }

    public Entry at(BlockKey rail) {
        return index.get(rail);
    }

    public Map<BlockKey, Entry> all() {
        return index.view();
    }

    public void put(BlockKey rail, Entry entry) {
        Entry old = index.put(rail, entry);
        if (!entry.equals(old)) {
            dirty = true;
        }
    }

    public void remove(BlockKey rail) {
        if (index.remove(rail) != null) {
            dirty = true;
        }
    }

    public void syncChunk(BlockKey.ChunkKey chunk, Map<BlockKey, Entry> found) {
        for (BlockKey key : index.inChunk(chunk)) {
            if (!found.containsKey(key)) {
                remove(key);
            }
        }
        found.forEach(this::put);
    }

    public void load() {
        if (file == null || !file.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection section = yaml.getConfigurationSection("speed-signs");
        if (section == null) {
            return;
        }
        for (String id : section.getKeys(false)) {
            BlockKey rail = BlockKey.parse(id);
            ConfigurationSection e = section.getConfigurationSection(id);
            if (rail == null || e == null) {
                continue;
            }
            BlockKey sign = BlockKey.parse(e.getString("sign", ""));
            double speed = e.getDouble("speed", Double.NaN);
            if (sign != null && Double.isFinite(speed) && speed >= SpeedSign.MIN_SPEED_BPS && speed <= SpeedSign.MAX_SPEED_BPS) {
                index.put(rail, new Entry(sign, speed));
            }
        }
    }

    public void saveIfDirty() {
        if (!dirty || file == null) {
            return;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        index.view().forEach((rail, e) -> {
            yaml.set("speed-signs." + rail + ".sign", e.sign().toString());
            yaml.set("speed-signs." + rail + ".speed", e.speedBps());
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
