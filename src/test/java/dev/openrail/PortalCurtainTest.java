package dev.openrail;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Unit tests for OpenRail 1.4.1-neol fake particle light-curtain portals, {@code /portal tp}, and walking teleport:
 * <ul>
 *   <li>Obsidian &amp; crying-obsidian frame material detection</li>
 *   <li>Sign-centered bounding-box frame scanning (complete, cornerless, disconnected/gapped, pillars-only,
 *       custom scan radius, and default fallback when no frame exists or oversized/too low)</li>
 *   <li>Default curtain sizes (single-track width 1 × height 3, dual-track width 2 × height 3, X and Z planes)</li>
 *   <li>Particle plane point generation &amp; transfer hold ring generation</li>
 *   <li>Flexible sign-to-rail candidate ranking</li>
 *   <li>{@code portals.yml} curtain persistence &amp; backward compatibility with legacy files</li>
 *   <li>{@code /portal tp} coordinate conversion (1:8 / 8:1 including negative coords), safe Y resolution,
 *       and portal ID tab completion</li>
 *   <li>Walking teleport cooldown, Vault fare decision, movement cancel threshold, yaw mapping, and
 *       {@code portal.*} config &amp; permission parsing</li>
 * </ul>
 */
public final class PortalCurtainTest {

    private static final UUID OVERWORLD = UUID.fromString("30000000-0000-0000-0000-000000000001");
    private static final UUID NETHER = UUID.fromString("40000000-0000-0000-0000-000000000002");
    private static final double EPS = 1e-6;

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("frameMaterialRecognizesObsidianAndCryingObsidian", PortalCurtainTest::testFrameMaterials);
        run("boundingBoxFrameScanCompleteAndDisconnected", PortalCurtainTest::testBoundingBoxFrameScan);
        run("boundingBoxFrameScanSignCenteredRadiusAndFallback", PortalCurtainTest::testSignCenteredRadiusAndFallback);
        run("defaultCurtainSizesSingleAndDualBothAxes", PortalCurtainTest::testDefaultCurtainSizes);
        run("particlePlaneAndHoldRingPointGeneration", PortalCurtainTest::testParticlePlaneAndHoldRingGeneration);
        run("signToRailCandidateRanking", PortalCurtainTest::testSignToRailCandidateRanking);
        run("curtainPersistenceAndLegacyCompatibility", PortalCurtainTest::testCurtainPersistenceAndLegacyCompatibility);
        run("portalTpCoordinateConversionSafeYAndTabComplete", PortalCurtainTest::testPortalTpCoordinateAndSafeY);
        run("walkTeleportCooldownFareAndMoveThreshold", PortalCurtainTest::testWalkTeleportCooldownFareAndMove);
        run("portalSettingsAndPermissionsConfigParsing", PortalCurtainTest::testPortalSettingsAndPermissionsConfig);

