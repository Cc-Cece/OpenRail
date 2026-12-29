package dev.openrail;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Ellipse2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;

import javax.imageio.ImageIO;

/**
 * Unified data export model for all web-map integrations (BlueMap, Pl3xMap, squaremap, Dynmap).
 *
 * <p>Exports per-world track polylines ({@link TrackLine}) and merged station markers ({@link StationMarker}),
 * plus optional junction markers ({@link JunctionMarker}), without referencing any third-party map API.
 */
public final class WebMapData {

    /** A logical station marker in a specific world (same-name platforms averaged to one position). */
    public record StationMarker(String key, String name, String description, UUID world,
                                double x, double y, double z, List<BlockKey> platforms) {
        public int platformCount() {
            return platforms.size();
        }

        public String detailHtml() {
            StringBuilder detail = new StringBuilder()
                .append("<b>").append(html(name)).append("</b>");
            if (!description.isEmpty()) {
                detail.append("<br>").append(html(description));
            }
            detail.append("<br><code>/dest ").append(html(key)).append("</code>");
            if (platforms.size() == 1) {
                BlockKey loc = platforms.getFirst();
                detail.append("<br><small>").append(loc.x()).append(", ").append(loc.y()).append(", ")
                    .append(loc.z()).append("</small>");
            } else {
                detail.append("<br><small>").append(platforms.size()).append(" platforms</small>");
                for (BlockKey loc : platforms) {
                    detail.append("<br><small>").append(loc.x()).append(", ").append(loc.y()).append(", ")
                        .append(loc.z()).append("</small>");
                }
            }
            return detail.toString();
        }
    }

    /** A rail polyline segment in a specific world between two network nodes. */
    public record TrackLine(String id, UUID world, String fromName, String toName,
                            List<PathMath.P> points, int railBlocks, String estimatedTime, boolean twoWay) {
        public String label() {
            return fromName + " \u2194 " + toName + " (" + estimatedTime + ")";
        }

        public String detailHtml() {
            return "<b>" + html(fromName) + " &harr; " + html(toName) + "</b>"
                + "<br>" + String.format("%,d", railBlocks) + " blocks of track"
                + "<br>" + html(estimatedTime)
                + (twoWay ? "" : "<br><small>One way only</small>");
        }
    }

    /** A junction marker in a specific world (used by BlueMap when show-junctions is enabled). */
    public record JunctionMarker(String id, BlockKey rail, String name, List<String> connectedNames) {
        public String detailHtml() {
            StringBuilder detail = new StringBuilder("<b>").append(html(name)).append("</b><br>");
            detail.append(connectedNames.isEmpty() ? "Not connected to anything by track yet."
                : "Connects to: " + html(String.join(", ", connectedNames)));
            detail.append("<br><small>").append(rail.x()).append(", ").append(rail.y()).append(", ")
                .append(rail.z()).append("</small>");
            return detail.toString();
        }
    }

    /** Immutable snapshot of all web-map overlays grouped by world UUID. */
    public record Snapshot(Map<UUID, List<StationMarker>> stationsByWorld,
                           Map<UUID, List<TrackLine>> linesByWorld,
                           Map<UUID, List<JunctionMarker>> junctionsByWorld) {

        public static final Snapshot EMPTY = new Snapshot(Map.of(), Map.of(), Map.of());

        public List<StationMarker> stations(UUID worldId) {
            return stationsByWorld.getOrDefault(worldId, List.of());
        }

        public List<TrackLine> lines(UUID worldId) {
            return linesByWorld.getOrDefault(worldId, List.of());
        }

        public List<JunctionMarker> junctions(UUID worldId) {
            return junctionsByWorld.getOrDefault(worldId, List.of());
        }
    }

    private WebMapData() {
    }

