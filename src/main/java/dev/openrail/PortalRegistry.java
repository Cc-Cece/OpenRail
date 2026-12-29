package dev.openrail;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;

import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

/**
 * Every known {@code [portal]} trigger rail, keyed by its rail block ({@code 1..maxDepth} below the sign,
 * plus an optional 1-block laterally adjacent parallel twin rail managed by the same sign).
 *
 * <p>Automatic pairing rules:
 * <ul>
 *   <li>Only {@link World.Environment#NORMAL} (Overworld) and {@link World.Environment#NETHER} (Nether)
 *       portal sides with matching case-insensitive pair IDs in distinct worlds form a pair.</li>
 *   <li>Two endpoints in the same world or same dimension never pair with each other.</li>
 *   <li>When both sides have known exit directions, the turn angle between entry and partner exit must be
 *       at most 90° on both ends; incompatible orientations do not pair.</li>
 *   <li>When more than one sign shares the same ID in the same dimension, the earliest-registered sign
 *       (ordered deterministically by {@code registeredAtMs ASC, sign.toString() ASC}) wins as the active
 *       side for that dimension.</li>
 *   <li>For dual-track portals, lanes pair symmetrically by lateral position relative to entry/exit:
 *       {@code A.LEFT <-> B.RIGHT} and {@code A.RIGHT <-> B.LEFT} so outbound tracks land on outbound tracks
 *       and return tracks land on return tracks under both right-hand and left-hand traffic.</li>
 * </ul>
 * Persisted to {@code plugins/OpenRail/portals.yml} (backward-compatible with legacy single-track files) and
 * kept in sync by {@link SignIndexListener}.
 */
public final class PortalRegistry {

    /** Lateral identity of a trigger rail relative to the portal's {@code exitDir}. */
    public enum Lane {
        /** Single-track portal (no parallel twin rail). */
        SINGLE,
        /** Left track when facing {@code exitDir} (right track when facing {@code entryDir}). */
        LEFT,
        /** Right track when facing {@code exitDir} (left track when facing {@code entryDir}). */
        RIGHT;

        public Lane opposite() {
            return switch (this) {
                case LEFT -> RIGHT;
                case RIGHT -> LEFT;
                case SINGLE -> SINGLE;
            };
        }

