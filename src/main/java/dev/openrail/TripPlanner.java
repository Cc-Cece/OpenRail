package dev.openrail;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Rail;
import org.bukkit.entity.Player;

/**
 * Holds each rider's planned route, plus helpers to select the preferred traffic-side platform at a station
 * and check reachability / launch direction from any rail block on the network.
 */
final class TripPlanner {

    /** A stored plan: the junctions to pass, in order, and the arc (side and track) to leave each one by. */
    static final class Plan {
        final String destination;        // station key
        final List<String> junctions = new ArrayList<>();
        final List<Router.Arc> exits = new ArrayList<>();
        final Router.Route route;        // null when no route was found
        int next;                        // index of the next junction expected
        String lastFailedAt;             // junction and entry side a search last failed from (avoid repeating it)
        int failedVersion;               // network version that search ran on (new track may fix it)
        int plannedVersion;              // network version when this plan was built (replan when graph grows)
        boolean fromTrack;               // searched from where the cart is on the track (not just from nearby)
        int blocksToStart;               // rails from the cart to where the route starts, when fromTrack

        Plan(String destination, Router.Route route) {
            this.destination = destination;
            this.route = route;
            if (route != null) {
                for (Router.Arc arc : route.arcs()) {
                    if (TrackNodes.isJunction(arc.from())) {
                        junctions.add(arc.from());
                        exits.add(arc);
                    }
                }
            }
        }

        /**
         * Position of {@code junction} in the rest of the plan (including the one just passed, since a cart
         * is checked more than once as it approaches), or -1.
         */
        int find(String junction) {
            for (int i = Math.max(0, next - 1); i < junctions.size(); i++) {
                if (junctions.get(i).equals(junction)) {
                    return i;
                }
            }
            return -1;
        }
    }

    /** Chosen departure platform at an origin station, its route, and initial launch direction. */
    record PlatformChoice(Station platform, Block rail, Router.Route route, Side launchSide) {
    }

    /** Three-state platform selection result for {@code [dest]} signs. */
    record PlatformPlan(Reachability reachability, PlatformChoice choice) {
        static PlatformPlan reachable(PlatformChoice choice) {
            return new PlatformPlan(Reachability.REACHABLE, choice);
        }

        static PlatformPlan unknown(PlatformChoice choice) {
            return new PlatformPlan(Reachability.UNKNOWN, choice);
        }

        static PlatformPlan unreachable() {
            return new PlatformPlan(Reachability.UNREACHABLE, null);
        }
    }

    /** Three-state result of planning from an arbitrary rail block (either a node or mid-edge). */
    record RailPlan(Reachability reachability, Router.Route route, Side launchSide, int blocksToStart,
                    boolean alreadyAtDestination) {
        static RailPlan reachable(Router.Route route, Side launchSide, int blocksToStart) {
            return new RailPlan(Reachability.REACHABLE, route, launchSide, blocksToStart, false);
        }

        static RailPlan atDestination() {
            return new RailPlan(Reachability.REACHABLE, new Router.Route(List.of(), 0, 0, 0), null, 0, true);
        }

        static RailPlan unknown(Side launchSide) {
            return new RailPlan(Reachability.UNKNOWN, null, launchSide, 0, false);
        }

        static RailPlan unreachable() {
            return new RailPlan(Reachability.UNREACHABLE, null, null, 0, false);
        }
    }

    private final Router router;
    private final TrackGraph graph;
    private final StationRegistry stations;
    private final JunctionRegistry junctions;
    private final SpeedSettings speed;
    private final Map<UUID, Plan> plans = new HashMap<>();
    private int searches;

    TripPlanner(Router router, TrackGraph graph, StationRegistry stations, JunctionRegistry junctions, SpeedSettings speed) {
        this.router = router;
        this.graph = graph;
        this.stations = stations;
        this.junctions = junctions;
        this.speed = speed;
    }

    /** Number of route searches run so far (for tests and diagnostics). */
    int searches() {
        return searches;
    }

