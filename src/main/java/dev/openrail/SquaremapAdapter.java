package dev.openrail;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.logging.Level;

import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import xyz.jpenilla.squaremap.api.BukkitAdapter;
import xyz.jpenilla.squaremap.api.Key;
import xyz.jpenilla.squaremap.api.LayerProvider;
import xyz.jpenilla.squaremap.api.MapWorld;
import xyz.jpenilla.squaremap.api.Point;
import xyz.jpenilla.squaremap.api.Registry;
import xyz.jpenilla.squaremap.api.SimpleLayerProvider;
import xyz.jpenilla.squaremap.api.Squaremap;
import xyz.jpenilla.squaremap.api.SquaremapProvider;
import xyz.jpenilla.squaremap.api.marker.Marker;
import xyz.jpenilla.squaremap.api.marker.MarkerOptions;

/**
 * squaremap integration rendering rail lines as {@code Marker.polyline} and stations as {@code Marker.icon}.
 * Loaded only when the squaremap plugin is present.
 */
final class SquaremapAdapter implements MapOverlay {

    private static final Key LINES_LAYER_KEY = Key.of("openrail_lines");
    private static final Key STATIONS_LAYER_KEY = Key.of("openrail_stations");
    private static final Key STATION_ICON_KEY = Key.of("openrail_station");

    private final Plugin plugin;
    private final Supplier<WebMapData.Snapshot> snapshotSupplier;
    private final WebMapSettings settings;

    private boolean running;

    SquaremapAdapter(Plugin plugin, Supplier<WebMapData.Snapshot> snapshotSupplier, WebMapSettings settings) {
        this.plugin = plugin;
        this.snapshotSupplier = snapshotSupplier;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "squaremap";
    }

    @Override
    public void start() {
        running = true;
        Squaremap api = tryGetApi();
        if (api != null) {
            registerIcon(api);
            refresh(snapshotSupplier.get());
        } else {
            // Retry once on the next tick in case squaremap finishes registering its provider after onEnable.
            plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
                if (!running || !plugin.isEnabled()) {
                    return;
                }
                Squaremap delayed = tryGetApi();
                if (delayed != null) {
                    registerIcon(delayed);
                    refresh(snapshotSupplier.get());
                }
            }, 20L);
        }
    }

    @Override
    public void refresh(WebMapData.Snapshot snapshot) {
        if (!running || snapshot == null) {
            return;
        }
        Squaremap api = tryGetApi();
        if (api == null) {
            return;
        }
        registerIcon(api);

        for (World world : plugin.getServer().getWorlds()) {
            MapWorld mapWorld = api.getWorldIfEnabled(BukkitAdapter.worldIdentifier(world)).orElse(null);
            if (mapWorld == null) {
                continue;
            }
            Registry<LayerProvider> layers = mapWorld.layerRegistry();

            SimpleLayerProvider linesProvider = getOrCreateProvider(
                layers, LINES_LAYER_KEY, settings.linesLabel(), 5, 250);
            linesProvider.clearMarkers();
            int lineSeq = 0;
            for (WebMapData.TrackLine line : snapshot.lines(world.getUID())) {
                List<Point> pts = new ArrayList<>(line.points().size());
                for (PathMath.P p : line.points()) {
                    pts.add(Point.of(p.x() + 0.5, p.z() + 0.5));
                }
                if (pts.size() < 2) {
                    continue;
                }
                Marker poly = Marker.polyline(pts);
                poly.markerOptions(MarkerOptions.builder()
                    .stroke(true)
                    .strokeColor(settings.lineColorAwt())
                    .strokeWeight(settings.lineWidth())
                    .strokeOpacity(0.9)
                    .hoverTooltip(line.label())
                    .clickTooltip(line.detailHtml())
                    .build());
                linesProvider.addMarker(safeKey("line", line.id(), lineSeq++), poly);
            }

            SimpleLayerProvider stationsProvider = getOrCreateProvider(
                layers, STATIONS_LAYER_KEY, settings.stationsLabel(), 4, 260);
            stationsProvider.clearMarkers();
            int stationSeq = 0;
            for (WebMapData.StationMarker st : snapshot.stations(world.getUID())) {
                Marker icon = Marker.icon(Point.of(st.x(), st.z()), STATION_ICON_KEY, 16, 16);
                icon.markerOptions(MarkerOptions.builder()
                    .hoverTooltip(st.name())
                    .clickTooltip(st.detailHtml())
                    .build());
                stationsProvider.addMarker(safeKey("station", st.key(), stationSeq++), icon);
            }
        }
    }

    @Override
    public void shutdown() {
        running = false;
        Squaremap api = tryGetApi();
        if (api == null) {
            return;
        }
        try {
            for (MapWorld mapWorld : api.mapWorlds()) {
                Registry<LayerProvider> layers = mapWorld.layerRegistry();
                if (layers.hasEntry(LINES_LAYER_KEY)) {
                    layers.unregister(LINES_LAYER_KEY);
                }
                if (layers.hasEntry(STATIONS_LAYER_KEY)) {
                    layers.unregister(STATIONS_LAYER_KEY);
                }
            }
            if (api.iconRegistry().hasEntry(STATION_ICON_KEY)) {
                api.iconRegistry().unregister(STATION_ICON_KEY);
            }
        } catch (Throwable t) {
            plugin.getLogger().log(Level.FINE, "Ignored squaremap cleanup error during shutdown", t);
        }
    }

    private Squaremap tryGetApi() {
        try {
            return SquaremapProvider.get();
        } catch (IllegalStateException ignored) {
            return null;
        }
    }

    private static void registerIcon(Squaremap api) {
        if (!api.iconRegistry().hasEntry(STATION_ICON_KEY)) {
            api.iconRegistry().register(STATION_ICON_KEY, WebMapData.createStationIcon());
        }
    }

    private static SimpleLayerProvider getOrCreateProvider(Registry<LayerProvider> layers, Key key,
                                                           String label, int priority, int zIndex) {
        if (layers.hasEntry(key)) {
            LayerProvider existing = layers.get(key);
            if (existing instanceof SimpleLayerProvider simple) {
                return simple;
            }
            layers.unregister(key);
        }
        SimpleLayerProvider provider = SimpleLayerProvider.builder(label)
            .showControls(true)
            .defaultHidden(false)
            .layerPriority(priority)
            .zIndex(zIndex)
            .build();
        layers.register(key, provider);
        return provider;
    }

    private static Key safeKey(String prefix, String raw, int seq) {
        StringBuilder sb = new StringBuilder(prefix).append('_').append(seq);
        if (raw != null) {
            sb.append('_').append(Integer.toHexString(raw.hashCode()));
        }
        return Key.of(sb.toString());
    }
}
