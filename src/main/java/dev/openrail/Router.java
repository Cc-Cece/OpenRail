package dev.openrail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

/**
 * Finds the quickest route between nodes with support for three {@link RouteMode} policies:
 * <ul>
 *   <li>{@link RouteMode#OVERWORLD}: disables all cross-dimension portal special edges.</li>
 *   <li>{@link RouteMode#AUTO}: allows cross-dimension portal edges and minimizes total travel time
 *       (rail time + traffic-side penalties + portal transfer cost).</li>
 *   <li>{@link RouteMode#NETHER}: forces a route that traverses at least one portal pair (using a
 *       3-stage state-space Dijkstra that forbids bouncing immediately back through the same portal pair).</li>
 * </ul>
 * Edge weights are top-speed travel times given speed settings &amp; copper under each block (actual track blocks
 * in both Overworld and Nether without 8x scaling), plus traffic-side preference penalties on multi-platform
 * stations and parallel tracks.
 */
final class Router {

    /** One step of a route: ride {@code edge} from {@code from} to {@code to}, leaving {@code from} by {@code exit}. */
    record Arc(TrackEdge edge, String from, String to, Side exit, boolean inferred) {
    }

    /** A route; {@code arcs} is empty when the origin is already a destination. */
    record Route(List<Arc> arcs, double seconds, double travelBlocks, double routingCost,
                 boolean usesInferred, int portalCount, double portalSeconds) {
        Route(List<Arc> arcs, double seconds, double travelBlocks, double routingCost) {
            this(arcs, seconds, travelBlocks, routingCost, false, 0, 0.0);
        }

        Route(List<Arc> arcs, double seconds, double travelBlocks, double routingCost, boolean usesInferred) {
            this(arcs, seconds, travelBlocks, routingCost, usesInferred, 0, 0.0);
        }

        boolean usesPortal() {
            return portalCount > 0;
        }
    }

    private static final int CACHE_SIZE = 4096;
    private static final Route NO_ROUTE = new Route(List.of(), -1, -1, -1, false, 0, 0.0);
    /** Costs this close are the same cost (floating-point noise). */
    private static final double EXACT = 1e-9;
    /** A near-tie is also capped at this fraction of the route's time, so short hops aren't swapped for detours. */
    private static final double TIE_FRACTION = 0.05;
    /** Max horizontal distance (blocks) to consider same-name station signs as sibling platforms of one station. */
    private static final double PLATFORM_CLUSTER_RADIUS = 64.0;
    /** Default wrong-side penalty per block on parallel double-track segments (equivalent travel seconds/block). */
    static final double DEFAULT_WRONG_SIDE_PENALTY_PER_BLOCK = 0.5;
    /** Default wrong-side penalty when departing/arriving at a multi-platform station (equivalent travel seconds). */
    static final double DEFAULT_PLATFORM_WRONG_SIDE_PENALTY = 5.0;

