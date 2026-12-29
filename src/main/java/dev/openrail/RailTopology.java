package dev.openrail;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import org.bukkit.World;

/**
 * Schematic transit-map topology builder, layout engine, long-segment break classifier, and canvas size advisor
 * for {@code /railmap wall}.
 *
 * <p>Key rules:
 * <ul>
 *   <li>Stations sharing the same normalized name are merged into a single logical station node.</li>
 *   <li>Intermediate junctions and portals are contracted into direct station-to-station connections;
 *       connections passing through a paired portal or Nether track are flagged as {@code netherSegment}.</li>
 *   <li>The main axis ({@link MainAxis#NORTH_SOUTH} vs {@link MainAxis#EAST_WEST}) is chosen by comparing the
 *       station coordinate span along Z vs X.</li>
 *   <li>The longest simple path (trunk) is straightened with uniform station spacing; branches extend
 *       perpendicularly left/right (or up/down) according to their coordinate offset relative to the trunk.</li>
 *   <li>Edges whose actual distance exceeds {@code breakThreshold} are marked broken so the renderer draws
 *       the red double-slash break symbol and {@code 约 N 格} annotation.</li>
 *   <li>Stations with topology degree &ge; 3 or connected to a Nether segment are marked as transfer hubs
 *       (rendered as double concentric circles).</li>
 * </ul>
 */
public final class RailTopology {

    public static final int TILE_SIZE = 128;
    public static final int MIN_AUTO_COLS = 2;
    public static final int MIN_AUTO_ROWS = 2;
    public static final int MAX_AUTO_COLS = 8;
    public static final int MAX_AUTO_ROWS = 8;
    public static final int MAX_MANUAL_AXIS = 16;
    public static final int MAX_MANUAL_TILES = 100;

    static final double IDEAL_PX_PER_STEP = 76.0;
    static final double MIN_READABLE_PX_PER_STEP = 42.0;
    static final int TITLE_HEIGHT_PX = 34;
    static final int MARGIN_X_PX = 44;
    static final int MARGIN_Y_PX = 34;

    private static final int EXACT_TRUNK_LIMIT = 20;

    public enum MainAxis {
        /** Z span >= X span: vertical trunk (North up, South down), horizontal branches (West left, East right). */
        NORTH_SOUTH,
        /** X span > Z span: horizontal trunk (West left, East right), vertical branches (North up, South down). */
        EAST_WEST
    }

    /** A merged logical station in world coordinates. */
    public record LogicalStation(String key, String name, double x, double z, boolean netherOnly, int platformCount) {
    }

    /** A contracted connection between two distinct logical stations. */
    public record RawLink(String keyA, String keyB, int actualDistanceBlocks, boolean netherSegment) {
        public RawLink {
            if (keyA.compareTo(keyB) > 0) {
                String tmp = keyA;
                keyA = keyB;
                keyB = tmp;
            }
            actualDistanceBlocks = Math.max(0, actualDistanceBlocks);
        }
    }

    /** Positioned station node in normalized 2D schematic grid coordinates. */
    public record LayoutNode(String key, String name, int gridX, int gridY,
                             boolean onTrunk, boolean transfer, boolean netherOnly,
                             int branchIndex, int labelSideHint) {
    }

    /** Connection between two laid-out station nodes. */
    public record LayoutEdge(String keyA, String keyB, int actualDistanceBlocks,
                             boolean netherSegment, boolean broken, boolean onTrunk, int lineIndex) {
        public String breakLabel() {
            return "约 " + actualDistanceBlocks + " 格";
        }
    }

    /** Complete schematic layout ready for rendering or sizing. */
    public record Layout(MainAxis mainAxis, List<LayoutNode> nodes, List<LayoutEdge> edges,
                         int gridWidthUnits, int gridHeightUnits, int breakThreshold) {
        public Map<String, LayoutNode> nodeByKey() {
            Map<String, LayoutNode> map = new LinkedHashMap<>();
            for (LayoutNode n : nodes) {
                map.put(n.key(), n);
            }
            return map;
        }
    }

    /** Result of auto-size recommendation or manual-size readability evaluation. */
    public record SizeAdvice(int recommendedCols, int recommendedRows,
                             boolean requestedTooSmall, double minPixelsPerStep) {
    }

    private RailTopology() {
    }

    // --- Extraction from live registries -----------------------------------------------------

