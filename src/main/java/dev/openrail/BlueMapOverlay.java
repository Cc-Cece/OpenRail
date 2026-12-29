package dev.openrail;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

import com.flowpowered.math.vector.Vector3d;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import de.bluecolored.bluemap.api.BlueMapWorld;
import de.bluecolored.bluemap.api.markers.LineMarker;
import de.bluecolored.bluemap.api.markers.MarkerSet;
import de.bluecolored.bluemap.api.markers.POIMarker;
import de.bluecolored.bluemap.api.math.Color;
import de.bluecolored.bluemap.api.math.Line;
import org.bukkit.World;
import org.bukkit.plugin.Plugin;

/**
 * Shows stations ({@link POIMarker}), track lines ({@link LineMarker}), and optional junctions on BlueMap
 * as toggleable marker sets.
 *
 * <p>BlueMap doesn't persist API markers across {@code /bluemap reload}, so this adapter re-applies the latest
 * {@link WebMapData.Snapshot} whenever BlueMap enables and whenever {@link #refresh(WebMapData.Snapshot)} is called.
 */
final class BlueMapOverlay implements MapOverlay {

    static final String STATIONS_SET = "openrail-stations";
    static final String JUNCTIONS_SET = "openrail-junctions";
    static final String LINES_SET = "openrail-lines";

    private final Plugin plugin;
    private final Supplier<WebMapData.Snapshot> snapshotSupplier;
    private final Settings settings;

    private final Consumer<BlueMapAPI> onEnable = this::onBlueMapEnable;
    private final Consumer<BlueMapAPI> onDisable = this::onBlueMapDisable;

    private volatile BlueMapAPI api;
    private boolean running;

    record Settings(String stationsLabel, String junctionsLabel, boolean showJunctions,
                    boolean junctionsHiddenByDefault, double junctionMaxDistance,
                    boolean showLines, String linesLabel, String lineColor, int lineWidth) {
    }

    BlueMapOverlay(Plugin plugin, Supplier<WebMapData.Snapshot> snapshotSupplier, Settings settings) {
        this.plugin = plugin;
        this.snapshotSupplier = snapshotSupplier;
        this.settings = settings;
    }

    @Override
    public String name() {
        return "BlueMap";
    }

    @Override
    public void start() {
        running = true;
        BlueMapAPI.onDisable(onDisable);
        BlueMapAPI.onEnable(onEnable); // runs immediately if BlueMap is already up
    }

    @Override
    public void refresh(WebMapData.Snapshot snapshot) {
        BlueMapAPI current = api;
        if (!running || current == null || snapshot == null) {
            return;
        }
        for (World world : plugin.getServer().getWorlds()) {
            BlueMapWorld blueWorld = current.getWorld(world).orElse(null);
            if (blueWorld == null) {
                continue;
            }
            List<WebMapData.StationMarker> worldStations = snapshot.stations(world.getUID());
            List<WebMapData.TrackLine> worldLines = snapshot.lines(world.getUID());
            List<WebMapData.JunctionMarker> worldJunctions = snapshot.junctions(world.getUID());
            for (BlueMapMap map : blueWorld.getMaps()) {
                fillStations(map, worldStations);
                if (settings.showLines()) {
                    fillLines(map, worldLines);
                } else {
                    map.getMarkerSets().remove(LINES_SET);
                }
                if (settings.showJunctions()) {
                    fillJunctions(map, worldJunctions);
                } else {
                    map.getMarkerSets().remove(JUNCTIONS_SET);
                }
            }
        }
    }

    @Override
    public void shutdown() {
        running = false;
        BlueMapAPI.unregisterListener(onEnable);
        BlueMapAPI.unregisterListener(onDisable);
        BlueMapAPI current = api;
        if (current != null) {
            for (BlueMapMap map : current.getMaps()) {
                map.getMarkerSets().remove(STATIONS_SET);
                map.getMarkerSets().remove(JUNCTIONS_SET);
                map.getMarkerSets().remove(LINES_SET);
            }
        }
        api = null;
    }

    private void onBlueMapEnable(BlueMapAPI enabled) {
        api = enabled;
        // BlueMap usually calls this from its own thread; read our registries on the server thread.
        plugin.getServer().getScheduler().runTask(plugin, () -> refresh(snapshotSupplier.get()));
    }

    private void onBlueMapDisable(BlueMapAPI disabled) {
        api = null;
    }

    private void fillStations(BlueMapMap map, List<WebMapData.StationMarker> list) {
        MarkerSet set = map.getMarkerSets().computeIfAbsent(STATIONS_SET, id -> MarkerSet.builder()
            .label(settings.stationsLabel()).toggleable(true).defaultHidden(false).sorting(0).build());
        set.getMarkers().clear();
        for (WebMapData.StationMarker s : list) {
            set.put("station-" + s.key(), POIMarker.builder()
                .label(s.name())
                .position(new Vector3d(s.x(), s.y(), s.z()))
                .detail(s.detailHtml())
                .build());
        }
    }

    private void fillJunctions(BlueMapMap map, List<WebMapData.JunctionMarker> list) {
        MarkerSet set = map.getMarkerSets().computeIfAbsent(JUNCTIONS_SET, id -> MarkerSet.builder()
            .label(settings.junctionsLabel()).toggleable(true).defaultHidden(settings.junctionsHiddenByDefault())
            .sorting(1).build());
        set.getMarkers().clear();
        for (WebMapData.JunctionMarker j : list) {
            BlockKey rail = j.rail();
            POIMarker.Builder marker = POIMarker.builder()
                .label(j.name())
                .position(new Vector3d(rail.x() + 0.5, rail.y() + 0.5, rail.z() + 0.5))
                .detail(j.detailHtml());
            if (settings.junctionMaxDistance() > 0) {
                marker.maxDistance(settings.junctionMaxDistance());
            }
            set.put("junction-" + j.id(), marker.build());
        }
    }

    private void fillLines(BlueMapMap map, List<WebMapData.TrackLine> lines) {
        MarkerSet set = map.getMarkerSets().computeIfAbsent(LINES_SET, id -> MarkerSet.builder()
            .label(settings.linesLabel()).toggleable(true).defaultHidden(false).sorting(2).build());
        set.getMarkers().clear();
        Color color = new Color(settings.lineColor());
        for (WebMapData.TrackLine line : lines) {
            List<Vector3d> points = new ArrayList<>(line.points().size());
            for (PathMath.P p : line.points()) {
                points.add(new Vector3d(p.x() + 0.5, p.y() + 0.3, p.z() + 0.5)); // just above the rails
            }
            set.put("line-" + line.id(), LineMarker.builder()
                .label(line.label())
                .line(new Line(points))
                .detail(line.detailHtml())
                .lineColor(color)
                .lineWidth(settings.lineWidth())
                .depthTestEnabled(false)
                .build());
        }
    }

    static String html(String s) {
        return WebMapData.html(s);
    }
}
