package dev.openrail;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.logging.Level;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.PluginManager;

/**
 * Coordinates all detected web-map adapters (BlueMap, Pl3xMap, squaremap, Dynmap).
 *
 * <p>Only instantiates an adapter when both its configuration switch is enabled and the corresponding
 * plugin is present on the server, isolating optional API classes from {@link NoClassDefFoundError}.
 * Subscribes once to network registries and coalesces refreshes across all active adapters.
 */
public final class WebMapManager {

    private static final long REFRESH_DELAY_TICKS = 20L;

    private final Plugin plugin;
    private final StationRegistry stations;
    private final JunctionRegistry junctions;
    private final PortalRegistry portals;
    private final TrackGraph tracks;
    private final TrackNodes nodes;
    private final SpeedSettings speed;
    private final WebMapSettings settings;
    private final ConfigurationSection blueMapConfig;

    private final List<MapOverlay> adapters = new ArrayList<>();
    private boolean running;
    private boolean refreshQueued;

    public WebMapManager(Plugin plugin, StationRegistry stations, JunctionRegistry junctions,
                         PortalRegistry portals, TrackGraph tracks, TrackNodes nodes,
                         SpeedSettings speed, WebMapSettings settings, ConfigurationSection blueMapConfig) {
        this.plugin = plugin;
        this.stations = stations;
        this.junctions = junctions;
        this.portals = portals;
        this.tracks = tracks;
        this.nodes = nodes;
        this.speed = speed;
        this.settings = settings == null ? WebMapSettings.defaults() : settings;
        this.blueMapConfig = blueMapConfig;
    }

    public void start() {
        if (!settings.enabled()) {
            return;
        }
        running = true;
        PluginManager pm = plugin.getServer().getPluginManager();
        Supplier<WebMapData.Snapshot> snapshotSupplier = this::captureSnapshot;

        if (settings.isBlueMapActive() && pm.getPlugin("BlueMap") != null) {
            tryStart("BlueMap", () -> MapOverlays.blueMap(plugin, snapshotSupplier, settings, blueMapConfig));
        }
        if (settings.isPl3xMapActive() && pm.getPlugin("Pl3xMap") != null) {
            tryStart("Pl3xMap", () -> MapOverlays.pl3xMap(plugin, snapshotSupplier, settings));
        }
        if (settings.isSquaremapActive() && pm.getPlugin("squaremap") != null) {
            tryStart("squaremap", () -> MapOverlays.squaremap(plugin, snapshotSupplier, settings));
        }
        if (settings.isDynmapActive() && pm.getPlugin("dynmap") != null) {
            tryStart("Dynmap", () -> MapOverlays.dynmap(plugin, snapshotSupplier, settings));
        }

        if (adapters.isEmpty()) {
            return;
        }

        stations.addListener(this::requestRefresh);
        junctions.addListener(this::requestRefresh);
        if (portals != null) {
            portals.addListener(this::requestRefresh);
        }
        if (tracks != null) {
            tracks.addListener(this::requestRefresh);
        }
        speed.copper().addListener(this::requestRefresh);
    }

    /** Schedules a coalesced refresh of all active web-map adapters (e.g. after registry edits or retrace). */
    public void requestRefresh() {
        if (!running || adapters.isEmpty() || refreshQueued || !plugin.isEnabled()) {
            return;
        }
        refreshQueued = true;
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            refreshQueued = false;
            if (!running || !plugin.isEnabled() || adapters.isEmpty()) {
                return;
            }
            WebMapData.Snapshot snapshot = captureSnapshot();
            for (MapOverlay adapter : adapters) {
                try {
                    adapter.refresh(snapshot);
                } catch (Throwable t) {
                    plugin.getLogger().log(Level.WARNING,
                        "Failed to refresh " + adapter.name() + " web-map markers", t);
                }
            }
        }, REFRESH_DELAY_TICKS);
    }

    public void shutdown() {
        running = false;
        for (MapOverlay adapter : adapters) {
            try {
                adapter.shutdown();
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING,
                    "Error while shutting down " + adapter.name() + " integration", t);
            }
        }
        adapters.clear();
    }

    public List<String> activeAdapterNames() {
        return adapters.stream().map(MapOverlay::name).toList();
    }

    private WebMapData.Snapshot captureSnapshot() {
        return WebMapData.capture(stations, junctions, tracks, nodes, speed);
    }

    private void tryStart(String displayName, Supplier<MapOverlay> factory) {
        try {
            MapOverlay adapter = factory.get();
            adapter.start();
            adapters.add(adapter);
            plugin.getLogger().info(displayName + " found: showing rail stations and lines on the web map.");
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING,
                "Could not hook into " + displayName + "; its map markers are disabled.", t);
        }
    }
}