    /**
     * Builds a schematic layout from the live registries and track graph.
     *
     * @param worldEnvLookup maps a world UUID to its {@link World.Environment} (may return null if unloaded)
     */
    public static Layout buildFromNetwork(StationRegistry stations, PortalRegistry portals, TrackGraph graph,
                                          Function<UUID, World.Environment> worldEnvLookup, int breakThreshold) {
        List<Station> allStations = stations == null ? List.of() : stations.all();
        List<TrackEdge> trackEdges = graph == null ? List.of() : graph.edges();
        List<TrackEdge> portalEdges = portals == null ? List.of() : portals.buildPortalEdges(1.0);
        return buildFromRawRegistries(allStations, trackEdges, portalEdges, worldEnvLookup, breakThreshold);
    }

    /** Testable entry point accepting raw lists of stations, track edges, and portal edges. */
    static Layout buildFromRawRegistries(Collection<Station> allStations, Collection<TrackEdge> trackEdges,
                                         Collection<TrackEdge> portalEdges,
                                         Function<UUID, World.Environment> worldEnvLookup, int breakThreshold) {
        Map<String, List<Station>> byKey = new LinkedHashMap<>();
        List<Station> sortedStations = new ArrayList<>(allStations == null ? List.of() : allStations);
        sortedStations.sort(Comparator.comparing(Station::key).thenComparing(s -> s.rail().toString()));
        for (Station s : sortedStations) {
            byKey.computeIfAbsent(s.key(), k -> new ArrayList<>()).add(s);
        }

        // Merge same-name platforms into logical stations.
        Map<String, LogicalStation> logicalByKey = new LinkedHashMap<>();
        Map<String, String> nodeToStationKey = new HashMap<>();
        for (Map.Entry<String, List<Station>> entry : byKey.entrySet()) {
            String key = entry.getKey();
            List<Station> platforms = entry.getValue();
            List<Station> surfacePlatforms = new ArrayList<>();
            for (Station p : platforms) {
                nodeToStationKey.put(TrackNodes.station(p.rail()), key);
                World.Environment env = worldEnvLookup == null ? null : worldEnvLookup.apply(p.rail().world());
                if (env != World.Environment.NETHER) {
                    surfacePlatforms.add(p);
                }
            }
            List<Station> coordSource = surfacePlatforms.isEmpty() ? platforms : surfacePlatforms;
            double sumX = 0;
            double sumZ = 0;
            for (Station p : coordSource) {
                sumX += p.rail().x();
                sumZ += p.rail().z();
            }
            double avgX = sumX / coordSource.size();
            double avgZ = sumZ / coordSource.size();
            boolean netherOnly = surfacePlatforms.isEmpty();
            logicalByKey.put(key, new LogicalStation(
                key, platforms.getFirst().name(), avgX, avgZ, netherOnly, platforms.size()));
        }

        // Build full node adjacency over track edges + portal edges.
        Map<String, List<TrackEdge>> adj = new HashMap<>();
        if (trackEdges != null) {
            for (TrackEdge e : trackEdges) {
                adj.computeIfAbsent(e.a, k -> new ArrayList<>()).add(e);
                adj.computeIfAbsent(e.b, k -> new ArrayList<>()).add(e);
            }
        }
        if (portalEdges != null) {
            for (TrackEdge e : portalEdges) {
                adj.computeIfAbsent(e.a, k -> new ArrayList<>()).add(e);
                adj.computeIfAbsent(e.b, k -> new ArrayList<>()).add(e);
            }
        }

        // Contract intermediate junctions/portals into direct station-to-station links.
        // Keyed by (keyA|keyB|nether) -> shortest actualDistanceBlocks.
        record LinkKey(String a, String b, boolean nether) {
        }
        Map<LinkKey, Integer> bestLinks = new LinkedHashMap<>();

        for (Map.Entry<String, List<Station>> entry : byKey.entrySet()) {
            String startKey = entry.getKey();
            for (Station platform : entry.getValue()) {
                String startNode = TrackNodes.station(platform.rail());
                if (!adj.containsKey(startNode)) {
                    continue;
                }
                contractFromPlatform(startNode, startKey, adj, nodeToStationKey, worldEnvLookup,
                    (targetKey, distance, usedNether) -> {
                        String a = startKey.compareTo(targetKey) <= 0 ? startKey : targetKey;
                        String b = startKey.compareTo(targetKey) <= 0 ? targetKey : startKey;
                        LinkKey lk = new LinkKey(a, b, usedNether);
                        bestLinks.merge(lk, distance, Math::min);
                    });
            }
        }

        List<RawLink> links = new ArrayList<>(bestLinks.size());
        for (Map.Entry<LinkKey, Integer> e : bestLinks.entrySet()) {
            LinkKey lk = e.getKey();
            int dist = e.getValue();
            if (dist <= 0) {
                LogicalStation sa = logicalByKey.get(lk.a());
                LogicalStation sb = logicalByKey.get(lk.b());
                if (sa != null && sb != null) {
                    dist = (int) Math.round(Math.hypot(sa.x() - sb.x(), sa.z() - sb.z()));
                }
            }
            links.add(new RawLink(lk.a(), lk.b(), dist, lk.nether()));
        }

        return layout(List.copyOf(logicalByKey.values()), links, breakThreshold);
    }