    Plan plan(Player player) {
        return plans.get(player.getUniqueId());
    }

    void clear(Player player) {
        plans.remove(player.getUniqueId());
    }

    void setPlan(Player player, String destination, Router.Route route, int blocksToStart) {
        Plan plan = new Plan(destination, route);
        plan.fromTrack = true;
        plan.blocksToStart = blocksToStart;
        plan.plannedVersion = router.version();
        plans.put(player.getUniqueId(), plan);
    }

    /** Marks the rider as heading to {@code destination} while waiting for unloaded chunks to complete the graph. */
    void setPendingTrackPlan(Player player, String destination) {
        Plan plan = new Plan(destination, null);
        plan.fromTrack = false;
        plan.plannedVersion = router.version();
        plans.put(player.getUniqueId(), plan);
    }

    /**
     * Searches from the station or junction nearest the player and stores the plan. It's searched again from
     * the track once their cart is moving ({@link #fromTrack}).
     */
    Plan planFrom(Player player, String destination) {
        String origin = nearestNode(player.getLocation());
        Router.Route route = origin == null ? null : search(origin, null, destination);
        Plan plan = new Plan(destination, route);
        plan.plannedVersion = router.version();
        plans.put(player.getUniqueId(), plan);
        return plan;
    }

    /** Whether the rider's plan to {@code destination} still needs searching from where their cart is. */
    boolean needsTrackPlan(Player player, String destination) {
        Plan plan = plans.get(player.getUniqueId());
        if (plan == null || !plan.destination.equals(destination) || !plan.fromTrack) {
            return true;
        }
        return plan.route == null && plan.plannedVersion != router.version();
    }

    /** The rider got into a cart: their route is searched again once it's moving on the track. */
    void boarded(Player player) {
        Plan plan = plans.get(player.getUniqueId());
        if (plan != null) {
            plan.fromTrack = false;
        }
    }

    /**
     * Searches again from where the rider's cart is: from each station or junction it can come to next
     * ({@code ahead}, from {@link TrackGraph#ahead}), keeping the best whole trip (respecting traffic-side cost).
     */
    Plan fromTrack(Player player, String destination, List<TrackGraph.Ahead> ahead) {
        double baseBps = speed.effectiveSpeedBps((OxidationState) null, null);
        Router.Route best = null;
        TrackGraph.Ahead start = null;
        double bestCost = Double.POSITIVE_INFINITY;
        for (TrackGraph.Ahead a : ahead) {
            Router.Route route = search(a.node(), a.entry(), destination);
            if (route != null) {
                double totalCost = a.blocks() / baseBps + route.routingCost();
                boolean better = best == null
                    || (best.usesInferred() && !route.usesInferred())
                    || (best.usesInferred() == route.usesInferred() && totalCost < bestCost);
                if (better) {
                    best = route;
                    start = a;
                    bestCost = totalCost;
                }
            }
        }
        Plan plan = new Plan(destination, best);
        plan.fromTrack = true;
        plan.blocksToStart = start == null ? 0 : start.blocks();
        plan.plannedVersion = router.version();
        plans.put(player.getUniqueId(), plan);
        return plan;
    }

