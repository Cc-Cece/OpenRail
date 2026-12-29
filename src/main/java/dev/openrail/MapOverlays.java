package dev.openrail;

import java.util.function.Supplier;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.Plugin;

/**
 * Isolated factory for optional web-map integrations.
 *
 * <p>Each method returns {@link MapOverlay} so callers never reference optional map-plugin types in their
 * bytecode; each adapter class is only loaded by the JVM when its corresponding plugin is detected and enabled.
 */
final class MapOverlays {

    private MapOverlays() {
    }

    static MapOverlay blueMap(Plugin plugin, Supplier<WebMapData.Snapshot> snapshotSupplier,
                              WebMapSettings webSettings, ConfigurationSection blueMapConfig) {
        BlueMapOverlay.Settings settings = new BlueMapOverlay.Settings(
            blueMapConfig == null ? webSettings.stationsLabel()
                : blueMapConfig.getString("stations-label", webSettings.stationsLabel()),
            blueMapConfig == null ? "Rail Junctions"
                : blueMapConfig.getString("junctions-label", "Rail Junctions"),
            blueMapConfig == null || blueMapConfig.getBoolean("show-junctions", true),
            blueMapConfig == null || blueMapConfig.getBoolean("junctions-hidden-by-default", true),
            blueMapConfig == null ? 1500 : blueMapConfig.getDouble("junction-max-distance", 1500),
            blueMapConfig == null || blueMapConfig.getBoolean("show-lines", true),
            blueMapConfig == null ? webSettings.linesLabel()
                : blueMapConfig.getString("lines-label", webSettings.linesLabel()),
            blueMapConfig == null ? webSettings.lineColorHex()
                : blueMapConfig.getString("line-color", webSettings.lineColorHex()),
            blueMapConfig == null ? webSettings.lineWidth()
                : Math.max(1, blueMapConfig.getInt("line-width", webSettings.lineWidth())));
        return new BlueMapOverlay(plugin, snapshotSupplier, settings);
    }

    static MapOverlay pl3xMap(Plugin plugin, Supplier<WebMapData.Snapshot> snapshotSupplier, WebMapSettings settings) {
        return new Pl3xMapAdapter(plugin, snapshotSupplier, settings);
    }

    static MapOverlay squaremap(Plugin plugin, Supplier<WebMapData.Snapshot> snapshotSupplier, WebMapSettings settings) {
        return new SquaremapAdapter(plugin, snapshotSupplier, settings);
    }

    static MapOverlay dynmap(Plugin plugin, Supplier<WebMapData.Snapshot> snapshotSupplier, WebMapSettings settings) {
        return new DynmapAdapter(plugin, snapshotSupplier, settings);
    }
}