    @FunctionalInterface
    private interface ContractedConsumer {
        void accept(String targetStationKey, int distanceBlocks, boolean usedNether);
    }

    private static void contractFromPlatform(String startNode, String startStationKey,
                                             Map<String, List<TrackEdge>> adj,
                                             Map<String, String> nodeToStationKey,
                                             Function<UUID, World.Environment> worldEnvLookup,
                                             ContractedConsumer consumer) {
        record State(String node, boolean usedNether, int dist) {
        }
        record VisitedKey(String node, boolean usedNether) {
        }
        PriorityQueue<State> pq = new PriorityQueue<>(Comparator.comparingInt(State::dist));
        Map<VisitedKey, Integer> bestDist = new HashMap<>();
        pq.add(new State(startNode, false, 0));
        bestDist.put(new VisitedKey(startNode, false), 0);

        while (!pq.isEmpty()) {
            State cur = pq.poll();
            VisitedKey vk = new VisitedKey(cur.node(), cur.usedNether());
            if (cur.dist() > bestDist.getOrDefault(vk, Integer.MAX_VALUE)) {
                continue;
            }
            String stKey = nodeToStationKey.get(cur.node());
            if (stKey != null && !stKey.equals(startStationKey)) {
                consumer.accept(stKey, cur.dist(), cur.usedNether());
                continue; // stop at adjacent logical station
            }
            for (TrackEdge edge : adj.getOrDefault(cur.node(), List.of())) {
                String next = edge.other(cur.node());
                boolean edgeNether = edge.portal || isNetherEdge(edge, worldEnvLookup);
                boolean nextNether = cur.usedNether() || edgeNether;
                int stepDist = edge.portal ? 0 : Math.max(1, edge.railBlocks);
                int nextDist = cur.dist() + stepDist;

                // Avoid looping back into another platform of the starting station via non-portal track.
                String nextStKey = nodeToStationKey.get(next);
                if (startStationKey.equals(nextStKey)) {
                    continue;
                }
                VisitedKey nvk = new VisitedKey(next, nextNether);
                if (nextDist < bestDist.getOrDefault(nvk, Integer.MAX_VALUE)) {
                    bestDist.put(nvk, nextDist);
                    pq.add(new State(next, nextNether, nextDist));
                }
            }
        }
    }

    private static boolean isNetherEdge(TrackEdge edge, Function<UUID, World.Environment> worldEnvLookup) {
        if (edge.world == null || worldEnvLookup == null) {
            return false;
        }
        return worldEnvLookup.apply(edge.world) == World.Environment.NETHER;
    }

    // --- Pure Topology Layout Algorithm ------------------------------------------------------

