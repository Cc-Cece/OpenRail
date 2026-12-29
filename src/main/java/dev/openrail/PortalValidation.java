package dev.openrail;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.Rail;
import org.bukkit.block.data.Rotatable;
import org.bukkit.block.data.type.WallSign;

/**
 * Geometry and placement validation for fake-curtain {@code [portal]} signs:
 * <ul>
 *   <li>Locates the trigger rail within {@code sign-search.max-depth} downward and horizontally around the sign
 *       (supporting top lintel, side pillar, or center hanging placement, prioritizing rails inside a complete
 *       obsidian frame).</li>
 *   <li>Requires the trigger rail to be a flat straight rail ({@code NORTH_SOUTH} or {@code EAST_WEST}).</li>
 *   <li>Resolves the portal's exit/entry directions from track connectivity and sign facing.</li>
 *   <li>After scanning the frame (radius {@code frame-scan-radius}, default 8) for the curtain
 *       cross-section, registers <em>every</em> same-direction parallel track inside that
 *       cross-section as a trigger rail of the one sign — single/dual/triple/quad tracks at any
 *       spacing, sign hung on the frame top, side or centre. Without a detected frame it falls
 *       back to the adjacent parallel twin rail (1 block laterally adjacent).</li>
 *   <li>Verifies at least {@link #MIN_STRAIGHT_BLOCKS} (3) consecutive flat straight rails ahead of every
 *       landing rail along the exit direction.</li>
 *   <li>Verifies the turn angle between one side's entry direction and the opposite side's exit direction
 *       is at most {@link #MAX_TURN_ANGLE_DEGREES} (90 degrees) on both ends of a pair.</li>
 *   <li>Scans the obsidian frame perpendicular to the trigger rail(s) to compute the {@link PortalCurtain}
 *       dimensions (falling back to default track-width × 3-high), and warns in Chinese if any vanilla
 *       {@link Material#NETHER_PORTAL} block is detected above the trigger rail(s) or inside the frame.</li>
 * </ul>
 */
final class PortalValidation {

    static final int MIN_STRAIGHT_BLOCKS = 3;
    static final int MAX_TURN_ANGLE_DEGREES = 90;

    static final String REAL_PORTAL_WARNING =
        "警告：检测到触发轨道上方或门框内存在原版真地狱门方块！OpenRail 1.4.1 已改用假光幕粒子传送，"
            + "请将真地狱门方块敲掉（保留真传送门方块不保证行为正常）。";

    enum TwinStatus {
        /** No adjacent rail on either perpendicular side. */
        SINGLE,
        /** Found one adjacent parallel same-direction twin rail. */
        DUAL,
        /** Found an adjacent rail that is not parallel/same-axis; fell back to single-track registration. */
        NON_PARALLEL_FALLBACK_SINGLE,
        /** Both perpendicular sides have parallel rails (3+ tracks); picked one twin deterministically. */
        AMBIGUOUS_TRIPLE_PICKED_DUAL
    }

    /** Pure result of checking the two perpendicular neighbors of a primary trigger rail. */
    record TwinCheck(TwinStatus status, Side twinSide) {
    }

    /** Pure result of resolving a portal's exit direction along its straight track axis. */
    record DirectionResult(Side exitDir, String errorMessage) {
        boolean valid() {
            return exitDir != null && errorMessage == null;
        }
    }

    /** Pure candidate rail descriptor for ranking nearby rails around a {@code [portal]} sign. */
    record RailCandidate(int x, int y, int z, boolean flatStraight, boolean inCompleteObsidianFrame,
                         boolean directlyBelowSign, int horizDistSqToSign, int horizDistSqToAttached,
                         int verticalDrop) {
    }

    private static final Comparator<RailCandidate> RAIL_CANDIDATE_ORDER = Comparator
        .comparing(RailCandidate::inCompleteObsidianFrame, Comparator.reverseOrder())
        .thenComparing(RailCandidate::flatStraight, Comparator.reverseOrder())
        .thenComparing(RailCandidate::directlyBelowSign, Comparator.reverseOrder())
        .thenComparingInt(RailCandidate::horizDistSqToSign)
        .thenComparingInt(RailCandidate::horizDistSqToAttached)
        .thenComparingInt(RailCandidate::verticalDrop)
        .thenComparingInt(RailCandidate::x)
        .thenComparingInt(RailCandidate::y)
        .thenComparingInt(RailCandidate::z);