        System.out.println("PortalCurtainTest summary: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            throw new AssertionError(failed + " test(s) failed");
        }
    }

    private static void run(String name, Runnable body) {
        try {
            body.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            failed++;
            System.err.println("[FAIL] " + name + ": " + t);
            t.printStackTrace(System.err);
        }
    }

    // --- 1. Obsidian + Crying Obsidian frame materials ---------------------------------------

    private static void testFrameMaterials() {
        assertTrue(PortalCurtain.isFrameMaterial(Material.OBSIDIAN), "OBSIDIAN is frame material");
        assertTrue(PortalCurtain.isFrameMaterial(Material.CRYING_OBSIDIAN), "CRYING_OBSIDIAN is frame material");
        assertTrue(!PortalCurtain.isFrameMaterial(Material.STONE), "STONE is not frame material");
        assertTrue(!PortalCurtain.isFrameMaterial(Material.NETHER_PORTAL), "NETHER_PORTAL is not frame material");
        assertTrue(!PortalCurtain.isFrameMaterial(Material.AIR), "AIR is not frame material");
        assertTrue(!PortalCurtain.isFrameMaterial(null), "null is not frame material");
    }

    // --- 2. Bounding-box frame scanning (complete, cornerless, disconnected/gapped) ----------

    private static void testBoundingBoxFrameScan() {
        // Case A: Standard vanilla 2×3 cornerless frame (no obsidian floor under rails)
        Set<Long> frame2x3 = buildFrame(-1, 2, 3, false);
        PortalCurtain.ScanResult s1 = PortalCurtain.scanObsidianFrame2D(0, 0, (u, v) -> frame2x3.contains(pack(u, v)));
        assertTrue(s1.completeFrame(), "standard cornerless 2x3 frame recognized");
        assertEquals(0, s1.minU(), "2x3 minU=0");
        assertEquals(1, s1.maxU(), "2x3 maxU=1");
        assertEquals(0, s1.minV(), "2x3 minV=0");
        assertEquals(2, s1.maxV(), "2x3 maxV=2");
        assertEquals(2, s1.width(), "2x3 width=2");
        assertEquals(3, s1.height(), "2x3 height=3");

        // Case B: Centered 3×4 frame with corners around single rail at u=0
        Set<Long> frame3x4 = buildFrame(-2, 2, 4, true);
        PortalCurtain.ScanResult s2 = PortalCurtain.scanObsidianFrame2D(0, 0, (u, v) -> frame3x4.contains(pack(u, v)));
        assertTrue(s2.completeFrame(), "3x4 frame with corners recognized");
        assertEquals(-1, s2.minU(), "3x4 minU=-1");
        assertEquals(1, s2.maxU(), "3x4 maxU=1");
        assertEquals(3, s2.width(), "3x4 width=3");
        assertEquals(4, s2.height(), "3x4 height=4");

        // Case C: Dual-track (rails at u=0 and u=1) inside tight 2×3 frame
        PortalCurtain.ScanResult dualTight = PortalCurtain.scanObsidianFrame2D(0, 1, (u, v) -> frame2x3.contains(pack(u, v)));
        assertTrue(dualTight.completeFrame(), "dual-track tight 2x3 frame recognized");
        assertEquals(2, dualTight.width(), "dual tight width=2");
        assertEquals(3, dualTight.height(), "dual tight height=3");

        // Case D: Dual-track (rails at u=-1 and u=0) inside wide 5×6 frame
        Set<Long> frame5x6 = buildFrame(-3, 3, 6, false);
        PortalCurtain.ScanResult dualWide = PortalCurtain.scanObsidianFrame2D(-1, 0, (u, v) -> frame5x6.contains(pack(u, v)));
        assertTrue(dualWide.completeFrame(), "dual-track wide 5x6 frame recognized");
        assertEquals(-2, dualWide.minU(), "dual wide minU=-2");
        assertEquals(2, dualWide.maxU(), "dual wide maxU=2");
        assertEquals(5, dualWide.width(), "dual wide width=5");
        assertEquals(6, dualWide.height(), "dual wide height=6");

        // Case E: Disconnected / gapped frame (missing middle pillar block + missing lintel block + missing corners)
        Set<Long> gapped = buildFrame(-1, 2, 4, false);
        gapped.remove(pack(2, 1)); // gap in right pillar
        gapped.remove(pack(-1, 2)); // gap in left pillar
        gapped.remove(pack(1, 4)); // gap in top lintel
        PortalCurtain.ScanResult gappedRes = PortalCurtain.scanObsidianFrame2D(0, 1, (u, v) -> gapped.contains(pack(u, v)));
        assertTrue(gappedRes.completeFrame(), "disconnected/gapped frame still infers bounding box");
        assertEquals(0, gappedRes.minU(), "gapped minU=0");
        assertEquals(1, gappedRes.maxU(), "gapped maxU=1");
        assertEquals(0, gappedRes.minV(), "gapped minV=0");
        assertEquals(3, gappedRes.maxV(), "gapped maxV=3");
        assertEquals(2, gappedRes.width(), "gapped width=2");
        assertEquals(4, gappedRes.height(), "gapped height=4");

        // Case F: Pillars-only frame (no top lintel blocks at all, just left and right pillars v=0..3)
        List<PortalCurtain.Point2D> pillarsOnly = List.of(
            new PortalCurtain.Point2D(-1, 0), new PortalCurtain.Point2D(-1, 3),
            new PortalCurtain.Point2D(2, 1), new PortalCurtain.Point2D(2, 3));
        PortalCurtain.ScanResult pillarsRes = PortalCurtain.inferFrameBoundingBox2D(0, 1, pillarsOnly);
        assertTrue(pillarsRes.completeFrame(), "two disconnected pillars infer bounding box");
        assertEquals(0, pillarsRes.minU(), "pillars minU=0");
        assertEquals(1, pillarsRes.maxU(), "pillars maxU=1");
        assertEquals(0, pillarsRes.minV(), "pillars minV=0");
        assertEquals(3, pillarsRes.maxV(), "pillars maxV=3 (top of pillars)");
        assertEquals(4, pillarsRes.height(), "pillars height=4");

        // Case G: Frame with obsidian floor below rails (v=-1) still keeps curtain bottom at v=0
        Set<Long> withFloor = buildFrame(-1, 2, 3, true);
        withFloor.add(pack(0, -1));
        withFloor.add(pack(1, -1));
        PortalCurtain.ScanResult floorRes = PortalCurtain.scanObsidianFrame2D(0, 1, (u, v) -> withFloor.contains(pack(u, v)));
        assertTrue(floorRes.completeFrame(), "frame with obsidian floor recognized");
        assertEquals(0, floorRes.minV(), "curtain starts at rail height v=0");
        assertEquals(2, floorRes.maxV(), "curtain ends below lintel v=2");

        // Case H: World coordinate projection from ScanResult (both X and Z planes)
        BlockKey rail = new BlockKey(OVERWORLD, 100, 64, 200);
        PortalCurtain xCurtain = PortalCurtain.fromScanResult(rail, PortalCurtain.PlaneAxis.X, s2);
        assertEquals(PortalCurtain.PlaneAxis.X, xCurtain.axis(), "X plane axis");
        assertEquals(99, xCurtain.minX(), "X minX=99");
        assertEquals(101, xCurtain.maxX(), "X maxX=101");
        assertEquals(64, xCurtain.minY(), "X minY=64");
        assertEquals(67, xCurtain.maxY(), "X maxY=67");
        assertEquals(200, xCurtain.minZ(), "X fixed minZ=200");
        assertEquals(200, xCurtain.maxZ(), "X fixed maxZ=200");
        assertEquals(3, xCurtain.width(), "X width=3");
        assertEquals(4, xCurtain.height(), "X height=4");
        assertTrue(xCurtain.scannedFromFrame(), "X curtain marked scannedFromFrame");

        PortalCurtain zCurtain = PortalCurtain.fromScanResult(rail, PortalCurtain.PlaneAxis.Z, dualWide);
        assertEquals(PortalCurtain.PlaneAxis.Z, zCurtain.axis(), "Z plane axis");
        assertEquals(100, zCurtain.minX(), "Z fixed minX=100");
        assertEquals(100, zCurtain.maxX(), "Z fixed maxX=100");
        assertEquals(198, zCurtain.minZ(), "Z minZ=198");
        assertEquals(202, zCurtain.maxZ(), "Z maxZ=202");
        assertEquals(5, zCurtain.width(), "Z width=5");
        assertEquals(6, zCurtain.height(), "Z height=6");
    }

    // --- 3. Sign-centered scan radius & fallback cases ---------------------------------------

    private static void testSignCenteredRadiusAndFallback() {
        // Sign mounted high on top lintel (signU=0, signV=6) of a 5×6 frame (u=-3..3, v=0..6):
        // With radius=8 centered on sign (0, 6), all frame blocks down to v=0 and out to u=±3 are captured!
        Set<Long> tallFrame = buildFrame(-3, 3, 6, false);
        PortalCurtain.ScanResult fromTopSign = PortalCurtain.scanFrameBoundingBox2D(
            0, 0, 0, 6, 8, (u, v) -> tallFrame.contains(pack(u, v)));
        assertTrue(fromTopSign.completeFrame(), "sign-centered scan radius 8 captures full 5x6 frame from lintel");
        assertEquals(5, fromTopSign.width(), "fromTopSign width=5");
        assertEquals(6, fromTopSign.height(), "fromTopSign height=6");

        // Same frame scanned with small radius=2 centered on sign at (0, 6) misses side pillars at u=±3,
        // only sees top lintel u=-2..2 at v=6 -> still respects radius limit cleanly!
        PortalCurtain.ScanResult smallRadius = PortalCurtain.scanFrameBoundingBox2D(
            0, 0, 0, 6, 2, (u, v) -> tallFrame.contains(pack(u, v)));
        assertTrue(smallRadius.completeFrame(), "lintel-only within small radius still yields overhead curtain");
        assertEquals(3, smallRadius.width(), "small radius only sees lintel u=-2..2 -> inner width 3");
        assertEquals(6, smallRadius.height(), "small radius height=6");

        // No obsidian at all (single track) -> width 1, height 3, completeFrame=false
        PortalCurtain.ScanResult emptySingle = PortalCurtain.scanFrameBoundingBox2D(0, 0, 0, 2, 8, (u, v) -> false);
        assertTrue(!emptySingle.completeFrame(), "no obsidian single track falls back to default");
        assertEquals(1, emptySingle.width(), "no obsidian single width=1");
        assertEquals(3, emptySingle.height(), "no obsidian single height=3");

        // No obsidian at all (dual track) -> width 2, height 3, completeFrame=false
        PortalCurtain.ScanResult emptyDual = PortalCurtain.scanFrameBoundingBox2D(0, 1, 0, 2, 8, (u, v) -> false);
        assertTrue(!emptyDual.completeFrame(), "no obsidian dual track falls back to default");
        assertEquals(2, emptyDual.width(), "no obsidian dual width=2");
        assertEquals(3, emptyDual.height(), "no obsidian dual height=3");

        // Unrelated obsidian pillar strictly to one side (u=5, v=0..3) with nothing on left or above rail -> fallback
        List<PortalCurtain.Point2D> straySide = List.of(
            new PortalCurtain.Point2D(5, 0), new PortalCurtain.Point2D(5, 1), new PortalCurtain.Point2D(5, 2));
        PortalCurtain.ScanResult strayRes = PortalCurtain.inferFrameBoundingBox2D(0, 0, straySide);
        assertTrue(!strayRes.completeFrame(), "unrelated single-side obsidian pillar falls back to default");
        assertEquals(1, strayRes.width(), "stray side falls back to track width");
        assertEquals(3, strayRes.height(), "stray side falls back to default height 3");

        // Ceiling too low (height 1 < MIN_INTERIOR_HEIGHT 2) -> fallback
        Set<Long> tooLow = buildFrame(-1, 2, 1, false);
        PortalCurtain.ScanResult resTooLow = PortalCurtain.scanObsidianFrame2D(0, 0, (u, v) -> tooLow.contains(pack(u, v)));
        assertTrue(!resTooLow.completeFrame(), "height 1 too low falls back");
        assertEquals(3, resTooLow.height(), "too low falls back to height 3");

        // Too wide (> 21 interior width) -> fallback even with large scan radius
        Set<Long> tooWide = buildFrame(-12, 12, 4, false); // interior width = 23 > 21
        PortalCurtain.ScanResult resTooWide = PortalCurtain.scanFrameBoundingBox2D(
            0, 0, 0, 2, 20, (u, v) -> tooWide.contains(pack(u, v)));
        assertTrue(!resTooWide.completeFrame(), "width 23 exceeds max 21 -> falls back");
        assertEquals(1, resTooWide.width(), "oversized width falls back to track width");

        // Too tall (> 21 interior height) -> fallback even with large scan radius
        Set<Long> tooTall = buildFrame(-1, 2, 22, false); // interior height = 22 > 21
        PortalCurtain.ScanResult resTooTall = PortalCurtain.scanFrameBoundingBox2D(
            0, 0, 0, 10, 20, (u, v) -> tooTall.contains(pack(u, v)));
        assertTrue(!resTooTall.completeFrame(), "height 22 exceeds max 21 -> falls back");
        assertEquals(3, resTooTall.height(), "oversized height falls back to height 3");
    }

    // --- 4. Default curtain dimensions -------------------------------------------------------

    private static void testDefaultCurtainSizes() {
        BlockKey p = new BlockKey(OVERWORLD, 10, 64, 20);
        BlockKey twinX = new BlockKey(OVERWORLD, 11, 64, 20);
        BlockKey twinZ = new BlockKey(OVERWORLD, 10, 64, 19);

        PortalCurtain sX = PortalCurtain.defaultCurtain(p, null, PortalCurtain.PlaneAxis.X);
        assertEquals(1, sX.width(), "single X default width=1");
        assertEquals(3, sX.height(), "single X default height=3");
        assertEquals(10, sX.minX(), "single X minX=10");
        assertEquals(10, sX.maxX(), "single X maxX=10");
        assertEquals(64, sX.minY(), "single X minY=64");
        assertEquals(66, sX.maxY(), "single X maxY=66");
        assertEquals(20, sX.minZ(), "single X z=20");
        assertTrue(!sX.scannedFromFrame(), "default curtain has scannedFromFrame=false");

        PortalCurtain dX = PortalCurtain.defaultCurtain(p, twinX, PortalCurtain.PlaneAxis.X);
        assertEquals(2, dX.width(), "dual X default width=2");
        assertEquals(3, dX.height(), "dual X default height=3");
        assertEquals(10, dX.minX(), "dual X minX=10");
        assertEquals(11, dX.maxX(), "dual X maxX=11");
        assertEquals(20, dX.minZ(), "dual X fixed z=20");
        assertEquals(20, dX.maxZ(), "dual X fixed z=20");

        PortalCurtain dZ = PortalCurtain.defaultCurtain(p, twinZ, PortalCurtain.PlaneAxis.Z);
        assertEquals(PortalCurtain.PlaneAxis.Z, dZ.axis(), "dual Z axis=Z");
        assertEquals(2, dZ.width(), "dual Z default width=2");
        assertEquals(3, dZ.height(), "dual Z default height=3");
        assertEquals(10, dZ.minX(), "dual Z fixed x=10");
        assertEquals(10, dZ.maxX(), "dual Z fixed x=10");
        assertEquals(19, dZ.minZ(), "dual Z minZ=19");
        assertEquals(20, dZ.maxZ(), "dual Z maxZ=20");
    }

    // --- 5. Particle plane & hold ring point generation --------------------------------------

    private static void testParticlePlaneAndHoldRingGeneration() {
        Random rng = new Random(42L);

        PortalCurtain xCurtain = new PortalCurtain(PortalCurtain.PlaneAxis.X, 10, 11, 64, 66, 20, 20, true);
        List<PortalCurtain.Point3D> xPts = PortalCurtain.generatePlanePoints(xCurtain, 4.0, 128, rng);
        assertEquals(24, xPts.size(), "6 blocks² × 4.0 density = 24 particles");
        for (PortalCurtain.Point3D pt : xPts) {
            assertClose(20.5, pt.z(), "X-plane point lies strictly on z=20.5");
            assertTrue(pt.x() > 10.0 && pt.x() < 12.0, "X-plane point x within (10, 12): " + pt.x());
            assertTrue(pt.y() > 64.0 && pt.y() < 67.0, "X-plane point y within (64, 67): " + pt.y());
        }

        PortalCurtain zCurtain = new PortalCurtain(PortalCurtain.PlaneAxis.Z, 50, 50, 70, 73, 30, 32, true);
        List<PortalCurtain.Point3D> zPts = PortalCurtain.generatePlanePoints(zCurtain, 2.5, 128, rng);
        assertEquals(30, zPts.size(), "12 blocks² × 2.5 density = 30 particles");
        for (PortalCurtain.Point3D pt : zPts) {
            assertClose(50.5, pt.x(), "Z-plane point lies strictly on x=50.5");
            assertTrue(pt.z() > 30.0 && pt.z() < 33.0, "Z-plane point z within (30, 33): " + pt.z());
            assertTrue(pt.y() > 70.0 && pt.y() < 74.0, "Z-plane point y within (70, 74): " + pt.y());
        }

        PortalCurtain giant = new PortalCurtain(PortalCurtain.PlaneAxis.X, 0, 20, 64, 84, 0, 0, true);
        assertEquals(441, giant.area(), "21×21 area = 441");
        List<PortalCurtain.Point3D> capped = PortalCurtain.generatePlanePoints(giant, 10.0, 128, rng);
        assertEquals(128, capped.size(), "giant frame particle count capped at maxPoints=128");

        assertEquals(0, PortalCurtain.generatePlanePoints(xCurtain, 0.0, 128, rng).size(), "0 density -> 0 points");
        assertEquals(0, PortalCurtain.generatePlanePoints(xCurtain, 4.0, 0, rng).size(), "0 maxPoints -> 0 points");

        List<PortalCurtain.Point3D> ring = PortalCurtain.generateHoldRingPoints(10.5, 64.8, 20.5, 0.3, 0.85, 8);
        assertEquals(8, ring.size(), "hold ring generates requested count");
        for (PortalCurtain.Point3D pt : ring) {
            double r = Math.hypot(pt.x() - 10.5, pt.z() - 20.5);
            assertClose(0.85, r, "hold ring point lies on radius 0.85");
            assertTrue(Math.abs(pt.y() - 64.8) <= 0.25 + EPS, "hold ring vertical wave bounded within ±0.25");
        }
    }

    // --- 6. Flexible sign-to-rail candidate ranking ------------------------------------------

    private static void testSignToRailCandidateRanking() {
        PortalValidation.RailCandidate outsideDirectBelow = new PortalValidation.RailCandidate(
            0, 64, 1, true, false, true, 0, 1, 3);
        PortalValidation.RailCandidate insideFrame = new PortalValidation.RailCandidate(
            0, 64, 0, true, true, false, 1, 0, 3);
        PortalValidation.RailCandidate pickedLintel = PortalValidation.selectBestRailCandidate(
            List.of(outsideDirectBelow, insideFrame));
        assertEquals(insideFrame, pickedLintel, "wall sign on lintel front prefers rail inside frame");

        PortalValidation.RailCandidate outsideNear = new PortalValidation.RailCandidate(
            0, 64, 1, true, false, false, 1, 2, 1);
        PortalValidation.RailCandidate insideNear = new PortalValidation.RailCandidate(
            0, 64, 0, true, true, false, 2, 1, 1);
        PortalValidation.RailCandidate insideFar = new PortalValidation.RailCandidate(
            1, 64, 0, true, true, false, 5, 4, 1);
        PortalValidation.RailCandidate pickedPillar = PortalValidation.selectBestRailCandidate(
            List.of(outsideNear, insideFar, insideNear));
        assertEquals(insideNear, pickedPillar, "wall sign on side pillar prefers nearest rail inside frame");

        PortalValidation.RailCandidate directNoFrame = new PortalValidation.RailCandidate(
            0, 64, 0, true, false, true, 0, 0, 2);
        PortalValidation.RailCandidate adjNoFrame = new PortalValidation.RailCandidate(
            1, 64, 0, true, false, false, 1, 1, 1);
        assertEquals(directNoFrame, PortalValidation.selectBestRailCandidate(List.of(adjNoFrame, directNoFrame)),
            "without frame, rail directly below sign wins");

        PortalValidation.RailCandidate curvedBelow = new PortalValidation.RailCandidate(
            0, 64, 0, false, false, true, 0, 0, 1);
        PortalValidation.RailCandidate straightSide = new PortalValidation.RailCandidate(
            1, 64, 0, true, false, false, 1, 1, 1);
        assertEquals(straightSide, PortalValidation.selectBestRailCandidate(List.of(curvedBelow, straightSide)),
            "flat straight rail preferred over curved rail");
    }

    // --- 7. Curtain YAML persistence & legacy portals.yml compatibility ----------------------

    private static void testCurtainPersistenceAndLegacyCompatibility() {
        try {
            File tmpDir = Files.createTempDirectory("openrail-curtain-persist-test").toFile();
            tmpDir.deleteOnExit();

            PortalRegistry reg1 = new PortalRegistry(null, tmpDir);
            BlockKey owW = new BlockKey(OVERWORLD, 10, 64, 20);
            BlockKey owE = new BlockKey(OVERWORLD, 11, 64, 20);
            BlockKey owSign = new BlockKey(OVERWORLD, 9, 65, 21);
            PortalCurtain scanned = new PortalCurtain(PortalCurtain.PlaneAxis.X, 9, 12, 64, 67, 20, 20, true);

            reg1.putGroup(owSign, new PortalSign("Gate-1"), World.Environment.NORMAL, Side.SOUTH,
                owW, owE, scanned, 1000L);
            reg1.saveIfDirty();

            assertEquals(1, reg1.allSides().size(), "dual-track sign yields 1 logical PortalSide");
            assertEquals(scanned, reg1.allSides().getFirst().effectiveCurtain(), "side exposes scanned curtain");

            PortalRegistry reg2 = new PortalRegistry(null, tmpDir);
            reg2.load();
            PortalRegistry.PortalEndpoint restoredW = reg2.at(owW);
            PortalRegistry.PortalEndpoint restoredE = reg2.at(owE);
            assertEquals(scanned, restoredW.curtain(), "primary endpoint curtain persisted & restored");
            assertEquals(scanned, restoredE.curtain(), "twin endpoint curtain persisted & restored");

            reg2.removeBySign(owSign, null);
            assertEquals(0, reg2.all().size(), "breaking side-mounted sign unregisters all rails");
            assertEquals(0, reg2.allSides().size(), "breaking sign removes portal side so curtain disappears");

            File legacyDir = Files.createTempDirectory("openrail-curtain-legacy-test").toFile();
            legacyDir.deleteOnExit();
            YamlConfiguration legacy = new YamlConfiguration();
            legacy.set("portals." + owW + ".sign", owSign.toString());
            legacy.set("portals." + owW + ".id", "OldDual");
            legacy.set("portals." + owW + ".env", "NORMAL");
            legacy.set("portals." + owW + ".registered-at", 5000L);
            legacy.set("portals." + owW + ".exit-dir", "SOUTH");
            legacy.set("portals." + owW + ".lane", "RIGHT");
            legacy.set("portals." + owW + ".twin-rail", owE.toString());
            legacy.set("portals." + owE + ".sign", owSign.toString());
            legacy.set("portals." + owE + ".id", "OldDual");
            legacy.set("portals." + owE + ".env", "NORMAL");
            legacy.set("portals." + owE + ".registered-at", 5000L);
            legacy.set("portals." + owE + ".exit-dir", "SOUTH");
            legacy.set("portals." + owE + ".lane", "LEFT");
            legacy.set("portals." + owE + ".twin-rail", owW.toString());
            legacy.save(new File(legacyDir, "portals.yml"));

            PortalRegistry legReg = new PortalRegistry(null, legacyDir);
            legReg.load();
            assertEquals(1, legReg.allSides().size(), "legacy dual-track file loads as 1 PortalSide");
            PortalCurtain fallbackCurtain = legReg.allSides().getFirst().effectiveCurtain();
            assertTrue(fallbackCurtain != null && !fallbackCurtain.scannedFromFrame(), "legacy gets default curtain");
            assertEquals(2, fallbackCurtain.width(), "legacy dual-track default curtain width=2");
            assertEquals(3, fallbackCurtain.height(), "legacy dual-track default curtain height=3");
            assertEquals(PortalCurtain.PlaneAxis.X, fallbackCurtain.axis(), "legacy SOUTH exit -> X plane");

            new File(tmpDir, "portals.yml").delete();
            new File(legacyDir, "portals.yml").delete();
        } catch (Exception e) {
            throw new AssertionError("Curtain persistence test failed", e);
        }
    }

    // --- 8. /portal tp coordinate conversion, safe Y, and tab completion ---------------------

    private static void testPortalTpCoordinateAndSafeY() {
        // Overworld -> Nether (floorDiv by 8)
        PortalCommand.ConvertedCoord owToNe1 = PortalCommand.convertCoordinates(80, 160, World.Environment.NORMAL);
        assertEquals(new PortalCommand.ConvertedCoord(10, 20, World.Environment.NETHER), owToNe1, "OW(80,160)->NE(10,20)");

        PortalCommand.ConvertedCoord owToNeNeg = PortalCommand.convertCoordinates(-1, -9, World.Environment.NORMAL);
        assertEquals(new PortalCommand.ConvertedCoord(-1, -2, World.Environment.NETHER), owToNeNeg, "OW(-1,-9)->NE(-1,-2) floorDiv");

        PortalCommand.ConvertedCoord owToNeZero = PortalCommand.convertCoordinates(7, -8, World.Environment.NORMAL);
        assertEquals(new PortalCommand.ConvertedCoord(0, -1, World.Environment.NETHER), owToNeZero, "OW(7,-8)->NE(0,-1)");

        // Nether -> Overworld (multiply by 8)
        PortalCommand.ConvertedCoord neToOw1 = PortalCommand.convertCoordinates(10, -12, World.Environment.NETHER);
        assertEquals(new PortalCommand.ConvertedCoord(80, -96, World.Environment.NORMAL), neToOw1, "NE(10,-12)->OW(80,-96)");

        // Unsupported environment -> null
        assertEquals(null, PortalCommand.convertCoordinates(0, 0, World.Environment.THE_END), "THE_END -> null");
        assertEquals(null, PortalCommand.convertCoordinates(0, 0, null), "null env -> null");

        // Highest safe landing Y scanner: skips lava/hazards & solid blocks, picks highest valid 2-tall air pocket
        Integer safeY = PortalCommand.findHighestSafeLandingY(32, 120, y -> {
            if (y == 100) {
                return PortalCommand.ColumnCell.HAZARDOUS; // lava at y=100
            }
            if (y == 99) {
                return PortalCommand.ColumnCell.SOLID_SAFE;
            }
            if (y == 70) {
                return PortalCommand.ColumnCell.SOLID_SAFE;
            }
            if (y == 71 || y == 72) {
                return PortalCommand.ColumnCell.CLEAR;
            }
            if (y == 50) {
                return PortalCommand.ColumnCell.SOLID_SAFE;
            }
            if (y == 51 || y == 52) {
                return PortalCommand.ColumnCell.CLEAR;
            }
            return PortalCommand.ColumnCell.SOLID_SAFE;
        });
        assertEquals(71, safeY, "picks highest safe floor+2-clear spot (y=71 over y=51, skips lava at y=100)");

        // No safe pocket -> returns null
        Integer noneSafe = PortalCommand.findHighestSafeLandingY(32, 60, y -> PortalCommand.ColumnCell.HAZARDOUS);
        assertEquals(null, noneSafe, "all-hazardous column returns null");

        // resolveTargetY: uses found safe Y when non-null
        PortalCommand.SafeYResult found = PortalCommand.resolveTargetY(World.Environment.NETHER, 64, 0, 256, 71);
        assertEquals(71, found.y(), "uses discovered safe Y");
        assertTrue(!found.usedFallback(), "did not use fallback");

        // resolveTargetY fallback in Nether clamps into [35..120]
        PortalCommand.SafeYResult netherHigh = PortalCommand.resolveTargetY(World.Environment.NETHER, 180, 0, 256, null);
        assertEquals(120, netherHigh.y(), "Nether fallback clamps high Y=180 -> 120");
        assertTrue(netherHigh.usedFallback(), "Nether high used fallback");

        PortalCommand.SafeYResult netherLow = PortalCommand.resolveTargetY(World.Environment.NETHER, 10, 0, 256, null);
        assertEquals(35, netherLow.y(), "Nether fallback clamps low Y=10 -> 35");
        assertTrue(netherLow.usedFallback(), "Nether low used fallback");

        // resolveTargetY fallback in Overworld preserves valid Y and clamps extreme values
        PortalCommand.SafeYResult owKeep = PortalCommand.resolveTargetY(World.Environment.NORMAL, 72, -64, 320, null);
        assertEquals(72, owKeep.y(), "Overworld fallback preserves valid Y=72");
        assertTrue(owKeep.usedFallback(), "Overworld keep used fallback");

        PortalCommand.SafeYResult owClamp = PortalCommand.resolveTargetY(World.Environment.NORMAL, -100, -64, 320, null);
        assertEquals(-62, owClamp.y(), "Overworld fallback clamps below minHeight to -62");

        // Tab completion prioritizes current dimension and filters by prefix case-insensitively
        PortalRegistry reg = new PortalRegistry(null, null);
        reg.putGroup(new BlockKey(OVERWORLD, 0, 66, 0), new PortalSign("Hub-01"),
            World.Environment.NORMAL, Side.NORTH, new BlockKey(OVERWORLD, 0, 64, 0), null, 1000L);
        reg.putGroup(new BlockKey(OVERWORLD, 20, 66, 0), new PortalSign("Hub-02"),
            World.Environment.NORMAL, Side.NORTH, new BlockKey(OVERWORLD, 20, 64, 0), null, 2000L);
        reg.putGroup(new BlockKey(NETHER, 0, 70, 0), new PortalSign("NetherOnly"),
            World.Environment.NETHER, Side.NORTH, new BlockKey(NETHER, 0, 68, 0), null, 3000L);

        assertEquals(List.of("Hub-01", "Hub-02"),
            PortalCommand.completePortalIds(reg.allSides(), World.Environment.NORMAL, "hu"),
            "Overworld tab completion returns matching Overworld IDs");
        assertEquals(List.of("NetherOnly"),
            PortalCommand.completePortalIds(reg.allSides(), World.Environment.NETHER, ""),
            "Nether tab completion prioritizes Nether IDs");
    }

    // --- 9. Walking teleport cooldown, fare, move threshold, and yaw -------------------------

    private static void testWalkTeleportCooldownFareAndMove() {
        // Cooldown pure logic
        PortalWalkManager.CooldownResult firstUse = PortalWalkManager.evaluateCooldown(null, 10_000L, 5_000L);
        assertTrue(firstUse.allowed() && firstUse.remainingMs() == 0L, "first use allowed");

        PortalWalkManager.CooldownResult cooling = PortalWalkManager.evaluateCooldown(10_000L, 12_300L, 5_000L);
        assertTrue(!cooling.allowed(), "within 5s cooldown blocked");
        assertEquals(2_700L, cooling.remainingMs(), "remaining cooldown = 2700ms");
        assertEquals("2.7", PortalWalkManager.formatCooldownSeconds(cooling.remainingMs()), "format 2700ms -> 2.7");
        assertEquals("5", PortalWalkManager.formatCooldownSeconds(5_000L), "format 5000ms -> 5");
        assertEquals("0.1", PortalWalkManager.formatCooldownSeconds(50L), "format 50ms -> 0.1");

        PortalWalkManager.CooldownResult exactBoundary = PortalWalkManager.evaluateCooldown(10_000L, 15_000L, 5_000L);
        assertTrue(exactBoundary.allowed(), "exact cooldown boundary allowed");

        PortalWalkManager.CooldownResult zeroCooldown = PortalWalkManager.evaluateCooldown(10_000L, 10_001L, 0L);
        assertTrue(zeroCooldown.allowed(), "0 cooldown always allowed");

        // Fare pure logic
        PortalWalkManager.FareDecision defaultFree = PortalWalkManager.evaluateWalkFare(0.0, true, false, 0.0);
        assertTrue(defaultFree.allowed() && !defaultFree.shouldCharge(), "walk-fare=0 is free");

        PortalWalkManager.FareDecision noVaultFree = PortalWalkManager.evaluateWalkFare(10.0, false, false, 0.0);
        assertTrue(noVaultFree.allowed() && !noVaultFree.shouldCharge(), "no Vault economy -> free");

        PortalWalkManager.FareDecision permFree = PortalWalkManager.evaluateWalkFare(10.0, true, true, 0.0);
        assertTrue(permFree.allowed() && !permFree.shouldCharge(), "openrail.fare.free -> free");

        PortalWalkManager.FareDecision paidOk = PortalWalkManager.evaluateWalkFare(12.5, true, false, 20.0);
        assertTrue(paidOk.allowed() && paidOk.shouldCharge(), "sufficient balance allows & charges");
        assertClose(12.5, paidOk.chargeAmount(), "chargeAmount=12.5");
        assertEquals(null, paidOk.failureMessage(), "no failure message when affordable");

        PortalWalkManager.FareDecision broke = PortalWalkManager.evaluateWalkFare(12.5, true, false, 5.0);
        assertTrue(!broke.allowed() && !broke.shouldCharge(), "insufficient balance rejects");
        assertTrue(broke.failureMessage() != null
            && broke.failureMessage().contains("余额不足")
            && broke.failureMessage().contains("12.5")
            && broke.failureMessage().contains("5"),
            "insufficient balance emits Chinese message with amounts: " + broke.failureMessage());

        // Move threshold: tiny jitter doesn't cancel, stepping > 0.35 blocks cancels
        assertTrue(!PortalWalkManager.hasMovedTooFar(10.5, 64.0, 20.5, 10.5, 64.0, 20.5), "stationary does not cancel");
        assertTrue(!PortalWalkManager.hasMovedTooFar(10.5, 64.0, 20.5, 10.7, 64.0, 20.6), "small 0.22 jitter does not cancel");
        assertTrue(PortalWalkManager.hasMovedTooFar(10.5, 64.0, 20.5, 11.0, 64.0, 20.5), "0.5 block step cancels");

        // Yaw mapping
        assertClose(0.0, PortalWalkManager.yawForDirection(Side.SOUTH, 45f), "SOUTH -> yaw 0");
        assertClose(180.0, PortalWalkManager.yawForDirection(Side.NORTH, 45f), "NORTH -> yaw 180");
        assertClose(90.0, PortalWalkManager.yawForDirection(Side.WEST, 45f), "WEST -> yaw 90");
        assertClose(-90.0, PortalWalkManager.yawForDirection(Side.EAST, 45f), "EAST -> yaw -90");
        assertClose(45.0, PortalWalkManager.yawForDirection(null, 45f), "null -> fallback yaw");
    }

    // --- 10. portal.* settings & permissions config parsing ----------------------------------

    private static void testPortalSettingsAndPermissionsConfig() {
        // Omitted keys -> silent defaults
        CapturingLogger silentLog = new CapturingLogger();
        PortalSettings defaults = PortalSettings.load(new YamlConfiguration(), silentLog.logger);
        assertEquals(0, silentLog.warnings.size(), "omitted portal keys produce no warnings");
        assertEquals(8, defaults.frameScanRadius(), "default frame-scan-radius=8");
        assertClose(0.0, defaults.walkFare(), "default walk-fare=0.0");
        assertClose(5.0, defaults.walkCooldownSeconds(), "default walk-cooldown-seconds=5.0");
        assertEquals(5_000L, defaults.walkCooldownMs(), "default walkCooldownMs=5000");

        PortalPermissions dp = defaults.permissions();
        assertTrue(dp.canTp(true, false, false, "Admin"), "default portal.tp allows OP");
        assertTrue(!dp.canTp(false, false, false, "Steve"), "default portal.tp denies non-OP");
        assertTrue(dp.canTp(false, false, true, "Steve"), "explicit portal.tp perm node allows non-OP");
        assertTrue(dp.canWalkUse(false, false, false, "Steve"), "default portal.walk.use allows everyone");

        PortalSettings.ParticleSettings dPart = defaults.particle();
        assertTrue(dPart.enabled(), "default particle.enabled=true");
        assertEquals(PortalSettings.ParticleType.BOTH, dPart.type(), "default particle.type=BOTH");
        assertClose(48.0, dPart.radius(), "default particle.radius=48.0");
        assertEquals(4, dPart.intervalTicks(), "default particle.intervalTicks=4");
        assertClose(4.0, dPart.density(), "default particle.density=4.0");

        // Custom valid values
        YamlConfiguration customCfg = new YamlConfiguration();
        customCfg.set("portal.frame-scan-radius", 12);
        customCfg.set("portal.tp", List.of("op", "shili"));
        customCfg.set("portal.walk-fare", 15.5);
        customCfg.set("portal.walk-cooldown-seconds", 10.0);
        customCfg.set("portal.walk.use", List.of("op", "Ceceport"));
        customCfg.set("portal.particle.enabled", false);
        customCfg.set("portal.particle.type", "DUST");
        customCfg.set("portal.particle.radius", 64.0);
        customCfg.set("portal.particle.interval-ticks", 2);
        customCfg.set("portal.particle.density", 8.5);
        CapturingLogger cleanLog = new CapturingLogger();
        PortalSettings cs = PortalSettings.load(customCfg, cleanLog.logger);
        assertEquals(0, cleanLog.warnings.size(), "valid portal config produces no warnings");
        assertEquals(12, cs.frameScanRadius(), "custom frame-scan-radius=12");
        assertClose(15.5, cs.walkFare(), "custom walk-fare=15.5");
        assertClose(10.0, cs.walkCooldownSeconds(), "custom walk-cooldown-seconds=10.0");
        assertTrue(cs.permissions().canTp(false, false, false, "SHILI"), "whitelist shili allowed for /portal tp");
        assertTrue(!cs.permissions().canTp(false, false, false, "Other"), "unlisted player denied for /portal tp");
        assertTrue(cs.permissions().canWalkUse(false, false, false, "ceceport"), "whitelist Ceceport allowed to walk");
        assertTrue(cs.permissions().canWalkUse(true, false, false, "Admin"), "OP allowed to walk in [op, Ceceport]");
        assertTrue(!cs.permissions().canWalkUse(false, false, false, "Random"), "unlisted player denied walk");
        assertTrue(!cs.particle().enabled(), "custom particle.enabled=false");
        assertEquals(PortalSettings.ParticleType.DUST, cs.particle().type(), "custom particle.type=DUST");

        // Invalid values -> log warnings & fall back to defaults
        YamlConfiguration badCfg = new YamlConfiguration();
        badCfg.set("portal.frame-scan-radius", 0);
        badCfg.set("portal.tp", "not-a-role");
        badCfg.set("portal.walk-fare", -5.0);
        badCfg.set("portal.walk-cooldown-seconds", -1.0);
        badCfg.set("portal.walk.use", "bad-role");
        badCfg.set("portal.particle.enabled", "maybe");
        badCfg.set("portal.particle.type", "flame");
        badCfg.set("portal.particle.radius", 0.0);
        badCfg.set("portal.particle.interval-ticks", 0);
        badCfg.set("portal.particle.density", 99.0);
        CapturingLogger warnLog = new CapturingLogger();
        PortalSettings bs = PortalSettings.load(badCfg, warnLog.logger);
        assertEquals(10, warnLog.warnings.size(), "10 invalid portal keys emit 10 warnings");
        assertEquals(8, bs.frameScanRadius(), "invalid frame-scan-radius falls back to 8");
        assertClose(0.0, bs.walkFare(), "invalid walk-fare falls back to 0.0");
        assertClose(5.0, bs.walkCooldownSeconds(), "invalid walk-cooldown falls back to 5.0");
        assertTrue(bs.permissions().canTp(true, false, false, "Op"), "invalid portal.tp falls back to op");
        assertTrue(!bs.permissions().canTp(false, false, false, "User"), "invalid portal.tp denies non-op");
        assertTrue(bs.permissions().canWalkUse(false, false, false, "User"), "invalid portal.walk.use falls back to everyone");
        assertTrue(bs.particle().enabled(), "invalid particle.enabled falls back to true");
        assertEquals(PortalSettings.ParticleType.BOTH, bs.particle().type(), "invalid particle.type falls back to BOTH");
        assertClose(48.0, bs.particle().radius(), "invalid particle.radius falls back to 48.0");
        assertEquals(4, bs.particle().intervalTicks(), "invalid particle.interval falls back to 4");
        assertClose(4.0, bs.particle().density(), "invalid particle.density falls back to 4.0");
    }

    // --- Helpers -----------------------------------------------------------------------------

    /**
     * Builds a 2D frame coordinate set with pillars at {@code leftWall} and {@code rightWall} for
     * {@code v = 0..topWall-1} and top lintel at {@code v = topWall} for {@code u = leftWall+1..rightWall-1}
     * (plus corners if {@code includeCorners}). Floor {@code v = -1} is intentionally omitted.
     */
    private static Set<Long> buildFrame(int leftWall, int rightWall, int topWall, boolean includeCorners) {
        Set<Long> cells = new HashSet<>();
        for (int v = 0; v < topWall; v++) {
            cells.add(pack(leftWall, v));
            cells.add(pack(rightWall, v));
        }
        int uStart = includeCorners ? leftWall : leftWall + 1;
        int uEnd = includeCorners ? rightWall : rightWall - 1;
        for (int u = uStart; u <= uEnd; u++) {
            cells.add(pack(u, topWall));
        }
        return cells;
    }

    private static long pack(int u, int v) {
        return (((long) u) << 32) | (v & 0xffffffffL);
    }

    private static final class CapturingLogger {
        final Logger logger;
        final List<String> warnings = new ArrayList<>();

        CapturingLogger() {
            this.logger = Logger.getAnonymousLogger();
            this.logger.setUseParentHandlers(false);
            this.logger.setLevel(Level.ALL);
            this.logger.addHandler(new Handler() {
                @Override
                public void publish(LogRecord record) {
                    if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                        warnings.add(record.getMessage());
                    }
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                }
            });
        }
    }

    private static void assertClose(double expected, double actual, String msg) {
        if (Math.abs(expected - actual) > EPS) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void assertTrue(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError(msg);
        }
    }
}
