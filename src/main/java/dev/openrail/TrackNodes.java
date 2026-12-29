package dev.openrail;

/**
 * Network nodes: {@code station:<station rail block>}, {@code junction:<junction rail block>},
 * or {@code portal:<portal trigger rail block>}.
 */
final class TrackNodes {

    static final String STATION = "station:";
    static final String JUNCTION = "junction:";
    static final String PORTAL = "portal:";

    private final StationRegistry stations;
    private final JunctionRegistry junctions;
    private final PortalRegistry portals;

    TrackNodes(StationRegistry stations, JunctionRegistry junctions) {
        this(stations, junctions, null);
    }

    TrackNodes(StationRegistry stations, JunctionRegistry junctions, PortalRegistry portals) {
        this.stations = stations;
        this.junctions = junctions;
        this.portals = portals;
    }

    static String station(BlockKey rail) {
        return STATION + rail;
    }

    static String junction(BlockKey rail) {
        return JUNCTION + rail;
    }

    static String portal(BlockKey rail) {
        return PORTAL + rail;
    }

    static boolean isJunction(String node) {
        return node != null && node.startsWith(JUNCTION);
    }

    static boolean isPortal(String node) {
        return node != null && node.startsWith(PORTAL);
    }

    static BlockKey location(String node) {
        int colon = node.indexOf(':');
        return colon < 0 ? null : BlockKey.parse(node.substring(colon + 1));
    }

    boolean exists(String node) {
        BlockKey key = location(node);
        if (key == null) {
            return false;
        }
        if (node.startsWith(STATION)) {
            return stations.at(key) != null;
        }
        if (isPortal(node)) {
            PortalRegistry.PortalEndpoint ep = portals == null ? null : portals.at(key);
            return ep != null && ep.isRailPortal();
        }
        return isJunction(node) && junctions.isJunctionRail(key);
    }

    /** Human-readable name, e.g. "Mall", "Junction: Eastgate", "Portal: hub", or "Junction at 120, -40". */
    String displayName(String node) {
        BlockKey key = location(node);
        if (key == null) {
            return node;
        }
        if (node.startsWith(STATION)) {
            Station s = stations.at(key);
            return s != null ? s.name() : "Removed station";
        }
        if (isPortal(node)) {
            PortalRegistry.PortalEndpoint ep = portals == null ? null : portals.at(key);
            return ep != null ? "Portal: " + ep.id() : "Removed portal";
        }
        JunctionRegistry.Junction j = junctions.at(key);
        if (j == null) {
            return "Removed junction";
        }
        return j.label().isEmpty() ? "Junction at " + key.x() + ", " + key.z() : "Junction: " + j.label();
    }
}