    /** Full validation outcome for a {@code [portal]} sign in the world (either RAIL or WALK). */
    record Result(boolean valid, PortalRegistry.PortalType portalType, PortalFill fillMaterial,
                  BlockKey primaryRail, BlockKey twinRail, Side exitDir,
                  TwinStatus twinStatus, PortalCurtain curtain, boolean realPortalDetected,
                  String errorMessage, List<String> warnings, List<BlockKey> rails) {
        Result {
            portalType = portalType == null ? PortalRegistry.PortalType.RAIL : portalType;
            fillMaterial = fillMaterial == null ? PortalFill.PARTICLE : fillMaterial;
            warnings = warnings == null ? List.of() : List.copyOf(warnings);
            if (rails == null || rails.isEmpty()) {
                rails = primaryRail == null ? List.of()
                    : (twinRail == null ? List.of(primaryRail) : List.of(primaryRail, twinRail));
            } else {
                rails = List.copyOf(rails);
            }
        }

        Result(boolean valid, PortalRegistry.PortalType portalType, PortalFill fillMaterial,
               BlockKey primaryRail, BlockKey twinRail, Side exitDir,
               TwinStatus twinStatus, PortalCurtain curtain, boolean realPortalDetected,
               String errorMessage, List<String> warnings) {
            this(valid, portalType, fillMaterial, primaryRail, twinRail, exitDir, twinStatus,
                curtain, realPortalDetected, errorMessage, warnings, null);
        }

        static Result fail(String errorMessage) {
            return new Result(false, PortalRegistry.PortalType.RAIL, PortalFill.PARTICLE,
                null, null, null, TwinStatus.SINGLE, null, false, errorMessage, List.of());
        }

        static Result ok(BlockKey primaryRail, BlockKey twinRail, Side exitDir,
                         TwinStatus twinStatus, PortalCurtain curtain, boolean realPortalDetected,
                         List<String> warnings) {
            return new Result(true, PortalRegistry.PortalType.RAIL, PortalFill.PARTICLE,
                primaryRail, twinRail, exitDir, twinStatus, curtain, realPortalDetected, null, warnings);
        }

        static Result okMulti(List<BlockKey> rails, BlockKey primaryRail, Side exitDir,
                              PortalCurtain curtain, boolean realPortalDetected,
                              List<String> warnings) {
            BlockKey twin = rails == null ? null
                : rails.stream().filter(k -> !k.equals(primaryRail)).findFirst().orElse(null);
            TwinStatus status = rails != null && rails.size() >= 2 ? TwinStatus.DUAL : TwinStatus.SINGLE;
            return new Result(true, PortalRegistry.PortalType.RAIL, PortalFill.PARTICLE,
                primaryRail, twin, exitDir, status, curtain, realPortalDetected, null, warnings, rails);
        }

        static Result okWalk(BlockKey signKey, Side exitDir, PortalCurtain curtain, PortalFill fillMaterial,
                             boolean realPortalDetected, List<String> warnings) {
            return new Result(true, PortalRegistry.PortalType.WALK, fillMaterial,
                signKey, null, exitDir, TwinStatus.SINGLE, curtain, realPortalDetected, null, warnings);
        }

        boolean isRailPortal() {
            return portalType == PortalRegistry.PortalType.RAIL;
        }

        boolean isWalkPortal() {
            return portalType == PortalRegistry.PortalType.WALK;
        }

        boolean isDualTrack() {
            return isRailPortal() && rails.size() >= 2;
        }

        int trackCount() {
            return isRailPortal() ? rails.size() : 0;
        }

        String warningMessage() {
            return warnings.isEmpty() ? null : String.join("\n", warnings);
        }
    }

    private PortalValidation() {
    }

    /** Pure auto-detection of portal type based on whether tracks were found near the {@code [portal]} sign. */
    static PortalRegistry.PortalType detectPortalType(boolean hasRailNearby) {
        return hasRailNearby ? PortalRegistry.PortalType.RAIL : PortalRegistry.PortalType.WALK;
    }

    /**
     * Pure same-ID type consistency validation: returns a Chinese rejection message when {@code newType}
     * conflicts with {@code existingType}, or {@code null} when consistent (or when no existing side exists).
     */
    static String validateTypeConsistency(String portalId, PortalRegistry.PortalType newType,
                                          PortalRegistry.PortalType existingType) {
        if (newType == null || existingType == null || newType == existingType) {
            return null;
        }
        return "[portal] 传送门「" + portalId + "」类型冲突，拒绝登记：当前检测到为" + newType.displayName()
            + "，但已登记的同编号传送门为" + existingType.displayName()
            + "。同编号传送门两端必须同为车用门或同为人用门。";
    }

