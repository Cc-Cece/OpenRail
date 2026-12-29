package dev.openrail;

import java.util.List;

import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.block.data.Rail;
import org.bukkit.block.data.Rotatable;

/**
 * Geometry and placement validation for {@code [portal]} signs:
 * <ul>
 *   <li>Requires the trigger rail to be a flat straight rail ({@code NORTH_SOUTH} or {@code EAST_WEST}).</li>
 *   <li>Resolves the portal's exit/entry directions from track connectivity and sign facing.</li>
 *   <li>Detects an adjacent parallel same-direction twin rail (1 block laterally adjacent) so one sign can
 *       manage a dual-track portal; non-parallel adjacent rails fall back to single-track with a tip.</li>
 *   <li>Verifies at least {@link #MIN_STRAIGHT_BLOCKS} (3) consecutive flat straight rails ahead of every
 *       landing rail along the exit direction.</li>
 *   <li>Verifies the turn angle between one side's entry direction and the opposite side's exit direction
 *       is at most {@link #MAX_TURN_ANGLE_DEGREES} (90 degrees) on both ends of a pair.</li>
 * </ul>
 */
final class PortalValidation {

    static final int MIN_STRAIGHT_BLOCKS = 3;
    static final int MAX_TURN_ANGLE_DEGREES = 90;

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

    /** Full validation outcome for a {@code [portal]} sign in the world. */
    record Result(boolean valid, BlockKey primaryRail, BlockKey twinRail, Side exitDir,
                  TwinStatus twinStatus, String errorMessage, String warningMessage) {
        static Result fail(String errorMessage) {
            return new Result(false, null, null, null, TwinStatus.SINGLE, errorMessage, null);
        }

        static Result ok(BlockKey primaryRail, BlockKey twinRail, Side exitDir,
                         TwinStatus twinStatus, String warningMessage) {
            return new Result(true, primaryRail, twinRail, exitDir, twinStatus, null, warningMessage);
        }

        boolean isDualTrack() {
            return twinRail != null;
        }
    }

    private PortalValidation() {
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
                + "请将牌子挂在门梁正下方或正面（悬挂牌或壁挂牌），使牌面朝向出门方向后重新立牌。");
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

    // --- Live-world validation ---------------------------------------------------------------

    /**
     * Validates a {@code [portal]} sign in the live world, resolving primary &amp; optional parallel twin rail,
     * checking 3-block straight runouts, and validating pair angles against any existing opposite-dimension partner.
     */
    static Result validateInWorld(Block signBlock, PortalSign portalSign, World.Environment env,
                                  PortalRegistry portals, int maxSearchDepth) {
        if (signBlock == null || portalSign == null || !PortalRegistry.isSupportedEnvironment(env)) {
            return Result.fail("[portal] 传送门牌仅支持在主世界与地狱之间配对，当前维度未登记。");
        }
        Block primaryRail = SignIndexListener.findRailBelow(signBlock, maxSearchDepth, false);
        if (primaryRail == null) {
            return Result.fail("[portal] 牌下方 1–" + maxSearchDepth
                + " 格内未找到铁轨（中间不能被实体方块遮挡），未登记。请在触发轨道正上方 1–"
                + maxSearchDepth + " 格处立牌。");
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

        // Check left and right perpendicular neighbors for an adjacent parallel twin rail.
        BlockKey signKey = BlockKey.of(signBlock);
        BlockKey primaryKey = BlockKey.of(primaryRail);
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

        BlockKey twinKey = null;
        String warning = null;
        if (twinCheck.twinSide() != null) {
            Block twinBlock = twinCheck.twinSide() == exitDir.left() ? leftBlock : rightBlock;
            int twinStraight = twinCheck.twinSide() == exitDir.left() ? leftStraight : rightStraight;
            String twinErr = validateStraightRunout(exitDir, twinStraight, true);
            if (twinErr != null) {
                return Result.fail(twinErr);
            }
            twinKey = BlockKey.of(twinBlock);
            if (twinCheck.status() == TwinStatus.AMBIGUOUS_TRIPLE_PICKED_DUAL) {
                warning = "提示：检测到 3 股及以上平行轨道，已自动绑定牌下轨道与"
                    + (twinCheck.twinSide() == exitDir.left() ? "左侧" : "右侧") + "相邻平行轨。";
            }
        } else if (twinCheck.status() == TwinStatus.NON_PARALLEL_FALLBACK_SINGLE) {
            warning = "提示：相邻轨道与牌下轨道不平行或非同向直轨，已仅登记牌下单轨；"
                + "如需一块牌管双轨，请将双线改为左右相邻 1 格的平行同向直轨。";
        }

        // Validate pair turn angles against opposite-dimension partner if one already exists.
        if (portals != null) {
            PortalRegistry.PortalSide partner = portals.findOppositePartnerSide(portalSign.id(), env, primaryKey);
            if (partner != null && partner.exitDir() != null) {
                String angleErr = validatePairAnglesMessage(
                    portalSign.id(), entryDir, exitDir, partner.entryDir(), partner.exitDir());
                if (angleErr != null) {
                    return Result.fail(angleErr);
                }
            }
        }

        return Result.ok(primaryKey, twinKey, exitDir, twinCheck.status(), warning);
    }

    /** Whether all chunks within {@link #MIN_STRAIGHT_BLOCKS} blocks of {@code block} are currently loaded. */
    static boolean isNeighborhoodLoaded(Block block) {
        if (block == null) {
            return false;
        }
        return RailUtil.unloadedNear(block.getWorld(), block.getX(), block.getZ(), MIN_STRAIGHT_BLOCKS + 1) == null;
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