    private final Supplier<List<TrackEdge>> edgeSupplier;
    private final StationRegistry stations;
    private final SpeedSettings speed;
    private final TrafficSide trafficSide;
    private final double tieTolerance;
    private final double wrongSidePenaltyPerBlock;
    private final double platformWrongSidePenalty;
    private final double inferredReversePenalty;
    private RoutingSettings routingSettings = RoutingSettings.DEFAULTS;
    private final Map<String, Route> cache = new LinkedHashMap<>(256, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Route> eldest) {
            return size() > CACHE_SIZE;
        }
    };

    // compiled network (null until needed)
    private Compiled net;
    private int version;
    /** For benchmarking: false runs a plain one-direction search instead. */
    boolean bidirectional = true;
    /** Nodes settled by the most recent search (for benchmarking). */
    int lastSettled;

    private static final class Compiled {
        final Map<String, Integer> index = new HashMap<>();
        final List<String> names = new ArrayList<>();
        double[] x;
        double[] z;
        UUID[] world;
        final List<Arc> arcs = new ArrayList<>();
        int[] arcFrom;
        int[] arcTo;
        double[] arcWeight;
        boolean[] arcInferred;
        boolean[] arcPortal;
        byte[] arcPortalKind; // -1 rail; 0 direct portal; 1 nether portal
        int[] arcPortalId; // -1 for rail arcs; >= 0 shared by both directions of the same portal edge
        int[][] out;       // node -> all arc ids leaving it (real + inferred reverse)
        int[][] in;        // node -> all arc ids arriving at it (real + inferred reverse)
        int[][] outReal;   // node -> real (direct-traced) arc ids leaving it
        int[][] inReal;    // node -> real (direct-traced) arc ids arriving at it
        Object forward;    // reusable Search state (typed Object: Search is an inner class of Router)
        Object backward;

        int id(String node) {
            Integer i = index.get(node);
            if (i == null) {
                i = names.size();
                index.put(node, i);
                names.add(node);
            }
            return i;
        }
    }

    Router(TrackGraph graph, StationRegistry stations, SpeedSettings speed, TrafficSide trafficSide, double tieTolerance) {
        this(graph, stations, speed, trafficSide, tieTolerance,
            DEFAULT_WRONG_SIDE_PENALTY_PER_BLOCK, DEFAULT_PLATFORM_WRONG_SIDE_PENALTY);
    }

    Router(TrackGraph graph, StationRegistry stations, SpeedSettings speed, TrafficSide trafficSide,
           double tieTolerance, double wrongSidePenaltyPerBlock, double platformWrongSidePenalty) {
        this(() -> combineGraphEdges(graph), stations, speed, trafficSide, tieTolerance,
            wrongSidePenaltyPerBlock, platformWrongSidePenalty);
        graph.addListener(this::invalidate);
    }

    Router(Supplier<List<TrackEdge>> edgeSupplier, StationRegistry stations, SpeedSettings speed,
           TrafficSide trafficSide, double tieTolerance, double wrongSidePenaltyPerBlock,
           double platformWrongSidePenalty) {
        this.edgeSupplier = edgeSupplier;
        this.stations = stations;
        this.speed = speed;
        this.trafficSide = trafficSide == null ? TrafficSide.RIGHT : trafficSide;
        this.tieTolerance = sanitizeNonNegative(tieTolerance, 0.5);
        this.wrongSidePenaltyPerBlock = sanitizeNonNegative(wrongSidePenaltyPerBlock, DEFAULT_WRONG_SIDE_PENALTY_PER_BLOCK);
        this.platformWrongSidePenalty = sanitizeNonNegative(platformWrongSidePenalty, DEFAULT_PLATFORM_WRONG_SIDE_PENALTY);
        this.inferredReversePenalty = Math.max(100.0, this.platformWrongSidePenalty * 10.0);
        speed.copper().addListener(this::invalidate); // weights depend on copper settings
        if (stations != null) {
            stations.addListener(this::invalidate); // platform clusters affect traffic-side weights
        }
    }

    private static List<TrackEdge> combineGraphEdges(TrackGraph graph) {
        List<TrackEdge> physical = graph.edges();
        List<TrackEdge> portals = graph.portalEdges();
        if (portals.isEmpty()) {
            return physical;
        }
        List<TrackEdge> all = new ArrayList<>(physical.size() + portals.size());
        all.addAll(physical);
        all.addAll(portals);
        return all;
    }

    static double sanitizeNonNegative(double value, double defaultValue) {
        return Double.isFinite(value) && value >= 0.0 ? value : defaultValue;
    }

    /** Reads a non-negative double from config, warning and falling back to {@code defaultValue} on invalid/negative values. */
    static double readNonNegativeDouble(ConfigurationSection config, String path, double defaultValue, Logger log) {
        if (config == null || !config.contains(path)) {
            return defaultValue;
        }
        Object raw = config.get(path);
        double value;
        if (raw instanceof Number n) {
            value = n.doubleValue();
        } else if (raw instanceof String s) {
            try {
                value = Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                value = Double.NaN;
            }
        } else {
            value = Double.NaN;
        }
        if (!Double.isFinite(value) || value < 0.0) {
            if (log != null) {
                log.warning(path + " 配置值无效（" + raw + "），必须为非负数，已回退默认值 " + defaultValue);
            }
            return defaultValue;
        }
        return value;
    }

    double wrongSidePenaltyPerBlock() {
        return wrongSidePenaltyPerBlock;
    }

    double platformWrongSidePenalty() {
        return platformWrongSidePenalty;
    }

    /** Global portal policy (prefer/force + cost factor); changing it invalidates cached routes. */
    void setRoutingSettings(RoutingSettings settings) {
        this.routingSettings = settings == null ? RoutingSettings.DEFAULTS : settings;
        invalidate();
    }

    RoutingSettings routingSettings() {
        return routingSettings;
    }

    void invalidate() {
        net = null;
        cache.clear();
        version++;
    }

    /** Goes up whenever the network or weights change, so callers can tell a stale answer from a current one. */
    int version() {
        return version;
    }

    TrafficSide trafficSide() {
        return trafficSide;
    }

    /** For benchmarking: forget cached answers but keep the compiled network. */
    void invalidateCacheOnly() {
        cache.clear();
    }

    private Compiled compile() {
        Compiled c = new Compiled();
        for (TrackEdge e : edgeSupplier.get()) {
            // Every ARRIVED edge proves bidirectional rail connectivity; when one direction lacks a direct trace,
            // add its reverse as an inferred fallback arc (only used when no real-traced route exists).
            addArc(c, e, e.a, e.b, !e.aToB);
            addArc(c, e, e.b, e.a, !e.bToA);
        }
        int n = c.names.size();
        c.x = new double[n];
        c.z = new double[n];
        c.world = new UUID[n];
        for (int i = 0; i < n; i++) {
            BlockKey k = TrackNodes.location(c.names.get(i));
            c.x[i] = k == null ? 0 : k.x();
            c.z[i] = k == null ? 0 : k.z();
            c.world[i] = k == null ? null : k.world();
        }
        int m = c.arcs.size();
        c.arcFrom = new int[m];
        c.arcTo = new int[m];
        c.arcWeight = new double[m];
        c.arcInferred = new boolean[m];
        c.arcPortal = new boolean[m];
        c.arcPortalKind = new byte[m];
        Arrays.fill(c.arcPortalKind, (byte) -1);
        c.arcPortalId = new int[m];
        Arrays.fill(c.arcPortalId, -1);

        int[] outCount = new int[n];
        int[] inCount = new int[n];
        int[] outRealCount = new int[n];
        int[] inRealCount = new int[n];
        Map<String, Integer> portalEdgeIds = new HashMap<>();
        List<ParallelTrackPenalty.OrientedTrack> orientedArcs = new ArrayList<>(m);
        int[] orientedToArc = new int[m];
        int orientedCount = 0;

        for (int a = 0; a < m; a++) {
            Arc arc = c.arcs.get(a);
            int fromId = c.index.get(arc.from());
            int toId = c.index.get(arc.to());
            c.arcFrom[a] = fromId;
            c.arcTo[a] = toId;
            c.arcInferred[a] = arc.inferred();
            TrackEdge edge = arc.edge();
            c.arcPortal[a] = edge.portal;
            if (edge.portal) {
                c.arcPortalKind[a] = (byte) (edge.portalKind == PortalKind.NETHER ? 1 : 0);
                String groupKey = edge.portalGroup != null ? edge.portalGroup : edge.id;
                c.arcPortalId[a] = portalEdgeIds.computeIfAbsent(groupKey, k -> portalEdgeIds.size());
                c.arcWeight[a] = Math.max(0.05, edge.seconds(speed));
            } else {
                double baseWeight = Math.max(0.05, edge.seconds(speed));
                double sidePenalty = platformSidePenalty(arc.from(), edge, true)
                    + platformSidePenalty(arc.to(), edge, false);
                c.arcWeight[a] = baseWeight + sidePenalty + (arc.inferred() ? inferredReversePenalty : 0.0);
                List<PathMath.P> pts = orientedPoints(edge, arc.from(), c.x[fromId], c.z[fromId], c.x[toId], c.z[toId]);
                double segmentBlocks = edge.travelBlocks > 0.0 ? edge.travelBlocks : Math.max(0.0, edge.railBlocks - 1);
                orientedArcs.add(new ParallelTrackPenalty.OrientedTrack(
                    edge.id, edge.world, pts, segmentBlocks, arc.inferred()));
                orientedToArc[orientedCount++] = a;
            }
            outCount[fromId]++;
            inCount[toId]++;
            if (!arc.inferred()) {
                outRealCount[fromId]++;
                inRealCount[toId]++;
            }
        }
        // Pair parallel double-track segments (non-portal rail arcs only) and accumulate wrong-side penalties.
        if (orientedCount > 0) {
            double[] parallelPenalties = ParallelTrackPenalty.computePenalties(
                orientedArcs, trafficSide, wrongSidePenaltyPerBlock);
            for (int i = 0; i < orientedCount; i++) {
                c.arcWeight[orientedToArc[i]] += parallelPenalties[i];
            }
        }
        c.out = new int[n][];
        c.in = new int[n][];
        c.outReal = new int[n][];
        c.inReal = new int[n][];
        for (int i = 0; i < n; i++) {
            c.out[i] = new int[outCount[i]];
            c.in[i] = new int[inCount[i]];
            c.outReal[i] = new int[outRealCount[i]];
            c.inReal[i] = new int[inRealCount[i]];
        }
        Arrays.fill(outCount, 0);
        Arrays.fill(inCount, 0);
        Arrays.fill(outRealCount, 0);
        Arrays.fill(inRealCount, 0);
        for (int a = 0; a < m; a++) {
            int fromId = c.arcFrom[a];
            int toId = c.arcTo[a];
            c.out[fromId][outCount[fromId]++] = a;
            c.in[toId][inCount[toId]++] = a;
            if (!c.arcInferred[a]) {
                c.outReal[fromId][outRealCount[fromId]++] = a;
                c.inReal[toId][inRealCount[toId]++] = a;
            }
        }
        return c;
    }

    private static List<PathMath.P> orientedPoints(TrackEdge edge, String fromNode,
                                                   double fromX, double fromZ, double toX, double toZ) {
        if (edge.points != null && edge.points.size() >= 2) {
            return fromNode.equals(edge.a) ? edge.points : edge.points.reversed();
        }
        return List.of(
            new PathMath.P((int) Math.round(fromX), 0, (int) Math.round(fromZ)),
            new PathMath.P((int) Math.round(toX), 0, (int) Math.round(toZ)));
    }

    /**
     * Penalty when leaving or arriving at a multi-platform station on the wrong traffic side.
     * Returns 0 for single-platform stations, junctions, tandem platforms, portals, or the preferred side.
     */
    private double platformSidePenalty(String node, TrackEdge edge, boolean leaving) {
        if (platformWrongSidePenalty <= 0.0 || stations == null || edge.portal || !node.startsWith(TrackNodes.STATION)
            || edge.points == null || edge.points.size() < 2) {
            return 0.0;
        }
        BlockKey loc = TrackNodes.location(node);
        Station station = loc == null ? null : stations.at(loc);
        if (station == null) {
            return 0.0;
        }
        List<Station> cluster = stations.clusterPlatforms(station, PLATFORM_CLUSTER_RADIUS);
        if (cluster.size() < 2) {
            return 0.0;
        }
        double cx = 0;
        double cz = 0;
        for (Station s : cluster) {
            cx += s.location().x();
            cz += s.location().z();
        }
        cx /= cluster.size();
        cz /= cluster.size();
        double ox = station.location().x() - cx;
        double oz = station.location().z() - cz;

        List<PathMath.P> pts = edge.points;
        int n = pts.size();
        boolean isA = node.equals(edge.a);
        PathMath.P from;
        PathMath.P to;
        if (leaving) {
            from = isA ? pts.getFirst() : pts.getLast();
            to = isA ? pts.get(1) : pts.get(n - 2);
        } else {
            from = isA ? pts.get(1) : pts.get(n - 2);
            to = isA ? pts.getFirst() : pts.getLast();
        }
        double score = trafficSide.sideScore(to.x() - from.x(), to.z() - from.z(), ox, oz);
        return score < -0.1 ? platformWrongSidePenalty : 0.0;
    }

    private static boolean isExcludedEdge(TrackEdge edge, String excludedEdgeId) {
        return excludedEdgeId.equals(edge.id)
            || (edge.portalGroup != null && excludedEdgeId.equals(edge.portalGroup));
    }

    private static void addArc(Compiled c, TrackEdge e, String from, String to, boolean inferred) {
        c.id(from);
        c.id(to);
        c.arcs.add(new Arc(e, from, to, e.exitAt(from), inferred));
    }

    /**
     * Quickest same-dimension route ({@link RouteMode#OVERWORLD}) from {@code origin} to any of {@code targets},
     * never leaving the origin by {@code noExit}, or null if no track leads there.
     */
    Route find(String origin, Side noExit, Collection<String> targets) {
        return find(origin, noExit, targets, RouteMode.NORMAL, null);
    }

    /**
     * Quickest route from {@code origin} to any of {@code targets} under {@code mode}.
     */
    Route find(String origin, Side noExit, Collection<String> targets, RouteMode mode) {
        return find(origin, noExit, targets, mode, null);
    }

    /**
     * Quickest route from {@code origin} to any of {@code targets} under {@code mode}, optionally excluding a
     * specific portal edge ID (e.g. to prevent reversing back through the portal just exited).
     */
    Route find(String origin, Side noExit, Collection<String> targets, RouteMode mode, String excludedEdgeId) {
        if (targets == null || targets.isEmpty()) {
            return null;
        }
        if (targets.contains(origin)) {
            return new Route(List.of(), 0, 0, 0, false, 0, 0.0);
        }
        RouteMode effectiveMode = mode == null ? RouteMode.NORMAL : mode;
        String key = origin + '|' + noExit + '|' + effectiveMode.id()
            + '|' + routingSettings.portalMode() + '|' + routingSettings.portalCostFactor()
            + '|' + (excludedEdgeId == null ? "" : excludedEdgeId)
            + '|' + new TreeSet<>(targets);
        Route cached = cache.get(key);
        if (cached != null) {
            return cached == NO_ROUTE ? null : cached;
        }
        if (net == null) {
            net = compile();
        }
        Route route;
        if (effectiveMode.isPortalTier() && routingSettings.isForce()) {
            route = searchForcedPortal(net, origin, noExit, targets, false, effectiveMode, excludedEdgeId);
            if (route == null) {
                route = searchForcedPortal(net, origin, noExit, targets, true, effectiveMode, excludedEdgeId);
            }
        } else {
            // prefer portal tiers: discount portal-edge cost so routes lean through portals;
            // normal/auto search at face value (auto = fastest by estimated time).
            double portalFactor = effectiveMode.isPortalTier()
                ? routingSettings.portalCostFactor() : 1.0;
            route = search(net, origin, noExit, targets, false, effectiveMode, portalFactor, excludedEdgeId);
            if (route == null) {
                route = search(net, origin, noExit, targets, true, effectiveMode, portalFactor, excludedEdgeId);
            }
        }
        cache.put(key, route == null ? NO_ROUTE : route);
        return route;
    }

    /**
     * Per-direction search state over node ids. Arrays are sized to the network once and reused: only
     * the entries a search touched are reset afterwards, so a search costs what it explores.
     */
    private final class Search {
        final double[] dist;
        final double[] dev;
        final int[] parent;      // arc id used to reach the node (forward: arriving; backward: leaving)
        final boolean[] settled;
        final Heap heap;
        private int[] touched;
        private int touchedCount;

        Search(int n) {
            dist = new double[n];
            dev = new double[n];
            parent = new int[n];
            settled = new boolean[n];
            Arrays.fill(dist, Double.POSITIVE_INFINITY);
            Arrays.fill(parent, -1);
            heap = new Heap(Math.max(16, n));
            touched = new int[Math.max(16, n)];
        }

        private void touch(int node) {
            if (dist[node] == Double.POSITIVE_INFINITY) {
                if (touchedCount == touched.length) {
                    touched = Arrays.copyOf(touched, touchedCount * 2);
                }
                touched[touchedCount++] = node;
            }
        }

        void reset() {
            for (int i = 0; i < touchedCount; i++) {
                int node = touched[i];
                dist[node] = Double.POSITIVE_INFINITY;
                dev[node] = 0;
                parent[node] = -1;
                settled[node] = false;
            }
            touchedCount = 0;
            heap.clear();
        }

        void seed(int node) {
            touch(node);
            dist[node] = 0;
            heap.push(0, 0, node);
        }

        /** Cost of the cheapest unsettled node waiting, discarding stale heap entries. */
        double top() {
            while (!heap.isEmpty()) {
                int node = heap.peekNode();
                if (settled[node] || heap.peekCost() > dist[node] + 1e-9) {
                    heap.pop();
                    continue;
                }
                return heap.peekCost();
            }
            return Double.POSITIVE_INFINITY;
        }

        void relax(int node, double cost, double d, int arc) {
            if (settled[node]) {
                return;
            }
            double current = dist[node];
            if (cost < current - EXACT || (cost <= current + EXACT && d < dev[node])) {
                touch(node);
                dist[node] = cost;
                dev[node] = d;
                parent[node] = arc;
                heap.push(cost, d, node);
            }
        }
    }

    private Route search(Compiled c, String originName, Side noExit, Collection<String> targetNames,
                         boolean allowInferred, RouteMode mode, double portalFactor, String excludedEdgeId) {
        Integer originId = c.index.get(originName);
        if (originId == null) {
            return null;
        }
        int origin = originId;
        int n = c.names.size();
        List<Integer> targets = new ArrayList<>();
        for (String t : targetNames) {
            Integer id = c.index.get(t);
            if (id != null) {
                targets.add(id);
            }
        }
        if (targets.isEmpty()) {
            return null;
        }
        // Compass line only applies when origin and nearest target share the same world.
        int nearest = targets.getFirst();
        boolean sameWorldCompass = Objects.equals(c.world[origin], c.world[nearest]);
        for (int t : targets) {
            if (Objects.equals(c.world[origin], c.world[t])) {
                if (!sameWorldCompass || Math.hypot(c.x[t] - c.x[origin], c.z[t] - c.z[origin])
                    < Math.hypot(c.x[nearest] - c.x[origin], c.z[nearest] - c.z[origin])) {
                    nearest = t;
                    sameWorldCompass = true;
                }
            }
        }
        double dirX = sameWorldCompass ? c.x[nearest] - c.x[origin] : 0.0;
        double dirZ = sameWorldCompass ? c.z[nearest] - c.z[origin] : 0.0;
        double dirLen = sameWorldCompass ? Math.hypot(dirX, dirZ) : 0.0;

        if (c.forward == null) {
            c.forward = new Search(n);
            c.backward = new Search(n);
        }
        Search fwd = (Search) c.forward;
        Search bwd = (Search) c.backward;
        fwd.reset();
        bwd.reset();
        lastSettled = 0;
        fwd.seed(origin);
        for (int t : targets) {
            bwd.seed(t);
        }
        double best = Double.POSITIVE_INFINITY;
        Set<Integer> meetings = new LinkedHashSet<>();
        int[][] outAdj = allowInferred ? c.out : c.outReal;
        int[][] inAdj = allowInferred ? c.in : c.inReal;

        while (true) {
            double topF = fwd.top();
            double topB = bwd.top();
            if (topF == Double.POSITIVE_INFINITY || topB == Double.POSITIVE_INFINITY
                || topF + topB >= best + tolerance(best)) {
                break;
            }
            boolean forward = !bidirectional || topF <= topB;
            Search s = forward ? fwd : bwd;
            Search other = forward ? bwd : fwd;
            int u = s.heap.peekNode();
            double cost = s.heap.peekCost();
            s.heap.pop();
            s.settled[u] = true;
            lastSettled++;
            for (int a : forward ? outAdj[u] : inAdj[u]) {
                if (c.arcPortal[a] && !mode.allowsPortalKind(kindOf(c, a))) {
                    continue;
                }
                if (excludedEdgeId != null && isExcludedEdge(c.arcs.get(a).edge(), excludedEdgeId)) {
                    continue;
                }
                if (c.arcFrom[a] == origin && noExit != null && noExit == c.arcs.get(a).exit()) {
                    continue;
                }
                int next = forward ? c.arcTo[a] : c.arcFrom[a];
                double arcDev = (c.arcPortal[a] || !sameWorldCompass || !Objects.equals(c.world[u], c.world[origin]))
                    ? 0.0
                    : deviation(c, a, dirX, dirZ, dirLen);
                double arcCost = c.arcPortal[a] ? c.arcWeight[a] * portalFactor : c.arcWeight[a];
                s.relax(next, cost + arcCost, arcDev, a);
                double total = s.dist[next] + other.dist[next];
                if (total == Double.POSITIVE_INFINITY) {
                    continue;
                }
                meetings.add(next);
                best = Math.min(best, total);
            }
        }
        int meet = -1;
        double meetTotal = Double.POSITIVE_INFINITY;
        double meetAlignment = Double.POSITIVE_INFINITY;
        for (int node : meetings) {
            double total = fwd.dist[node] + bwd.dist[node];
            if (total > best + tolerance(best)) {
                continue;
            }
            double alignment = fwd.dev[node] + bwd.dev[node];
            if (alignment < meetAlignment - EXACT || (alignment <= meetAlignment + EXACT && total < meetTotal)) {
                meet = node;
                meetTotal = total;
                meetAlignment = alignment;
            }
        }
        if (meet < 0) {
            return null;
        }
        List<Arc> route = new ArrayList<>();
        for (int node = meet; node != origin; ) {
            int a = fwd.parent[node];
            route.add(c.arcs.get(a));
            node = c.arcFrom[a];
        }
        Collections.reverse(route);
        for (int node = meet; !targets.contains(node); ) {
            int a = bwd.parent[node];
            route.add(c.arcs.get(a));
            node = c.arcTo[a];
        }
        return buildRoute(route, meetTotal);
    }

    /**
     * Exact 3-stage state-space Dijkstra for {@link RouteMode#NETHER} (passes through at least one portal edge):
     * <ul>
     *   <li>Stage 0: before crossing any portal edge.</li>
     *   <li>Stage 1: crossed one portal edge (identified by {@code entryPortalId}); each node settles at most
     *       2 distinct {@code entryPortalId}s so any exit portal {@code q != entryPortalId} finds the exact global
     *       optimum without ever allowing a degenerate same-portal bounce ({@code P -> P}).</li>
     *   <li>Stage 2: crossed a second distinct portal edge (e.g. Overworld -> Nether -> Overworld).</li>
     * </ul>
     * Any target reached in Stage 1 or Stage 2 is accepted:
     * <ul>
     *   <li>For same-world direct portals ({@code A -> P1_A ==P1==> P1_B -> B}), Stage 1 reaches {@code B}
     *       directly across 1 portal edge without bouncing.</li>
     *   <li>For cross-world portals ({@code Overworld -> Nether}), Stage 1 reaches targets in the other world,
     *       while returning to the origin world requires crossing a second distinct portal into Stage 2 because
     *       bouncing back via {@code entryPortalId} is forbidden.</li>
     * </ul>
     */
    private Route searchForcedPortal(Compiled c, String originName, Side noExit, Collection<String> targetNames,
                               boolean allowInferred, RouteMode mode, String excludedEdgeId) {
        Integer originId = c.index.get(originName);
        if (originId == null) {
            return null;
        }
        int origin = originId;
        int n = c.names.size();
        boolean[] isTarget = new boolean[n];
        int targetCount = 0;
        for (String t : targetNames) {
            Integer id = c.index.get(t);
            if (id != null && !isTarget[id]) {
                isTarget[id] = true;
                targetCount++;
            }
        }
        if (targetCount == 0) {
            return null;
        }

        int[][] outAdj = allowInferred ? c.out : c.outReal;
        boolean[] settled0 = new boolean[n];
        int[] settled1Count = new int[n];
        int[] settled1PortalA = new int[n];
        Arrays.fill(settled1PortalA, -1);
        boolean[] settled2 = new boolean[n];

        // Append-only search states for exact path reconstruction without parent-pointer overwriting.
        int cap = Math.max(64, n * 2);
        int[] stNode = new int[cap];
        byte[] stStage = new byte[cap];
        int[] stEntryPortal = new int[cap];
        int[] stPrev = new int[cap];
        int[] stViaArc = new int[cap];
        int stCount = 0;

        stNode[0] = origin;
        stStage[0] = 0;
        stEntryPortal[0] = -1;
        stPrev[0] = -1;
        stViaArc[0] = -1;
        stCount = 1;

        Heap heap = new Heap(Math.max(32, n));
        heap.push(0.0, 0.0, 0);
        lastSettled = 0;

        int bestGoalState = -1;
        double bestGoalCost = Double.POSITIVE_INFINITY;

        while (!heap.isEmpty()) {
            double cost = heap.peekCost();
            int sid = heap.peekNode();
            heap.pop();

            if (cost > bestGoalCost + EXACT) {
                break;
            }

            int u = stNode[sid];
            int stage = stStage[sid];
            int entryPortal = stEntryPortal[sid];

            if (stage == 0) {
                if (settled0[u]) {
                    continue;
                }
                settled0[u] = true;
            } else if (stage == 1) {
                int count = settled1Count[u];
                if (count >= 2 || (count == 1 && settled1PortalA[u] == entryPortal)) {
                    continue;
                }
                if (count == 0) {
                    settled1PortalA[u] = entryPortal;
                    settled1Count[u] = 1;
                } else {
                    settled1Count[u] = 2;
                }
            } else {
                if (settled2[u]) {
                    continue;
                }
                settled2[u] = true;
            }
            lastSettled++;

            boolean validGoal = isTarget[u] && stage >= 1;
            if (validGoal) {
                if (cost < bestGoalCost) {
                    bestGoalCost = cost;
                    bestGoalState = sid;
                }
                continue;
            }

            for (int a : outAdj[u]) {
                if (c.arcPortal[a] && !mode.allowsPortalKind(kindOf(c, a))) {
                    continue;
                }
                if (stage == 0 && u == origin && noExit != null && noExit == c.arcs.get(a).exit()) {
                    continue;
                }
                if (excludedEdgeId != null && isExcludedEdge(c.arcs.get(a).edge(), excludedEdgeId)) {
                    continue;
                }
                int next = c.arcTo[a];
                int pId = c.arcPortalId[a];
                int nextStage;
                int nextEntryPortal;
                if (pId < 0) {
                    nextStage = stage;
                    nextEntryPortal = entryPortal;
                } else if (stage == 0) {
                    nextStage = 1;
                    nextEntryPortal = pId;
                } else if (stage == 1) {
                    if (pId == entryPortal) {
                        continue; // forbid immediate bounce back through the same portal pair
                    }
                    nextStage = 2;
                    nextEntryPortal = -1;
                } else {
                    nextStage = 2;
                    nextEntryPortal = -1;
                }

                // Prune already-settled target states.
                if (nextStage == 0 && settled0[next]) {
                    continue;
                }
                if (nextStage == 1) {
                    int cnt = settled1Count[next];
                    if (cnt >= 2 || (cnt == 1 && settled1PortalA[next] == nextEntryPortal)) {
                        continue;
                    }
                }
                if (nextStage == 2 && settled2[next]) {
                    continue;
                }

                double nextCost = cost + c.arcWeight[a];
                if (nextCost > bestGoalCost + EXACT) {
                    continue;
                }

                if (stCount == stNode.length) {
                    int newCap = stNode.length * 2;
                    stNode = Arrays.copyOf(stNode, newCap);
                    stStage = Arrays.copyOf(stStage, newCap);
                    stEntryPortal = Arrays.copyOf(stEntryPortal, newCap);
                    stPrev = Arrays.copyOf(stPrev, newCap);
                    stViaArc = Arrays.copyOf(stViaArc, newCap);
                }
                int child = stCount++;
                stNode[child] = next;
                stStage[child] = (byte) nextStage;
                stEntryPortal[child] = nextEntryPortal;
                stPrev[child] = sid;
                stViaArc[child] = a;
                heap.push(nextCost, 0.0, child);
            }
        }

        if (bestGoalState < 0) {
            return null;
        }
        List<Arc> route = new ArrayList<>();
        for (int cur = bestGoalState; cur != 0; cur = stPrev[cur]) {
            route.add(c.arcs.get(stViaArc[cur]));
        }
        Collections.reverse(route);
        return buildRoute(route, bestGoalCost);
    }

    private static PortalKind kindOf(Compiled c, int arc) {
        return c.arcPortalKind[arc] == 1 ? PortalKind.NETHER : PortalKind.DIRECT;
    }

    private Route buildRoute(List<Arc> route, double routingCost) {
        double seconds = 0.0;
        double blocks = 0.0;
        boolean usesInferred = false;
        int portalCount = 0;
        double portalSeconds = 0.0;
        for (Arc arc : route) {
            double edgeSec = Math.max(0.05, arc.edge().seconds(speed));
            seconds += edgeSec;
            blocks += arc.edge().travelBlocks;
            if (arc.inferred()) {
                usesInferred = true;
            }
            if (arc.edge().portal) {
                portalCount++;
                portalSeconds += edgeSec;
            }
        }
        return new Route(List.copyOf(route), seconds, blocks, routingCost, usesInferred, portalCount, portalSeconds);
    }

    /** How much slower than the quickest ({@code best} seconds) a route may be and still count as tied with it. */
    private double tolerance(double best) {
        return best == Double.POSITIVE_INFINITY ? 0 : Math.min(tieTolerance, best * TIE_FRACTION);
    }

    /** Angle (radians, 0..pi) between an arc's direction of travel and the origin-to-destination line. */
    private static double deviation(Compiled c, int arc, double dirX, double dirZ, double dirLen) {
        double ax = c.x[c.arcTo[arc]] - c.x[c.arcFrom[arc]];
        double az = c.z[c.arcTo[arc]] - c.z[c.arcFrom[arc]];
        double len = Math.hypot(ax, az) * dirLen;
        if (len < 1e-9) {
            return 0;
        }
        return Math.acos(Math.max(-1, Math.min(1, (ax * dirX + az * dirZ) / len)));
    }

    /** Binary min-heap of (cost, deviation, node), ordered by cost then deviation. */
    private static final class Heap {
        private double[] cost;
        private double[] dev;
        private int[] node;
        private int size;

        Heap(int capacity) {
            cost = new double[capacity];
            dev = new double[capacity];
            node = new int[capacity];
        }

        boolean isEmpty() {
            return size == 0;
        }

        void clear() {
            size = 0;
        }

        double peekCost() {
            return cost[0];
        }

        int peekNode() {
            return node[0];
        }

        void push(double c, double d, int n) {
            if (size == cost.length) {
                cost = Arrays.copyOf(cost, size * 2);
                dev = Arrays.copyOf(dev, size * 2);
                node = Arrays.copyOf(node, size * 2);
            }
            int i = size++;
            while (i > 0) {
                int p = (i - 1) >>> 1;
                if (!less(c, d, cost[p], dev[p])) {
                    break;
                }
                cost[i] = cost[p];
                dev[i] = dev[p];
                node[i] = node[p];
                i = p;
            }
            cost[i] = c;
            dev[i] = d;
            node[i] = n;
        }

        void pop() {
            size--;
            if (size == 0) {
                return;
            }
            double c = cost[size];
            double d = dev[size];
            int n = node[size];
            int i = 0;
            while (true) {
                int l = 2 * i + 1;
                if (l >= size) {
                    break;
                }
                int r = l + 1;
                int m = r < size && less(cost[r], dev[r], cost[l], dev[l]) ? r : l;
                if (!less(cost[m], dev[m], c, d)) {
                    break;
                }
                cost[i] = cost[m];
                dev[i] = dev[m];
                node[i] = node[m];
                i = m;
            }
            cost[i] = c;
            dev[i] = d;
            node[i] = n;
        }

        private static boolean less(double c1, double d1, double c2, double d2) {
            return c1 < c2 || (c1 == c2 && d1 < d2);
        }
    }
}