    /**
     * Computes a schematic transit-map layout from logical stations and contracted links.
     */
    public static Layout layout(List<LogicalStation> stations, List<RawLink> rawLinks, int breakThreshold) {
        int threshold = breakThreshold > 0 ? breakThreshold : MapWallSettings.DEFAULT_BREAK_THRESHOLD;
        if (stations == null || stations.isEmpty()) {
            return new Layout(MainAxis.EAST_WEST, List.of(), List.of(), 0, 0, threshold);
        }

        // Deduplicate stations by key defensively.
        Map<String, LogicalStation> stationMap = new LinkedHashMap<>();
        List<LogicalStation> sorted = new ArrayList<>(stations);
        sorted.sort(Comparator.comparing(LogicalStation::key));
        for (LogicalStation s : sorted) {
            stationMap.putIfAbsent(s.key(), s);
        }

        // Determine main axis by station coordinate span.
        double minX = Double.POSITIVE_INFINITY, maxX = Double.NEGATIVE_INFINITY;
        double minZ = Double.POSITIVE_INFINITY, maxZ = Double.NEGATIVE_INFINITY;
        for (LogicalStation s : stationMap.values()) {
            minX = Math.min(minX, s.x());
            maxX = Math.max(maxX, s.x());
            minZ = Math.min(minZ, s.z());
            maxZ = Math.max(maxZ, s.z());
        }
        double spanX = maxX - minX;
        double spanZ = maxZ - minZ;
        MainAxis axis = spanZ >= spanX ? MainAxis.NORTH_SOUTH : MainAxis.EAST_WEST;

        // Filter valid links and deduplicate by (keyA, keyB, netherSegment).
        record DedupKey(String a, String b, boolean nether) {
        }
        Map<DedupKey, RawLink> linkMap = new LinkedHashMap<>();
        if (rawLinks != null) {
            for (RawLink link : rawLinks) {
                if (link == null || link.keyA().equals(link.keyB())) {
                    continue;
                }
                if (!stationMap.containsKey(link.keyA()) || !stationMap.containsKey(link.keyB())) {
                    continue;
                }
                DedupKey dk = new DedupKey(link.keyA(), link.keyB(), link.netherSegment());
                linkMap.merge(dk, link, (a, b) -> a.actualDistanceBlocks() <= b.actualDistanceBlocks() ? a : b);
            }
        }
        List<RawLink> links = List.copyOf(linkMap.values());

        // Build adjacency: all edges and surface-only edges.
        Map<String, Set<String>> allAdj = new LinkedHashMap<>();
        Map<String, Set<String>> surfaceAdj = new LinkedHashMap<>();
        Map<String, Integer> incidentLinkCount = new HashMap<>();
        Set<String> touchesNether = new HashSet<>();
        for (String key : stationMap.keySet()) {
            allAdj.put(key, new LinkedHashSet<>());
            surfaceAdj.put(key, new LinkedHashSet<>());
        }
        for (RawLink link : links) {
            allAdj.get(link.keyA()).add(link.keyB());
            allAdj.get(link.keyB()).add(link.keyA());
            incidentLinkCount.merge(link.keyA(), 1, Integer::sum);
            incidentLinkCount.merge(link.keyB(), 1, Integer::sum);
            if (link.netherSegment()) {
                touchesNether.add(link.keyA());
                touchesNether.add(link.keyB());
            } else {
                surfaceAdj.get(link.keyA()).add(link.keyB());
                surfaceAdj.get(link.keyB()).add(link.keyA());
            }
        }

        // Partition into connected components (using all links), largest first.
        List<List<String>> components = connectedComponents(stationMap.keySet(), allAdj);
        components.sort((a, b) -> {
            int cmp = Integer.compare(b.size(), a.size());
            if (cmp != 0) {
                return cmp;
            }
            return a.getFirst().compareTo(b.getFirst());
        });

        // Grid coordinates in (main, cross) space before mapping to (gridX, gridY).
        Map<String, Cell> placed = new LinkedHashMap<>();
        Set<Cell> occupied = new HashSet<>();
        Set<String> trunkSet = new HashSet<>();
        Map<String, Integer> nodeBranchIndex = new HashMap<>();
        Map<String, Integer> nodeLabelSideHint = new HashMap<>();
        Set<String> trunkEdgePairs = new HashSet<>();

        int nextComponentCrossBase = 0;
        int nextBranchId = 1;

        for (int compIdx = 0; compIdx < components.size(); compIdx++) {
            List<String> comp = components.get(compIdx);
            int baseCross = compIdx == 0 ? 0 : nextComponentCrossBase;

            if (comp.size() == 1) {
                String k = comp.getFirst();
                int mainPos = 0;
                while (occupied.contains(new Cell(mainPos, baseCross))) {
                    mainPos++;
                }
                Cell pos = new Cell(mainPos, baseCross);
                placed.put(k, pos);
                occupied.add(pos);
                if (compIdx == 0) {
                    trunkSet.add(k);
                }
                nodeBranchIndex.put(k, compIdx == 0 ? 0 : nextBranchId++);
                nodeLabelSideHint.put(k, 1);
                nextComponentCrossBase = Math.max(nextComponentCrossBase, baseCross + 2);
                continue;
            }

            // Pick trunk path in this component: prefer surface edges if component has surface edges.
            boolean hasSurface = comp.stream().anyMatch(k -> !surfaceAdj.get(k).isEmpty());
            Map<String, Set<String>> trunkAdj = hasSurface ? surfaceAdj : allAdj;
            List<String> trunk = findLongestSimplePath(comp, trunkAdj, stationMap, axis);
            if (trunk.size() < 2 && hasSurface) {
                trunk = findLongestSimplePath(comp, allAdj, stationMap, axis);
            }

            // Orient trunk along increasing main-axis world coordinate (North->South or West->East).
            if (trunk.size() >= 2) {
                LogicalStation first = stationMap.get(trunk.getFirst());
                LogicalStation last = stationMap.get(trunk.getLast());
                if (mainCoord(first, axis) > mainCoord(last, axis)) {
                    Collections.reverse(trunk);
                }
            }

            // Place trunk straight along cross = baseCross with uniform main spacing 0..K-1.
            for (int i = 0; i < trunk.size(); i++) {
                String k = trunk.get(i);
                Cell pos = new Cell(i, baseCross);
                placed.put(k, pos);
                occupied.add(pos);
                if (compIdx == 0) {
                    trunkSet.add(k);
                }
                nodeBranchIndex.put(k, compIdx == 0 ? 0 : nextBranchId);
                nodeLabelSideHint.put(k, -1); // default side; adjusted below if branches exist on that side
                if (i > 0) {
                    trunkEdgePairs.add(pairKey(trunk.get(i - 1), k));
                }
            }
            if (compIdx > 0) {
                nextBranchId++;
            }

            // Build branch spanning forest rooted at trunk stations.
            Map<String, String> parent = new HashMap<>();
            Map<String, List<String>> children = new HashMap<>();
            Deque<String> queue = new ArrayDeque<>();
            for (String tk : trunk) {
                parent.put(tk, null);
                children.put(tk, new ArrayList<>());
                queue.add(tk);
            }
            // BFS over surface edges first, then remaining edges (e.g. nether-only branches).
            bfsAttachBranches(queue, surfaceAdj, parent, children);
            for (String k : comp) {
                if (parent.containsKey(k)) {
                    queue.add(k);
                }
            }
            bfsAttachBranches(queue, allAdj, parent, children);

            // Track which sides of each trunk anchor have branches so labels avoid them.
            Map<String, Integer> branchSidesUsed = new HashMap<>(); // bitmask: 1 = -1 side, 2 = +1 side

            for (String anchor : trunk) {
                List<String> directBranches = children.getOrDefault(anchor, List.of());
                if (directBranches.isEmpty()) {
                    continue;
                }
                Cell anchorPos = placed.get(anchor);
                LogicalStation anchorStation = stationMap.get(anchor);
                double anchorCross = crossCoord(anchorStation, axis);

                // Sort branches deterministically by cross offset then key.
                directBranches.sort(Comparator
                    .comparingDouble((String root) -> subtreeMeanCross(root, children, stationMap, axis) - anchorCross)
                    .thenComparing(Function.identity()));

                for (String branchRoot : directBranches) {
                    int branchId = nextBranchId++;
                    double meanCross = subtreeMeanCross(branchRoot, children, stationMap, axis);
                    int side = meanCross < anchorCross ? -1 : 1;
                    branchSidesUsed.merge(anchor, side < 0 ? 1 : 2, (a, b) -> a | b);
                    placeBranchSubtree(branchRoot, anchorPos.main(), anchorPos.cross(), side, branchId,
                        children, placed, occupied, nodeBranchIndex, nodeLabelSideHint);
                }
            }

            // Hint trunk node labels toward the clear side (opposite any attached branch).
            for (String tk : trunk) {
                int mask = branchSidesUsed.getOrDefault(tk, 0);
                if (mask == 1) {
                    nodeLabelSideHint.put(tk, 1);
                } else if (mask == 2) {
                    nodeLabelSideHint.put(tk, -1);
                } else {
                    nodeLabelSideHint.put(tk, 1);
                }
            }

            int maxCrossInComp = baseCross;
            for (String k : comp) {
                Cell p = placed.get(k);
                if (p != null) {
                    maxCrossInComp = Math.max(maxCrossInComp, p.cross());
                }
            }
            nextComponentCrossBase = Math.max(nextComponentCrossBase, maxCrossInComp + 2);
        }

        // Convert (main, cross) -> (gridX, gridY) and normalize origin to (0, 0).
        Map<String, int[]> rawXY = new LinkedHashMap<>();
        int minGX = Integer.MAX_VALUE, maxGX = Integer.MIN_VALUE;
        int minGY = Integer.MAX_VALUE, maxGY = Integer.MIN_VALUE;
        for (Map.Entry<String, Cell> entry : placed.entrySet()) {
            Cell gp = entry.getValue();
            int gx = axis == MainAxis.NORTH_SOUTH ? gp.cross() : gp.main();
            int gy = axis == MainAxis.NORTH_SOUTH ? gp.main() : gp.cross();
            rawXY.put(entry.getKey(), new int[] {gx, gy});
            minGX = Math.min(minGX, gx);
            maxGX = Math.max(maxGX, gx);
            minGY = Math.min(minGY, gy);
            maxGY = Math.max(maxGY, gy);
        }

        List<LayoutNode> layoutNodes = new ArrayList<>(stationMap.size());
        for (Map.Entry<String, int[]> entry : rawXY.entrySet()) {
            String key = entry.getKey();
            LogicalStation s = stationMap.get(key);
            int gx = entry.getValue()[0] - minGX;
            int gy = entry.getValue()[1] - minGY;
            boolean onTrunk = trunkSet.contains(key);
            int degree = incidentLinkCount.getOrDefault(key, 0);
            boolean transfer = degree >= 3 || touchesNether.contains(key);
            layoutNodes.add(new LayoutNode(
                key,
                s.name(),
                gx,
                gy,
                onTrunk,
                transfer,
                s.netherOnly(),
                nodeBranchIndex.getOrDefault(key, 0),
                nodeLabelSideHint.getOrDefault(key, 1)));
        }

        List<LayoutEdge> layoutEdges = new ArrayList<>(links.size());
        for (RawLink link : links) {
            boolean onTrunk = !link.netherSegment() && trunkEdgePairs.contains(pairKey(link.keyA(), link.keyB()));
            boolean broken = link.actualDistanceBlocks() > threshold;
            int lineIdx = onTrunk ? 0 : Math.max(
                nodeBranchIndex.getOrDefault(link.keyA(), 1),
                nodeBranchIndex.getOrDefault(link.keyB(), 1));
            layoutEdges.add(new LayoutEdge(
                link.keyA(),
                link.keyB(),
                link.actualDistanceBlocks(),
                link.netherSegment(),
                broken,
                onTrunk,
                lineIdx));
        }

        int gridWidth = Math.max(0, maxGX - minGX);
        int gridHeight = Math.max(0, maxGY - minGY);
        return new Layout(axis, List.copyOf(layoutNodes), List.copyOf(layoutEdges), gridWidth, gridHeight, threshold);
    }