    /**
     * Picks the best departure platform from {@code homePlatforms} to reach {@code destination}, returning
     * three-state reachability ({@link Reachability#REACHABLE}, {@link Reachability#UNKNOWN}, or
     * {@link Reachability#UNREACHABLE}) and preferring platforms matching {@link TrafficSide}.
     */
    PlatformPlan selectDeparturePlatform(List<Station> homePlatforms, String destination) {
        if (homePlatforms == null || homePlatforms.isEmpty()) {
            return PlatformPlan.unreachable();
        }
        UUID homeWorld = homePlatforms.getFirst().rail().world();
        List<String> targets = targetNodesInWorld(destination, homeWorld);
        if (targets.isEmpty()) {
            return PlatformPlan.unreachable();
        }
        PlatformChoice best = null;
        double bestCost = Double.POSITIVE_INFINITY;
        for (Station platform : homePlatforms) {
            BlockKey railLoc = platform.rail();
            World world = Bukkit.getWorld(railLoc.world());
            if (world == null || !world.isChunkLoaded(railLoc.x() >> 4, railLoc.z() >> 4)) {
                continue;
            }
            Block rail = world.getBlockAt(railLoc.x(), railLoc.y(), railLoc.z());
            if (!Tag.RAILS.isTagged(rail.getType())) {
                continue;
            }
            String origin = TrackNodes.station(railLoc);
            searches++;
            Router.Route route = router.find(origin, null, targets);
            if (route == null || route.arcs().isEmpty()) {
                continue;
            }
            boolean better = best == null
                || (best.route().usesInferred() && !route.usesInferred())
                || (best.route().usesInferred() == route.usesInferred() && route.routingCost() < bestCost);
            if (better) {
                Side launch = graph.departureSide(origin, route.arcs().getFirst().edge());
                bestCost = route.routingCost();
                best = new PlatformChoice(platform, rail, route, launch);
            }
        }
        if (best != null) {
            return PlatformPlan.reachable(best);
        }
        if (!graph.hasTargetUnloadedFrontier(targets)) {
            return PlatformPlan.unreachable();
        }

        // No complete route yet, but targets have an unloaded frontier: pick the best platform whose forward
        // component also reaches an unloaded frontier, preferring the configured TrafficSide toward the target.
        double cx = 0;
        double cz = 0;
        for (Station p : homePlatforms) {
            cx += p.rail().x();
            cz += p.rail().z();
        }
        cx /= homePlatforms.size();
        cz /= homePlatforms.size();

        PlatformChoice bestUnknown = null;
        double bestScore = Double.NEGATIVE_INFINITY;
        for (Station platform : homePlatforms) {
            BlockKey railLoc = platform.rail();
            World world = Bukkit.getWorld(railLoc.world());
            if (world == null || !world.isChunkLoaded(railLoc.x() >> 4, railLoc.z() >> 4)) {
                continue;
            }
            Block rail = world.getBlockAt(railLoc.x(), railLoc.y(), railLoc.z());
            if (!Tag.RAILS.isTagged(rail.getType())) {
                continue;
            }
            String origin = TrackNodes.station(railLoc);
            if (!graph.hasForwardUnloadedFrontier(List.of(origin), null)) {
                continue;
            }
            List<Side> unloadedSides = graph.unloadedDepartureSides(origin, null);
            Side launch = bestDirectionTowards(railLoc, unloadedSides, targets);
            double score = 0.0;
            if (launch != null) {
                if (homePlatforms.size() >= 2) {
                    double sideScore = router.trafficSide().sideScore(
                        launch.dx, launch.dz, railLoc.x() - cx, railLoc.z() - cz);
                    if (sideScore > 0.1) {
                        score += 10.0;
                    } else if (sideScore < -0.1) {
                        score -= 10.0;
                    }
                }
                score += alignmentTowards(railLoc, launch, targets);
            }
            if (bestUnknown == null || score > bestScore) {
                bestScore = score;
                bestUnknown = new PlatformChoice(platform, rail, null, launch);
            }
        }
        return bestUnknown == null ? PlatformPlan.unreachable() : PlatformPlan.unknown(bestUnknown);
    }