    /** Pure ranking selector for candidate rails discovered around a {@code [portal]} sign. */
    static RailCandidate selectBestRailCandidate(List<RailCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return null;
        }
        return candidates.stream().min(RAIL_CANDIDATE_ORDER).orElse(null);
    }

    /** Whether {@code shape} is a flat horizontal straight rail ({@code NORTH_SOUTH} or {@code EAST_WEST}). */
    static boolean isFlatStraight(Rail.Shape shape) {
        return shape == Rail.Shape.NORTH_SOUTH || shape == Rail.Shape.EAST_WEST;
    }

    /** The flat straight rail shape required for track running along {@code dir}. */
    static Rail.Shape straightShapeFor(Side dir) {
        if (dir == null) {
            return null;
        }
        return (dir == Side.NORTH || dir == Side.SOUTH) ? Rail.Shape.NORTH_SOUTH : Rail.Shape.EAST_WEST;
    }

    /** The two opposite directions along a flat straight rail shape, or {@code null} for curves/slopes. */
    static Side[] axisSides(Rail.Shape shape) {
        if (shape == Rail.Shape.NORTH_SOUTH) {
            return new Side[] {Side.NORTH, Side.SOUTH};
        }
        if (shape == Rail.Shape.EAST_WEST) {
            return new Side[] {Side.EAST, Side.WEST};
        }
        return null;
    }

    /**
     * Projects a sign's facing {@link BlockFace} onto the straight rail axis, returning the matching {@link Side}
     * or {@code null} if the sign faces perpendicular/diagonal to the rail.
     */
    static Side projectFacingToAxis(BlockFace face, Rail.Shape axisShape) {
        if (face == null || !isFlatStraight(axisShape)) {
            return null;
        }
        int mx = face.getModX();
        int mz = face.getModZ();
        if (axisShape == Rail.Shape.NORTH_SOUTH) {
            if (Math.abs(mz) > Math.abs(mx)) {
                return mz < 0 ? Side.NORTH : Side.SOUTH;
            }
            return null;
        }
        if (Math.abs(mx) > Math.abs(mz)) {
            return mx > 0 ? Side.EAST : Side.WEST;
        }
        return null;
    }

    /** Extracts the front-facing horizontal {@link BlockFace} of a sign block, or {@code null}. */
    static BlockFace signFrontFace(Block signBlock) {
        if (signBlock == null) {
            return null;
        }
        BlockData data = signBlock.getBlockData();
        if (data instanceof Directional dir) {
            return dir.getFacing();
        }
        if (data instanceof Rotatable rot) {
            return rot.getRotation();
        }
        return null;
    }

    /**
     * Counts consecutive flat straight rails matching {@code requiredShape} from the head of {@code aheadShapes}
     * (index 0 = 1 block ahead of the landing rail).
     */
    static int countConsecutiveStraight(Rail.Shape requiredShape, List<Rail.Shape> aheadShapes) {
        if (!isFlatStraight(requiredShape) || aheadShapes == null) {
            return 0;
        }
        int count = 0;
        for (Rail.Shape shape : aheadShapes) {
            if (shape != requiredShape) {
                break;
            }
            count++;
        }
        return count;
    }

    /**
     * Resolves a portal endpoint's exit direction along its straight track axis:
     * <ul>
     *   <li>If track exists on only one side of the trigger rail, that side is unambiguously the exit direction.</li>
     *   <li>If track exists on both sides (through-portal), the sign's facing projected onto the track axis
     *       selects the exit direction; if the sign faces sideways, a side that uniquely satisfies the 3-block
     *       straight requirement is chosen, otherwise registration is rejected with a clear fix.</li>
     * </ul>
     */
    static DirectionResult resolveExitDirection(Rail.Shape axisShape, Side signAxisFacing,
                                                boolean hasRailA, int straightA,
                                                boolean hasRailB, int straightB) {
        Side[] sides = axisSides(axisShape);
        if (sides == null) {
            return new DirectionResult(null,
                "[portal] 触发格轨道必须为水平直轨（南北或东西向），不能是弯道或坡道，未登记。请将光幕处轨道改为水平直轨后重新立牌。");
        }
        Side dirA = sides[0];
        Side dirB = sides[1];

        if (hasRailA && !hasRailB) {
            return new DirectionResult(dirA, null);
        }
        if (hasRailB && !hasRailA) {
            return new DirectionResult(dirB, null);
        }
        if (!hasRailA && !hasRailB) {
            Side chosen = signAxisFacing != null ? signAxisFacing : dirA;
            return new DirectionResult(chosen, null);
        }

        // Through-portal: rails exist on both sides.
        if (signAxisFacing == dirA || signAxisFacing == dirB) {
            return new DirectionResult(signAxisFacing, null);
        }
        boolean aOk = straightA >= MIN_STRAIGHT_BLOCKS;
        boolean bOk = straightB >= MIN_STRAIGHT_BLOCKS;
        if (aOk && !bOk) {
            return new DirectionResult(dirA, null);
        }
        if (bOk && !aOk) {
            return new DirectionResult(dirB, null);
        }
        return new DirectionResult(null,
            "[portal] 该传送门前后均有轨道且告示牌朝向垂直于轨道方向，无法判断出门方向，未登记。"
                + "请调整牌子朝向使牌面朝向出门方向（例如贴在门梁/门柱正面，或挂在门内面向出门方向）后重新立牌。");
    }

    /**
     * Checks the two perpendicular adjacent blocks ({@code exitDir.left()} and {@code exitDir.right()}) of a
     * flat straight primary rail to decide whether a parallel twin rail should be bound to the same sign.
     */
    static TwinCheck evaluateParallelTwin(Rail.Shape primaryShape, Side exitDir,
                                          Rail.Shape leftShape, boolean leftOwnedByOtherSign, int leftStraight,
                                          Rail.Shape rightShape, boolean rightOwnedByOtherSign, int rightStraight) {
        if (!isFlatStraight(primaryShape) || exitDir == null) {
            return new TwinCheck(TwinStatus.SINGLE, null);
        }
        boolean leftParallel = leftShape == primaryShape && !leftOwnedByOtherSign;
        boolean rightParallel = rightShape == primaryShape && !rightOwnedByOtherSign;
        boolean leftNonParallel = leftShape != null && leftShape != primaryShape;
        boolean rightNonParallel = rightShape != null && rightShape != primaryShape;

        if (leftParallel && rightParallel) {
            // 3+ parallel rails: prefer whichever side satisfies the 3-block straight requirement, tie-breaking to right.
            boolean rightOk = rightStraight >= MIN_STRAIGHT_BLOCKS;
            boolean leftOk = leftStraight >= MIN_STRAIGHT_BLOCKS;
            Side chosen = (leftOk && !rightOk) ? exitDir.left() : exitDir.right();
            return new TwinCheck(TwinStatus.AMBIGUOUS_TRIPLE_PICKED_DUAL, chosen);
        }
        if (leftParallel) {
            return new TwinCheck(TwinStatus.DUAL, exitDir.left());
        }
        if (rightParallel) {
            return new TwinCheck(TwinStatus.DUAL, exitDir.right());
        }
        if (leftNonParallel || rightNonParallel) {
            return new TwinCheck(TwinStatus.NON_PARALLEL_FALLBACK_SINGLE, null);
        }
        return new TwinCheck(TwinStatus.SINGLE, null);
    }

    /** One candidate trigger rail inside a portal frame cross-section. */
    record TrackCandidate(BlockKey rail, Rail.Shape shape, int straightAhead, boolean ownedByOtherSign) {
    }

    /**
     * Pure multi-track selection: from {@code candidates} (every rail found in the curtain plane at
     * the primary rail's height), keeps those inside the scanned curtain's lateral span that run
     * parallel same-direction with the primary rail, have the required straight runout, and are not
     * owned by another sign. Any track count and any spacing qualify; the sign's own position
     * (frame top/side/centre) does not matter because selection is by curtain cross-section.
     * Returns rails sorted laterally (ascending x for NORTH_SOUTH tracks, ascending z for
     * EAST_WEST), always including {@code primaryRail}. Without a frame-scanned curtain, returns
     * just the primary rail (adjacent-twin fallback is handled separately).
     */
    static List<BlockKey> selectTriggerRails(PortalCurtain curtain, BlockKey primaryRail,
                                             Rail.Shape primaryShape, List<TrackCandidate> candidates) {
        if (primaryRail == null) {
            return List.of();
        }
        if (curtain == null || !curtain.scannedFromFrame() || candidates == null) {
            return List.of(primaryRail);
        }
        boolean northSouth = primaryShape == Rail.Shape.NORTH_SOUTH;
        List<BlockKey> selected = new ArrayList<>();
        for (TrackCandidate c : candidates) {
            if (c == null || c.rail() == null || c.ownedByOtherSign()) {
                continue;
            }
            BlockKey rail = c.rail();
            if (rail.y() != primaryRail.y() || c.shape() != primaryShape
                || c.straightAhead() < MIN_STRAIGHT_BLOCKS) {
                continue;
            }
            boolean inCrossSection = northSouth
                ? rail.z() == primaryRail.z() && rail.x() >= curtain.minX() && rail.x() <= curtain.maxX()
                : rail.x() == primaryRail.x() && rail.z() >= curtain.minZ() && rail.z() <= curtain.maxZ();
            if (inCrossSection && !selected.contains(rail)) {
                selected.add(rail);
            }
        }
        if (!selected.contains(primaryRail)) {
            selected.add(primaryRail);
        }
        selected.sort((a, b) -> northSouth
            ? Integer.compare(a.x(), b.x()) : Integer.compare(a.z(), b.z()));
        return List.copyOf(selected);
    }

    /**
     * Computes a rail's lateral {@link PortalRegistry.Lane} relative to {@code exitDir} when paired with
     * {@code otherRail} (1 block laterally adjacent).
     */
    static PortalRegistry.Lane laneRelativeToExit(BlockKey rail, BlockKey otherRail, Side exitDir) {
        if (rail == null || otherRail == null || exitDir == null) {
            return PortalRegistry.Lane.SINGLE;
        }
        Side rightSide = exitDir.right();
        int dot = (rail.x() - otherRail.x()) * rightSide.dx + (rail.z() - otherRail.z()) * rightSide.dz;
        if (dot > 0) {
            return PortalRegistry.Lane.RIGHT;
        }
        if (dot < 0) {
            return PortalRegistry.Lane.LEFT;
        }
        return PortalRegistry.Lane.SINGLE;
    }

    /** Angle in degrees (0, 90, or 180) between two cardinal horizontal directions. */
    static int angleDegrees(Side a, Side b) {
        if (a == null || b == null) {
            return 0;
        }
        int dot = a.dx * b.dx + a.dz * b.dz;
        if (dot > 0) {
            return 0;
        }
        if (dot == 0) {
            return 90;
        }
        return 180;
    }

    /** Whether entering along {@code entryDir} and exiting along {@code destExitDir} is within the 90° limit. */
    static boolean isValidTurnAngle(Side entryDir, Side destExitDir) {
        return angleDegrees(entryDir, destExitDir) <= MAX_TURN_ANGLE_DEGREES;
    }

    /** Validates turn angles in both directions of a portal pair (A->B and B->A). */
    static boolean isValidPairAngles(Side entryA, Side exitA, Side entryB, Side exitB) {
        return isValidTurnAngle(entryA, exitB) && isValidTurnAngle(entryB, exitA);
    }

    /** Validates straight runout length (>= 3 blocks) and returns a Chinese error message on failure, or null. */
    static String validateStraightRunout(Side exitDir, int straightCount, boolean isTwinRail) {
        if (straightCount >= MIN_STRAIGHT_BLOCKS) {
            return null;
        }
        String railLabel = isTwinRail ? "相邻平行轨道" : "落点";
        return "[portal] " + railLabel + "前方（向" + directionName(exitDir) + "）连续直轨不足 "
            + MIN_STRAIGHT_BLOCKS + " 格（当前仅 " + straightCount + " 格），未登记。"
            + "请沿向" + directionName(exitDir) + "方向铺设至少 " + MIN_STRAIGHT_BLOCKS
            + " 格连续水平直轨（转弯/坡道须在直道之后）后重新立牌。";
    }

    /** Validates pair turn angles on both ends and returns a Chinese error message on failure, or null. */
    static String validatePairAnglesMessage(String portalId, Side entryA, Side exitA, Side entryB, Side exitB) {
        if (entryA == null || exitA == null || entryB == null || exitB == null) {
            return null;
        }
        if (!isValidTurnAngle(entryA, exitB)) {
            int angle = angleDegrees(entryA, exitB);
            return "[portal] 传送门「" + portalId + "」方向冲突，未登记/未配对：本端进门方向（向"
                + directionName(entryA) + "）与对端落点出门方向（向" + directionName(exitB)
                + "）夹角为 " + angle + "°（超过 " + MAX_TURN_ANGLE_DEGREES
                + "° 上限）。请调整其中一端轨道或牌面朝向，使进门与落点出门同向或垂直（≤90°）后重新立牌。";
        }
        if (!isValidTurnAngle(entryB, exitA)) {
            int angle = angleDegrees(entryB, exitA);
            return "[portal] 传送门「" + portalId + "」方向冲突，未登记/未配对：对端进门方向（向"
                + directionName(entryB) + "）与本端落点出门方向（向" + directionName(exitA)
                + "）夹角为 " + angle + "°（超过 " + MAX_TURN_ANGLE_DEGREES
                + "° 上限）。请调整其中一端轨道或牌面朝向，使进门与落点出门同向或垂直（≤90°）后重新立牌。";
        }
        return null;
    }

    static String directionName(Side side) {
        if (side == null) {
            return "未知";
        }
        return switch (side) {
            case NORTH -> "北";
            case SOUTH -> "南";
            case EAST -> "东";
            case WEST -> "西";
        };
    }

    // --- Live-world rail discovery & validation ----------------------------------------------

    /**
     * Searches around a {@code [portal]} sign (downward and horizontally within {@code maxSearchDepth})
     * so builders can hang the sign on top of the frame, on a side pillar, or inside the opening.
     * Prioritizes flat straight rails sitting inside a complete obsidian frame.
     */
    static Block findPortalRailNearSign(Block signBlock, int maxSearchDepth) {
        return findPortalRailNearSign(signBlock, maxSearchDepth, PortalCurtain.DEFAULT_FRAME_SCAN_RADIUS);
    }

    static Block findPortalRailNearSign(Block signBlock, int maxSearchDepth, int frameScanRadius) {
        if (signBlock == null) {
            return null;
        }
        int depth = Math.max(1, maxSearchDepth);
        int scanRadius = Math.max(1, frameScanRadius);
        World world = signBlock.getWorld();
        int sx = signBlock.getX();
        int sy = signBlock.getY();
        int sz = signBlock.getZ();

        Block attached = null;
        BlockData data = signBlock.getBlockData();
        if (data instanceof WallSign wallSign) {
            attached = signBlock.getRelative(wallSign.getFacing().getOppositeFace());
        }
        int ax = attached != null ? attached.getX() : sx;
        int az = attached != null ? attached.getZ() : sz;

        // If the sign is standing directly on or attached to obsidian/crying obsidian (e.g. top of a frame lintel),
        // allow 1 extra block vertically to account for the lintel's own thickness.
        boolean onObsidian = (attached != null && PortalCurtain.isFrameMaterial(attached.getType()))
            || PortalCurtain.isFrameMaterial(signBlock.getRelative(0, -1, 0).getType());
        int verticalDepth = depth + (onObsidian ? 1 : 0);
        int minWorldY = world.getMinHeight();

        List<RailCandidate> candidates = new ArrayList<>();
        for (int dy = 0; dy >= -verticalDepth; dy--) {
            int y = sy + dy;
            if (y < minWorldY) {
                continue;
            }
            for (int dx = -depth; dx <= depth; dx++) {
                int x = sx + dx;
                for (int dz = -depth; dz <= depth; dz++) {
                    int z = sz + dz;
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    Block b = world.getBlockAt(x, y, z);
                    if (!Tag.RAILS.isTagged(b.getType())) {
                        continue;
                    }
                    Rail.Shape shape = RailUtil.shapeOf(b);
                    boolean flat = isFlatStraight(shape);
                    boolean inFrame = false;
                    if (flat) {
                        PortalCurtain scan = PortalCurtain.scanInWorld(signBlock, b, null, shape, scanRadius, true);
                        inFrame = scan != null && scan.scannedFromFrame();
                    }
                    boolean directlyBelow = (dx == 0 && dz == 0);
                    int distSignSq = dx * dx + dz * dz;
                    int adx = x - ax;
                    int adz = z - az;
                    int distAttachedSq = adx * adx + adz * adz;
                    candidates.add(new RailCandidate(
                        x, y, z, flat, inFrame, directlyBelow, distSignSq, distAttachedSq, -dy));
                }
            }
        }
        RailCandidate best = selectBestRailCandidate(candidates);
        return best == null ? null : world.getBlockAt(best.x(), best.y(), best.z());
    }

    /**
     * Validates a {@code [portal]} sign in the live world, locating the trigger rail near the sign, resolving
     * optional parallel twin rail, checking 3-block straight runouts and pair turn angles, scanning the obsidian
     * / crying-obsidian frame bounding box around the sign, and warning if any vanilla {@link Material#NETHER_PORTAL}
     * block is present.
     */
    static Result validateInWorld(Block signBlock, PortalSign portalSign, World.Environment env,
                                  PortalRegistry portals, int maxSearchDepth) {
        return validateInWorld(signBlock, portalSign, env, portals, maxSearchDepth, PortalCurtain.DEFAULT_FRAME_SCAN_RADIUS);
    }

    static Result validateInWorld(Block signBlock, PortalSign portalSign, World.Environment env,
                                  PortalRegistry portals, int maxSearchDepth, int frameScanRadius) {
        if (signBlock == null || portalSign == null || !PortalRegistry.isSupportedEnvironment(env)) {
            return Result.fail("[portal] 当前世界环境无效，未登记。");
        }
        int depth = Math.max(1, maxSearchDepth);
        int scanRadius = Math.max(1, frameScanRadius);
        BlockKey signKey = BlockKey.of(signBlock);
        Block primaryRail = findPortalRailNearSign(signBlock, depth, scanRadius);
        PortalRegistry.PortalType detectedType = detectPortalType(primaryRail != null);

        // Enforce same-ID type consistency before completing registration.
        if (portals != null) {
            PortalRegistry.PortalSide conflict = portals.findTypeConflict(portalSign.id(), detectedType, signKey);
            if (conflict != null) {
                return Result.fail(validateTypeConsistency(portalSign.id(), detectedType, conflict.type()));
            }
        }

        if (detectedType == PortalRegistry.PortalType.WALK) {
            return validateWalkInWorld(signBlock, signKey, portalSign, scanRadius);
        }

        Rail.Shape primaryShape = RailUtil.shapeOf(primaryRail);
        if (!isFlatStraight(primaryShape)) {
            return Result.fail("[portal] 触发格轨道必须为水平直轨（南北或东西向），当前为弯道或坡道，未登记。"
                + "请将光幕处轨道改为水平直轨后重新立牌。");
        }

        Side[] axis = axisSides(primaryShape);
        Side dirA = axis[0];
        Side dirB = axis[1];
        boolean hasRailA = hasRailAtStep(primaryRail, dirA);
        boolean hasRailB = hasRailAtStep(primaryRail, dirB);
        int straightA = countStraightInWorld(primaryRail, dirA, primaryShape);
        int straightB = countStraightInWorld(primaryRail, dirB, primaryShape);
        Side signAxisFacing = projectFacingToAxis(signFrontFace(signBlock), primaryShape);

        DirectionResult dirResult = resolveExitDirection(
            primaryShape, signAxisFacing, hasRailA, straightA, hasRailB, straightB);
        if (!dirResult.valid()) {
            return Result.fail(dirResult.errorMessage());
        }
        Side exitDir = dirResult.exitDir();
        Side entryDir = exitDir.opposite();

        int primaryStraight = exitDir == dirA ? straightA : straightB;
        String primaryErr = validateStraightRunout(exitDir, primaryStraight, false);
        if (primaryErr != null) {
            return Result.fail(primaryErr);
        }

        BlockKey primaryKey = BlockKey.of(primaryRail);
        List<String> warnings = new ArrayList<>();

        // Scan the obsidian frame first (radius 8 by default): the curtain cross-section decides
        // which tracks this one sign manages. Sign position (frame top/side/centre) is irrelevant.
        PortalCurtain frameCurtain = PortalCurtain.scanInWorld(
            signBlock, primaryRail, null, primaryShape, scanRadius);
        List<BlockKey> triggerRails;
        PortalCurtain curtain;
        TwinStatus twinStatus;
        if (frameCurtain != null && frameCurtain.scannedFromFrame()) {
            // Every same-direction parallel track inside the curtain cross-section registers,
            // whatever the count (1/2/3/4+) or spacing (adjacent, 1-block gap, wider).
            boolean northSouth = primaryShape == Rail.Shape.NORTH_SOUTH;
            int lateralMin = northSouth ? frameCurtain.minX() : frameCurtain.minZ();
            int lateralMax = northSouth ? frameCurtain.maxX() : frameCurtain.maxZ();
            List<TrackCandidate> candidates = new ArrayList<>();
            for (int lateral = lateralMin; lateral <= lateralMax; lateral++) {
                Block candidate = northSouth
                    ? primaryRail.getWorld().getBlockAt(lateral, primaryKey.y(), primaryKey.z())
                    : primaryRail.getWorld().getBlockAt(primaryKey.x(), primaryKey.y(), lateral);
                if (!Tag.RAILS.isTagged(candidate.getType())) {
                    continue;
                }
                Rail.Shape shape = RailUtil.shapeOf(candidate);
                int straight = shape == primaryShape
                    ? countStraightInWorld(candidate, exitDir, primaryShape) : 0;
                boolean owned = isOwnedByOtherSign(portals, BlockKey.of(candidate), signKey);
                candidates.add(new TrackCandidate(BlockKey.of(candidate), shape, straight, owned));
                if (!BlockKey.of(candidate).equals(primaryKey)) {
                    if (owned) {
                        warnings.add("提示：门框内轨道 " + lateral + " 已被另一块 [portal] 牌登记，未纳入本门。");
                    } else if (shape != primaryShape) {
                        warnings.add("提示：门框内轨道 " + lateral + " 与主轨不平行，未纳入本门触发轨。");
                    } else if (straight < MIN_STRAIGHT_BLOCKS) {
                        warnings.add("提示：门框内轨道 " + lateral + " 出门方向连续直轨不足 "
                            + MIN_STRAIGHT_BLOCKS + " 格，未纳入本门触发轨。");
                    }
                }
            }
            triggerRails = selectTriggerRails(frameCurtain, primaryKey, primaryShape, candidates);
            curtain = frameCurtain.coveringRails(triggerRails);
            twinStatus = triggerRails.size() >= 2 ? TwinStatus.DUAL : TwinStatus.SINGLE;
            if (triggerRails.size() >= 2) {
                warnings.add("提示：已识别门框内 " + triggerRails.size()
                    + " 条平行轨道，全部登记为本门触发轨（一块牌管全部）。");
            }
        } else {
            // No frame detected: legacy fallback — adjacent parallel twin rail only.
            Block leftBlock = primaryRail.getRelative(exitDir.left().dx, 0, exitDir.left().dz);
            Block rightBlock = primaryRail.getRelative(exitDir.right().dx, 0, exitDir.right().dz);
            Rail.Shape leftShape = Tag.RAILS.isTagged(leftBlock.getType()) ? RailUtil.shapeOf(leftBlock) : null;
            Rail.Shape rightShape = Tag.RAILS.isTagged(rightBlock.getType()) ? RailUtil.shapeOf(rightBlock) : null;
            boolean leftOther = isOwnedByOtherSign(portals, BlockKey.of(leftBlock), signKey);
            boolean rightOther = isOwnedByOtherSign(portals, BlockKey.of(rightBlock), signKey);
            int leftStraight = leftShape == primaryShape ? countStraightInWorld(leftBlock, exitDir, primaryShape) : 0;
            int rightStraight = rightShape == primaryShape ? countStraightInWorld(rightBlock, exitDir, primaryShape) : 0;
            TwinCheck twinCheck = evaluateParallelTwin(
                primaryShape, exitDir, leftShape, leftOther, leftStraight, rightShape, rightOther, rightStraight);
            twinStatus = twinCheck.status();
            Block twinBlock = null;
            List<BlockKey> rails = new ArrayList<>();
            rails.add(primaryKey);
            if (twinCheck.twinSide() != null) {
                twinBlock = twinCheck.twinSide() == exitDir.left() ? leftBlock : rightBlock;
                int twinStraight = twinCheck.twinSide() == exitDir.left() ? leftStraight : rightStraight;
                String twinErr = validateStraightRunout(exitDir, twinStraight, true);
                if (twinErr != null) {
                    return Result.fail(twinErr);
                }
                rails.add(BlockKey.of(twinBlock));
                if (twinCheck.status() == TwinStatus.AMBIGUOUS_TRIPLE_PICKED_DUAL) {
                    warnings.add("提示：检测到 3 股及以上平行轨道，已自动绑定触发轨道与"
                        + (twinCheck.twinSide() == exitDir.left() ? "左侧" : "右侧") + "相邻平行轨。");
                }
            } else if (twinCheck.status() == TwinStatus.NON_PARALLEL_FALLBACK_SINGLE) {
                warnings.add("提示：相邻轨道与触发轨道不平行或非同向直轨，已仅登记单轨；"
                    + "如需一块牌管多轨，请用黑曜石门框围住全部轨道后重新立牌。");
            }
            triggerRails = List.copyOf(rails);
            curtain = PortalCurtain.scanInWorld(signBlock, primaryRail, twinBlock, primaryShape, scanRadius);
            if (curtain != null) {
                curtain = curtain.coveringRails(triggerRails);
            }
        }

        // Line 3 fill material is only effective for WALK portals; warn if builder wrote a fill keyword on a RAIL portal.
        if (portalSign.parsedFill() != null) {
            warnings.add("提示：牌子周围检测到铁轨，已自动登记为车用门；第三行填充材质「"
                + portalSign.fillLine() + "」仅对人用门有效，已忽略。");
        }

        // Validate pair turn angles against existing partner (any dimension) if one already exists,
        // and warn when the two sides have different track counts (landing uses nearest position).
        if (portals != null) {
            PortalRegistry.PortalSide partner = portals.findPartnerSide(portalSign.id(), signKey);
            if (partner != null && partner.isRailPortal() && partner.exitDir() != null) {
                String angleErr = validatePairAnglesMessage(
                    portalSign.id(), entryDir, exitDir, partner.entryDir(), partner.exitDir());
                if (angleErr != null) {
                    return Result.fail(angleErr);
                }
            }
            if (partner != null && partner.isRailPortal()
                && partner.trackCount() != triggerRails.size()) {
                warnings.add("提示：传送门「" + portalSign.id() + "」两侧轨道数不一致（本端 "
                    + triggerRails.size() + " 条 / 对端 " + partner.trackCount()
                    + " 条），落点将按相对位置就近对应。");
            }
        }

        BlockKey twinKey = triggerRails.stream()
            .filter(k -> !k.equals(primaryKey)).findFirst().orElse(null);
        boolean realPortal = PortalCurtain.hasRealNetherPortalBlock(
            signBlock.getWorld(), curtain, primaryKey, twinKey);
        if (realPortal) {
            warnings.add(REAL_PORTAL_WARNING);
        }

        return Result.okMulti(triggerRails, primaryKey, exitDir, curtain, realPortal, warnings);
    }

    private static Result validateWalkInWorld(Block signBlock, BlockKey signKey, PortalSign portalSign, int scanRadius) {
        List<String> warnings = new ArrayList<>();
        PortalFill fill;
        if (!portalSign.hasFillLine()) {
            fill = PortalFill.PARTICLE;
        } else {
            PortalFill parsed = portalSign.parsedFill();
            if (parsed != null) {
                fill = parsed;
            } else {
                fill = PortalFill.PARTICLE;
                warnings.add("提示：第三行填充材质「" + portalSign.fillLine()
                    + "」无法识别，已回退为粒子光幕（支持 water/水、lava/岩浆、cobweb/蛛网、end/末地、particle/粒子）。");
            }
        }

        BlockFace face = signFrontFace(signBlock);
        Side signFacing = face == null ? null : Side.dominant(face.getModX(), face.getModZ());
        PortalCurtain.WalkScan scan = PortalCurtain.scanWalkInWorld(signBlock, signFacing, scanRadius);
        PortalCurtain curtain = scan != null ? scan.curtain() : PortalCurtain.defaultWalkCurtain(signKey, signFacing);
        Side exitDir = scan != null && scan.exitDir() != null ? scan.exitDir() : (signFacing != null ? signFacing : Side.SOUTH);

        if (fill.fillsBlocks() && (curtain == null || !curtain.scannedFromFrame())) {
            warnings.add("提示：周围未检测到黑曜石/哭泣黑曜石门框，已按默认 1×3 区域尝试填充；如需自定义门框大小请使用黑曜石或哭泣黑曜石搭建门框。");
        }

        boolean realPortal = PortalCurtain.hasRealNetherPortalBlock(signBlock.getWorld(), curtain, null, null);
        if (realPortal) {
            warnings.add(REAL_PORTAL_WARNING);
        }
        return Result.okWalk(signKey, exitDir, curtain, fill, realPortal, warnings);
    }

    /** Whether all chunks within {@link #MIN_STRAIGHT_BLOCKS} blocks of {@code block} are currently loaded. */
    static boolean isNeighborhoodLoaded(Block block) {
        return isNeighborhoodLoaded(block, 0);
    }

    /** Whether all chunks needed to search rails around {@code block} and validate 3-block runouts are loaded. */
    static boolean isNeighborhoodLoaded(Block block, int maxSearchDepth) {
        if (block == null) {
            return false;
        }
        int radius = Math.max(0, maxSearchDepth) + MIN_STRAIGHT_BLOCKS + 1;
        return RailUtil.unloadedNear(block.getWorld(), block.getX(), block.getZ(), radius) == null;
    }

    private static boolean hasRailAtStep(Block rail, Side dir) {
        return RailUtil.hasRail(rail, dir);
    }

    private static int countStraightInWorld(Block startRail, Side dir, Rail.Shape requiredShape) {
        int count = 0;
        for (int step = 1; step <= MIN_STRAIGHT_BLOCKS; step++) {
            Block next = startRail.getRelative(dir.dx * step, 0, dir.dz * step);
            if (!Tag.RAILS.isTagged(next.getType())) {
                break;
            }
            if (RailUtil.shapeOf(next) != requiredShape) {
                break;
            }
            count++;
        }
        return count;
    }

    private static boolean isOwnedByOtherSign(PortalRegistry portals, BlockKey railKey, BlockKey signKey) {
        if (portals == null || railKey == null || signKey == null) {
            return false;
        }
        PortalRegistry.PortalEndpoint ep = portals.at(railKey);
        return ep != null && !ep.sign().equals(signKey);
    }
}
