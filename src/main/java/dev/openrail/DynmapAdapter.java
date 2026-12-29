package dev.openrail;

import java.io.InputStream;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import org.bukkit.World;
import org.bukkit.plugin.Plugin;
import org.dynmap.DynmapCommonAPI;
import org.dynmap.DynmapCommonAPIListener;
import org.dynmap.markers.Marker;
import org.dynmap.markers.MarkerAPI;
import org.dynmap.markers.MarkerIcon;
import org.dynmap.markers.MarkerSet;
import org.dynmap.markers.PolyLineMarker;

/**
 * Dynmap integration rendering rail lines as {@link PolyLineMarker} and stations as {@link Marker}.
 * Loaded only when the Dynmap plugin is present.
 */
final class DynmapAdapter implements MapOverlay {

    static final String STATIONS_SET_ID = "openrail.stations";
    static final String LINES_SET_ID = "openrail.lines";
    static final String STATION_ICON_ID = "openrail_station";

    private final Plugin plugin;
    private final Supplier<WebMapData.Snapshot> snapshotSupplier;
    private final WebMapSettings settings;

    private final DynmapCommonAPIListener apiListener = new DynmapCommonAPIListener() {
        @Override
        public void apiEnabled(DynmapCommonAPI enabled) {
            api = enabled;
            if (running && plugin.isEnabled()) {
                plugin.getServer().getScheduler().runTask(plugin, () -> refresh(snapshotSupplier.get()));
            }
        }

        @Override
        public void apiDisabled(DynmapCommonAPI disabled) {
            api = null;
        }
    };

    private volatile DynmapCommonAPI api;
    private boolean running;

    DynmapAdapter(Plugin plugin, Supplier<WebMapData.Snapshot> snapshotSupplier, WebMapSettings settings) {
        this.plugin = plugin;
        this.snapshotSupplier = snapshotSupplier;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "Dynmap";
    }

    @Override
    public void start() {
        running = true;
        DynmapCommonAPIListener.register(apiListener);
        // Fallback if Dynmap was already initialized via plugin instance directly.
        if (api == null) {
            Plugin dynmapPlugin = plugin.getServer().getPluginManager().getPlugin("dynmap");
            if (dynmapPlugin instanceof DynmapCommonAPI directApi) {
                api = directApi;
                refresh(snapshotSupplier.get());
            }
        }
    }

    @Override
    public void refresh(WebMapData.Snapshot snapshot) {
        DynmapCommonAPI current = api;
        if (!running || current == null || snapshot == null || !current.markerAPIInitialized()) {
            return;
        }
        MarkerAPI markerAPI = current.getMarkerAPI();
        if (markerAPI == null) {
            return;
        }

        MarkerIcon stationIcon = resolveStationIcon(markerAPI);

        MarkerSet stationSet = getOrCreateSet(markerAPI, STATIONS_SET_ID, settings.stationsLabel(), 0);
        if (stationSet != null) {
            for (Marker old : Set.copyOf(stationSet.getMarkers())) {
                old.deleteMarker();
            }
            int stSeq = 0;
            for (World world : plugin.getServer().getWorlds()) {
                List<WebMapData.StationMarker> stations = snapshot.stations(world.getUID());
                for (WebMapData.StationMarker st : stations) {
                    String id = "st_" + stSeq++ + "_" + Integer.toHexString(st.key().hashCode());
                    Marker m = stationSet.createMarker(
                        id, st.name(), false, world.getName(), st.x(), st.y(), st.z(), stationIcon, false);
                    if (m != null) {
                        m.setDescription(st.detailHtml());
                    }
                }
            }
        }

        MarkerSet lineSet = getOrCreateSet(markerAPI, LINES_SET_ID, settings.linesLabel(), 1);
        if (lineSet != null) {
            for (PolyLineMarker old : Set.copyOf(lineSet.getPolyLineMarkers())) {
                old.deleteMarker();
            }
            int lineSeq = 0;
            for (World world : plugin.getServer().getWorlds()) {
                List<WebMapData.TrackLine> lines = snapshot.lines(world.getUID());
                for (WebMapData.TrackLine line : lines) {
                    int n = line.points().size();
                    if (n < 2) {
                        continue;
                    }
                    double[] xs = new double[n];
                    double[] ys = new double[n];
                    double[] zs = new double[n];
                    for (int i = 0; i < n; i++) {
                        PathMath.P p = line.points().get(i);
                        xs[i] = p.x() + 0.5;
                        ys[i] = p.y() + 0.3;
                        zs[i] = p.z() + 0.5;
                    }
                    String id = "ln_" + lineSeq++ + "_" + Integer.toHexString(line.id().hashCode());
                    PolyLineMarker poly = lineSet.createPolyLineMarker(
                        id, line.label(), false, world.getName(), xs, ys, zs, false);
                    if (poly != null) {
                        poly.setLineStyle(settings.lineWidth(), 0.9, settings.lineColorRgb());
                        poly.setDescription(line.detailHtml());
                    }
                }
            }
        }
    }

    @Override
    public void shutdown() {
        running = false;
        DynmapCommonAPIListener.unregister(apiListener);
        DynmapCommonAPI current = api;
        api = null;
        if (current == null || !current.markerAPIInitialized()) {
            return;
        }
        MarkerAPI markerAPI = current.getMarkerAPI();
        if (markerAPI == null) {
            return;
        }
        MarkerSet stationSet = markerAPI.getMarkerSet(STATIONS_SET_ID);
        if (stationSet != null) {
            stationSet.deleteMarkerSet();
        }
        MarkerSet lineSet = markerAPI.getMarkerSet(LINES_SET_ID);
        if (lineSet != null) {
            lineSet.deleteMarkerSet();
        }
    }

    private static MarkerSet getOrCreateSet(MarkerAPI markerAPI, String id, String label, int priority) {
        MarkerSet set = markerAPI.getMarkerSet(id);
        if (set == null) {
            set = markerAPI.createMarkerSet(id, label, null, false);
        } else {
            set.setMarkerSetLabel(label);
        }
        if (set != null) {
            set.setHideByDefault(false);
            set.setLayerPriority(priority);
        }
        return set;
    }

    private static MarkerIcon resolveStationIcon(MarkerAPI markerAPI) {
        MarkerIcon icon = markerAPI.getMarkerIcon(STATION_ICON_ID);
        if (icon != null) {
            return icon;
        }
        InputStream png = WebMapData.createStationIconPngStream();
        if (png != null) {
            icon = markerAPI.createMarkerIcon(STATION_ICON_ID, "Rail Station", png);
            if (icon != null) {
                return icon;
            }
        }
        icon = markerAPI.getMarkerIcon("minecart");
        if (icon != null) {
            return icon;
        }
        return markerAPI.getMarkerIcon(MarkerIcon.DEFAULT);
    }
}