    /**
     * Checks three-state reachability from {@code rail} to {@code destination}, returning the best route and
     * launch direction when reachable, or a candidate launch direction toward an unloaded frontier when unknown.
     */
    RailPlan planFromRail(Block rail, String destination) {
        if (rail == null || !Tag.RAILS.isTagged(rail.getType())) {
            return RailPlan.unreachable();
        }
        List<String> targets = targetNodesInWorld(destination, rail.getWorld().getUID());
        if (targets.isEmpty()) {
            return RailPlan.unreachable();
        }
        BlockKey railKey = BlockKey.of(rail);
        String node = graph.nodeAt(railKey);
        if (node != null) {
            if (targets.contains(node)) {
                return RailPlan.atDestination();
            }
            searches++;
            Router.Route route = router.find(node, null, targets);
            if (route != null && !route.arcs().isEmpty()) {
                Side launch = graph.departureSide(node, route.arcs().getFirst().edge());
                return RailPlan.reachable(route, launch, 0);
            }
            if (graph.hasForwardUnloadedFrontier(List.of(node), null) && graph.hasTargetUnloadedFrontier(targets)) {
                Side launch = bestDirectionTowards(railKey, graph.unloadedDepartureSides(node, null), targets);
                return RailPlan.unknown(launch);
            }
            return RailPlan.unreachable();
        }
        Rail.Shape shape = RailUtil.shapeOf(rail);
        if (shape == null) {
            return RailPlan.unreachable();
        }
        double baseBps = speed.effectiveSpeedBps((OxidationState) null, null);
        Router.Route bestRoute = null;
        Side bestSide = null;
        int bestBlocks = 0;
        double bestCost = Double.POSITIVE_INFINITY;
        Side[] sides = RailShapes.sides(shape);
        List<TrackGraph.RailDirection> directions = new ArrayList<>(sides.length);
        for (Side side : sides) {
            TrackGraph.RailDirection dir = graph.inspectRailDirection(rail, side);
            directions.add(dir);
            for (TrackGraph.Ahead a : dir.ahead()) {
                searches++;
                Router.Route route = router.find(a.node(), a.entry(), targets);
                if (route == null) {
                    continue;
                }
                double cost = a.blocks() / baseBps + route.routingCost();
                boolean better = bestRoute == null
                    || (bestRoute.usesInferred() && !route.usesInferred())
                    || (bestRoute.usesInferred() == route.usesInferred() && cost < bestCost);
                if (better) {
                    bestRoute = route;
                    bestSide = side;
                    bestBlocks = a.blocks();
                    bestCost = cost;
                }
            }
        }
        if (bestRoute != null) {
            return RailPlan.reachable(bestRoute, bestSide, bestBlocks);
        }
        if (!graph.hasTargetUnloadedFrontier(targets)) {
            return RailPlan.unreachable();
        }
        List<Side> unloadedSides = new ArrayList<>();
        for (int i = 0; i < sides.length; i++) {
            Side side = sides[i];
            TrackGraph.RailDirection dir = directions.get(i);
            if (dir.directUnloaded()) {
                unloadedSides.add(side);
                continue;
            }
            for (TrackGraph.Ahead a : dir.ahead()) {
                if (graph.hasForwardUnloadedFrontier(List.of(a.node()), a.entry())) {
                    unloadedSides.add(side);
                    break;
                }
            }
        }
        if (!unloadedSides.isEmpty()) {
            return RailPlan.unknown(bestDirectionTowards(railKey, unloadedSides, targets));
        }
        return RailPlan.unreachable();
    }