        public static Lane parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return SINGLE;
            }
            try {
                return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return SINGLE;
            }
        }
    }

    public record PortalEndpoint(BlockKey rail, BlockKey sign, String id, String normalizedId,
                                 World.Environment environment, long registeredAtMs,
                                 Side exitDir, Lane lane, BlockKey twinRail, BlockKey pairedRail) {
        /** Backward-compatible 6-arg constructor for legacy single-track endpoints. */
        public PortalEndpoint(BlockKey rail, BlockKey sign, String id, String normalizedId,
                              World.Environment environment, long registeredAtMs) {
            this(rail, sign, id, normalizedId, environment, registeredAtMs, null, Lane.SINGLE, null, null);
        }

        public PortalEndpoint {
            normalizedId = PortalSign.normalizeId(id);
            lane = lane == null ? Lane.SINGLE : lane;
        }

        public String node() {
            return TrackNodes.portal(rail);
        }

        public Side entryDir() {
            return exitDir == null ? null : exitDir.opposite();
        }

        public boolean isDualTrack() {
            return twinRail != null && lane != Lane.SINGLE;
        }

        PortalEndpoint withPairedRail(BlockKey newPairedRail) {
            if (Objects.equals(pairedRail, newPairedRail)) {
                return this;
            }
            return new PortalEndpoint(rail, sign, id, normalizedId, environment, registeredAtMs,
                exitDir, lane, twinRail, newPairedRail);
        }

        PortalEndpoint asSingleTrack() {
            if (lane == Lane.SINGLE && twinRail == null) {
                return this;
            }
            return new PortalEndpoint(rail, sign, id, normalizedId, environment, registeredAtMs,
                exitDir, Lane.SINGLE, null, pairedRail);
        }
    }

    /** Logical portal side managed by a single {@code [portal]} sign (1 rail for single-track, 2 for dual-track). */
    public record PortalSide(BlockKey sign, String id, String normalizedId, World.Environment environment,
                             long registeredAtMs, Side exitDir, PortalEndpoint primary,
                             List<PortalEndpoint> endpoints) {
        public Side entryDir() {
            return exitDir == null ? null : exitDir.opposite();
        }

        public UUID world() {
            return primary.rail().world();
        }

        public boolean isDualTrack() {
            return endpointForLane(Lane.LEFT) != null && endpointForLane(Lane.RIGHT) != null;
        }

        public PortalEndpoint endpointForLane(Lane lane) {
            for (PortalEndpoint ep : endpoints) {
                if (ep.lane() == lane) {
                    return ep;
                }
            }
            return null;
        }
    }

    /** One cross-dimension rail-to-rail link within a paired portal. */
    public record LaneLink(PortalEndpoint overworld, PortalEndpoint nether, String edgeId) {
    }

    public record PortalPair(String normalizedId, PortalEndpoint overworld, PortalEndpoint nether,
                             PortalSide overworldSide, PortalSide netherSide,
                             List<LaneLink> links, Map<BlockKey, PortalEndpoint> partnerByRail) {

        /** Convenience constructor for single-track pairs. */
        public PortalPair(String normalizedId, PortalEndpoint overworld, PortalEndpoint nether) {
            this(normalizedId, overworld, nether,
                new PortalSide(overworld.sign(), overworld.id(), normalizedId, overworld.environment(),
                    overworld.registeredAtMs(), overworld.exitDir(), overworld, List.of(overworld)),
                new PortalSide(nether.sign(), nether.id(), normalizedId, nether.environment(),
                    nether.registeredAtMs(), nether.exitDir(), nether, List.of(nether)),
                List.of(new LaneLink(overworld, nether, laneEdgeId(normalizedId, overworld.rail(), nether.rail()))),
                Map.of(overworld.rail(), nether, nether.rail(), overworld));
        }

        /** Shared group key for all lane edges of this portal pair (used by Router to prevent lane-hop bounce). */
        public String portalGroup() {
            return "portal:" + normalizedId;
        }

        public String edgeId() {
            return laneEdgeId(normalizedId, overworld.rail(), nether.rail());
        }

        public boolean isDualTrack() {
            return links.size() >= 2;
        }

        public PortalEndpoint partnerOf(BlockKey rail) {
            return rail == null ? null : partnerByRail.get(rail);
        }

        static String laneEdgeId(String normalizedId, BlockKey owRail, BlockKey neRail) {
            return "portal:" + normalizedId + ":" + owRail + "<->" + neRail;
        }
    }

    private static final Comparator<PortalEndpoint> EARLIEST_ENDPOINT_ORDER = Comparator
        .comparingLong(PortalEndpoint::registeredAtMs)
        .thenComparing(e -> e.rail().toString());

    private static final Comparator<PortalSide> EARLIEST_SIDE_ORDER = Comparator
        .comparingLong(PortalSide::registeredAtMs)
        .thenComparing(s -> s.primary().rail().toString());

    private final Plugin plugin;
    private final File file;
    private final ChunkedIndex<PortalEndpoint> index = new ChunkedIndex<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    /** normalizedId -> active Overworld/Nether pair */
    private Map<String, PortalPair> activePairs = Map.of();
    /** active endpoint rail -> its active pair */
    private Map<BlockKey, PortalPair> activeByRail = Map.of();
    private boolean dirty;

    public PortalRegistry(Plugin plugin, File dataFolder) {
        this.plugin = plugin;
        this.file = dataFolder == null ? null : new File(dataFolder, "portals.yml");
    }

    public static boolean isSupportedEnvironment(World.Environment env) {
        return env == World.Environment.NORMAL || env == World.Environment.NETHER;
    }

    public void addListener(Runnable listener) {
        listeners.add(listener);
    }

    public PortalEndpoint at(BlockKey rail) {
        return index.get(rail);
    }

    public List<PortalEndpoint> all() {
        return List.copyOf(index.view().values());
    }

    public List<PortalPair> activePairs() {
        return List.copyOf(activePairs.values());
    }

    public PortalPair activePairById(String rawId) {
        return activePairs.get(PortalSign.normalizeId(rawId));
    }

    /** Returns the active pair if {@code rail} is one of its active endpoints (primary or twin), or {@code null}. */
    public PortalPair activePairForRail(BlockKey rail) {
        return activeByRail.get(rail);
    }

    /** Returns all endpoints currently owned by {@code signKey} (chunk-boundary safe). */
    public List<PortalEndpoint> endpointsForSign(BlockKey signKey) {
        if (signKey == null) {
            return List.of();
        }
        List<PortalEndpoint> result = new ArrayList<>(2);
        for (PortalEndpoint ep : index.view().values()) {
            if (ep.sign().equals(signKey)) {
                result.add(ep);
            }
        }
        result.sort(EARLIEST_ENDPOINT_ORDER);
        return result;
    }

    /**
     * Returns the earliest existing endpoint with the same normalized ID and same dimension, excluding
     * {@code excludeRail} and {@code excludeSign} (used to warn builders about duplicate IDs).
     */
    public PortalEndpoint findDuplicateInDimension(String rawId, World.Environment env,
                                                   BlockKey excludeRail, BlockKey excludeSign) {
        if (!isSupportedEnvironment(env)) {
            return null;
        }
        String norm = PortalSign.normalizeId(rawId);
        if (norm.isEmpty()) {
            return null;
        }
        PortalEndpoint best = null;
        for (PortalEndpoint ep : index.view().values()) {
            if (ep.environment() != env || !ep.normalizedId().equals(norm)) {
                continue;
            }
            if (excludeRail != null && ep.rail().equals(excludeRail)) {
                continue;
            }
            if (excludeSign != null && ep.sign().equals(excludeSign)) {
                continue;
            }
            if (best == null || EARLIEST_ENDPOINT_ORDER.compare(ep, best) < 0) {
                best = ep;
            }
        }
        return best;
    }

    /** Returns the earliest existing endpoint in the opposite dimension with matching normalized ID, or {@code null}. */
    public PortalEndpoint findOppositePartner(String rawId, World.Environment env, BlockKey selfRail) {
        PortalSide side = findOppositePartnerSide(rawId, env, selfRail);
        return side == null ? null : side.primary();
    }

    /** Returns the earliest existing {@link PortalSide} in the opposite dimension with matching normalized ID. */
    public PortalSide findOppositePartnerSide(String rawId, World.Environment env, BlockKey selfRail) {
        if (!isSupportedEnvironment(env)) {
            return null;
        }
        World.Environment targetEnv = env == World.Environment.NORMAL
            ? World.Environment.NETHER
            : World.Environment.NORMAL;
        String norm = PortalSign.normalizeId(rawId);
        if (norm.isEmpty()) {
            return null;
        }
        PortalSide best = null;
        for (PortalSide side : collectSides()) {
            if (side.environment() != targetEnv || !side.normalizedId().equals(norm)) {
                continue;
            }
            if (selfRail != null && side.world().equals(selfRail.world())) {
                continue;
            }
            if (best == null || EARLIEST_SIDE_ORDER.compare(side, best) < 0) {
                best = side;
            }
        }
        return best;
    }

    /** Registers a single-track portal endpoint (legacy/compatibility API). */
    public void put(BlockKey rail, BlockKey sign, PortalSign portalSign,
                    World.Environment env, long nowMs) {
        if (rail == null || sign == null || portalSign == null || !isSupportedEnvironment(env)) {
            return;
        }
        PortalEndpoint existing = index.get(rail);
        long timestamp = (existing != null
            && existing.sign().equals(sign)
            && existing.normalizedId().equals(portalSign.normalizedId())
            && existing.environment() == env)
            ? existing.registeredAtMs()
            : nowMs;
        put(new PortalEndpoint(rail, sign, portalSign.id(), portalSign.normalizedId(), env, timestamp));
    }

    /**
     * Registers a {@code [portal]} sign managing either a single rail ({@code twinRail == null}) or a
     * parallel dual-track pair ({@code primaryRail} + {@code twinRail}) with validated {@code exitDir}.
     * Computes left/right {@link Lane} identities immediately and updates paired lane correspondence.
     */
    public void putGroup(BlockKey sign, PortalSign portalSign, World.Environment env, Side exitDir,
                         BlockKey primaryRail, BlockKey twinRail, long nowMs) {
        if (sign == null || portalSign == null || primaryRail == null || !isSupportedEnvironment(env)) {
            return;
        }
        if (twinRail != null && twinRail.equals(primaryRail)) {
            twinRail = null;
        }

        // Preserve earliest registeredAtMs when re-registering the same sign with the same ID & dimension.
        long timestamp = nowMs;
        for (PortalEndpoint ep : endpointsForSign(sign)) {
            if (ep.normalizedId().equals(portalSign.normalizedId()) && ep.environment() == env) {
                timestamp = Math.min(timestamp, ep.registeredAtMs());
            }
        }

        Set<BlockKey> keep = twinRail == null ? Set.of(primaryRail) : Set.of(primaryRail, twinRail);
        boolean modified = removeBySignInternal(sign, keep);

        if (twinRail == null || exitDir == null) {
            PortalEndpoint existing = index.get(primaryRail);
            BlockKey prevPaired = existing == null ? null : existing.pairedRail();
            PortalEndpoint ep = new PortalEndpoint(primaryRail, sign, portalSign.id(), portalSign.normalizedId(),
                env, timestamp, exitDir, Lane.SINGLE, null, prevPaired);
            PortalEndpoint old = index.put(primaryRail, ep);
            if (!ep.equals(old)) {
                modified = true;
            }
        } else {
            Lane primaryLane = PortalValidation.laneRelativeToExit(primaryRail, twinRail, exitDir);
            Lane twinLane = primaryLane.opposite();
            PortalEndpoint existingPrimary = index.get(primaryRail);
            PortalEndpoint existingTwin = index.get(twinRail);

            PortalEndpoint epPrimary = new PortalEndpoint(primaryRail, sign, portalSign.id(), portalSign.normalizedId(),
                env, timestamp, exitDir, primaryLane, twinRail,
                existingPrimary == null ? null : existingPrimary.pairedRail());
            PortalEndpoint epTwin = new PortalEndpoint(twinRail, sign, portalSign.id(), portalSign.normalizedId(),
                env, timestamp, exitDir, twinLane, primaryRail,
                existingTwin == null ? null : existingTwin.pairedRail());

            if (!epPrimary.equals(index.put(primaryRail, epPrimary))) {
                modified = true;
            }
            if (!epTwin.equals(index.put(twinRail, epTwin))) {
                modified = true;
            }
        }
        if (modified) {
            changed();
        }
    }

    void put(PortalEndpoint endpoint) {
        if (endpoint == null || !isSupportedEnvironment(endpoint.environment())) {
            return;
        }
        PortalEndpoint old = index.put(endpoint.rail(), endpoint);
        if (endpoint.equals(old)) {
            return;
        }
        changed();
    }

    public void remove(BlockKey rail) {
        if (rail == null) {
            return;
        }
        PortalEndpoint removed = index.remove(rail);
        if (removed == null) {
            return;
        }
        // If this rail had a surviving parallel twin owned by the same sign, downgrade the survivor to single-track.
        if (removed.twinRail() != null) {
            PortalEndpoint survivor = index.get(removed.twinRail());
            if (survivor != null && survivor.sign().equals(removed.sign())) {
                index.put(survivor.rail(), survivor.asSingleTrack());
            }
        }
        changed();
    }

    /** Removes any portal endpoint bound to {@code signKey}, except at {@code keepRail} (if non-null). */
    public void removeBySign(BlockKey signKey, BlockKey keepRail) {
        removeBySignKeeping(signKey, keepRail == null ? Set.of() : Set.of(keepRail));
    }

    /** Removes any portal endpoint bound to {@code signKey} whose rail is not in {@code keepRails}. */
    public void removeBySignKeeping(BlockKey signKey, Set<BlockKey> keepRails) {
        if (signKey == null) {
            return;
        }
        if (removeBySignInternal(signKey, keepRails == null ? Set.of() : keepRails)) {
            changed();
        }
    }

    private boolean removeBySignInternal(BlockKey signKey, Set<BlockKey> keepRails) {
        List<BlockKey> toRemove = new ArrayList<>();
        for (PortalEndpoint ep : index.view().values()) {
            if (ep.sign().equals(signKey) && !keepRails.contains(ep.rail())) {
                toRemove.add(ep.rail());
            }
        }
        boolean modified = false;
        for (BlockKey railKey : toRemove) {
            if (index.remove(railKey) != null) {
                modified = true;
            }
        }
        return modified;
    }

    /**
     * Replaces everything known for signs residing in {@code chunk} with what a scan of {@code chunk} found
     * (rail -> endpoint). Preserves twin rails that happen to sit in {@code chunk} but belong to a sign in a
     * neighboring chunk.
     */
    public void syncChunk(BlockKey.ChunkKey chunk, Map<BlockKey, PortalEndpoint> found) {
        boolean modified = false;
        List<BlockKey> stale = new ArrayList<>();
        for (PortalEndpoint ep : index.view().values()) {
            if (ep.sign().chunk().equals(chunk) && !found.containsKey(ep.rail())) {
                stale.add(ep.rail());
            }
        }
        for (BlockKey key : stale) {
            if (index.remove(key) != null) {
                modified = true;
            }
        }
        for (PortalEndpoint ep : found.values()) {
            if (!isSupportedEnvironment(ep.environment())) {
                continue;
            }
            PortalEndpoint existing = index.get(ep.rail());
            PortalEndpoint toStore = (existing != null
                && existing.sign().equals(ep.sign())
                && existing.normalizedId().equals(ep.normalizedId())
                && existing.environment() == ep.environment())
                ? new PortalEndpoint(ep.rail(), ep.sign(), ep.id(), ep.normalizedId(),
                    ep.environment(), existing.registeredAtMs(),
                    ep.exitDir() != null ? ep.exitDir() : existing.exitDir(),
                    ep.lane(), ep.twinRail(), existing.pairedRail())
                : ep;
            PortalEndpoint old = index.put(toStore.rail(), toStore);
            if (!toStore.equals(old)) {
                modified = true;
            }
        }
        if (modified) {
            changed();
        }
    }

    /** Builds cross-dimension {@link TrackEdge}s for all currently active portal pairs (1 per lane link). */
    List<TrackEdge> buildPortalEdges(double portalEdgeCostSeconds) {
        if (activePairs.isEmpty()) {
            return List.of();
        }
        List<TrackEdge> edges = new ArrayList<>(activePairs.size() * 2);
        for (PortalPair pair : activePairs.values()) {
            String group = pair.portalGroup();
            for (LaneLink link : pair.links()) {
                String nodeA = link.overworld().node();
                String nodeB = link.nether().node();
                if (nodeA.compareTo(nodeB) <= 0) {
                    edges.add(TrackEdge.portal(link.edgeId(), group, nodeA, nodeB, portalEdgeCostSeconds));
                } else {
                    edges.add(TrackEdge.portal(link.edgeId(), group, nodeB, nodeA, portalEdgeCostSeconds));
                }
            }
        }
        return List.copyOf(edges);
    }

    private void changed() {
        dirty = true;
        recomputePairs(true);
        listeners.forEach(Runnable::run);
    }

    private List<PortalSide> collectSides() {
        Map<BlockKey, List<PortalEndpoint>> bySign = new LinkedHashMap<>();
        for (PortalEndpoint ep : index.view().values()) {
            bySign.computeIfAbsent(ep.sign(), k -> new ArrayList<>(2)).add(ep);
        }
        List<PortalSide> sides = new ArrayList<>(bySign.size());
        for (Map.Entry<BlockKey, List<PortalEndpoint>> entry : bySign.entrySet()) {
            List<PortalEndpoint> eps = entry.getValue();
            eps.sort(EARLIEST_ENDPOINT_ORDER);
            // Primary rail is the rail directly below the sign (same x, z), or fallback to earliest.
            PortalEndpoint primary = eps.getFirst();
            BlockKey sign = entry.getKey();
            long minReg = Long.MAX_VALUE;
            Side exitDir = null;
            for (PortalEndpoint ep : eps) {
                minReg = Math.min(minReg, ep.registeredAtMs());
                if (exitDir == null && ep.exitDir() != null) {
                    exitDir = ep.exitDir();
                }
                if (ep.rail().x() == sign.x() && ep.rail().z() == sign.z()) {
                    primary = ep;
                }
            }
            sides.add(new PortalSide(sign, primary.id(), primary.normalizedId(), primary.environment(),
                minReg, exitDir, primary, List.copyOf(eps)));
        }
        return sides;
    }

    /**
     * Recomputes deterministic active pairs using earliest-registered portal side per (normalizedId, environment),
     * enforcing angle compatibility (<= 90°) and computing left/right lane-to-lane partner mappings.
     */
    private void recomputePairs(boolean markDirtyOnPairChange) {
        Map<String, PortalSide> bestOverworld = new HashMap<>();
        Map<String, PortalSide> bestNether = new HashMap<>();
        for (PortalSide side : collectSides()) {
            if (side.environment() == World.Environment.NORMAL) {
                PortalSide cur = bestOverworld.get(side.normalizedId());
                if (cur == null || EARLIEST_SIDE_ORDER.compare(side, cur) < 0) {
                    bestOverworld.put(side.normalizedId(), side);
                }
            } else if (side.environment() == World.Environment.NETHER) {
                PortalSide cur = bestNether.get(side.normalizedId());
                if (cur == null || EARLIEST_SIDE_ORDER.compare(side, cur) < 0) {
                    bestNether.put(side.normalizedId(), side);
                }
            }
        }

        Map<BlockKey, BlockKey> computedPairedRails = new HashMap<>();
        Map<String, PortalPair> pairs = new LinkedHashMap<>();
        Map<BlockKey, PortalPair> byRail = new HashMap<>();

        for (Map.Entry<String, PortalSide> entry : bestOverworld.entrySet()) {
            String id = entry.getKey();
            PortalSide owSide = entry.getValue();
            PortalSide neSide = bestNether.get(id);
            if (neSide == null || owSide.world().equals(neSide.world())) {
                continue;
            }
            // Enforce <= 90° turn angle compatibility when both sides have known exit directions.
            if (owSide.exitDir() != null && neSide.exitDir() != null
                && !PortalValidation.isValidPairAngles(
                    owSide.entryDir(), owSide.exitDir(), neSide.entryDir(), neSide.exitDir())) {
                continue;
            }

            List<LaneLink> links = new ArrayList<>(2);
            Map<BlockKey, PortalEndpoint> partnerMap = new LinkedHashMap<>();

            if (owSide.isDualTrack() && neSide.isDualTrack()) {
                // Symmetric lateral pairing: OW.LEFT <-> NE.RIGHT and OW.RIGHT <-> NE.LEFT.
                PortalEndpoint owLeft = owSide.endpointForLane(Lane.LEFT);
                PortalEndpoint owRight = owSide.endpointForLane(Lane.RIGHT);
                PortalEndpoint neLeft = neSide.endpointForLane(Lane.LEFT);
                PortalEndpoint neRight = neSide.endpointForLane(Lane.RIGHT);

                PortalEndpoint owLeftUpd = owLeft.withPairedRail(neRight.rail());
                PortalEndpoint neRightUpd = neRight.withPairedRail(owLeft.rail());
                PortalEndpoint owRightUpd = owRight.withPairedRail(neLeft.rail());
                PortalEndpoint neLeftUpd = neLeft.withPairedRail(owRight.rail());

                links.add(new LaneLink(owLeftUpd, neRightUpd,
                    PortalPair.laneEdgeId(id, owLeftUpd.rail(), neRightUpd.rail())));
                links.add(new LaneLink(owRightUpd, neLeftUpd,
                    PortalPair.laneEdgeId(id, owRightUpd.rail(), neLeftUpd.rail())));

                partnerMap.put(owLeftUpd.rail(), neRightUpd);
                partnerMap.put(neRightUpd.rail(), owLeftUpd);
                partnerMap.put(owRightUpd.rail(), neLeftUpd);
                partnerMap.put(neLeftUpd.rail(), owRightUpd);

                computedPairedRails.put(owLeftUpd.rail(), neRightUpd.rail());
                computedPairedRails.put(neRightUpd.rail(), owLeftUpd.rail());
                computedPairedRails.put(owRightUpd.rail(), neLeftUpd.rail());
                computedPairedRails.put(neLeftUpd.rail(), owRightUpd.rail());
            } else if (!owSide.isDualTrack() && !neSide.isDualTrack()) {
                // Legacy / single-track pairing.
                PortalEndpoint ow = owSide.primary().withPairedRail(neSide.primary().rail());
                PortalEndpoint ne = neSide.primary().withPairedRail(owSide.primary().rail());
                links.add(new LaneLink(ow, ne, PortalPair.laneEdgeId(id, ow.rail(), ne.rail())));
                partnerMap.put(ow.rail(), ne);
                partnerMap.put(ne.rail(), ow);
                computedPairedRails.put(ow.rail(), ne.rail());
                computedPairedRails.put(ne.rail(), ow.rail());
            } else if (owSide.isDualTrack()) {
                // Mixed: Overworld dual-track + Nether single-track.
                PortalEndpoint neTarget = neSide.primary();
                PortalEndpoint owLanding = owSide.endpointForLane(Lane.RIGHT);
                if (owLanding == null) {
                    owLanding = owSide.primary();
                }
                PortalEndpoint neUpd = neTarget.withPairedRail(owLanding.rail());
                partnerMap.put(neUpd.rail(), owLanding.withPairedRail(neUpd.rail()));
                computedPairedRails.put(neUpd.rail(), owLanding.rail());
                for (PortalEndpoint owEp : owSide.endpoints()) {
                    PortalEndpoint owUpd = owEp.withPairedRail(neUpd.rail());
                    links.add(new LaneLink(owUpd, neUpd, PortalPair.laneEdgeId(id, owUpd.rail(), neUpd.rail())));
                    partnerMap.put(owUpd.rail(), neUpd);
                    computedPairedRails.put(owUpd.rail(), neUpd.rail());
                }
            } else {
                // Mixed: Overworld single-track + Nether dual-track.
                PortalEndpoint owTarget = owSide.primary();
                PortalEndpoint neLanding = neSide.endpointForLane(Lane.RIGHT);
                if (neLanding == null) {
                    neLanding = neSide.primary();
                }
                PortalEndpoint owUpd = owTarget.withPairedRail(neLanding.rail());
                partnerMap.put(owUpd.rail(), neLanding.withPairedRail(owUpd.rail()));
                computedPairedRails.put(owUpd.rail(), neLanding.rail());
                for (PortalEndpoint neEp : neSide.endpoints()) {
                    PortalEndpoint neUpd = neEp.withPairedRail(owUpd.rail());
                    links.add(new LaneLink(owUpd, neUpd, PortalPair.laneEdgeId(id, owUpd.rail(), neUpd.rail())));
                    partnerMap.put(neUpd.rail(), owUpd);
                    computedPairedRails.put(neUpd.rail(), owUpd.rail());
                }
            }

            PortalEndpoint owPrimary = owSide.primary().withPairedRail(computedPairedRails.get(owSide.primary().rail()));
            PortalEndpoint nePrimary = neSide.primary().withPairedRail(computedPairedRails.get(neSide.primary().rail()));
            PortalPair pair = new PortalPair(id, owPrimary, nePrimary, owSide, neSide,
                List.copyOf(links), Map.copyOf(partnerMap));
            pairs.put(id, pair);
            for (BlockKey railKey : partnerMap.keySet()) {
                byRail.put(railKey, pair);
            }
        }

        // Sync computed pairedRail back onto every indexed endpoint so portals.yml persists the lane mapping.
        for (PortalEndpoint ep : List.copyOf(index.view().values())) {
            BlockKey newPaired = computedPairedRails.get(ep.rail());
            PortalEndpoint updated = ep.withPairedRail(newPaired);
            if (!updated.equals(ep)) {
                index.put(ep.rail(), updated);
                if (markDirtyOnPairChange) {
                    dirty = true;
                }
            }
        }

        this.activePairs = Map.copyOf(pairs);
        this.activeByRail = Map.copyOf(byRail);
    }

    // --- persistence -------------------------------------------------------------------------

    public void load() {
        if (file == null || !file.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection section = yaml.getConfigurationSection("portals");
        if (section == null) {
            return;
        }
        for (String keyStr : section.getKeys(false)) {
            BlockKey rail = BlockKey.parse(keyStr);
            ConfigurationSection entry = section.getConfigurationSection(keyStr);
            if (rail == null || entry == null) {
                continue;
            }
            BlockKey sign = BlockKey.parse(entry.getString("sign", ""));
            String id = entry.getString("id", "").trim();
            String envRaw = entry.getString("env", "");
            long registeredAt = entry.getLong("registered-at", 0L);
            if (sign == null || id.isEmpty() || envRaw.isEmpty()) {
                continue;
            }
            World.Environment env;
            try {
                env = World.Environment.valueOf(envRaw);
            } catch (IllegalArgumentException e) {
                continue;
            }
            if (!isSupportedEnvironment(env)) {
                continue;
            }
            Side exitDir = Side.parse(entry.getString("exit-dir", ""));
            Lane lane = Lane.parse(entry.getString("lane", ""));
            BlockKey twinRail = BlockKey.parse(entry.getString("twin-rail", ""));
            BlockKey pairedRail = BlockKey.parse(entry.getString("paired-rail", ""));
            index.put(rail, new PortalEndpoint(rail, sign, id, PortalSign.normalizeId(id), env, registeredAt,
                exitDir, lane, twinRail, pairedRail));
        }
        recomputePairs(false);
    }

    public void saveIfDirty() {
        if (!dirty || file == null) {
            return;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        index.view().forEach((rail, ep) -> {
            String base = "portals." + rail + ".";
            yaml.set(base + "sign", ep.sign().toString());
            yaml.set(base + "id", ep.id());
            yaml.set(base + "env", ep.environment().name());
            yaml.set(base + "registered-at", ep.registeredAtMs());
            if (ep.exitDir() != null) {
                yaml.set(base + "exit-dir", ep.exitDir().name());
            }
            if (ep.lane() != Lane.SINGLE) {
                yaml.set(base + "lane", ep.lane().name());
            }
            if (ep.twinRail() != null) {
                yaml.set(base + "twin-rail", ep.twinRail().toString());
            }
            if (ep.pairedRail() != null) {
                yaml.set(base + "paired-rail", ep.pairedRail().toString());
            }
        });
        try {
            yaml.save(file);
            dirty = false;
        } catch (IOException ex) {
            if (plugin != null) {
                plugin.getLogger().log(Level.WARNING, "Could not save " + file.getName(), ex);
            }
        }
    }
}
