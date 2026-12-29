package dev.openrail;

import java.util.List;
import java.util.UUID;

/**
 * A stretch of track between two nodes (stations or junctions), stored from node {@code a} to {@code b}
 * (a sorts before b). Built from the rails themselves by {@link RailTracer}.
 */
final class TrackEdge {

    /** Index 0 = no copper, then one slot per {@link OxidationState} in declaration order. */
    static final int TIERS = OxidationState.values().length + 1;

    final String id;
    final String a;
    final String b;
    final UUID world;
    final boolean portal;
    /** Portal tag (direct = same dimension, nether = cross-dimension); null for plain track edges. */
    final PortalKind portalKind;
    final String portalGroup;
    final double portalCostSeconds;
    List<PathMath.P> points;     // simplified; every point is a real rail block
    int railBlocks;              // rail blocks along the track, both ends included
    double travelBlocks;         // effective distance at top speed (see PathMath.travelBlocks)
    double[] travelByCopper;     // travelBlocks split by the copper found under the track
    Side exitA;                  // side of junction a this track leaves from (null if a is a station)
    Side exitB;                  // side of junction b this track leaves from (null if b is a station)
    Side armA;                   // which way the rail beside junction a leads on along this track (or null)
    Side armB;                   // ... and beside junction b
    boolean aToB;                // a cart can run along it from a to b
    boolean bToA;                // ... and from b to a (false past a one-way merge)

    TrackEdge(String id, String a, String b, UUID world) {
        this(id, a, b, world, false, null, 0.0);
    }

    private TrackEdge(String id, String a, String b, UUID world, boolean portal,
                      String portalGroup, double portalCostSeconds) {
        this.id = id;
        this.a = a;
        this.b = b;
        this.world = world;
        this.portal = portal;
        this.portalKind = portal ? kindOf(a, b) : null;
        this.portalGroup = portal ? (portalGroup == null || portalGroup.isEmpty() ? id : portalGroup) : null;
        this.portalCostSeconds = portal ? Math.max(0.05, portalCostSeconds) : 0.0;
        this.travelByCopper = new double[TIERS];
    }

    /**
     * Derives the portal tag from the two ends' worlds (encoded in the node ids): same world means a
     * direct portal, different worlds a nether portal. Applied at pair registration and whenever a
     * stored pair is rebuilt, so old data without a tag is backfilled automatically.
     */
    static PortalKind kindOf(String nodeA, String nodeB) {
        BlockKey a = TrackNodes.location(nodeA);
        BlockKey b = TrackNodes.location(nodeB);
        boolean sameWorld = a != null && b != null && a.world().equals(b.world());
        return PortalKind.of(sameWorld);
    }

    /** Creates a bidirectional portal special edge connecting a paired portal (any dimensions). */
    static TrackEdge portal(String id, String a, String b, double costSeconds) {
        return portal(id, id, a, b, costSeconds);
    }

    /**
     * Creates a bidirectional portal edge belonging to logical pair {@code portalGroup}
     * (shared by both lanes of a dual-track portal so routing cannot bounce across lanes of the same portal).
     */
    static TrackEdge portal(String id, String portalGroup, String a, String b, double costSeconds) {
        TrackEdge e = new TrackEdge(id, a, b, null, true, portalGroup, costSeconds);
        e.points = List.of();
        e.railBlocks = 0;
        e.travelBlocks = 0.0;
        e.aToB = true;
        e.bToA = true;
        return e;
    }

    void setGeometry(List<PathMath.P> simplified, int railBlocks, double[] travelByCopper) {
        this.points = List.copyOf(simplified);
        this.railBlocks = railBlocks;
        this.travelByCopper = travelByCopper.clone();
        double total = 0;
        for (double t : travelByCopper) {
            total += t;
        }
        this.travelBlocks = total;
    }

    boolean touches(String node) {
        return a.equals(node) || b.equals(node);
    }

    String other(String node) {
        return a.equals(node) ? b : a;
    }

    /** Side of {@code node} (one of this edge's ends) that this track leaves from, or null if it's a station. */
    Side exitAt(String node) {
        boolean fromA = a.equals(node);
        Side known = fromA ? exitA : exitB;
        if (known != null || !TrackNodes.isJunction(node) || points == null || points.size() < 2) {
            return known;
        }
        PathMath.P from = fromA ? points.getFirst() : points.getLast();
        PathMath.P to = fromA ? points.get(1) : points.get(points.size() - 2);
        return Side.dominant(to.x() - from.x(), to.z() - from.z());
    }

    /** Which way the rail beside junction {@code node} leads on along this track, or null if unknown. */
    Side armAt(String node) {
        return a.equals(node) ? armA : armB;
    }

    /** Seconds to ride this edge at top speed, given the copper under it and current copper settings. */
    double seconds(CopperSpeedSettings copper) {
        if (portal) {
            return portalCostSeconds;
        }
        double base = copper.baseMaxSpeed() * 20;
        double total = travelByCopper[0] / base;
        OxidationState[] states = OxidationState.values();
        for (int i = 0; i < states.length; i++) {
            double multiplier = copper.enabled() ? copper.multiplier(states[i]) : 1.0;
            total += travelByCopper[i + 1] / (base * multiplier);
        }
        return total;
    }

    /** Seconds to ride this edge at top speed, taking global cruise speed, cap, and copper into account. */
    double seconds(SpeedSettings speed) {
        if (portal) {
            return portalCostSeconds;
        }
        double total = travelByCopper[0] / speed.effectiveSpeedBps((OxidationState) null, null);
        OxidationState[] states = OxidationState.values();
        for (int i = 0; i < states.length; i++) {
            total += travelByCopper[i + 1] / speed.effectiveSpeedBps(states[i], null);
        }
        return total;
    }
}