    /**
     * Read-only shortest-path remaining distance (in travel-blocks) from {@code rail} to {@code destination},
     * reusing {@link TrackGraph} and {@link Router}'s cache without mutating rider plans.
     *
     * <p>When moving along a traced stretch, uses {@link TrackGraph#aheadWithTravelDistance} (O(1) index lookup +
     * cached {@link Router#find}). Only falls back to {@link #planFromRail(Block, String)} when the rail is not
     * covered by the trace index and {@code allowProbe} is true.
     *
     * @return non-negative remaining travel-blocks, or {@link Double#NaN} if no route is currently known
     */
    double estimateRemainingBlocks(Block rail, double dx, double dz, String destination, boolean allowProbe) {
        if (rail == null || destination == null || !Tag.RAILS.isTagged(rail.getType())) {
            return Double.NaN;
        }
        List<String> targets = targetNodesInWorld(destination, rail.getWorld().getUID());
        if (targets.isEmpty()) {
            return Double.NaN;
        }
        BlockKey railKey = BlockKey.of(rail);
        String node = graph.nodeAt(railKey);
        if (node != null) {
            if (targets.contains(node)) {
                return 0.0;
            }
            Side noExit = null;
            if (TrackNodes.isJunction(node) && dx * dx + dz * dz >= 1e-6) {
                noExit = Side.dominant(-dx, -dz);
            }
            Router.Route route = router.find(node, noExit, targets);
            if (route == null && noExit != null) {
                route = router.find(node, null, targets);
            }
            return route == null ? Double.NaN : Math.max(0.0, route.travelBlocks());
        }

        double baseBps = speed.effectiveSpeedBps((OxidationState) null, null);
        // 1. Moving on an indexed track: follow the cart's current direction of travel first.
        if (dx * dx + dz * dz >= 1e-6) {
            double forward = bestAheadRemaining(graph.aheadWithTravelDistance(railKey, dx, dz), targets, baseBps);
            if (Double.isFinite(forward)) {
                return forward;
            }
        }

        // 2. Stationary (or direction not matching a trace): check both rail ends in O(1) via the trace index.
        Rail.Shape shape = RailUtil.shapeOf(rail);
        if (shape != null) {
            List<TrackGraph.AheadDistance> both = new ArrayList<>(4);
            for (Side side : RailShapes.sides(shape)) {
                both.addAll(graph.aheadWithTravelDistance(railKey, side.dx, side.dz));
            }
            double indexed = bestAheadRemaining(both, targets, baseBps);
            if (Double.isFinite(indexed)) {
                return indexed;
            }
        }

        // 3. Unindexed rail fallback: throttled probe via planFromRail.
        if (!allowProbe) {
            return Double.NaN;
        }
        RailPlan plan = planFromRail(rail, destination);
        if (plan.alreadyAtDestination()) {
            return 0.0;
        }
        if (plan.reachability() == Reachability.REACHABLE && plan.route() != null) {
            return Math.max(0.0, plan.blocksToStart() + plan.route().travelBlocks());
        }
        return Double.NaN;
    }

    private double bestAheadRemaining(List<TrackGraph.AheadDistance> ahead, List<String> targets, double baseBps) {
        if (ahead == null || ahead.isEmpty()) {
            return Double.NaN;
        }
        Router.Route bestRoute = null;
        double bestRemaining = Double.NaN;
        double bestCost = Double.POSITIVE_INFINITY;
        for (TrackGraph.AheadDistance a : ahead) {
            Router.Route route = router.find(a.node(), a.entry(), targets);
            if (route == null) {
                continue;
            }
            double cost = a.travelBlocks() / baseBps + route.routingCost();
            boolean better = bestRoute == null
                || (bestRoute.usesInferred() && !route.usesInferred())
                || (bestRoute.usesInferred() == route.usesInferred() && cost < bestCost);
            if (better) {
                bestRoute = route;
                bestCost = cost;
                bestRemaining = Math.max(0.0, a.travelBlocks() + route.travelBlocks());
            }
        }
        return bestRemaining;
    }

    /** Whether {@code junction} is on the rest of the player's plan to {@code destination} (never searches). */
    boolean expects(Player player, String destination, String junction) {
        Plan plan = plans.get(player.getUniqueId());
        return plan != null && plan.destination.equals(destination) && plan.find(junction) >= 0;
    }

    /**
     * Peek at the planned exit side for {@code junction} without triggering a re-search (used for braking lookahead).
     */
    Side peekPlannedExit(Player player, String destination, String junction, Side entry) {
        Plan plan = plans.get(player.getUniqueId());
        if (plan == null || !plan.destination.equals(destination)) {
            return null;
        }
        int i = plan.find(junction);
        if (i < 0) {
            return null;
        }
        Side planned = plan.exits.get(i).exit();
        return planned != null && planned != entry ? planned : null;
    }

