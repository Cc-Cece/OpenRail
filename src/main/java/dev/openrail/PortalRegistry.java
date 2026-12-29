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
 * Every known {@code [portal]} endpoint, supporting both vehicle/rail portals ({@link PortalType#RAIL}) and
 * pedestrian walk-in portals ({@link PortalType#WALK}) across ANY dimension or within the same dimension.
 *
 * <p>Automatic pairing rules:
 * <ul>
 *   <li>Any two registered portal sides with matching case-insensitive pair IDs and matching
 *       {@link PortalType} form a pair — whether in the same world, different worlds of the same dimension,
 *       or different dimensions (Overworld, Nether, The End, Custom).</li>
 *   <li>Same-ID portals must share the same {@link PortalType} ({@code RAIL} pairs only with {@code RAIL},
 *       {@code WALK} pairs only with {@code WALK}).</li>
 *   <li>For {@link PortalType#RAIL} portals, when both sides have known exit directions, the turn angle
 *       between entry and partner exit must be at most 90° on both ends; incompatible orientations do not pair.</li>
 *   <li>When more than two sides share the same ID, the earliest-registered compatible pair
 *       (ordered deterministically by {@code registeredAtMs ASC, sign.toString() ASC}) wins as the active pair.</li>
 *   <li>Multi-track {@link PortalType#RAIL} portals (any track count/spacing inside the frame) pair
 *       by relative lateral order: the k-th track from the traveller's left on one side lands on the
 *       k-th from the left on the other side (left-to-left, right-to-right); when the two sides have
 *       different track counts the nearest relative position is used. For classic dual track this is
 *       exactly {@code A.LEFT <-> B.RIGHT} and {@code A.RIGHT <-> B.LEFT}.</li>
 * </ul>
 * Each registered portal side also persists its scanned (or default) {@link PortalCurtain}, {@link PortalType},
 * {@link PortalFill}, and plugin-placed {@code filledBlocks} in {@code plugins/OpenRail/portals.yml}
 * (backward-compatible with legacy 1.3.0 / 1.4.0 / 1.4.1 files), and is kept in sync by {@link SignIndexListener}.
 */
public final class PortalRegistry {

    /** Portal category detected automatically from whether tracks exist near the {@code [portal]} sign. */
    public enum PortalType {
        /** Vehicle/rail portal: tracks found near sign, participates in rail routing &amp; minecart transfer. */
        RAIL("车用门"),
        /** Pedestrian/walk-in portal: no tracks near sign, optional interior block fill &amp; walk-in trigger. */
        WALK("人用门");

        private final String displayName;

        PortalType(String displayName) {
            this.displayName = displayName;
        }

        public String displayName() {
            return displayName;
        }

        public static PortalType parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return RAIL;
            }
            try {
                return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return RAIL;
            }
        }
    }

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
                                 Side exitDir, Lane lane, BlockKey twinRail, BlockKey pairedRail,
                                 PortalCurtain curtain, PortalType type, PortalFill fill,
                                 List<BlockKey> filledBlocks) {
        /** Backward-compatible 6-arg constructor for legacy single-track rail endpoints. */
        public PortalEndpoint(BlockKey rail, BlockKey sign, String id, String normalizedId,
                              World.Environment environment, long registeredAtMs) {
            this(rail, sign, id, normalizedId, environment, registeredAtMs, null, Lane.SINGLE, null, null, null,
                PortalType.RAIL, PortalFill.PARTICLE, List.of());
        }

        /** Backward-compatible 10-arg constructor (1.4.0 rail endpoints without persisted curtain geometry). */
        public PortalEndpoint(BlockKey rail, BlockKey sign, String id, String normalizedId,
                              World.Environment environment, long registeredAtMs,
                              Side exitDir, Lane lane, BlockKey twinRail, BlockKey pairedRail) {
            this(rail, sign, id, normalizedId, environment, registeredAtMs, exitDir, lane, twinRail, pairedRail, null,
                PortalType.RAIL, PortalFill.PARTICLE, List.of());
        }

        /** Backward-compatible 11-arg constructor (1.4.1 rail endpoints with curtain geometry). */
        public PortalEndpoint(BlockKey rail, BlockKey sign, String id, String normalizedId,
                              World.Environment environment, long registeredAtMs,
                              Side exitDir, Lane lane, BlockKey twinRail, BlockKey pairedRail,
                              PortalCurtain curtain) {
            this(rail, sign, id, normalizedId, environment, registeredAtMs, exitDir, lane, twinRail, pairedRail,
                curtain, PortalType.RAIL, PortalFill.PARTICLE, List.of());
        }

        public PortalEndpoint {
            normalizedId = PortalSign.normalizeId(id);
            lane = lane == null ? Lane.SINGLE : lane;
            type = type == null ? PortalType.RAIL : type;
            fill = fill == null ? PortalFill.PARTICLE : fill;
            filledBlocks = filledBlocks == null ? List.of() : List.copyOf(filledBlocks);
        }

        public boolean isRailPortal() {
            return type == PortalType.RAIL;
        }

        public boolean isWalkPortal() {
            return type == PortalType.WALK;
        }

        public String node() {
            return TrackNodes.portal(rail);
        }

        public Side entryDir() {
            return exitDir == null ? null : exitDir.opposite();
        }

        public boolean isDualTrack() {
            return type == PortalType.RAIL && twinRail != null && lane != Lane.SINGLE;
        }

        PortalEndpoint withPairedRail(BlockKey newPairedRail) {
            if (Objects.equals(pairedRail, newPairedRail)) {
                return this;
            }
            return new PortalEndpoint(rail, sign, id, normalizedId, environment, registeredAtMs,
                exitDir, lane, twinRail, newPairedRail, curtain, type, fill, filledBlocks);
        }

        PortalEndpoint asSingleTrack() {
            if (lane == Lane.SINGLE && twinRail == null) {
                return this;
            }
            PortalCurtain updatedCurtain = curtain;
            if (updatedCurtain != null && !updatedCurtain.scannedFromFrame()) {
                updatedCurtain = PortalCurtain.defaultCurtain(rail, null, updatedCurtain.axis());
            }
            return new PortalEndpoint(rail, sign, id, normalizedId, environment, registeredAtMs,
                exitDir, Lane.SINGLE, null, pairedRail, updatedCurtain, type, fill, filledBlocks);
        }
    }

    /** Logical portal side managed by a single {@code [portal]} sign (1..N rails for RAIL, 1 sign anchor for WALK). */
    public record PortalSide(BlockKey sign, String id, String normalizedId, World.Environment environment,
                             long registeredAtMs, Side exitDir, PortalEndpoint primary,
                             List<PortalEndpoint> endpoints) {
        public Side entryDir() {
            return exitDir == null ? null : exitDir.opposite();
        }

        public UUID world() {
            return primary.rail().world();
        }

        public PortalType type() {
            return primary == null ? PortalType.RAIL : primary.type();
        }

        public boolean isRailPortal() {
            return type() == PortalType.RAIL;
        }

        public boolean isWalkPortal() {
            return type() == PortalType.WALK;
        }

        public PortalFill fill() {
            return primary == null ? PortalFill.PARTICLE : primary.fill();
        }

        public List<BlockKey> filledBlocks() {
            return primary == null ? List.of() : primary.filledBlocks();
        }

        /** True when this side manages two or more trigger rails (dual/multi-track). */
        public boolean isDualTrack() {
            return isRailPortal() && endpoints.size() >= 2;
        }

        /** Number of trigger rails managed by this side's sign. */
        public int trackCount() {
            return isRailPortal() ? endpoints.size() : 0;
        }

        /** Endpoints ordered left-to-right when facing {@code exitDir}. */
        public List<PortalEndpoint> orderedEndpoints() {
            return lateralOrder(endpoints, exitDir);
        }

        /** Representative block anchor (trigger rail for RAIL portals; floor center of curtain or sign for WALK). */
        public BlockKey anchor() {
            if (isRailPortal() && primary != null) {
                return primary.rail();
            }
            PortalCurtain c = effectiveCurtain();
            if (c != null) {
                return new BlockKey(world(), (c.minX() + c.maxX()) / 2, c.minY(), (c.minZ() + c.maxZ()) / 2);
            }
            return sign;
        }

        public PortalEndpoint endpointForLane(Lane lane) {
            for (PortalEndpoint ep : endpoints) {
                if (ep.lane() == lane) {
                    return ep;
                }
            }
            return null;
        }

        /** Returns the persisted {@link PortalCurtain} for this portal side, or {@code null} if not stored. */
        public PortalCurtain curtain() {
            if (primary != null && primary.curtain() != null) {
                return primary.curtain();
            }
            for (PortalEndpoint ep : endpoints) {
                if (ep.curtain() != null) {
                    return ep.curtain();
                }
            }
            return null;
        }

        /**
         * Returns the persisted curtain if present, or synthesizes the default curtain covering this side's
         * rail(s) (or sign for WALK portals) for backward compatibility with legacy portals.yml.
         */
        public PortalCurtain effectiveCurtain() {
            PortalCurtain stored = curtain();
            if (stored != null) {
                return stored;
            }
            if (primary == null) {
                return null;
            }
            if (isWalkPortal()) {
                return PortalCurtain.defaultWalkCurtain(sign, exitDir);
            }
            List<BlockKey> rails = endpoints.stream().map(PortalEndpoint::rail).toList();
            return PortalCurtain.defaultCurtainForRails(primary.rail(), rails,
                PortalCurtain.PlaneAxis.forExitDir(exitDir));
        }
    }

    /** One rail-to-rail (or walk-to-walk) link within a paired portal. */
    public record LaneLink(PortalEndpoint sideA, PortalEndpoint sideB, String edgeId) {
        /** Compatibility accessor for legacy callers. */
        public PortalEndpoint overworld() {
            return sideA.environment() == World.Environment.NORMAL ? sideA
                : (sideB.environment() == World.Environment.NORMAL ? sideB : sideA);
        }

        /** Compatibility accessor for legacy callers. */
        public PortalEndpoint nether() {
            return sideB.environment() == World.Environment.NETHER ? sideB
                : (sideA.environment() == World.Environment.NETHER ? sideA : sideB);
        }
    }

    public record PortalPair(String normalizedId, PortalEndpoint endpointA, PortalEndpoint endpointB,
                             PortalSide sideA, PortalSide sideB,
                             List<LaneLink> links, Map<BlockKey, PortalEndpoint> partnerByRail) {

        /** Convenience constructor for single-track / simple pairs. */
        public PortalPair(String normalizedId, PortalEndpoint endpointA, PortalEndpoint endpointB) {
            this(normalizedId, endpointA, endpointB,
                new PortalSide(endpointA.sign(), endpointA.id(), normalizedId, endpointA.environment(),
                    endpointA.registeredAtMs(), endpointA.exitDir(), endpointA, List.of(endpointA)),
                new PortalSide(endpointB.sign(), endpointB.id(), normalizedId, endpointB.environment(),
                    endpointB.registeredAtMs(), endpointB.exitDir(), endpointB, List.of(endpointB)),
                List.of(new LaneLink(endpointA, endpointB, laneEdgeId(normalizedId, endpointA.rail(), endpointB.rail()))),
                Map.of(endpointA.rail(), endpointB, endpointB.rail(), endpointA));
        }

        public PortalType type() {
            return sideA == null ? PortalType.RAIL : sideA.type();
        }

        public boolean isRailPortal() {
            return type() == PortalType.RAIL;
        }

        public boolean isWalkPortal() {
            return type() == PortalType.WALK;
        }

        /** Compatibility accessor: returns the Overworld endpoint if present, otherwise {@link #endpointA}. */
        public PortalEndpoint overworld() {
            if (endpointA != null && endpointA.environment() == World.Environment.NORMAL) {
                return endpointA;
            }
            if (endpointB != null && endpointB.environment() == World.Environment.NORMAL) {
                return endpointB;
            }
            return endpointA;
        }

        /** Compatibility accessor: returns the Nether endpoint if present, otherwise {@link #endpointB}. */
        public PortalEndpoint nether() {
            if (endpointB != null && endpointB.environment() == World.Environment.NETHER) {
                return endpointB;
            }
            if (endpointA != null && endpointA.environment() == World.Environment.NETHER) {
                return endpointA;
            }
            return endpointB;
        }

        public PortalSide overworldSide() {
            if (sideA != null && sideA.environment() == World.Environment.NORMAL) {
                return sideA;
            }
            if (sideB != null && sideB.environment() == World.Environment.NORMAL) {
                return sideB;
            }
            return sideA;
        }

        public PortalSide netherSide() {
            if (sideB != null && sideB.environment() == World.Environment.NETHER) {
                return sideB;
            }
            if (sideA != null && sideA.environment() == World.Environment.NETHER) {
                return sideA;
            }
            return sideB;
        }

        /** Shared group key for all lane edges of this portal pair (used by Router to prevent lane-hop bounce). */
        public String portalGroup() {
            return "portal:" + normalizedId;
        }

        public String edgeId() {
            return laneEdgeId(normalizedId, endpointA.rail(), endpointB.rail());
        }

        public boolean isDualTrack() {
            return isRailPortal() && links.size() >= 2;
        }

        public PortalEndpoint partnerOf(BlockKey rail) {
            return rail == null ? null : partnerByRail.get(rail);
        }

        public PortalSide partnerSideOf(BlockKey signKey) {
            if (signKey == null) {
                return null;
            }
            if (sideA != null && sideA.sign().equals(signKey)) {
                return sideB;
            }
            if (sideB != null && sideB.sign().equals(signKey)) {
                return sideA;
            }
            return null;
        }

        static String laneEdgeId(String normalizedId, BlockKey railA, BlockKey railB) {
            return "portal:" + normalizedId + ":" + railA + "<->" + railB;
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

    /** normalizedId -> active pair */
    private Map<String, PortalPair> activePairs = Map.of();
    /** active endpoint rail (or sign key for WALK portals) -> its active pair */
    private Map<BlockKey, PortalPair> activeByRail = Map.of();
    /** active sign key -> its active pair */
    private Map<BlockKey, PortalPair> activeBySign = Map.of();
    private boolean dirty;

    public PortalRegistry(Plugin plugin, File dataFolder) {
        this.plugin = plugin;
        this.file = dataFolder == null ? null : new File(dataFolder, "portals.yml");
    }

    /** Any loaded world environment (Overworld, Nether, The End, Custom) is supported for paired portals. */
    public static boolean isSupportedEnvironment(World.Environment env) {
        return env != null;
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

    /** Returns every registered logical portal side (one entry per {@code [portal]} sign, single or dual track). */
    public List<PortalSide> allSides() {
        return List.copyOf(collectSides());
    }

    public List<PortalPair> activePairs() {
        return List.copyOf(activePairs.values());
    }

    public PortalPair activePairById(String rawId) {
        return activePairs.get(PortalSign.normalizeId(rawId));
    }

    /** Returns the active pair if {@code rail} (or walk sign key) is one of its active endpoints, or {@code null}. */
    public PortalPair activePairForRail(BlockKey rail) {
        return activeByRail.get(rail);
    }

    /** Returns the active pair for {@code signKey} (works for both RAIL and WALK portals), or {@code null}. */
    public PortalPair activePairForSign(BlockKey signKey) {
        return signKey == null ? null : activeBySign.get(signKey);
    }

    /** Returns the registered {@link PortalSide} owned by {@code signKey}, or {@code null}. */
    public PortalSide sideForSign(BlockKey signKey) {
        if (signKey == null) {
            return null;
        }
        for (PortalSide side : collectSides()) {
            if (side.sign().equals(signKey)) {
                return side;
            }
        }
        return null;
    }

    /** Returns all registered {@link PortalSide}s sharing {@code rawId} (excluding {@code excludeSign}), earliest first. */
    public List<PortalSide> findSidesById(String rawId, BlockKey excludeSign) {
        String norm = PortalSign.normalizeId(rawId);
        if (norm.isEmpty()) {
            return List.of();
        }
        List<PortalSide> matches = new ArrayList<>();
        for (PortalSide side : collectSides()) {
            if (!side.normalizedId().equals(norm)) {
                continue;
            }
            if (excludeSign != null && side.sign().equals(excludeSign)) {
                continue;
            }
            matches.add(side);
        }
        matches.sort(EARLIEST_SIDE_ORDER);
        return matches;
    }

    /**
     * Checks whether any existing registered portal with {@code rawId} (excluding {@code excludeSign}) has a
     * different {@link PortalType} than {@code candidateType}. Returns the conflicting side or {@code null}.
     */
    public PortalSide findTypeConflict(String rawId, PortalType candidateType, BlockKey excludeSign) {
        if (candidateType == null) {
            return null;
        }
        for (PortalSide side : findSidesById(rawId, excludeSign)) {
            if (side.type() != candidateType) {
                return side;
            }
        }
        return null;
    }

    /**
     * Returns the earliest existing {@link PortalSide} with the same normalized ID (any world/dimension),
     * excluding {@code excludeSign}, or {@code null}.
     */
    public PortalSide findPartnerSide(String rawId, BlockKey excludeSign) {
        List<PortalSide> sides = findSidesById(rawId, excludeSign);
        return sides.isEmpty() ? null : sides.getFirst();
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

    /**
     * Returns the earliest existing {@link PortalSide} with matching normalized ID (in any world/dimension,
     * excluding {@code selfRail}'s side when matched), retained for compatibility with older callers.
     */
    public PortalSide findOppositePartnerSide(String rawId, World.Environment env, BlockKey selfRail) {
        if (!isSupportedEnvironment(env)) {
            return null;
        }
        String norm = PortalSign.normalizeId(rawId);
        if (norm.isEmpty()) {
            return null;
        }
        PortalSide best = null;
        for (PortalSide side : collectSides()) {
            if (!side.normalizedId().equals(norm)) {
                continue;
            }
            if (selfRail != null && (side.primary().rail().equals(selfRail) || side.sign().equals(selfRail))) {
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
        putGroup(sign, portalSign, env, exitDir, primaryRail, twinRail, null, nowMs);
    }

    /**
     * Registers a {@code [portal]} sign managing either a single rail ({@code twinRail == null}) or a
     * parallel dual-track pair ({@code primaryRail} + {@code twinRail}) with validated {@code exitDir}
     * and scanned/default {@link PortalCurtain}.
     */
    public void putGroup(BlockKey sign, PortalSign portalSign, World.Environment env, Side exitDir,
                         BlockKey primaryRail, BlockKey twinRail, PortalCurtain curtain, long nowMs) {
        List<BlockKey> rails = new ArrayList<>(2);
        if (primaryRail != null) {
            rails.add(primaryRail);
        }
        if (twinRail != null && !twinRail.equals(primaryRail)) {
            rails.add(twinRail);
        }
        putGroup(sign, portalSign, env, exitDir, rails, curtain, nowMs);
    }

    /**
     * Registers a {@code [portal]} sign managing every trigger rail inside its frame cross-section
     * (single, dual, triple, quad or more tracks, any spacing; the sign may hang on the frame top,
     * side or centre). All rails share the sign, exit direction and curtain; landing correspondence
     * is computed by relative lateral order in {@link #recomputePairs(boolean)}.
     */
    public void putGroup(BlockKey sign, PortalSign portalSign, World.Environment env, Side exitDir,
                         List<BlockKey> rails, PortalCurtain curtain, long nowMs) {
        if (sign == null || portalSign == null || rails == null || rails.isEmpty()
            || !isSupportedEnvironment(env)) {
            return;
        }
        List<BlockKey> uniqueRails = new ArrayList<>();
        for (BlockKey rail : rails) {
            if (rail != null && !uniqueRails.contains(rail)) {
                uniqueRails.add(rail);
            }
        }
        if (uniqueRails.isEmpty()) {
            return;
        }
        BlockKey primaryRail = uniqueRails.getFirst();

        // Preserve earliest registeredAtMs when re-registering the same sign with the same ID & dimension.
        long timestamp = nowMs;
        for (PortalEndpoint ep : endpointsForSign(sign)) {
            if (ep.normalizedId().equals(portalSign.normalizedId()) && ep.environment() == env) {
                timestamp = Math.min(timestamp, ep.registeredAtMs());
            }
        }

        boolean modified = removeBySignInternal(sign, Set.copyOf(uniqueRails));

        PortalCurtain effectiveCurtain = curtain != null
            ? curtain.coveringRails(uniqueRails)
            : PortalCurtain.defaultCurtainForRails(primaryRail, uniqueRails,
                PortalCurtain.PlaneAxis.forExitDir(exitDir));

        // Left-to-right order facing exitDir drives legacy lane labels and twin references.
        List<BlockKey> ordered = new ArrayList<>(uniqueRails);
        if (exitDir != null) {
            Side right = exitDir.right();
            ordered.sort(Comparator
                .comparingInt((BlockKey k) -> k.x() * right.dx + k.z() * right.dz)
                .thenComparingInt(BlockKey::x)
                .thenComparingInt(BlockKey::z));
        }
        int count = ordered.size();
        for (int i = 0; i < count; i++) {
            BlockKey rail = ordered.get(i);
            Lane lane = exitDir == null ? Lane.SINGLE : laneForIndex(i, count);
            BlockKey twin = null;
            if (count == 2) {
                twin = ordered.get(1 - i);
            } else if (count > 2) {
                twin = rail.equals(primaryRail)
                    ? ordered.stream().filter(k -> !k.equals(rail)).findFirst().orElse(null)
                    : primaryRail;
            }
            PortalEndpoint existing = index.get(rail);
            PortalEndpoint ep = new PortalEndpoint(rail, sign, portalSign.id(), portalSign.normalizedId(),
                env, timestamp, exitDir, lane, twin,
                existing == null ? null : existing.pairedRail(), effectiveCurtain);
            if (!ep.equals(index.put(rail, ep))) {
                modified = true;
            }
        }
        if (modified) {
            changed();
        }
    }

    /**
     * Registers a pedestrian ({@link PortalType#WALK}) {@code [portal]} sign with its scanned/default curtain,
     * interior {@link PortalFill}, and the exact list of plugin-filled blocks (empty for {@link PortalFill#PARTICLE}).
     */
    public void putWalk(BlockKey sign, PortalSign portalSign, World.Environment env, Side exitDir,
                        PortalCurtain curtain, PortalFill fill, List<BlockKey> filledBlocks, long nowMs) {
        if (sign == null || portalSign == null || !isSupportedEnvironment(env)) {
            return;
        }
        long timestamp = nowMs;
        for (PortalEndpoint ep : endpointsForSign(sign)) {
            if (ep.normalizedId().equals(portalSign.normalizedId())
                && ep.environment() == env
                && ep.type() == PortalType.WALK) {
                timestamp = Math.min(timestamp, ep.registeredAtMs());
            }
        }
        boolean modified = removeBySignInternal(sign, Set.of(sign));
        PortalCurtain effectiveCurtain = curtain != null ? curtain : PortalCurtain.defaultWalkCurtain(sign, exitDir);
        PortalFill effectiveFill = fill == null ? PortalFill.PARTICLE : fill;
        List<BlockKey> storedFilled = effectiveFill.fillsBlocks() && filledBlocks != null
            ? List.copyOf(filledBlocks)
            : List.of();
        PortalEndpoint existing = index.get(sign);
        BlockKey prevPaired = existing == null ? null : existing.pairedRail();
        PortalEndpoint ep = new PortalEndpoint(sign, sign, portalSign.id(), portalSign.normalizedId(),
            env, timestamp, exitDir, Lane.SINGLE, null, prevPaired, effectiveCurtain,
            PortalType.WALK, effectiveFill, storedFilled);
        if (!ep.equals(index.put(sign, ep))) {
            modified = true;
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
        // If only one rail of this sign survives, downgrade it to single-track; with 2+ survivors
        // the side stays multi-track and pairing is recomputed from the remaining rails.
        List<PortalEndpoint> survivors = endpointsForSign(removed.sign());
        if (survivors.size() == 1) {
            PortalEndpoint survivor = survivors.getFirst();
            index.put(survivor.rail(), survivor.asSingleTrack());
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
                && existing.environment() == ep.environment()
                && existing.type() == ep.type())
                ? new PortalEndpoint(ep.rail(), ep.sign(), ep.id(), ep.normalizedId(),
                    ep.environment(), existing.registeredAtMs(),
                    ep.exitDir() != null ? ep.exitDir() : existing.exitDir(),
                    ep.lane(), ep.twinRail(), existing.pairedRail(),
                    ep.curtain() != null ? ep.curtain() : existing.curtain(),
                    ep.type(), ep.fill(),
                    !ep.filledBlocks().isEmpty() ? ep.filledBlocks() : existing.filledBlocks())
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

    /** Builds {@link TrackEdge}s for all currently active {@link PortalType#RAIL} pairs (same-world or cross-world). */
    List<TrackEdge> buildPortalEdges(double portalEdgeCostSeconds) {
        if (activePairs.isEmpty()) {
            return List.of();
        }
        List<TrackEdge> edges = new ArrayList<>(activePairs.size() * 2);
        for (PortalPair pair : activePairs.values()) {
            if (!pair.isRailPortal()) {
                continue;
            }
            String group = pair.portalGroup();
            for (LaneLink link : pair.links()) {
                String nodeA = link.sideA().node();
                String nodeB = link.sideB().node();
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

    /**
     * Orders endpoints left-to-right when facing {@code exitDir} (projection onto the right-hand
     * lateral axis). Without a known exit direction, falls back to rail coordinate order.
     */
    static List<PortalEndpoint> lateralOrder(List<PortalEndpoint> endpoints, Side exitDir) {
        List<PortalEndpoint> ordered = new ArrayList<>(endpoints);
        if (exitDir == null) {
            ordered.sort(Comparator.comparingInt((PortalEndpoint e) -> e.rail().x())
                .thenComparingInt(e -> e.rail().z()));
            return ordered;
        }
        Side right = exitDir.right();
        ordered.sort(Comparator
            .comparingInt((PortalEndpoint e) -> e.rail().x() * right.dx + e.rail().z() * right.dz)
            .thenComparingInt(e -> e.rail().x())
            .thenComparingInt(e -> e.rail().z()));
        return ordered;
    }

    /**
     * Landing index on the far side for a cart entering on track {@code index} (left-to-right facing
     * this side's exit direction) of {@code fromCount} tracks, landing among {@code toCount} tracks.
     * The traveller enters facing the entry direction, so their left-to-right order is the reverse of
     * the exit-frame order; the landing preserves the traveller's relative position (left-to-left,
     * right-to-right), choosing the nearest relative position when counts differ.
     * Dual track: index 0 (LEFT) of 2 lands on index 1 (RIGHT) of 2, and vice versa.
     */
    static int partnerIndex(int index, int fromCount, int toCount) {
        if (toCount <= 1) {
            return 0;
        }
        if (fromCount <= 1) {
            // Single entry track sits at the traveller's centre: nearest relative position
            // (dual-track landing keeps the legacy RIGHT-lane choice).
            return (int) Math.round(0.5 * (toCount - 1));
        }
        double travellerFraction = (double) (fromCount - 1 - index) / (fromCount - 1);
        int landing = (int) Math.round(travellerFraction * (toCount - 1));
        return Math.max(0, Math.min(toCount - 1, landing));
    }

    /** Legacy lane label for track {@code index} of {@code count} (left-to-right facing exit). */
    static Lane laneForIndex(int index, int count) {
        if (count <= 1) {
            return Lane.SINGLE;
        }
        if (index == 0) {
            return Lane.LEFT;
        }
        if (index == count - 1) {
            return Lane.RIGHT;
        }
        return Lane.SINGLE;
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
     * Recomputes deterministic active pairs across ANY world/dimension using the earliest two compatible
     * portal sides per {@code normalizedId}:
     * <ul>
     *   <li>Same {@link PortalType} required ({@code RAIL <-> RAIL} or {@code WALK <-> WALK}).</li>
     *   <li>No dimension or world restriction (same-world and cross-world pairs are both active).</li>
     *   <li>For {@link PortalType#RAIL} pairs, enforces <= 90° turn angle compatibility when both sides have
     *       known exit directions, and computes left/right lane-to-lane partner mappings.</li>
     * </ul>
     */
    private void recomputePairs(boolean markDirtyOnPairChange) {
        Map<String, List<PortalSide>> byId = new LinkedHashMap<>();
        for (PortalSide side : collectSides()) {
            byId.computeIfAbsent(side.normalizedId(), k -> new ArrayList<>(2)).add(side);
        }

        Map<BlockKey, BlockKey> computedPairedRails = new HashMap<>();
        Map<String, PortalPair> pairs = new LinkedHashMap<>();
        Map<BlockKey, PortalPair> byRail = new HashMap<>();
        Map<BlockKey, PortalPair> bySign = new HashMap<>();

        for (Map.Entry<String, List<PortalSide>> entry : byId.entrySet()) {
            String id = entry.getKey();
            List<PortalSide> sides = entry.getValue();
            if (sides.size() < 2) {
                continue;
            }
            sides.sort(EARLIEST_SIDE_ORDER);
            PortalSide sideA = sides.getFirst();
            PortalSide sideB = null;
            for (int i = 1; i < sides.size(); i++) {
                PortalSide cand = sides.get(i);
                if (cand.sign().equals(sideA.sign()) || cand.primary().rail().equals(sideA.primary().rail())) {
                    continue;
                }
                if (cand.type() != sideA.type()) {
                    continue;
                }
                // Enforce <= 90° turn angle compatibility for RAIL pairs when both sides have known exit directions.
                if (sideA.isRailPortal() && sideA.exitDir() != null && cand.exitDir() != null
                    && !PortalValidation.isValidPairAngles(
                        sideA.entryDir(), sideA.exitDir(), cand.entryDir(), cand.exitDir())) {
                    continue;
                }
                sideB = cand;
                break;
            }
            if (sideB == null) {
                continue;
            }

            // General multi-track pairing by relative lateral order (left-to-left from the
            // traveller's perspective; nearest relative position when counts differ). Covers
            // single, dual, triple, quad and mixed-count sides uniformly.
            List<PortalEndpoint> orderedA = sideA.orderedEndpoints();
            List<PortalEndpoint> orderedB = sideB.orderedEndpoints();
            List<LaneLink> links = new ArrayList<>();
            Map<BlockKey, PortalEndpoint> partnerMap = new LinkedHashMap<>();
            java.util.Set<String> linkedPairs = new java.util.HashSet<>();
            for (int i = 0; i < orderedA.size(); i++) {
                PortalEndpoint a = orderedA.get(i);
                PortalEndpoint b = orderedB.get(partnerIndex(i, orderedA.size(), orderedB.size()));
                PortalEndpoint aUpd = a.withPairedRail(b.rail());
                PortalEndpoint bUpd = b.withPairedRail(a.rail());
                partnerMap.put(a.rail(), bUpd);
                computedPairedRails.put(a.rail(), b.rail());
                if (linkedPairs.add(a.rail() + "<->" + b.rail())) {
                    links.add(new LaneLink(aUpd, bUpd, PortalPair.laneEdgeId(id, a.rail(), b.rail())));
                }
            }
            for (int j = 0; j < orderedB.size(); j++) {
                PortalEndpoint b = orderedB.get(j);
                PortalEndpoint a = orderedA.get(partnerIndex(j, orderedB.size(), orderedA.size()));
                PortalEndpoint bUpd = b.withPairedRail(a.rail());
                PortalEndpoint aUpd = a.withPairedRail(b.rail());
                partnerMap.put(b.rail(), aUpd);
                computedPairedRails.put(b.rail(), a.rail());
                if (linkedPairs.add(a.rail() + "<->" + b.rail())) {
                    links.add(new LaneLink(aUpd, bUpd, PortalPair.laneEdgeId(id, a.rail(), b.rail())));
                }
            }

            PortalEndpoint primaryA = sideA.primary().withPairedRail(computedPairedRails.get(sideA.primary().rail()));
            PortalEndpoint primaryB = sideB.primary().withPairedRail(computedPairedRails.get(sideB.primary().rail()));
            PortalPair pair = new PortalPair(id, primaryA, primaryB, sideA, sideB,
                List.copyOf(links), Map.copyOf(partnerMap));
            pairs.put(id, pair);
            for (BlockKey railKey : partnerMap.keySet()) {
                byRail.put(railKey, pair);
            }
            bySign.put(sideA.sign(), pair);
            bySign.put(sideB.sign(), pair);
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
        this.activeBySign = Map.copyOf(bySign);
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
            PortalCurtain curtain = PortalCurtain.readFrom(entry.getConfigurationSection("curtain"));
            PortalType type = PortalType.parse(entry.getString("type", ""));
            PortalFill fill = PortalFill.parseOrDefault(entry.getString("fill", ""), PortalFill.PARTICLE);
            List<BlockKey> filledBlocks = new ArrayList<>();
            for (String rawBlock : entry.getStringList("filled-blocks")) {
                BlockKey bk = BlockKey.parse(rawBlock);
                if (bk != null) {
                    filledBlocks.add(bk);
                }
            }
            index.put(rail, new PortalEndpoint(rail, sign, id, PortalSign.normalizeId(id), env, registeredAt,
                exitDir, lane, twinRail, pairedRail, curtain, type, fill, filledBlocks));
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
            if (ep.type() != PortalType.RAIL) {
                yaml.set(base + "type", ep.type().name());
            }
            if (ep.type() == PortalType.WALK && ep.fill() != PortalFill.PARTICLE) {
                yaml.set(base + "fill", ep.fill().id());
            }
            if (!ep.filledBlocks().isEmpty()) {
                yaml.set(base + "filled-blocks", ep.filledBlocks().stream().map(BlockKey::toString).toList());
            }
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
            if (ep.curtain() != null) {
                ep.curtain().writeTo(yaml, base + "curtain");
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