    /** Builds a fresh snapshot from the current registries and track graph. Must be called on the server thread. */
    public static Snapshot capture(StationRegistry stations, JunctionRegistry junctions,
                                   TrackGraph tracks, TrackNodes nodes, SpeedSettings speed) {
        // 1. Stations grouped by world, merged by normalized key.
        Map<UUID, Map<String, List<Station>>> groupedByWorld = new HashMap<>();
        if (stations != null) {
            for (Station s : stations.all()) {
                groupedByWorld
                    .computeIfAbsent(s.location().world(), k -> new HashMap<>())
                    .computeIfAbsent(s.key(), k -> new ArrayList<>())
                    .add(s);
            }
        }
        Map<UUID, List<StationMarker>> stationMarkers = new HashMap<>();
        for (Map.Entry<UUID, Map<String, List<Station>>> worldEntry : groupedByWorld.entrySet()) {
            List<StationMarker> list = new ArrayList<>();
            for (List<Station> platforms : worldEntry.getValue().values()) {
                Station primary = platforms.getFirst();
                double sumX = 0, sumY = 0, sumZ = 0;
                List<BlockKey> coords = new ArrayList<>(platforms.size());
                for (Station p : platforms) {
                    BlockKey loc = p.location();
                    sumX += loc.x() + 0.5;
                    sumY += loc.y() + 0.5;
                    sumZ += loc.z() + 0.5;
                    coords.add(loc);
                }
                int count = platforms.size();
                String desc = platforms.stream()
                    .map(Station::description)
                    .filter(d -> d != null && !d.isEmpty())
                    .findFirst()
                    .orElse("");
                list.add(new StationMarker(
                    primary.key(), primary.name(), desc, worldEntry.getKey(),
                    sumX / count, sumY / count, sumZ / count, List.copyOf(coords)));
            }
            stationMarkers.put(worldEntry.getKey(), List.copyOf(list));
        }

        // 2. Track polylines grouped by world (non-portal real rail edges with >= 2 points).
        Map<UUID, List<TrackLine>> trackLines = new HashMap<>();
        if (tracks != null) {
            for (TrackEdge e : tracks.edges()) {
                if (e.portal || e.world == null || e.points == null || e.points.size() < 2) {
                    continue;
                }
                String from = nodes.displayName(e.a);
                String to = nodes.displayName(e.b);
                String time = TravelTime.estimate(e.travelBlocks, speed);
                TrackLine line = new TrackLine(
                    e.id, e.world, from, to, List.copyOf(e.points), e.railBlocks, time, e.aToB && e.bToA);
                trackLines.computeIfAbsent(e.world, k -> new ArrayList<>()).add(line);
            }
        }
        Map<UUID, List<TrackLine>> immutableLines = new HashMap<>();
        trackLines.forEach((w, list) -> immutableLines.put(w, List.copyOf(list)));

        // 3. Junction markers grouped by world.
        Map<UUID, List<JunctionMarker>> junctionMarkers = new HashMap<>();
        if (junctions != null) {
            junctions.junctions().forEach((rail, j) -> {
                String node = TrackNodes.junction(rail);
                TreeSet<String> connected = new TreeSet<>();
                if (tracks != null) {
                    for (TrackEdge e : tracks.edges()) {
                        if (e.touches(node)) {
                            connected.add(nodes.displayName(e.other(node)));
                        }
                    }
                }
                String id = rail.x() + "_" + rail.y() + "_" + rail.z();
                JunctionMarker jm = new JunctionMarker(id, rail, nodes.displayName(node), List.copyOf(connected));
                junctionMarkers.computeIfAbsent(rail.world(), k -> new ArrayList<>()).add(jm);
            });
        }
        Map<UUID, List<JunctionMarker>> immutableJunctions = new HashMap<>();
        junctionMarkers.forEach((w, list) -> immutableJunctions.put(w, List.copyOf(list)));

        return new Snapshot(
            Collections.unmodifiableMap(stationMarkers),
            Collections.unmodifiableMap(immutableLines),
            Collections.unmodifiableMap(immutableJunctions));
    }

    /** Generates a crisp 16x16 station marker icon for web-map adapters (Pl3xMap, squaremap, Dynmap). */
    public static BufferedImage createStationIcon() {
        BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            // Outer white ring for contrast on any map tile
            g.setColor(Color.WHITE);
            g.fill(new Ellipse2D.Double(1, 1, 14, 14));
            // Transit blue ring
            g.setColor(new Color(0x1D, 0x6F, 0xD6));
            g.setStroke(new BasicStroke(2.4f));
            g.draw(new Ellipse2D.Double(2.2, 2.2, 11.6, 11.6));
            // Inner warm copper/orange center dot matching rail lines
            g.setColor(new Color(0xC9, 0x6F, 0x35));
            g.fill(new Ellipse2D.Double(5.5, 5.5, 5, 5));
        } finally {
            g.dispose();
        }
        return img;
    }

    /** Encodes {@link #createStationIcon()} as PNG bytes for APIs expecting an InputStream (e.g. Dynmap). */
    public static InputStream createStationIconPngStream() {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            ImageIO.write(createStationIcon(), "png", out);
            return new ByteArrayInputStream(out.toByteArray());
        } catch (IOException e) {
            return null;
        }
    }

    public static String html(String s) {
        if (s == null) {
            return "";
        }
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