    /**
     * The arc to leave {@code junction} by when entering it from {@code entry} (its exit side and the track
     * after it), or null if no track leads there. Follows the stored plan; searches again only on a deviation.
     */
    Router.Arc exitAt(Player player, String destination, String junction, Side entry) {
        Plan plan = plans.get(player.getUniqueId());
        if (plan != null && plan.destination.equals(destination)) {
            int i = plan.find(junction);
            Side planned = i >= 0 ? plan.exits.get(i).exit() : null;
            if (planned != null && planned != entry) {
                plan.next = i + 1;
                return plan.exits.get(i);
            }
            if (plan.route == null && plan.junctions.isEmpty() && failKey(junction, entry).equals(plan.lastFailedAt)
                && plan.failedVersion == router.version()) {
                return null; // already searched from here and found nothing; don't repeat it every block
            }
        }
        // Deviation (or no plan yet, e.g. after relogging): search from where the cart actually is.
        Router.Route route = search(junction, entry, destination);
        Plan replanned = new Plan(destination, route);
        replanned.lastFailedAt = route == null ? failKey(junction, entry) : null;
        replanned.failedVersion = router.version();
        replanned.plannedVersion = router.version();
        replanned.fromTrack = true;
        plans.put(player.getUniqueId(), replanned);
        if (replanned.junctions.isEmpty() || !replanned.junctions.getFirst().equals(junction)) {
            return null;
        }
        replanned.next = 1;
        return replanned.exits.getFirst();
    }

    private static String failKey(String junction, Side entry) {
        return junction + '|' + entry;
    }

    private List<String> targetNodes(String destination) {
        List<String> targets = new ArrayList<>();
        for (Station s : stations.named(destination)) {
            targets.add(TrackNodes.station(s.rail()));
        }
        return targets;
    }

    private List<String> targetNodesInWorld(String destination, UUID world) {
        List<String> targets = new ArrayList<>();
        for (Station s : stations.named(destination)) {
            if (s.rail().world().equals(world)) {
                targets.add(TrackNodes.station(s.rail()));
            }
        }
        return targets;
    }

    private static Side bestDirectionTowards(BlockKey from, List<Side> candidates, List<String> targets) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        if (candidates.size() == 1) {
            return candidates.getFirst();
        }
        Side best = candidates.getFirst();
        double bestAlign = Double.NEGATIVE_INFINITY;
        for (Side side : candidates) {
            double align = alignmentTowards(from, side, targets);
            if (align > bestAlign) {
                bestAlign = align;
                best = side;
            }
        }
        return best;
    }

    private static double alignmentTowards(BlockKey from, Side side, List<String> targets) {
        BlockKey nearest = null;
        double bestDistSq = Double.POSITIVE_INFINITY;
        for (String target : targets) {
            BlockKey loc = TrackNodes.location(target);
            if (loc == null || !loc.world().equals(from.world())) {
                continue;
            }
            double dx = loc.x() - from.x();
            double dz = loc.z() - from.z();
            double distSq = dx * dx + dz * dz;
            if (distSq < bestDistSq) {
                bestDistSq = distSq;
                nearest = loc;
            }
        }
        if (nearest == null || bestDistSq < 1e-6) {
            return 0.0;
        }
        double dist = Math.sqrt(bestDistSq);
        return (side.dx * (nearest.x() - from.x()) + side.dz * (nearest.z() - from.z())) / dist;
    }

    private Router.Route search(String origin, Side noExit, String destination) {
        List<String> targets = targetNodes(destination);
        searches++;
        return router.find(origin, noExit, targets);
    }

    private String nearestNode(Location here) {
        List<String> nodes = new ArrayList<>();
        junctions.junctions().keySet().forEach(rail -> nodes.add(TrackNodes.junction(rail)));
        stations.all().forEach(s -> nodes.add(TrackNodes.station(s.rail())));
        String best = null;
        double bestDistance = Double.MAX_VALUE;
        for (String node : nodes) {
            BlockKey at = TrackNodes.location(node);
            if (at != null && at.isIn(here.getWorld())) {
                double d = Math.hypot(at.x() + 0.5 - here.getX(), at.z() + 0.5 - here.getZ());
                if (d < bestDistance) {
                    bestDistance = d;
                    best = node;
                }
            }
        }
        return best;
    }
}
