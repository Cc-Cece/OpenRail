package dev.openrail;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiPredicate;
import java.util.random.RandomGenerator;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Rail;
import org.bukkit.configuration.ConfigurationSection;

/**
 * Geometric definition of a fake particle light curtain for a {@code [portal]} sign, together with pure
 * testable helpers for obsidian frame boundary scanning, default sizing, and plane/ring particle sampling.
 *
 * <p>The curtain occupies a vertical rectangle in the plane perpendicular to the straight trigger rail(s):
 * <ul>
 *   <li>{@link PlaneAxis#X}: rails run {@code NORTH_SOUTH} (along Z); curtain spans {@code [minX..maxX]} ×
 *       {@code [minY..maxY]} at fixed {@code z = minZ = maxZ}.</li>
 *   <li>{@link PlaneAxis#Z}: rails run {@code EAST_WEST} (along X); curtain spans {@code [minZ..maxZ]} ×
 *       {@code [minY..maxY]} at fixed {@code x = minX = maxX}.</li>
 * </ul>
 */
public record PortalCurtain(PlaneAxis axis, int minX, int maxX, int minY, int maxY, int minZ, int maxZ,
                            boolean scannedFromFrame) {

    /** Default horizontal &amp; vertical radius (blocks) centered on the {@code [portal]} sign when scanning frame blocks. */
    public static final int DEFAULT_FRAME_SCAN_RADIUS = 8;
    /** Default height (blocks) when no obsidian/crying-obsidian frame is detected around the sign. */
    public static final int DEFAULT_HEIGHT = 3;
    /** Minimum interior height (blocks) for a scanned frame to be considered valid. */
    public static final int MIN_INTERIOR_HEIGHT = 2;
    /** Maximum interior width (blocks) scanned for a portal frame. */
    public static final int MAX_INTERIOR_WIDTH = 21;
    /** Maximum interior height (blocks) scanned for a portal frame. */
    public static final int MAX_INTERIOR_HEIGHT = 21;
    /** Per-portal per-burst particle cap to protect server & client performance on giant frames. */
    public static final int DEFAULT_MAX_PARTICLES_PER_BURST = 128;

    private static final double EDGE_MARGIN = 0.08;

    /** Whether {@code material} counts as a portal frame block (regular or crying obsidian). */
    public static boolean isFrameMaterial(Material material) {
        return material == Material.OBSIDIAN || material == Material.CRYING_OBSIDIAN;
    }

    /** 2D integer block coordinate in the curtain plane relative to the primary trigger rail. */
    public record Point2D(int u, int v) {
    }

    /** Horizontal span axis of the vertical curtain plane. */
    public enum PlaneAxis {
        /** Curtain spans along X (fixed Z) — perpendicular to {@code NORTH_SOUTH} rails. */
        X,
        /** Curtain spans along Z (fixed X) — perpendicular to {@code EAST_WEST} rails. */
        Z;

        public static PlaneAxis forRailShape(Rail.Shape shape) {
            if (shape == Rail.Shape.NORTH_SOUTH) {
                return X;
            }
            if (shape == Rail.Shape.EAST_WEST) {
                return Z;
            }
            return null;
        }

        public static PlaneAxis forExitDir(Side exitDir) {
            if (exitDir == null) {
                return null;
            }
            return (exitDir == Side.NORTH || exitDir == Side.SOUTH) ? X : Z;
        }

        public static PlaneAxis parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            try {
                return valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException e) {
                return null;
            }
        }
    }

    /** 3D world-space sample point for particle emission. */
    public record Point3D(double x, double y, double z) {
    }

    /**
     * Pure 2D scan result in frame-local coordinates {@code (u, v)} relative to the primary trigger rail
     * ({@code u = 0, v = 0}), where {@code u} runs laterally along the curtain plane and {@code v} runs upward.
     */
    public record ScanResult(int minU, int maxU, int minV, int maxV, boolean completeFrame) {
        public int width() {
            return maxU - minU + 1;
        }

        public int height() {
            return maxV - minV + 1;
        }
    }

    public PortalCurtain {
        if (axis == null) {
            axis = (minZ == maxZ) ? PlaneAxis.X : PlaneAxis.Z;
        }
        if (minX > maxX) {
            int t = minX;
            minX = maxX;
            maxX = t;
        }
        if (minY > maxY) {
            int t = minY;
            minY = maxY;
            maxY = t;
        }
        if (minZ > maxZ) {
            int t = minZ;
            minZ = maxZ;
            maxZ = t;
        }
    }

    public int width() {
        return axis == PlaneAxis.X ? (maxX - minX + 1) : (maxZ - minZ + 1);
    }

    public int height() {
        return maxY - minY + 1;
    }

    public int area() {
        return width() * height();
    }

    public double centerX() {
        return (minX + maxX + 1) * 0.5;
    }

    public double centerY() {
        return (minY + maxY + 1) * 0.5;
    }

    public double centerZ() {
        return (minZ + maxZ + 1) * 0.5;
    }

    /** Squared Euclidean distance from the curtain center to {@code (px, py, pz)}. */
    public double distanceSquaredTo(double px, double py, double pz) {
        double dx = centerX() - px;
        double dy = centerY() - py;
        double dz = centerZ() - pz;
        return dx * dx + dy * dy + dz * dz;
    }

    /** Result of scanning a pedestrian (no-rail) portal frame in the live world. */
    public record WalkScan(PortalCurtain curtain, Side exitDir) {
    }

    /** Half-width of a standing player's horizontal collision box (blocks). */
    private static final double PLAYER_HALF_WIDTH = 0.3;
    /** Height of a standing player's collision box (blocks). */
    private static final double PLAYER_HEIGHT = 1.8;

    public boolean containsBlock(int x, int y, int z) {
        return x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ;
    }

    /**
     * Pure AABB overlap test between a standing player at {@code (px, py, pz)} (feet position)
     * and this portal curtain's block volume {@code [minX..maxX+1] × [minY..maxY+1] × [minZ..maxZ+1]}.
     */
    public boolean intersectsPlayerBox(double px, double py, double pz) {
        return (px + PLAYER_HALF_WIDTH) > minX && (px - PLAYER_HALF_WIDTH) < (maxX + 1.0)
            && (py + PLAYER_HEIGHT) > minY && py < (maxY + 1.0)
            && (pz + PLAYER_HALF_WIDTH) > minZ && (pz - PLAYER_HALF_WIDTH) < (maxZ + 1.0);
    }

    /**
     * Computes every interior block coordinate inside {@code curtain} eligible for block filling,
     * excluding {@code excludeSign} if the sign itself sits inside the curtain volume.
     */
    public static List<BlockKey> computeFillBlocks(UUID worldId, PortalCurtain curtain, BlockKey excludeSign) {
        if (worldId == null || curtain == null) {
            return List.of();
        }
        List<BlockKey> blocks = new ArrayList<>(curtain.area());
        for (int x = curtain.minX(); x <= curtain.maxX(); x++) {
            for (int y = curtain.minY(); y <= curtain.maxY(); y++) {
                for (int z = curtain.minZ(); z <= curtain.maxZ(); z++) {
                    BlockKey key = new BlockKey(worldId, x, y, z);
                    if (excludeSign != null && excludeSign.equals(key)) {
                        continue;
                    }
                    blocks.add(key);
                }
            }
        }
        return List.copyOf(blocks);
    }

    /**
     * Builds a default 1×3 curtain for a pedestrian (no-rail) portal when no obsidian/crying-obsidian
     * frame is detected around {@code signKey}.
     */
    public static PortalCurtain defaultWalkCurtain(BlockKey signKey, Side exitDir) {
        if (signKey == null) {
            return null;
        }
        PlaneAxis axis = PlaneAxis.forExitDir(exitDir);
        if (axis == null) {
            axis = PlaneAxis.X;
        }
        int minY = signKey.y() - (DEFAULT_HEIGHT - 1);
        int maxY = signKey.y();
        return new PortalCurtain(axis, signKey.x(), signKey.x(), minY, maxY, signKey.z(), signKey.z(), false);
    }

    /**
     * Pure 2D bounding-box frame scanner for pedestrian (no-rail) portals, centered on {@code (signU, signV)}
     * with radius {@code scanRadius}. Returns {@code null} when no valid frame enclosing at least 1×2 interior
     * space is found.
     */
    public static ScanResult scanWalkFrameBoundingBox2D(int signU, int signV, int scanRadius,
                                                        BiPredicate<Integer, Integer> isFrameBlock) {
        if (isFrameBlock == null || scanRadius < 1) {
            return null;
        }
        List<Point2D> frameBlocks = new ArrayList<>();
        for (int u = signU - scanRadius; u <= signU + scanRadius; u++) {
            for (int v = signV - scanRadius; v <= signV + scanRadius; v++) {
                if (isFrameBlock.test(u, v)) {
                    frameBlocks.add(new Point2D(u, v));
                }
            }
        }
        return inferWalkFrameBoundingBox2D(frameBlocks);
    }

    /**
     * Pure 2D bounding-box inference for pedestrian (no-rail) portals from collected obsidian / crying-obsidian
     * coordinates {@code (u, v)} in a single plane slice.
     *
     * <p>Requires frame blocks bounding left and right (so interior width >= 1). Bottom sill and top lintel
     * are detected automatically: if frame blocks exist along {@code minFrameV} inside {@code [innerMinU..innerMaxU]},
     * the interior starts at {@code minFrameV + 1}; otherwise (floorless arch resting on normal ground) it starts
     * at {@code minFrameV}. Similarly for {@code maxFrameV}. Returns {@code null} if no valid interior opening
     * (1..21 wide × 2..21 tall) can be inferred.
     */
    public static ScanResult inferWalkFrameBoundingBox2D(Collection<Point2D> frameBlocks) {
        if (frameBlocks == null || frameBlocks.size() < 2) {
            return null;
        }
        int minFrameU = Integer.MAX_VALUE;
        int maxFrameU = Integer.MIN_VALUE;
        int minFrameV = Integer.MAX_VALUE;
        int maxFrameV = Integer.MIN_VALUE;
        for (Point2D pt : frameBlocks) {
            if (pt == null) {
                continue;
            }
            if (pt.u() < minFrameU) {
                minFrameU = pt.u();
            }
            if (pt.u() > maxFrameU) {
                maxFrameU = pt.u();
            }
            if (pt.v() < minFrameV) {
                minFrameV = pt.v();
            }
            if (pt.v() > maxFrameV) {
                maxFrameV = pt.v();
            }
        }
        if (minFrameU == Integer.MAX_VALUE || (maxFrameU - minFrameU) < 2) {
            return null;
        }
        int innerMinU = minFrameU + 1;
        int innerMaxU = maxFrameU - 1;

        boolean hasBottomSill = false;
        boolean hasTopLintel = false;
        for (Point2D pt : frameBlocks) {
            if (pt == null || pt.u() < innerMinU || pt.u() > innerMaxU) {
                continue;
            }
            if (pt.v() == minFrameV) {
                hasBottomSill = true;
            }
            if (pt.v() == maxFrameV) {
                hasTopLintel = true;
            }
        }

        int innerMinV = hasBottomSill ? (minFrameV + 1) : minFrameV;
        int innerMaxV = hasTopLintel ? (maxFrameV - 1) : maxFrameV;
        int width = innerMaxU - innerMinU + 1;
        int height = innerMaxV - innerMinV + 1;
        if (width < 1 || width > MAX_INTERIOR_WIDTH || height < MIN_INTERIOR_HEIGHT || height > MAX_INTERIOR_HEIGHT) {
            return null;
        }
        return new ScanResult(innerMinU, innerMaxU, innerMinV, innerMaxV, true);
    }

    /**
     * Scans the live world centered on {@code signBlock} for an obsidian / crying-obsidian frame of a
     * pedestrian (no-rail) portal, checking both X and Z planes and preferring the plane perpendicular to
     * {@code signFacing}. Falls back to {@link #defaultWalkCurtain} if no valid frame is detected.
     */
    public static WalkScan scanWalkInWorld(Block signBlock, Side signFacing, int scanRadius) {
        if (signBlock == null) {
            return null;
        }
        World world = signBlock.getWorld();
        BlockKey signKey = BlockKey.of(signBlock);
        int radius = Math.max(1, scanRadius);
        int cx = signKey.x();
        int cy = signKey.y();
        int cz = signKey.z();
        int minY = Math.max(world.getMinHeight(), cy - radius);
        int maxY = Math.min(world.getMaxHeight() - 1, cy + radius);

        Map<Integer, List<Point2D>> xPlaneByZ = new HashMap<>();
        Map<Integer, List<Point2D>> zPlaneByX = new HashMap<>();

        for (int bx = cx - radius; bx <= cx + radius; bx++) {
            for (int bz = cz - radius; bz <= cz + radius; bz++) {
                if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                    continue;
                }
                for (int by = minY; by <= maxY; by++) {
                    if (isFrameMaterial(world.getBlockAt(bx, by, bz).getType())) {
                        xPlaneByZ.computeIfAbsent(bz, k -> new ArrayList<>())
                            .add(new Point2D(bx - cx, by - cy));
                        zPlaneByX.computeIfAbsent(bx, k -> new ArrayList<>())
                            .add(new Point2D(bz - cz, by - cy));
                    }
                }
            }
        }

        PlaneAxis preferredAxis = PlaneAxis.forExitDir(signFacing);
        PortalCurtain bestX = selectBestWalkSlice(PlaneAxis.X, cx, cy, cz, xPlaneByZ);
        PortalCurtain bestZ = selectBestWalkSlice(PlaneAxis.Z, cx, cy, cz, zPlaneByX);

        PortalCurtain chosen;
        if (preferredAxis == PlaneAxis.X) {
            chosen = bestX != null ? bestX : bestZ;
        } else if (preferredAxis == PlaneAxis.Z) {
            chosen = bestZ != null ? bestZ : bestX;
        } else {
            chosen = pickCloserWalkCurtain(signKey, bestX, bestZ);
        }

        if (chosen == null) {
            Side fallbackExit = signFacing != null ? signFacing : Side.SOUTH;
            return new WalkScan(defaultWalkCurtain(signKey, fallbackExit), fallbackExit);
        }

        Side resolvedExit = resolveWalkExitDir(chosen, signKey, signFacing);
        return new WalkScan(chosen, resolvedExit);
    }

    private static PortalCurtain selectBestWalkSlice(PlaneAxis axis, int cx, int cy, int cz,
                                                     Map<Integer, List<Point2D>> bySlice) {
        int signW = axis == PlaneAxis.X ? cz : cx;
        PortalCurtain best = null;
        int bestDist = Integer.MAX_VALUE;
        int bestCount = -1;
        for (Map.Entry<Integer, List<Point2D>> entry : bySlice.entrySet()) {
            ScanResult scan = inferWalkFrameBoundingBox2D(entry.getValue());
            if (scan == null) {
                continue;
            }
            int sliceW = entry.getKey();
            int dist = Math.abs(sliceW - signW);
            int count = entry.getValue().size();
            if (best == null || dist < bestDist || (dist == bestDist && count > bestCount)) {
                bestDist = dist;
                bestCount = count;
                if (axis == PlaneAxis.X) {
                    best = new PortalCurtain(PlaneAxis.X,
                        cx + scan.minU(), cx + scan.maxU(),
                        cy + scan.minV(), cy + scan.maxV(),
                        sliceW, sliceW, true);
                } else {
                    best = new PortalCurtain(PlaneAxis.Z,
                        sliceW, sliceW,
                        cy + scan.minV(), cy + scan.maxV(),
                        cz + scan.minU(), cz + scan.maxU(), true);
                }
            }
        }
        return best;
    }

    private static PortalCurtain pickCloserWalkCurtain(BlockKey signKey, PortalCurtain a, PortalCurtain b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        double da = a.distanceSquaredTo(signKey.x() + 0.5, signKey.y() + 0.5, signKey.z() + 0.5);
        double db = b.distanceSquaredTo(signKey.x() + 0.5, signKey.y() + 0.5, signKey.z() + 0.5);
        return da <= db ? a : b;
    }

    private static Side resolveWalkExitDir(PortalCurtain curtain, BlockKey signKey, Side signFacing) {
        if (curtain.axis() == PlaneAxis.X) {
            if (signFacing == Side.NORTH || signFacing == Side.SOUTH) {
                return signFacing;
            }
            if (signKey != null && signKey.z() != curtain.minZ()) {
                return signKey.z() > curtain.minZ() ? Side.SOUTH : Side.NORTH;
            }
            return Side.SOUTH;
        }
        if (signFacing == Side.EAST || signFacing == Side.WEST) {
            return signFacing;
        }
        if (signKey != null && signKey.x() != curtain.minX()) {
            return signKey.x() > curtain.minX() ? Side.EAST : Side.WEST;
        }
        return Side.EAST;
    }

    // --- Pure testable geometry helpers ------------------------------------------------------

    /**
     * Builds the default curtain size covering the trigger rail (width 1 for single-track, width 2 for dual-track)
     * with height {@value #DEFAULT_HEIGHT} blocks.
     */
    public static PortalCurtain defaultCurtain(BlockKey primaryRail, BlockKey twinRail, PlaneAxis axis) {
        if (primaryRail == null) {
            return null;
        }
        PlaneAxis resolvedAxis = axis;
        if (resolvedAxis == null && twinRail != null) {
            if (twinRail.z() == primaryRail.z() && twinRail.x() != primaryRail.x()) {
                resolvedAxis = PlaneAxis.X;
            } else if (twinRail.x() == primaryRail.x() && twinRail.z() != primaryRail.z()) {
                resolvedAxis = PlaneAxis.Z;
            }
        }
        if (resolvedAxis == null) {
            resolvedAxis = PlaneAxis.X;
        }
        int minX = primaryRail.x();
        int maxX = primaryRail.x();
        int minZ = primaryRail.z();
        int maxZ = primaryRail.z();
        if (twinRail != null && twinRail.y() == primaryRail.y()) {
            if (resolvedAxis == PlaneAxis.X && twinRail.z() == primaryRail.z()) {
                minX = Math.min(minX, twinRail.x());
                maxX = Math.max(maxX, twinRail.x());
            } else if (resolvedAxis == PlaneAxis.Z && twinRail.x() == primaryRail.x()) {
                minZ = Math.min(minZ, twinRail.z());
                maxZ = Math.max(maxZ, twinRail.z());
            }
        }
        int minY = primaryRail.y();
        int maxY = minY + DEFAULT_HEIGHT - 1;
        return new PortalCurtain(resolvedAxis, minX, maxX, minY, maxY, minZ, maxZ, false);
    }

    /**
     * Default curtain covering every trigger rail of a multi-track portal (any count, any spacing):
     * lateral span from the leftmost to the rightmost rail, height {@value #DEFAULT_HEIGHT}.
     */
    public static PortalCurtain defaultCurtainForRails(BlockKey primaryRail, List<BlockKey> rails, PlaneAxis axis) {
        if (primaryRail == null) {
            return null;
        }
        PlaneAxis resolvedAxis = axis == null ? PlaneAxis.X : axis;
        int minX = primaryRail.x();
        int maxX = primaryRail.x();
        int minZ = primaryRail.z();
        int maxZ = primaryRail.z();
        if (rails != null) {
            for (BlockKey rail : rails) {
                if (rail == null || rail.y() != primaryRail.y()) {
                    continue;
                }
                if (resolvedAxis == PlaneAxis.X && rail.z() == primaryRail.z()) {
                    minX = Math.min(minX, rail.x());
                    maxX = Math.max(maxX, rail.x());
                } else if (resolvedAxis == PlaneAxis.Z && rail.x() == primaryRail.x()) {
                    minZ = Math.min(minZ, rail.z());
                    maxZ = Math.max(maxZ, rail.z());
                }
            }
        }
        int minY = primaryRail.y();
        return new PortalCurtain(resolvedAxis, minX, maxX, minY, minY + DEFAULT_HEIGHT - 1,
            minZ, maxZ, false);
    }

    /** Widens this curtain laterally so it covers every given trigger rail (same plane/y only). */
    public PortalCurtain coveringRails(List<BlockKey> rails) {
        if (rails == null || rails.isEmpty()) {
            return this;
        }
        int loX = minX;
        int hiX = maxX;
        int loZ = minZ;
        int hiZ = maxZ;
        for (BlockKey rail : rails) {
            if (rail == null) {
                continue;
            }
            if (axis == PlaneAxis.X && rail.z() == minZ) {
                loX = Math.min(loX, rail.x());
                hiX = Math.max(hiX, rail.x());
            } else if (axis == PlaneAxis.Z && rail.x() == minX) {
                loZ = Math.min(loZ, rail.z());
                hiZ = Math.max(hiZ, rail.z());
            }
        }
        if (loX == minX && hiX == maxX && loZ == minZ && hiZ == maxZ) {
            return this;
        }
        return new PortalCurtain(axis, loX, hiX, minY, maxY, loZ, hiZ, scannedFromFrame);
    }

    /**
     * Pure 2D bounding-box frame scanner in the curtain plane, centered on the sign at {@code (signU, signV)}
     * with horizontal &amp; vertical radius {@code scanRadius}.
     *
     * <p>Recognizes regular obsidian and crying obsidian (including mixed, cornerless, or disconnected/gapped
     * frames). When no frame blocks enclose or overhang the trigger rail span {@code [trackMinU, trackMaxU]}
     * (or the inferred opening violates {@code MIN_INTERIOR_HEIGHT..MAX_INTERIOR_HEIGHT} /
     * {@code MAX_INTERIOR_WIDTH}), falls back cleanly to the default size ({@code [trackMinU..trackMaxU]} ×
     * {@value #DEFAULT_HEIGHT}).
     */
    public static ScanResult scanFrameBoundingBox2D(int trackMinU, int trackMaxU,
                                                    int signU, int signV, int scanRadius,
                                                    BiPredicate<Integer, Integer> isFrameBlock) {
        int lo = Math.min(trackMinU, trackMaxU);
        int hi = Math.max(trackMinU, trackMaxU);
        if (isFrameBlock == null || scanRadius < 1) {
            return defaultScan(lo, hi);
        }
        List<Point2D> frameBlocks = new ArrayList<>();
        for (int u = signU - scanRadius; u <= signU + scanRadius; u++) {
            for (int v = signV - scanRadius; v <= signV + scanRadius; v++) {
                if (isFrameBlock.test(u, v)) {
                    frameBlocks.add(new Point2D(u, v));
                }
            }
        }
        return inferFrameBoundingBox2D(lo, hi, frameBlocks);
    }

    /**
     * Pure 2D bounding-box inference from collected obsidian/crying-obsidian coordinates {@code (u, v)}
     * relative to the primary trigger rail ({@code v = 0}).
     *
     * <p>Disconnected pillars, missing corners, gapped top lintels, and non-obsidian floors (e.g. copper blocks)
     * are all supported cleanly: the curtain spans the interior of the frame bounding box starting at rail height
     * {@code v = 0}. If no usable frame blocks are present, returns the default curtain size.
     */
    public static ScanResult inferFrameBoundingBox2D(int trackMinU, int trackMaxU,
                                                     Collection<Point2D> frameBlocks) {
        int lo = Math.min(trackMinU, trackMaxU);
        int hi = Math.max(trackMinU, trackMaxU);
        if (frameBlocks == null || frameBlocks.isEmpty()) {
            return defaultScan(lo, hi);
        }

        int minFrameU = Integer.MAX_VALUE;
        int maxFrameU = Integer.MIN_VALUE;
        int maxFrameV = Integer.MIN_VALUE;
        boolean hasOverhead = false;
        for (Point2D pt : frameBlocks) {
            if (pt == null) {
                continue;
            }
            int u = pt.u();
            int v = pt.v();
            // Rails themselves cannot be obsidian; guard against degenerate input.
            if (v == 0 && u >= lo && u <= hi) {
                return defaultScan(lo, hi);
            }
            if (u < minFrameU) {
                minFrameU = u;
            }
            if (u > maxFrameU) {
                maxFrameU = u;
            }
            if (v > maxFrameV) {
                maxFrameV = v;
            }
            if (v > 0 && u >= lo && u <= hi) {
                hasOverhead = true;
            }
        }
        if (minFrameU == Integer.MAX_VALUE || maxFrameV <= 0) {
            return defaultScan(lo, hi);
        }

        boolean hasBothSides = minFrameU < lo && maxFrameU > hi;
        if (!hasBothSides && !hasOverhead) {
            // Unrelated frame block(s) off to only one side with nothing above the rail -> use default size.
            return defaultScan(lo, hi);
        }

        int innerMinU = minFrameU < lo ? (minFrameU + 1) : lo;
        int innerMaxU = maxFrameU > hi ? (maxFrameU - 1) : hi;
        if (innerMinU > lo) {
            innerMinU = lo;
        }
        if (innerMaxU < hi) {
            innerMaxU = hi;
        }

        boolean hasTopLintelInside = false;
        for (Point2D pt : frameBlocks) {
            if (pt != null && pt.v() == maxFrameV && pt.u() >= innerMinU && pt.u() <= innerMaxU) {
                hasTopLintelInside = true;
                break;
            }
        }
        int innerMinV = 0;
        int innerMaxV = hasTopLintelInside ? (maxFrameV - 1) : maxFrameV;

        int width = innerMaxU - innerMinU + 1;
        int height = innerMaxV - innerMinV + 1;
        if (width < (hi - lo + 1) || width > MAX_INTERIOR_WIDTH
            || height < MIN_INTERIOR_HEIGHT || height > MAX_INTERIOR_HEIGHT) {
            return defaultScan(lo, hi);
        }
        return new ScanResult(innerMinU, innerMaxU, innerMinV, innerMaxV, true);
    }

    /**
     * Convenience 2D frame scanner centered at {@code (0, 0)} with {@value #DEFAULT_FRAME_SCAN_RADIUS} radius.
     */
    public static ScanResult scanObsidianFrame2D(int trackMinU, int trackMaxU,
                                                 BiPredicate<Integer, Integer> isObsidian) {
        return scanFrameBoundingBox2D(trackMinU, trackMaxU, 0, 0, DEFAULT_FRAME_SCAN_RADIUS, isObsidian);
    }

    private static ScanResult defaultScan(int lo, int hi) {
        return new ScanResult(lo, hi, 0, DEFAULT_HEIGHT - 1, false);
    }

    /** Converts a local 2D {@link ScanResult} anchored at {@code primaryRail} into world coordinates. */
    public static PortalCurtain fromScanResult(BlockKey primaryRail, PlaneAxis axis, ScanResult scan) {
        if (primaryRail == null || axis == null || scan == null) {
            return null;
        }
        int minY = primaryRail.y() + scan.minV();
        int maxY = primaryRail.y() + scan.maxV();
        if (axis == PlaneAxis.X) {
            return new PortalCurtain(
                PlaneAxis.X,
                primaryRail.x() + scan.minU(), primaryRail.x() + scan.maxU(),
                minY, maxY,
                primaryRail.z(), primaryRail.z(),
                scan.completeFrame());
        }
        return new PortalCurtain(
            PlaneAxis.Z,
            primaryRail.x(), primaryRail.x(),
            minY, maxY,
            primaryRail.z() + scan.minU(), primaryRail.z() + scan.maxU(),
            scan.completeFrame());
    }

    /** Computes the bounded number of particles to emit for one burst across {@code area} blocks². */
    public static int computeParticleCount(int area, double densityPerBlock, int maxPoints) {
        if (area <= 0 || !Double.isFinite(densityPerBlock) || densityPerBlock <= 0.0 || maxPoints <= 0) {
            return 0;
        }
        long raw = Math.round(area * densityPerBlock);
        return (int) Math.max(1L, Math.min(maxPoints, raw));
    }

    /**
     * Generates {@code count} random sample points strictly on the curtain's center plane within its inner bounds.
     */
    public static List<Point3D> generatePlanePoints(PortalCurtain curtain, double densityPerBlock,
                                                    int maxPoints, RandomGenerator rng) {
        if (curtain == null || rng == null) {
            return List.of();
        }
        int count = computeParticleCount(curtain.area(), densityPerBlock, maxPoints);
        if (count <= 0) {
            return List.of();
        }
        List<Point3D> points = new ArrayList<>(count);
        double spanY = Math.max(0.05, curtain.height() - 2.0 * EDGE_MARGIN);
        double spanU = Math.max(0.05, curtain.width() - 2.0 * EDGE_MARGIN);
        if (curtain.axis() == PlaneAxis.X) {
            double planeZ = curtain.minZ() + 0.5;
            for (int i = 0; i < count; i++) {
                double x = curtain.minX() + EDGE_MARGIN + rng.nextDouble() * spanU;
                double y = curtain.minY() + EDGE_MARGIN + rng.nextDouble() * spanY;
                points.add(new Point3D(x, y, planeZ));
            }
        } else {
            double planeX = curtain.minX() + 0.5;
            for (int i = 0; i < count; i++) {
                double z = curtain.minZ() + EDGE_MARGIN + rng.nextDouble() * spanU;
                double y = curtain.minY() + EDGE_MARGIN + rng.nextDouble() * spanY;
                points.add(new Point3D(planeX, y, z));
            }
        }
        return points;
    }

    /**
     * Generates swirling ring sample points around a held minecart during the {@code transfer-delay} hold window.
     */
    public static List<Point3D> generateHoldRingPoints(double centerX, double centerY, double centerZ,
                                                       double phaseRadians, double radius, int count) {
        if (count <= 0 || !Double.isFinite(radius) || radius <= 0.0) {
            return List.of();
        }
        List<Point3D> points = new ArrayList<>(count);
        double step = (2.0 * Math.PI) / count;
        for (int i = 0; i < count; i++) {
            double angle = phaseRadians + i * step;
            double x = centerX + Math.cos(angle) * radius;
            double z = centerZ + Math.sin(angle) * radius;
            double y = centerY + Math.sin(angle * 2.0) * 0.25;
            points.add(new Point3D(x, y, z));
        }
        return points;
    }

    // --- Live-world scanning & real-portal inspection ----------------------------------------

    /**
     * Scans the live world centered on {@code signBlock} (radius {@code scanRadius} horizontally &amp; vertically)
     * for obsidian / crying-obsidian blocks to infer the portal frame bounding box.
     * Falls back cleanly to {@link #defaultCurtain} if no frame blocks exist.
     */
    public static PortalCurtain scanInWorld(Block primaryRail, Block twinRail, Rail.Shape railShape) {
        return scanInWorld(primaryRail, primaryRail, twinRail, railShape, DEFAULT_FRAME_SCAN_RADIUS, false);
    }

    /**
     * Scans the live world centered on {@code signBlock} within {@code scanRadius} (both horizontally and
     * vertically) for regular obsidian + crying obsidian blocks to infer the curtain bounding box.
     */
    public static PortalCurtain scanInWorld(Block signBlock, Block primaryRail, Block twinRail,
                                            Rail.Shape railShape, int scanRadius) {
        return scanInWorld(signBlock, primaryRail, twinRail, railShape, scanRadius, false);
    }

    static PortalCurtain scanInWorld(Block signBlock, Block primaryRail, Block twinRail,
                                     Rail.Shape railShape, int scanRadius, boolean strictPlaneOnly) {
        if (primaryRail == null) {
            return null;
        }
        PlaneAxis axis = PlaneAxis.forRailShape(railShape);
        if (axis == null) {
            return null;
        }
        BlockKey primaryKey = BlockKey.of(primaryRail);
        BlockKey twinKey = twinRail == null ? null : BlockKey.of(twinRail);
        int radius = Math.max(1, scanRadius);

        int trackMinU = 0;
        int trackMaxU = 0;
        if (twinKey != null && twinKey.y() == primaryKey.y()) {
            if (axis == PlaneAxis.X && twinKey.z() == primaryKey.z()) {
                int twinU = twinKey.x() - primaryKey.x();
                trackMinU = Math.min(0, twinU);
                trackMaxU = Math.max(0, twinU);
            } else if (axis == PlaneAxis.Z && twinKey.x() == primaryKey.x()) {
                int twinU = twinKey.z() - primaryKey.z();
                trackMinU = Math.min(0, twinU);
                trackMaxU = Math.max(0, twinU);
            }
        }

        World world = primaryRail.getWorld();
        Block center = signBlock != null ? signBlock : primaryRail;
        int cx = center.getX();
        int cy = center.getY();
        int cz = center.getZ();
        int baseX = primaryKey.x();
        int baseY = primaryKey.y();
        int baseZ = primaryKey.z();
        int railW = axis == PlaneAxis.X ? baseZ : baseX;

        int minY = Math.max(world.getMinHeight(), cy - radius);
        int maxY = Math.min(world.getMaxHeight() - 1, cy + radius);

        Map<Integer, List<Point2D>> bySliceW = new HashMap<>();
        int wMin = strictPlaneOnly ? railW : (axis == PlaneAxis.X ? cz - radius : cx - radius);
        int wMax = strictPlaneOnly ? railW : (axis == PlaneAxis.X ? cz + radius : cx + radius);

        if (axis == PlaneAxis.X) {
            for (int bz = wMin; bz <= wMax; bz++) {
                for (int bx = cx - radius; bx <= cx + radius; bx++) {
                    if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                        continue;
                    }
                    for (int by = minY; by <= maxY; by++) {
                        if (isFrameMaterial(world.getBlockAt(bx, by, bz).getType())) {
                            bySliceW.computeIfAbsent(bz, k -> new ArrayList<>())
                                .add(new Point2D(bx - baseX, by - baseY));
                        }
                    }
                }
            }
        } else {
            for (int bx = wMin; bx <= wMax; bx++) {
                for (int bz = cz - radius; bz <= cz + radius; bz++) {
                    if (!world.isChunkLoaded(bx >> 4, bz >> 4)) {
                        continue;
                    }
                    for (int by = minY; by <= maxY; by++) {
                        if (isFrameMaterial(world.getBlockAt(bx, by, bz).getType())) {
                            bySliceW.computeIfAbsent(bx, k -> new ArrayList<>())
                                .add(new Point2D(bz - baseZ, by - baseY));
                        }
                    }
                }
            }
        }

        List<Point2D> chosen = bySliceW.get(railW);
        if ((chosen == null || chosen.isEmpty()) && !strictPlaneOnly && !bySliceW.isEmpty()) {
            int bestDist = Integer.MAX_VALUE;
            int bestCount = -1;
            for (Map.Entry<Integer, List<Point2D>> entry : bySliceW.entrySet()) {
                int dist = Math.abs(entry.getKey() - railW);
                int count = entry.getValue().size();
                if (dist < bestDist || (dist == bestDist && count > bestCount)) {
                    bestDist = dist;
                    bestCount = count;
                    chosen = entry.getValue();
                }
            }
        }

        ScanResult scan = inferFrameBoundingBox2D(trackMinU, trackMaxU, chosen);
        return fromScanResult(primaryKey, axis, scan);
    }

    /**
     * Checks whether any vanilla {@link Material#NETHER_PORTAL} block exists inside the curtain opening or
     * directly above the trigger rail(s), used to warn builders during registration.
     */
    public static boolean hasRealNetherPortalBlock(World world, PortalCurtain curtain,
                                                   BlockKey primaryRail, BlockKey twinRail) {
        if (world == null) {
            return false;
        }
        int minY = world.getMinHeight();
        int maxY = world.getMaxHeight();
        if (curtain != null) {
            for (int x = curtain.minX(); x <= curtain.maxX(); x++) {
                for (int z = curtain.minZ(); z <= curtain.maxZ(); z++) {
                    if (!world.isChunkLoaded(x >> 4, z >> 4)) {
                        continue;
                    }
                    int yStart = Math.max(minY, curtain.minY());
                    int yEnd = Math.min(maxY - 1, curtain.maxY());
                    for (int y = yStart; y <= yEnd; y++) {
                        if (world.getBlockAt(x, y, z).getType() == Material.NETHER_PORTAL) {
                            return true;
                        }
                    }
                }
            }
        }
        if (hasRealPortalAboveRail(world, primaryRail, minY, maxY)) {
            return true;
        }
        return hasRealPortalAboveRail(world, twinRail, minY, maxY);
    }

    private static boolean hasRealPortalAboveRail(World world, BlockKey rail, int minY, int maxY) {
        if (rail == null || !world.isChunkLoaded(rail.x() >> 4, rail.z() >> 4)) {
            return false;
        }
        for (int dy = 0; dy <= DEFAULT_HEIGHT; dy++) {
            int y = rail.y() + dy;
            if (y < minY || y >= maxY) {
                continue;
            }
            if (world.getBlockAt(rail.x(), y, rail.z()).getType() == Material.NETHER_PORTAL) {
                return true;
            }
        }
        return false;
    }

    // --- YAML persistence --------------------------------------------------------------------

    public void writeTo(ConfigurationSection parent, String path) {
        if (parent == null || path == null || path.isEmpty()) {
            return;
        }
        String prefix = path + ".";
        parent.set(prefix + "axis", axis.name());
        parent.set(prefix + "min-x", minX);
        parent.set(prefix + "max-x", maxX);
        parent.set(prefix + "min-y", minY);
        parent.set(prefix + "max-y", maxY);
        parent.set(prefix + "min-z", minZ);
        parent.set(prefix + "max-z", maxZ);
        parent.set(prefix + "from-frame", scannedFromFrame);
    }

    public static PortalCurtain readFrom(ConfigurationSection section) {
        if (section == null) {
            return null;
        }
        if (!section.contains("min-x") || !section.contains("max-x")
            || !section.contains("min-y") || !section.contains("max-y")
            || !section.contains("min-z") || !section.contains("max-z")) {
            return null;
        }
        int minX = section.getInt("min-x");
        int maxX = section.getInt("max-x");
        int minY = section.getInt("min-y");
        int maxY = section.getInt("max-y");
        int minZ = section.getInt("min-z");
        int maxZ = section.getInt("max-z");
        PlaneAxis axis = PlaneAxis.parse(section.getString("axis", ""));
        if (axis == null) {
            axis = (minZ == maxZ) ? PlaneAxis.X : PlaneAxis.Z;
        }
        boolean fromFrame = section.getBoolean("from-frame", false);
        return new PortalCurtain(axis, minX, maxX, minY, maxY, minZ, maxZ, fromFrame);
    }
}