    private static void bfsAttachBranches(Deque<String> queue, Map<String, Set<String>> adj,
                                          Map<String, String> parent, Map<String, List<String>> children) {
        while (!queue.isEmpty()) {
            String cur = queue.poll();
            List<String> neighbors = new ArrayList<>(adj.getOrDefault(cur, Set.of()));
            Collections.sort(neighbors);
            for (String nb : neighbors) {
                if (!parent.containsKey(nb)) {
                    parent.put(nb, cur);
                    children.computeIfAbsent(cur, k -> new ArrayList<>()).add(nb);
                    children.computeIfAbsent(nb, k -> new ArrayList<>());
                    queue.add(nb);
                }
            }
        }
    }

    private static double subtreeMeanCross(String root, Map<String, List<String>> children,
                                           Map<String, LogicalStation> stations, MainAxis axis) {
        double sum = 0;
        int count = 0;
        Deque<String> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            String cur = stack.pop();
            LogicalStation s = stations.get(cur);
            if (s != null) {
                sum += crossCoord(s, axis);
                count++;
            }
            for (String ch : children.getOrDefault(cur, List.of())) {
                stack.push(ch);
            }
        }
        return count == 0 ? 0.0 : sum / count;
    }

    private record Cell(int main, int cross) {
    }

    private static void placeBranchSubtree(String node, int parentMain, int parentCross, int side, int branchId,
                                           Map<String, List<String>> children,
                                           Map<String, Cell> placed, Set<Cell> occupied,
                                           Map<String, Integer> nodeBranchIndex,
                                           Map<String, Integer> nodeLabelSideHint) {
        int targetCross = parentCross + side;
        int targetMain = parentMain;
        Cell chosen = findFreeCell(targetMain, targetCross, side, occupied);
        placed.put(node, chosen);
        occupied.add(chosen);
        nodeBranchIndex.put(node, branchId);
        nodeLabelSideHint.put(node, side);

        List<String> kids = new ArrayList<>(children.getOrDefault(node, List.of()));
        if (kids.isEmpty()) {
            return;
        }
        // Longest child continues straight outward; secondary sub-branches step aside along main axis.
        kids.sort((a, b) -> {
            int cmp = Integer.compare(subtreeSize(b, children), subtreeSize(a, children));
            return cmp != 0 ? cmp : a.compareTo(b);
        });
        for (int i = 0; i < kids.size(); i++) {
            String child = kids.get(i);
            int childMain = i == 0 ? chosen.main() : chosen.main() + ((i % 2 == 1 ? 1 : -1) * ((i + 1) / 2));
            placeBranchSubtree(child, childMain, chosen.cross(), side, branchId,
                children, placed, occupied, nodeBranchIndex, nodeLabelSideHint);
        }
    }

    private static Cell findFreeCell(int preferredMain, int preferredCross, int side, Set<Cell> occupied) {
        Cell direct = new Cell(preferredMain, preferredCross);
        if (!occupied.contains(direct)) {
            return direct;
        }
        for (int delta = 1; delta <= 64; delta++) {
            Cell plus = new Cell(preferredMain + delta, preferredCross);
            if (!occupied.contains(plus)) {
                return plus;
            }
            Cell minus = new Cell(preferredMain - delta, preferredCross);
            if (!occupied.contains(minus)) {
                return minus;
            }
        }
        int c = preferredCross + side;
        while (occupied.contains(new Cell(preferredMain, c))) {
            c += side;
        }
        return new Cell(preferredMain, c);
    }

    private static int subtreeSize(String root, Map<String, List<String>> children) {
        int count = 0;
        Deque<String> stack = new ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            String cur = stack.pop();
            count++;
            for (String c : children.getOrDefault(cur, List.of())) {
                stack.push(c);
            }
        }
        return count;
    }

    private static List<List<String>> connectedComponents(Set<String> nodes, Map<String, Set<String>> adj) {
        List<List<String>> components = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String start : nodes) {
            if (!seen.add(start)) {
                continue;
            }
            List<String> comp = new ArrayList<>();
            Deque<String> queue = new ArrayDeque<>();
            queue.add(start);
            while (!queue.isEmpty()) {
                String cur = queue.poll();
                comp.add(cur);
                for (String nb : adj.getOrDefault(cur, Set.of())) {
                    if (seen.add(nb)) {
                        queue.add(nb);
                    }
                }
            }
            Collections.sort(comp);
            components.add(comp);
        }
        return components;
    }

    private static List<String> findLongestSimplePath(List<String> comp, Map<String, Set<String>> adj,
                                                      Map<String, LogicalStation> stations, MainAxis axis) {
        if (comp.size() <= 1) {
            return new ArrayList<>(comp);
        }
        Set<String> allowed = new HashSet<>(comp);
        double minMain = Double.POSITIVE_INFINITY, maxMain = Double.NEGATIVE_INFINITY;
        for (String k : comp) {
            double mc = mainCoord(stations.get(k), axis);
            minMain = Math.min(minMain, mc);
            maxMain = Math.max(maxMain, mc);
        }
        double compMainSpan = maxMain - minMain;
        double stationBonus = compMainSpan > 1e-3 ? (compMainSpan / Math.max(1, comp.size())) * 0.15 : 1.0;

        if (comp.size() <= EXACT_TRUNK_LIMIT) {
            List<String> best = new ArrayList<>();
            double[] bestScore = {Double.NEGATIVE_INFINITY};
            List<String> current = new ArrayList<>();
            Set<String> visited = new HashSet<>();
            for (String start : comp) {
                visited.add(start);
                current.add(start);
                double sc = crossCoord(stations.get(start), axis);
                dfsLongest(start, allowed, adj, stations, axis, compMainSpan > 1e-3, stationBonus,
                    sc, sc, visited, current, best, bestScore);
                current.removeLast();
                visited.remove(start);
            }
            return best.isEmpty() ? List.of(comp.getFirst()) : best;
        }
        // For large graphs (> 20 stations), span from the lowest to highest main-axis station in the component.
        String minNode = comp.getFirst();
        String maxNode = comp.getFirst();
        for (String k : comp) {
            if (mainCoord(stations.get(k), axis) < mainCoord(stations.get(minNode), axis)) {
                minNode = k;
            }
            if (mainCoord(stations.get(k), axis) > mainCoord(stations.get(maxNode), axis)) {
                maxNode = k;
            }
        }
        if (!minNode.equals(maxNode)) {
            List<String> spanned = shortestPath(minNode, maxNode, allowed, adj);
            if (spanned.size() >= 2) {
                return spanned;
            }
        }
        String a = farthestNode(comp.getFirst(), allowed, adj);
        return shortestPath(a, farthestNode(a, allowed, adj), allowed, adj);
    }

    private static void dfsLongest(String cur, Set<String> allowed, Map<String, Set<String>> adj,
                                   Map<String, LogicalStation> stations, MainAxis axis,
                                   boolean useGeoScore, double stationBonus,
                                   double minCross, double maxCross,
                                   Set<String> visited, List<String> current,
                                   List<String> best, double[] bestScore) {
        double score;
        if (useGeoScore) {
            double mainSpan = Math.abs(mainCoord(stations.get(current.getFirst()), axis)
                - mainCoord(stations.get(current.getLast()), axis));
            double crossSpan = maxCross - minCross;
            score = mainSpan - 0.35 * crossSpan + (current.size() - 1) * stationBonus;
        } else {
            score = current.size();
        }
        if (score > bestScore[0] + 1e-6
            || (Math.abs(score - bestScore[0]) <= 1e-6 && current.size() > best.size())) {
            best.clear();
            best.addAll(current);
            bestScore[0] = score;
        }
        for (String nb : adj.getOrDefault(cur, Set.of())) {
            if (allowed.contains(nb) && visited.add(nb)) {
                current.add(nb);
                double nbCross = crossCoord(stations.get(nb), axis);
                dfsLongest(nb, allowed, adj, stations, axis, useGeoScore, stationBonus,
                    Math.min(minCross, nbCross), Math.max(maxCross, nbCross),
                    visited, current, best, bestScore);
                current.removeLast();
                visited.remove(nb);
            }
        }
    }

    private static String farthestNode(String start, Set<String> allowed, Map<String, Set<String>> adj) {
        Deque<String> q = new ArrayDeque<>();
        Set<String> seen = new HashSet<>();
        q.add(start);
        seen.add(start);
        String last = start;
        while (!q.isEmpty()) {
            last = q.poll();
            for (String nb : adj.getOrDefault(last, Set.of())) {
                if (allowed.contains(nb) && seen.add(nb)) {
                    q.add(nb);
                }
            }
        }
        return last;
    }

    private static List<String> shortestPath(String start, String end, Set<String> allowed, Map<String, Set<String>> adj) {
        Deque<String> q = new ArrayDeque<>();
        Map<String, String> prev = new HashMap<>();
        q.add(start);
        prev.put(start, null);
        while (!q.isEmpty()) {
            String cur = q.poll();
            if (cur.equals(end)) {
                break;
            }
            for (String nb : adj.getOrDefault(cur, Set.of())) {
                if (allowed.contains(nb) && !prev.containsKey(nb)) {
                    prev.put(nb, cur);
                    q.add(nb);
                }
            }
        }
        List<String> path = new ArrayList<>();
        String cur = end;
        while (cur != null) {
            path.add(cur);
            cur = prev.get(cur);
        }
        Collections.reverse(path);
        return path;
    }

    private static double mainCoord(LogicalStation s, MainAxis axis) {
        return axis == MainAxis.NORTH_SOUTH ? s.z() : s.x();
    }

    private static double crossCoord(LogicalStation s, MainAxis axis) {
        return axis == MainAxis.NORTH_SOUTH ? s.x() : s.z();
    }

    private static String pairKey(String a, String b) {
        return a.compareTo(b) <= 0 ? a + "|" + b : b + "|" + a;
    }

    // --- Size Recommendation & Density Check -------------------------------------------------

    /**
     * Recommends wall dimensions (columns x rows of 128x128 maps) based on station count and layout grid extent.
     * Always returns at least {@value #MIN_AUTO_COLS}x{@value #MIN_AUTO_ROWS}.
     */
    public static SizeAdvice recommendSize(Layout layout) {
        if (layout == null || layout.nodes().size() <= 1) {
            return new SizeAdvice(MIN_AUTO_COLS, MIN_AUTO_ROWS, false, TILE_SIZE * 2.0);
        }
        int xSteps = Math.max(1, layout.gridWidthUnits());
        int ySteps = Math.max(1, layout.gridHeightUnits());
        double neededW = MARGIN_X_PX * 2 + xSteps * IDEAL_PX_PER_STEP;
        double neededH = TITLE_HEIGHT_PX + MARGIN_Y_PX * 2 + ySteps * IDEAL_PX_PER_STEP;
        int cols = clamp((int) Math.ceil(neededW / TILE_SIZE), MIN_AUTO_COLS, MAX_AUTO_COLS);
        int rows = clamp((int) Math.ceil(neededH / TILE_SIZE), MIN_AUTO_ROWS, MAX_AUTO_ROWS);
        double minPx = minPixelsPerStep(layout, cols, rows);
        return new SizeAdvice(cols, rows, false, minPx);
    }

    /**
     * Evaluates a user-specified wall size ({@code cols x rows}) against the layout, flagging
     * {@code requestedTooSmall} when per-station pixel spacing falls below {@value #MIN_READABLE_PX_PER_STEP}.
     */
    public static SizeAdvice evaluateSize(Layout layout, int cols, int rows) {
        SizeAdvice auto = recommendSize(layout);
        double minPx = minPixelsPerStep(layout, cols, rows);
        boolean tooSmall = layout != null
            && layout.nodes().size() >= 2
            && minPx < MIN_READABLE_PX_PER_STEP
            && (cols < auto.recommendedCols() || rows < auto.recommendedRows());
        return new SizeAdvice(auto.recommendedCols(), auto.recommendedRows(), tooSmall, minPx);
    }

    static double minPixelsPerStep(Layout layout, int cols, int rows) {
        if (layout == null || layout.nodes().size() <= 1) {
            return Math.min(cols, rows) * (double) TILE_SIZE;
        }
        double availW = Math.max(1.0, cols * (double) TILE_SIZE - MARGIN_X_PX * 2);
        double availH = Math.max(1.0, rows * (double) TILE_SIZE - TITLE_HEIGHT_PX - MARGIN_Y_PX * 2);
        double pxX = layout.gridWidthUnits() > 0 ? availW / layout.gridWidthUnits() : availW;
        double pxY = layout.gridHeightUnits() > 0 ? availH / layout.gridHeightUnits() : availH;
        return Math.min(pxX, pxY);
    }

    private static int clamp(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }
}
