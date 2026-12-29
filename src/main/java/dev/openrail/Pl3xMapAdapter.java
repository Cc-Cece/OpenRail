package dev.openrail;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.logging.Level;

import net.pl3x.map.core.Pl3xMap;
import net.pl3x.map.core.event.EventHandler;
import net.pl3x.map.core.event.EventListener;
import net.pl3x.map.core.event.server.Pl3xMapEnabledEvent;
import net.pl3x.map.core.event.world.WorldLoadedEvent;
import net.pl3x.map.core.image.IconImage;
import net.pl3x.map.core.markers.Point;
import net.pl3x.map.core.markers.layer.Layer;
import net.pl3x.map.core.markers.layer.SimpleLayer;
import net.pl3x.map.core.markers.marker.Icon;
import net.pl3x.map.core.markers.marker.Polyline;
import net.pl3x.map.core.markers.option.Options;
import net.pl3x.map.core.registry.Registry;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

/**
 * Pl3xMap v3 integration rendering rail lines as {@link Polyline} markers and stations as {@link Icon} markers.
 * Loaded only when the Pl3xMap plugin is present.
 */
final class Pl3xMapAdapter implements MapOverlay, EventListener {

    static final String LINES_LAYER_KEY = "openrail_lines";
    static final String STATIONS_LAYER_KEY = "openrail_stations";
    static final String STATION_ICON_KEY = "openrail_station";

    private final Plugin plugin;
    private final Supplier<WebMapData.Snapshot> snapshotSupplier;
    private final WebMapSettings settings;

    private boolean running;
    private boolean listenerRegistered;

    Pl3xMapAdapter(Plugin plugin, Supplier<WebMapData.Snapshot> snapshotSupplier, WebMapSettings settings) {
        this.plugin = plugin;
        this.snapshotSupplier = snapshotSupplier;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "Pl3xMap";
    }

    @Override
    public void start() {
        running = true;
        try {
            Pl3xMap api = Pl3xMap.api();
            if (!listenerRegistered) {
                api.getEventRegistry().register(this);
                listenerRegistered = true;
            }
            registerIcon(api);
            refresh(snapshotSupplier.get());
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "Pl3xMap initialization deferred or failed", t);
        }
    }

    @EventHandler
    public void onPl3xMapEnabled(Pl3xMapEnabledEvent event) {
        if (!running || !plugin.isEnabled()) {
            return;
        }
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            try {
                registerIcon(Pl3xMap.api());
                refresh(snapshotSupplier.get());
            } catch (Throwable t) {
                plugin.getLogger().log(Level.WARNING, "Failed to refresh Pl3xMap on enable", t);
            }
        });
    }

    @EventHandler
    public void onWorldLoaded(WorldLoadedEvent event) {
        if (!running || !plugin.isEnabled()) {
            return;
        }
        plugin.getServer().getScheduler().runTask(plugin, () -> refresh(snapshotSupplier.get()));
    }

    @Override
    public void refresh(WebMapData.Snapshot snapshot) {
        if (!running || snapshot == null) {
            return;
        }
        Pl3xMap api;
        try {
            api = Pl3xMap.api();
            if (api == null || !api.isEnabled()) {
                return;
            }
        } catch (Throwable ignored) {
            return;
        }

        registerIcon(api);

        for (World bukkitWorld : plugin.getServer().getWorlds()) {
            net.pl3x.map.core.world.World mapWorld = api.getWorldRegistry().get(bukkitWorld.getName());
            if (mapWorld == null || !mapWorld.isEnabled()) {
                continue;
            }
            Registry<Layer> layers = mapWorld.getLayerRegistry();

            SimpleLayer linesLayer = getOrCreateLayer(layers, LINES_LAYER_KEY, settings.linesLabel(), 2, 2);
            linesLayer.clearMarkers();
            List<WebMapData.TrackLine> lines = snapshot.lines(bukkitWorld.getUID());
            int lineSeq = 0;
            for (WebMapData.TrackLine line : lines) {
                List<Point> pts = new ArrayList<>(line.points().size());
                for (PathMath.P p : line.points()) {
                    pts.add(Point.of(p.x() + 0.5, p.z() + 0.5));
                }
                if (pts.size() < 2) {
                    continue;
                }
                String key = safeKey("line", line.id(), lineSeq++);
                Polyline poly = Polyline.of(key, pts);
                poly.setOptions(Options.builder()
                    .stroke(true)
                    .strokeColor(settings.lineColorArgb())
                    .strokeWeight(settings.lineWidth())
                    .tooltipContent(line.label())
                    .popupContent(line.detailHtml())
                    .build());
                linesLayer.addMarker(poly);
            }

            SimpleLayer stationsLayer = getOrCreateLayer(layers, STATIONS_LAYER_KEY, settings.stationsLabel(), 1, 3);
            stationsLayer.clearMarkers();
            List<WebMapData.StationMarker> stations = snapshot.stations(bukkitWorld.getUID());
            int stationSeq = 0;
            for (WebMapData.StationMarker st : stations) {
                String key = safeKey("station", st.key(), stationSeq++);
                Icon icon = Icon.of(key, Point.of(st.x(), st.z()), STATION_ICON_KEY, 16, 16);
                icon.setOptions(Options.builder()
                    .tooltipContent(st.name())
                    .popupContent(st.detailHtml())
                    .build());
                stationsLayer.addMarker(icon);
            }
        }
    }

    @Override
    public void shutdown() {
        running = false;
        try {
            Pl3xMap api = Pl3xMap.api();
            if (api == null) {
                return;
            }
            for (net.pl3x.map.core.world.World mapWorld : api.getWorldRegistry().values()) {
                Registry<Layer> layers = mapWorld.getLayerRegistry();
                if (layers.has(LINES_LAYER_KEY)) {
                    layers.unregister(LINES_LAYER_KEY);
                }
                if (layers.has(STATIONS_LAYER_KEY)) {
                    layers.unregister(STATIONS_LAYER_KEY);
                }
            }
        } catch (Throwable ignored) {
            // Pl3xMap may already be disabled during server shutdown.
        }
    }

    private void registerIcon(Pl3xMap api) {
        if (!api.getIconRegistry().has(STATION_ICON_KEY)) {
            api.getIconRegistry().register(STATION_ICON_KEY,
                new IconImage(STATION_ICON_KEY, WebMapData.createStationIcon(), "png"));
        }
    }

    private static SimpleLayer getOrCreateLayer(Registry<Layer> layers, String key, String label,
                                                int priority, int zIndex) {
        Layer existing = layers.get(key);
        if (existing instanceof SimpleLayer simple) {
            return simple;
        }
        SimpleLayer layer = new SimpleLayer(key, () -> label);
        layer.setShowControls(true);
        layer.setDefaultHidden(false);
        layer.setPriority(priority);
        layer.setZIndex(zIndex);
        layers.register(key, layer);
        return layer;
    }

    private static String safeKey(String prefix, String raw, int seq) {
        StringBuilder sb = new StringBuilder(prefix).append('_').append(seq).append('_');
        if (raw != null) {
            for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
                char c = raw.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-') {
                    sb.append(c);
                } else if (c >= 'A' && c <= 'Z') {
                    sb.append((char) (c + 32));
                }
            }
            sb.append('_').append(Integer.toHexString(raw.hashCode()));
        }
        return sb.toString();
    }
}
