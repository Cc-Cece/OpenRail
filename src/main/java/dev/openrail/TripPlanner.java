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
 * Holds each rider's planned route, plus helpers to select the preferred traffic-side platform at a station,
 * check reachability / launch direction from any rail block under a {@link RouteMode}, estimate remaining
 * cross-dimension distance &amp; portal transfer time, and pick the outgoing track side on portal arrival.
 */
final class TripPlanner {

    /** A stored plan: the junctions to pass, in order, and the arc (side and track) to leave each one by. */
    static final class Plan {
        final String destination;        // station key
        final RouteMode routeMode;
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
            this(destination, RouteMode.NORMAL, route);
        }

        Plan(String destination, RouteMode routeMode, Router.Route route) {
            this.destination = destination;
            this.routeMode = routeMode == null ? RouteMode.NORMAL : routeMode;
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

    /** Read-only remaining trip estimate across dimensions: rail travel-blocks plus remaining portal seconds. */
    record TripEstimate(double remainingBlocks, double remainingPortalSeconds) {
        static final TripEstimate UNKNOWN = new TripEstimate(Double.NaN, 0.0);

        boolean valid() {
            return Double.isFinite(remainingBlocks) && remainingBlocks >= 0.0;
        }
    }

    /** Route and outgoing rail side chosen when arriving at a destination portal trigger rail. */
    record PortalExit(Router.Route route, Side launchSide) {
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

    /**
     * Resolves the effective routing tier for a cart mid-trip: once a portal-tier cart has already
     * traversed a portal, if its destination exists in the current world it routes on plain track
     * ({@link RouteMode#NORMAL}) instead of re-entering another portal (this also keeps force-mode
     * searches from demanding a second portal); if its destination is in another world it uses
     * {@link RouteMode#AUTO} to take a portal out — except {@link RouteMode#P_DIRECT}, which never
     * enters the Nether and keeps its tier.
     */
    static RouteMode effectiveRouteMode(RouteMode configured, boolean portalTraversed, boolean destInSameWorld) {
        RouteMode mode = configured == null ? RouteMode.NORMAL : configured;
        if (mode.isPortalTier() && portalTraversed) {
            if (destInSameWorld) {
                return RouteMode.NORMAL;
            }
            return mode == RouteMode.P_DIRECT ? RouteMode.P_DIRECT : RouteMode.AUTO;
        }
        return mode;
    }

    /** Global portal policy in force (prefer/force, fallback/strict, cost factor). */
    RoutingSettings routingSettings() {
        return router.routingSettings();
    }

    /** Whether {@code destination} has at least one registered platform in {@code worldId}. */
    boolean hasDestinationInWorld(String destination, UUID worldId) {
        if (destination == null || worldId == null) {
            return false;
        }
        for (Station s : stations.named(destination)) {
            if (s.rail().world().equals(worldId)) {
                return true;
            }
        }
        return false;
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
        setPlan(player, destination, RouteMode.NORMAL, route, blocksToStart);
    }

    void setPlan(Player player, String destination, RouteMode mode, Router.Route route, int blocksToStart) {
        Plan plan = new Plan(destination, mode, route);
        plan.fromTrack = true;
        plan.blocksToStart = blocksToStart;
        plan.plannedVersion = router.version();
        plans.put(player.getUniqueId(), plan);
    }

    /** Marks the rider as heading to {@code destination} while waiting for unloaded chunks to complete the graph. */
    void setPendingTrackPlan(Player player, String destination) {
        setPendingTrackPlan(player, destination, RouteMode.NORMAL);
    }

    void setPendingTrackPlan(Player player, String destination, RouteMode mode) {
        Plan plan = new Plan(destination, mode, null);
        plan.fromTrack = false;
        plan.plannedVersion = router.version();
        plans.put(player.getUniqueId(), plan);
    }

    Plan planFrom(Player player, String destination) {
        return planFrom(player, destination, RouteMode.NORMAL);
    }

    Plan planFrom(Player player, String destination, RouteMode mode) {
        RouteMode effectiveMode = mode == null ? RouteMode.NORMAL : mode;
        String origin = nearestNode(player.getLocation());
        Router.Route route = origin == null ? null : search(origin, null, destination, effectiveMode, null);
        Plan plan = new Plan(destination, effectiveMode, route);
        plan.plannedVersion = router.version();
        plans.put(player.getUniqueId(), plan);
        return plan;
    }

    /** Whether the rider's plan to {@code destination} still needs searching from where their cart is. */
    boolean needsTrackPlan(Player player, String destination) {
        return needsTrackPlan(player, destination, RouteMode.NORMAL);
    }

    boolean needsTrackPlan(Player player, String destination, RouteMode mode) {
        RouteMode effectiveMode = mode == null ? RouteMode.NORMAL : mode;
        Plan plan = plans.get(player.getUniqueId());
        if (plan == null || !plan.destination.equals(destination) || plan.routeMode != effectiveMode || !plan.fromTrack) {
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

    Plan fromTrack(Player player, String destination, List<TrackGraph.Ahead> ahead) {
        return fromTrack(player, destination, RouteMode.NORMAL, ahead);
    }

    Plan fromTrack(Player player, String destination, RouteMode mode, List<TrackGraph.Ahead> ahead) {
        RouteMode effectiveMode = mode == null ? RouteMode.NORMAL : mode;
        double baseBps = speed.effectiveSpeedBps((OxidationState) null, null);
        Router.Route best = null;
        TrackGraph.Ahead start = null;
        double bestCost = Double.POSITIVE_INFINITY;
        for (TrackGraph.Ahead a : ahead) {
            Router.Route route = search(a.node(), a.entry(), destination, effectiveMode, null);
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
        Plan plan = new Plan(destination, effectiveMode, best);
        plan.fromTrack = true;
        plan.blocksToStart = start == null ? 0 : start.blocks();
        plan.plannedVersion = router.version();
        plans.put(player.getUniqueId(), plan);
        return plan;
    }

    PlatformPlan selectDeparturePlatform(List<Station> homePlatforms, String destination) {
        return selectDeparturePlatform(homePlatforms, destination, RouteMode.NORMAL);
    }

    /**
     * Picks the best departure platform from {@code homePlatforms} to reach {@code destination} under {@code mode},
     * returning three-state reachability and preferring platforms matching {@link TrafficSide}.
     */
    PlatformPlan selectDeparturePlatform(List<Station> homePlatforms, String destination, RouteMode mode) {
        if (homePlatforms == null || homePlatforms.isEmpty()) {
            return PlatformPlan.unreachable();
        }
        RouteMode effectiveMode = mode == null ? RouteMode.NORMAL : mode;
        boolean allowPortal = effectiveMode != RouteMode.NORMAL;
        UUID homeWorld = homePlatforms.getFirst().rail().world();
        List<String> targets = allowPortal
            ? targetNodes(destination)
            : targetNodesInWorld(destination, homeWorld);
        if (targets.isEmpty()) {
            return PlatformPlan.unreachable();
        }
        if (effectiveMode.isPortalTier() && router.routingSettings().isForce() && graph.portalEdges().isEmpty()) {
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
            Router.Route route = router.find(origin, null, targets, effectiveMode);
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
        if (!graph.hasTargetUnloadedFrontier(targets, allowPortal)) {
            return PlatformPlan.unreachable();
        }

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
            if (!graph.hasForwardUnloadedFrontier(List.of(origin), null, allowPortal)) {
                continue;
            }
            List<Side> unloadedSides = graph.unloadedDepartureSides(origin, null, allowPortal);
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

    RailPlan planFromRail(Block rail, String destination) {
        return planFromRail(rail, destination, RouteMode.NORMAL);
    }

    /**
     * Checks three-state reachability from {@code rail} to {@code destination} under {@code mode}.
     */
    RailPlan planFromRail(Block rail, String destination, RouteMode mode) {
        if (rail == null || !Tag.RAILS.isTagged(rail.getType())) {
            return RailPlan.unreachable();
        }
        RouteMode effectiveMode = mode == null ? RouteMode.NORMAL : mode;
        boolean allowPortal = effectiveMode != RouteMode.NORMAL;
        List<String> targets = allowPortal
            ? targetNodes(destination)
            : targetNodesInWorld(destination, rail.getWorld().getUID());
        if (targets.isEmpty()) {
            return RailPlan.unreachable();
        }
        if (effectiveMode.isPortalTier() && router.routingSettings().isForce() && graph.portalEdges().isEmpty()) {
            return RailPlan.unreachable();
        }
        BlockKey railKey = BlockKey.of(rail);
        String node = graph.nodeAt(railKey);
        if (node != null) {
            if (targets.contains(node)) {
                return RailPlan.atDestination();
            }
            searches++;
            Router.Route route = router.find(node, null, targets, effectiveMode);
            if (route != null && !route.arcs().isEmpty()) {
                Side launch = graph.departureSide(node, route.arcs().getFirst().edge());
                return RailPlan.reachable(route, launch, 0);
            }
            if (graph.hasForwardUnloadedFrontier(List.of(node), null, allowPortal)
                && graph.hasTargetUnloadedFrontier(targets, allowPortal)) {
                Side launch = bestDirectionTowards(railKey, graph.unloadedDepartureSides(node, null, allowPortal), targets);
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
                Router.Route route = router.find(a.node(), a.entry(), targets, effectiveMode);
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
        if (!graph.hasTargetUnloadedFrontier(targets, allowPortal)) {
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
                if (graph.hasForwardUnloadedFrontier(List.of(a.node()), a.entry(), allowPortal)) {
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
     * Checks reachability from a player's current location (standing rail or nearest network node in the player's
     * world) when purchasing a ticket via {@code /dest}.
     */
    Reachability checkReachabilityForPurchase(Location playerLoc, String destination, RouteMode mode) {
        return probeRouteForPurchase(playerLoc, destination, mode).reachability();
    }

    /**
     * Purchase probe: reachability from the player's current location under {@code mode}, plus whether
     * the found route crosses a portal. Drives {@link RouteResolver} (prefer fallback, force
     * fallback-chain downgrade, strict rejection) and route-tier pricing.
     */
    RouteResolver.Probe probeRouteForPurchase(Location playerLoc, String destination, RouteMode mode) {
        if (playerLoc == null || playerLoc.getWorld() == null || destination == null) {
            return RouteResolver.Probe.unreachable();
        }
        RouteMode effectiveMode = mode == null ? RouteMode.NORMAL : mode;
        boolean allowPortal = effectiveMode != RouteMode.NORMAL;
        if (effectiveMode.isPortalTier() && router.routingSettings().isForce()
            && graph.portalEdges().isEmpty()) {
            return RouteResolver.Probe.unreachable();
        }
        List<String> targets = allowPortal
            ? targetNodes(destination)
            : targetNodesInWorld(destination, playerLoc.getWorld().getUID());
        if (targets.isEmpty()) {
            return RouteResolver.Probe.unreachable();
        }
        Block rail = RailUtil.railAt(playerLoc);
        if (rail != null) {
            RailPlan plan = planFromRail(rail, destination, effectiveMode);
            return switch (plan.reachability()) {
                case REACHABLE -> RouteResolver.Probe.reachable(
                    plan.route() != null && plan.route().usesPortal());
                case UNKNOWN -> RouteResolver.Probe.unknown();
                case UNREACHABLE -> RouteResolver.Probe.unreachable();
            };
        }
        String origin = nearestNode(playerLoc);
        if (origin != null) {
            if (targets.contains(origin)) {
                return RouteResolver.Probe.reachable(false);
            }
            searches++;
            Router.Route route = router.find(origin, null, targets, effectiveMode);
            if (route != null) {
                return RouteResolver.Probe.reachable(route.usesPortal());
            }
            if (graph.hasForwardUnloadedFrontier(List.of(origin), null, allowPortal)
                && graph.hasTargetUnloadedFrontier(targets, allowPortal)) {
                return RouteResolver.Probe.unknown();
            }
            return RouteResolver.Probe.unreachable();
        }
        // Player is in a world with no nodes at all: for portal tiers check if any paired portal
        // of an allowed kind can reach the destination.
        if (effectiveMode.isPortalTier() || effectiveMode == RouteMode.AUTO) {
            for (TrackEdge pe : graph.portalEdges()) {
                if (!effectiveMode.allowsPortalKind(pe.portalKind)) {
                    continue;
                }
                Router.Route fromA = router.find(pe.a, null, targets, effectiveMode);
                if (fromA != null) {
                    return RouteResolver.Probe.reachable(fromA.usesPortal());
                }
                Router.Route fromB = router.find(pe.b, null, targets, effectiveMode);
                if (fromB != null) {
                    return RouteResolver.Probe.reachable(fromB.usesPortal());
                }
            }
            return graph.hasTargetUnloadedFrontier(targets, true)
                ? RouteResolver.Probe.unknown() : RouteResolver.Probe.unreachable();
        }
        return RouteResolver.Probe.unreachable();
    }

    /**
     * Decides whether a bound cart in {@link RouteMode#AUTO} passing over {@code portalRail} (belonging to
     * {@code portalGroup}) should trigger cross-dimension teleportation now, or pass straight through.
     *
     * <p>Uses the rider's current up-to-date {@code AUTO} plan if available, otherwise queries {@link Router}
     * directly from {@code portalRail} to see whether the optimal next hop crosses this portal.
     */
    boolean shouldTakePortalInAutoMode(Player rider, String destination, BlockKey portalRail,
                                       String portalGroup, String excludedEdgeId) {
        return shouldTakePortal(rider, destination, RouteMode.AUTO, portalRail, portalGroup, excludedEdgeId);
    }

    /**
     * Whether a bound cart in tier {@code mode} passing over {@code portalRail} should trigger this
     * portal now or pass through: only when the planned route for that tier actually crosses this
     * portal. This keeps prefer-mode carts whose best route stayed on plain track (and carts whose
     * route uses a different portal) from teleporting just because the track runs through a trigger
     * rail, and keeps p-direct/p-nether carts out of wrong-kind portals (their routes never
     * contain those edges).
     */
    boolean shouldTakePortal(Player rider, String destination, RouteMode mode, BlockKey portalRail,
                             String portalGroup, String excludedEdgeId) {
        if (destination == null || portalRail == null) {
            return false;
        }
        String portalNode = TrackNodes.portal(portalRail);
        Router.Route plannedRoute = null;
        if (rider != null) {
            Plan plan = plans.get(rider.getUniqueId());
            if (plan != null
                && plan.destination.equals(destination)
                && plan.routeMode == mode
                && plan.route != null
                && plan.plannedVersion == router.version()) {
                plannedRoute = plan.route;
            }
        }
        Router.Route routeFromPortal = null;
        if (plannedRoute == null) {
            List<String> targets = targetNodes(destination);
            if (!targets.isEmpty()) {
                searches++;
                routeFromPortal = router.find(portalNode, null, targets, mode, excludedEdgeId);
            }
        }
        boolean destOnlyInOtherWorld = mode != RouteMode.P_DIRECT
            && !hasDestinationInWorld(destination, portalRail.world())
            && !targetNodes(destination).isEmpty();
        return shouldTriggerAutoPortal(
            portalNode, portalGroup, portalRail.world(), plannedRoute, routeFromPortal, destOnlyInOtherWorld);
    }

    /**
     * Pure decision rule for {@link RouteMode#AUTO} portal gating:
     * <ul>
     *   <li>When {@code plannedRoute} is present, triggers iff the route contains a portal arc departing from
     *       {@code portalNode} or {@code portalGroup} in {@code currentWorld}.</li>
     *   <li>Otherwise, when {@code routeFromPortal} is present, triggers iff its first arc is a portal arc
     *       departing from {@code portalNode} or {@code portalGroup} in {@code currentWorld}.</li>
     *   <li>Otherwise (no route found, e.g. unloaded chunks), triggers only if the destination exists
     *       exclusively in another world.</li>
     * </ul>
     */
    static boolean shouldTriggerAutoPortal(String portalNode, String portalGroup, UUID currentWorld,
                                           Router.Route plannedRoute, Router.Route routeFromPortal,
                                           boolean destinationOnlyInOtherWorld) {
        if (plannedRoute != null) {
            for (Router.Arc arc : plannedRoute.arcs()) {
                if (arc.edge().portal && matchesPortalDeparture(arc, portalNode, portalGroup, currentWorld)) {
                    return true;
                }
            }
            return false;
        }
        if (routeFromPortal != null) {
            if (routeFromPortal.arcs().isEmpty()) {
                return false;
            }
            Router.Arc first = routeFromPortal.arcs().getFirst();
            return first.edge().portal && matchesPortalDeparture(first, portalNode, portalGroup, currentWorld);
        }
        return destinationOnlyInOtherWorld;
    }

    private static boolean matchesPortalDeparture(Router.Arc arc, String portalNode, String portalGroup,
                                                  UUID currentWorld) {
        if (portalNode != null && portalNode.equals(arc.from())) {
            return true;
        }
        TrackEdge edge = arc.edge();
        boolean sameGroup = portalGroup != null
            && (portalGroup.equals(edge.portalGroup) || portalGroup.equals(edge.id));
        if (!sameGroup) {
            return false;
        }
        BlockKey fromLoc = TrackNodes.location(arc.from());
        BlockKey toLoc = TrackNodes.location(arc.to());
        if (currentWorld != null && (fromLoc == null || !currentWorld.equals(fromLoc.world()))) {
            return false;
        }
        // For same-world portal pairs, distinguish the departure end (or its 1-block dual-track twin)
        // from the arrival end by comparing horizontal squared distance to arc.from() vs arc.to().
        if (fromLoc != null && toLoc != null && fromLoc.world().equals(toLoc.world())) {
            BlockKey portalLoc = portalNode == null ? null : TrackNodes.location(portalNode);
            if (portalLoc == null || !portalLoc.world().equals(fromLoc.world())) {
                return false;
            }
            return horizDistSq(portalLoc, fromLoc) < horizDistSq(portalLoc, toLoc);
        }
        return true;
    }

    private static long horizDistSq(BlockKey a, BlockKey b) {
        long dx = (long) a.x() - b.x();
        long dy = (long) a.y() - b.y();
        long dz = (long) a.z() - b.z();
        return dx * dx + dy * dy + dz * dz;
    }

    /**
     * Selects the route and outgoing rail side when a bound cart arrives at {@code arrivalPortalNode},
     * excluding {@code arrivedPortalEdgeId} so the cart never immediately reverses back through the portal.
     */
    PortalExit selectPortalExit(String arrivalPortalNode, String destination, RouteMode configuredMode,
                                String arrivedPortalEdgeId) {
        if (arrivalPortalNode == null || destination == null) {
            return new PortalExit(null, null);
        }
        BlockKey portalRailKey = TrackNodes.location(arrivalPortalNode);
        boolean destHere = portalRailKey != null && hasDestinationInWorld(destination, portalRailKey.world());
        RouteMode mode = effectiveRouteMode(configuredMode, true, destHere);
        boolean allowPortal = mode != RouteMode.NORMAL;
        List<String> targets = allowPortal
            ? targetNodes(destination)
            : (portalRailKey == null ? targetNodes(destination) : targetNodesInWorld(destination, portalRailKey.world()));
        if (targets.isEmpty()) {
            return new PortalExit(null, null);
        }
        searches++;
        Router.Route route = router.find(arrivalPortalNode, null, targets, mode, arrivedPortalEdgeId);
        if (route != null && !route.arcs().isEmpty()) {
            Router.Arc first = route.arcs().getFirst();
            Side launch = graph.departureSide(arrivalPortalNode, first.edge());
            return new PortalExit(route, launch);
        }
        if (portalRailKey != null && graph.hasTargetUnloadedFrontier(targets, allowPortal)) {
            List<Side> unloaded = graph.unloadedDepartureSides(arrivalPortalNode, null, allowPortal);
            Side launch = bestDirectionTowards(portalRailKey, unloaded, targets);
            return new PortalExit(null, launch);
        }
        return new PortalExit(null, null);
    }

    double estimateRemainingBlocks(Block rail, double dx, double dz, String destination, boolean allowProbe) {
        return estimateRemainingTrip(rail, dx, dz, destination, RouteMode.NORMAL, allowProbe).remainingBlocks();
    }

    /**
     * Read-only shortest-path remaining distance (actual rail travel-blocks across current + subsequent dimensions)
     * and remaining portal transfer seconds from {@code rail} to {@code destination} under {@code mode}.
     */
    TripEstimate estimateRemainingTrip(Block rail, double dx, double dz, String destination,
                                       RouteMode mode, boolean allowProbe) {
        if (rail == null || destination == null || !Tag.RAILS.isTagged(rail.getType())) {
            return TripEstimate.UNKNOWN;
        }
        RouteMode effectiveMode = mode == null ? RouteMode.NORMAL : mode;
        boolean allowPortal = effectiveMode != RouteMode.NORMAL;
        List<String> targets = allowPortal
            ? targetNodes(destination)
            : targetNodesInWorld(destination, rail.getWorld().getUID());
        if (targets.isEmpty()) {
            return TripEstimate.UNKNOWN;
        }
        BlockKey railKey = BlockKey.of(rail);
        String node = graph.nodeAt(railKey);
        if (node != null) {
            if (targets.contains(node)) {
                return new TripEstimate(0.0, 0.0);
            }
            Side noExit = null;
            if (TrackNodes.isJunction(node) && dx * dx + dz * dz >= 1e-6) {
                noExit = Side.dominant(-dx, -dz);
            }
            Router.Route route = router.find(node, noExit, targets, effectiveMode);
            if (route == null && noExit != null) {
                route = router.find(node, null, targets, effectiveMode);
            }
            return route == null
                ? TripEstimate.UNKNOWN
                : new TripEstimate(Math.max(0.0, route.travelBlocks()), Math.max(0.0, route.portalSeconds()));
        }

        double baseBps = speed.effectiveSpeedBps((OxidationState) null, null);
        // 1. Moving on an indexed track: follow the cart's current direction of travel first.
        if (dx * dx + dz * dz >= 1e-6) {
            TripEstimate forward = bestAheadRemaining(
                graph.aheadWithTravelDistance(railKey, dx, dz), targets, baseBps, effectiveMode);
            if (forward.valid()) {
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
            TripEstimate indexed = bestAheadRemaining(both, targets, baseBps, effectiveMode);
            if (indexed.valid()) {
                return indexed;
            }
        }

        // 3. Unindexed rail fallback: throttled probe via planFromRail.
        if (!allowProbe) {
            return TripEstimate.UNKNOWN;
        }
        RailPlan plan = planFromRail(rail, destination, effectiveMode);
        if (plan.alreadyAtDestination()) {
            return new TripEstimate(0.0, 0.0);
        }
        if (plan.reachability() == Reachability.REACHABLE && plan.route() != null) {
            return new TripEstimate(
                Math.max(0.0, plan.blocksToStart() + plan.route().travelBlocks()),
                Math.max(0.0, plan.route().portalSeconds()));
        }
        return TripEstimate.UNKNOWN;
    }

    private TripEstimate bestAheadRemaining(List<TrackGraph.AheadDistance> ahead, List<String> targets,
                                            double baseBps, RouteMode mode) {
        if (ahead == null || ahead.isEmpty()) {
            return TripEstimate.UNKNOWN;
        }
        Router.Route bestRoute = null;
        double bestRemaining = Double.NaN;
        double bestPortalSeconds = 0.0;
        double bestCost = Double.POSITIVE_INFINITY;
        for (TrackGraph.AheadDistance a : ahead) {
            Router.Route route = router.find(a.node(), a.entry(), targets, mode);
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
                bestPortalSeconds = Math.max(0.0, route.portalSeconds());
            }
        }
        return Double.isFinite(bestRemaining) ? new TripEstimate(bestRemaining, bestPortalSeconds) : TripEstimate.UNKNOWN;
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

    Router.Arc exitAt(Player player, String destination, String junction, Side entry) {
        return exitAt(player, destination, RouteMode.NORMAL, junction, entry);
    }

    /**
     * The arc to leave {@code junction} by when entering it from {@code entry} under {@code mode}, or null if no
     * track leads there. Follows the stored plan; searches again only on a deviation or route-mode change.
     */
    Router.Arc exitAt(Player player, String destination, RouteMode mode, String junction, Side entry) {
        RouteMode effectiveMode = mode == null ? RouteMode.NORMAL : mode;
        Plan plan = plans.get(player.getUniqueId());
        if (plan != null && plan.destination.equals(destination) && plan.routeMode == effectiveMode) {
            int i = plan.find(junction);
            Side planned = i >= 0 ? plan.exits.get(i).exit() : null;
            if (planned != null && planned != entry) {
                plan.next = i + 1;
                return plan.exits.get(i);
            }
            if (plan.route == null && plan.junctions.isEmpty() && failKey(junction, entry).equals(plan.lastFailedAt)
                && plan.failedVersion == router.version()) {
                return null;
            }
        }
        Router.Route route = search(junction, entry, destination, effectiveMode, null);
        Plan replanned = new Plan(destination, effectiveMode, route);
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

    /** Computes the next junction exit arc for an empty (unridden) bound minecart. */
    Router.Arc exitForUnriddenCart(String destination, RouteMode mode, String junction, Side entry) {
        if (destination == null || junction == null) {
            return null;
        }
        Router.Route route = search(junction, entry, destination, mode == null ? RouteMode.NORMAL : mode, null);
        if (route == null || route.arcs().isEmpty()) {
            return null;
        }
        Router.Arc first = route.arcs().getFirst();
        return first.from().equals(junction) && first.exit() != null && first.exit() != entry ? first : null;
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

    private Router.Route search(String origin, Side noExit, String destination, RouteMode mode, String excludedEdgeId) {
        BlockKey originKey = TrackNodes.location(origin);
        List<String> targets = (mode == RouteMode.NORMAL && originKey != null)
            ? targetNodesInWorld(destination, originKey.world())
            : targetNodes(destination);
        searches++;
        return router.find(origin, noExit, targets, mode, excludedEdgeId);
    }

    String nearestNode(Location here) {
        if (here == null || here.getWorld() == null) {
            return null;
        }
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
