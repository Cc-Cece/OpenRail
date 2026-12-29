package dev.openrail;

import java.io.File;
import java.nio.file.Files;
import java.util.List;
import java.util.UUID;

import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Rail;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Unit tests for OpenRail 1.4.0-neol dual-track {@code [portal]} support, placement validation,
 * and {@code auto}-mode portal gating:
 * <ul>
 *   <li>Dual-track left/right lane correspondence (0°, +90°, -90°), YAML persistence, legacy single-track
 *       compatibility, cross-chunk removal, anti-lane-bounce routing, and exit direction resolution</li>
 *   <li>Straight runout validation (>= 3 consecutive flat straight rails) &amp; parallel twin detection</li>
 *   <li>Entry-vs-exit turn angle validation (<= 90° allowed, > 90° rejected on both ends)</li>
 *   <li>{@code auto} mode portal gating via planned route and next-hop fallback</li>
 * </ul>
 */
public final class PortalDualTrackTest {

    private static final UUID OVERWORLD = UUID.fromString("10000000-0000-0000-0000-000000000011");
    private static final UUID NETHER = UUID.fromString("20000000-0000-0000-0000-000000000022");

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("dualTrackLaneCorrespondence0And90Degrees", PortalDualTrackTest::testDualTrackLaneCorrespondence);
        run("dualTrackPersistenceAndLegacyCompatibility", PortalDualTrackTest::testPersistenceAndLegacyCompatibility);
        run("dualTrackRouterForbidsSamePortalLaneBounce", PortalDualTrackTest::testRouterForbidsSamePortalLaneBounce);
        run("dualTrackExitDirectionSelection", PortalDualTrackTest::testExitDirectionSelection);
        run("straightTrackAndParallelTwinValidation", PortalDualTrackTest::testStraightTrackAndParallelTwinValidation);
        run("pairAngleValidationAndRegistryReject", PortalDualTrackTest::testPairAngleValidationAndRegistryReject);
        run("autoModePortalGating", PortalDualTrackTest::testAutoModePortalGating);

        System.out.println("PortalDualTrackTest summary: " + passed + " passed, " + failed + " failed");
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

    // --- 1. Dual-track left/right lane correspondence ----------------------------------------

    private static void testDualTrackLaneCorrespondence() {
        // Case A: 0° straight-through
        // OW exit=SOUTH (entry=NORTH): West rail x=0 is RIGHT (return), East rail x=1 is LEFT (outbound)
        // NE exit=NORTH (entry=SOUTH): West rail x=0 is LEFT (return), East rail x=1 is RIGHT (outbound)
        // Expected: OW East (outbound) <-> NE East (outbound), OW West (return) <-> NE West (return)
        PortalRegistry reg = new PortalRegistry(null, null);
        BlockKey owWest = new BlockKey(OVERWORLD, 0, 64, 100);
        BlockKey owEast = new BlockKey(OVERWORLD, 1, 64, 100);
        BlockKey owSign = new BlockKey(OVERWORLD, 0, 66, 100);
        BlockKey neWest = new BlockKey(NETHER, 0, 120, 12);
        BlockKey neEast = new BlockKey(NETHER, 1, 120, 12);
        BlockKey neSign = new BlockKey(NETHER, 1, 122, 12);

        reg.putGroup(owSign, new PortalSign("Hub0"), World.Environment.NORMAL, Side.SOUTH, owWest, owEast, 1000L);
        reg.putGroup(neSign, new PortalSign("hub0"), World.Environment.NETHER, Side.NORTH, neEast, neWest, 2000L);

        assertEquals(PortalRegistry.Lane.RIGHT, reg.at(owWest).lane(), "OW West is RIGHT when facing SOUTH exit");
        assertEquals(PortalRegistry.Lane.LEFT, reg.at(owEast).lane(), "OW East is LEFT when facing SOUTH exit");
        assertEquals(PortalRegistry.Lane.LEFT, reg.at(neWest).lane(), "NE West is LEFT when facing NORTH exit");
        assertEquals(PortalRegistry.Lane.RIGHT, reg.at(neEast).lane(), "NE East is RIGHT when facing NORTH exit");

        PortalRegistry.PortalPair pair0 = reg.activePairById("Hub0");
        assertTrue(pair0 != null && pair0.isDualTrack(), "0° dual-track pair active");
        assertEquals(neEast, pair0.partnerOf(owEast).rail(), "0° outbound: OW East -> NE East");
        assertEquals(owEast, pair0.partnerOf(neEast).rail(), "0° reverse check: NE East -> OW East");
        assertEquals(neWest, pair0.partnerOf(owWest).rail(), "0° return: OW West -> NE West");
        assertEquals(owWest, pair0.partnerOf(neWest).rail(), "0° return: NE West -> OW West");
        assertEquals(neEast, reg.at(owEast).pairedRail(), "computed pairedRail stored on OW East endpoint");
        assertEquals(owWest, reg.at(neWest).pairedRail(), "computed pairedRail stored on NE West endpoint");
        assertEquals(pair0, reg.activePairForRail(owEast), "activePairForRail works on twin rail too");

        // Case B: +90° turn (OW entry=NORTH / exit=SOUTH; NE exit=EAST / entry=WEST)
        // Facing NE exit=EAST: North z=0 is LEFT (return), South z=1 is RIGHT (outbound)
        // Right-hand outbound enters OW on East (OW.LEFT) -> lands on NE South (NE.RIGHT, right side heading EAST)!
        // Right-hand return enters NE on North (NE.LEFT) -> lands on OW West (OW.RIGHT, right side heading SOUTH)!
        BlockKey owW90 = new BlockKey(OVERWORLD, 10, 64, 100);
        BlockKey owE90 = new BlockKey(OVERWORLD, 11, 64, 100);
        BlockKey owS90 = new BlockKey(OVERWORLD, 10, 66, 100);
        BlockKey neN90 = new BlockKey(NETHER, 10, 120, 20);
        BlockKey neS90 = new BlockKey(NETHER, 10, 120, 21);
        BlockKey neSign90 = new BlockKey(NETHER, 10, 122, 20);

        reg.putGroup(owS90, new PortalSign("TurnR"), World.Environment.NORMAL, Side.SOUTH, owW90, owE90, 3000L);
        reg.putGroup(neSign90, new PortalSign("TurnR"), World.Environment.NETHER, Side.EAST, neN90, neS90, 4000L);

        PortalRegistry.PortalPair pair90 = reg.activePairById("turnr");
        assertTrue(pair90 != null && pair90.isDualTrack(), "+90° dual-track pair active");
        assertEquals(neS90, pair90.partnerOf(owE90).rail(), "+90° outbound: OW East -> NE South (right of EAST)");
        assertEquals(owW90, pair90.partnerOf(neN90).rail(), "+90° return: NE North -> OW West (right of SOUTH)");

        // Case C: -90° turn (OW entry=NORTH / exit=SOUTH; NE exit=WEST / entry=EAST)
        // Facing NE exit=WEST: South z=1 is LEFT (return), North z=0 is RIGHT (outbound)
        BlockKey owW270 = new BlockKey(OVERWORLD, 30, 64, 100);
        BlockKey owE270 = new BlockKey(OVERWORLD, 31, 64, 100);
        BlockKey owS270 = new BlockKey(OVERWORLD, 30, 66, 100);
        BlockKey neN270 = new BlockKey(NETHER, 30, 120, 40);
        BlockKey neS270 = new BlockKey(NETHER, 30, 120, 41);
        BlockKey neSign270 = new BlockKey(NETHER, 30, 122, 40);

        reg.putGroup(owS270, new PortalSign("TurnL"), World.Environment.NORMAL, Side.SOUTH, owW270, owE270, 5000L);
        reg.putGroup(neSign270, new PortalSign("TurnL"), World.Environment.NETHER, Side.WEST, neN270, neS270, 6000L);

        PortalRegistry.PortalPair pair270 = reg.activePairById("turnl");
        assertTrue(pair270 != null && pair270.isDualTrack(), "-90° dual-track pair active");
        assertEquals(neN270, pair270.partnerOf(owE270).rail(), "-90° outbound: OW East -> NE North (right of WEST)");
        assertEquals(owW270, pair270.partnerOf(neS270).rail(), "-90° return: NE South -> OW West (right of SOUTH)");
    }

    // --- 2. Persistence & legacy single-track compatibility ----------------------------------

    private static void testPersistenceAndLegacyCompatibility() {
        try {
            File tmpDir = Files.createTempDirectory("openrail-dual-portal-test").toFile();
            tmpDir.deleteOnExit();

            // Write dual-track pair across a chunk boundary (x=15 in chunk 0, x=16 in chunk 1!)
            PortalRegistry reg1 = new PortalRegistry(null, tmpDir);
            BlockKey owLeft = new BlockKey(OVERWORLD, 16, 64, 10);  // East (chunk 1)
            BlockKey owRight = new BlockKey(OVERWORLD, 15, 64, 10); // West (chunk 0)
            BlockKey owSign = new BlockKey(OVERWORLD, 15, 66, 10);  // chunk 0
            BlockKey neLeft = new BlockKey(NETHER, 2, 120, 5);      // West
            BlockKey neRight = new BlockKey(NETHER, 3, 120, 5);     // East
            BlockKey neSign = new BlockKey(NETHER, 2, 122, 5);

            reg1.putGroup(owSign, new PortalSign("DualSave"), World.Environment.NORMAL, Side.SOUTH,
                owRight, owLeft, 11111L);
            reg1.putGroup(neSign, new PortalSign("DualSave"), World.Environment.NETHER, Side.NORTH,
                neLeft, neRight, 22222L);
            reg1.saveIfDirty();

            // Verify portals.yml actually persisted exit-dir, lane, twin-rail, paired-rail
            YamlConfiguration saved = YamlConfiguration.loadConfiguration(new File(tmpDir, "portals.yml"));
            assertEquals("SOUTH", saved.getString("portals." + owLeft + ".exit-dir"), "exit-dir persisted");
            assertEquals("LEFT", saved.getString("portals." + owLeft + ".lane"), "lane persisted");
            assertEquals(owRight.toString(), saved.getString("portals." + owLeft + ".twin-rail"), "twin-rail persisted");
            assertEquals(neRight.toString(), saved.getString("portals." + owLeft + ".paired-rail"), "paired-rail persisted");

            // Reload into fresh registry
            PortalRegistry reg2 = new PortalRegistry(null, tmpDir);
            reg2.load();
            PortalRegistry.PortalPair restored = reg2.activePairById("dualsave");
            assertTrue(restored != null && restored.isDualTrack(), "dual pair restored from portals.yml");
            assertEquals(neRight, restored.partnerOf(owLeft).rail(), "OW LEFT -> NE RIGHT restored");
            assertEquals(owRight, restored.partnerOf(neLeft).rail(), "NE LEFT -> OW RIGHT restored");

            // Breaking one twin rail downgrades survivor cleanly to single-track (still paired mixed)
            reg2.remove(owLeft);
            assertEquals(null, reg2.at(owLeft), "broken twin removed");
            assertEquals(PortalRegistry.Lane.SINGLE, reg2.at(owRight).lane(), "survivor downgraded to SINGLE");
            assertEquals(null, reg2.at(owRight).twinRail(), "survivor twinRail cleared");
            PortalRegistry.PortalPair mixed = reg2.activePairById("dualsave");
            assertTrue(mixed != null, "mixed single/dual pair still active");
            assertEquals(neRight, mixed.partnerOf(owRight).rail(), "single OW maps to NE RIGHT landing rail");
            assertEquals(owRight, mixed.partnerOf(neLeft).rail(), "NE LEFT maps to single OW rail");
            assertEquals(owRight, mixed.partnerOf(neRight).rail(), "NE RIGHT maps to single OW rail");

            // Cross-chunk removeBySign removes both rails even when twin is in adjacent chunk
            reg1.removeBySign(owSign, null);
            assertEquals(null, reg1.at(owRight), "primary rail removed by sign");
            assertEquals(null, reg1.at(owLeft), "cross-chunk twin rail removed by sign");

            // Legacy portals.yml (1.3.0 format: no exit-dir, no lane, no twin-rail, no paired-rail)
            File legacyDir = Files.createTempDirectory("openrail-legacy-portal-test").toFile();
            legacyDir.deleteOnExit();
            BlockKey legOwRail = new BlockKey(OVERWORLD, 100, 64, 200);
            BlockKey legOwSign = new BlockKey(OVERWORLD, 100, 66, 200);
            BlockKey legNeRail = new BlockKey(NETHER, 12, 120, 25);
            BlockKey legNeSign = new BlockKey(NETHER, 12, 122, 25);

            YamlConfiguration legacyYaml = new YamlConfiguration();
            legacyYaml.set("portals." + legOwRail + ".sign", legOwSign.toString());
            legacyYaml.set("portals." + legOwRail + ".id", "OldLine");
            legacyYaml.set("portals." + legOwRail + ".env", "NORMAL");
            legacyYaml.set("portals." + legOwRail + ".registered-at", 5000L);
            legacyYaml.set("portals." + legNeRail + ".sign", legNeSign.toString());
            legacyYaml.set("portals." + legNeRail + ".id", "oldline");
            legacyYaml.set("portals." + legNeRail + ".env", "NETHER");
            legacyYaml.set("portals." + legNeRail + ".registered-at", 6000L);
            legacyYaml.save(new File(legacyDir, "portals.yml"));

            PortalRegistry legReg = new PortalRegistry(null, legacyDir);
            legReg.load();
            PortalRegistry.PortalPair legPair = legReg.activePairById("OLDLINE");
            assertTrue(legPair != null && !legPair.isDualTrack(), "legacy single-track pair loads cleanly");
            assertEquals(legNeRail, legPair.partnerOf(legOwRail).rail(), "legacy OW -> NE works");
            assertEquals(legOwRail, legPair.partnerOf(legNeRail).rail(), "legacy NE -> OW works");
            assertEquals(PortalRegistry.Lane.SINGLE, legReg.at(legOwRail).lane(), "legacy lane defaults to SINGLE");
            assertEquals(null, legReg.at(legOwRail).exitDir(), "legacy exitDir defaults to null");

            new File(tmpDir, "portals.yml").delete();
            new File(legacyDir, "portals.yml").delete();
        } catch (Exception e) {
            throw new AssertionError("Persistence/legacy test failed", e);
        }
    }

    // --- 3. Router forbids same-portal dual-lane bounce --------------------------------------

    private static void testRouterForbidsSamePortalLaneBounce() {
        PortalRegistry reg = new PortalRegistry(null, null);
        BlockKey owW = new BlockKey(OVERWORLD, 0, 64, 10);
        BlockKey owE = new BlockKey(OVERWORLD, 1, 64, 10);
        BlockKey neW = new BlockKey(NETHER, 0, 120, 1);
        BlockKey neE = new BlockKey(NETHER, 1, 120, 1);
        reg.putGroup(new BlockKey(OVERWORLD, 0, 66, 10), new PortalSign("Solo"),
            World.Environment.NORMAL, Side.SOUTH, owW, owE, 100L);
        reg.putGroup(new BlockKey(NETHER, 0, 122, 1), new PortalSign("Solo"),
            World.Environment.NETHER, Side.NORTH, neW, neE, 200L);

        List<TrackEdge> portalEdges = reg.buildPortalEdges(2.0);
        assertEquals(2, portalEdges.size(), "dual-track pair produces 2 lane portal edges");
        assertEquals(portalEdges.get(0).portalGroup, portalEdges.get(1).portalGroup,
            "both lanes share identical portalGroup");

        String sA = TrackNodes.station(new BlockKey(OVERWORLD, 1, 64, 0));
        String sB = TrackNodes.station(new BlockKey(OVERWORLD, 0, 64, 0));
        // Even if Nether has a crossover connecting neE <-> neW, NETHER mode must NOT bounce Solo(lane1) -> Solo(lane0)!
        List<TrackEdge> allEdges = new java.util.ArrayList<>();
        allEdges.add(railEdge("a_owE", OVERWORLD, sA, TrackNodes.portal(owE), 1, 64, 0, 1, 64, 10, 10));
        allEdges.add(railEdge("owW_b", OVERWORLD, TrackNodes.portal(owW), sB, 0, 64, 10, 0, 64, 0, 10));
        allEdges.add(railEdge("ne_cross", NETHER, TrackNodes.portal(neE), TrackNodes.portal(neW), 1, 120, 1, 0, 120, 1, 4));
        allEdges.addAll(portalEdges);

        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);
        Router router = new Router(() -> allEdges, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);
        router.setRoutingSettings(new RoutingSettings(
            RoutingSettings.PortalMode.FORCE, RoutingSettings.PortalFallback.FALLBACK, 0.5));
        assertEquals(null, router.find(sA, null, List.of(sB), RouteMode.P_NETHER),
            "NETHER mode forbids bouncing back via the other lane of the same portal pair");

        // Excluding portalGroup also blocks exiting via the twin lane
        assertEquals(null, router.find(TrackNodes.portal(neE), null, List.of(sB), RouteMode.AUTO, "portal:solo"),
            "excluding portalGroup blocks both lanes of that portal");
    }

    // --- 4. Post-portal exit direction selection ---------------------------------------------

    private static void testExitDirectionSelection() {
        PortalRegistry.PortalEndpoint owEast = new PortalRegistry.PortalEndpoint(
            new BlockKey(OVERWORLD, 1, 64, 10), new BlockKey(OVERWORLD, 1, 66, 10),
            "Hub", "hub", World.Environment.NORMAL, 100L, Side.SOUTH, PortalRegistry.Lane.LEFT,
            new BlockKey(OVERWORLD, 0, 64, 10), new BlockKey(NETHER, 10, 120, 21));
        PortalRegistry.PortalEndpoint neSouth = new PortalRegistry.PortalEndpoint(
            new BlockKey(NETHER, 10, 120, 21), new BlockKey(NETHER, 10, 122, 20),
            "Hub", "hub", World.Environment.NETHER, 200L, Side.EAST, PortalRegistry.Lane.RIGHT,
            new BlockKey(NETHER, 10, 120, 20), new BlockKey(OVERWORLD, 1, 64, 10));

        // 1. Planned route launch side takes priority
        assertEquals(Side.EAST,
            PortalTransferManager.resolvePortalExitSide(Side.EAST, owEast, neSouth, Side.NORTH,
                Rail.Shape.EAST_WEST, true, true),
            "planned launch side wins");

        // 2. Normal forward entry (heading NORTH = owEast.entryDir) with no planned route -> uses target.exitDir (EAST)
        assertEquals(Side.EAST,
            PortalTransferManager.resolvePortalExitSide(null, owEast, neSouth, Side.NORTH,
                Rail.Shape.EAST_WEST, true, true),
            "forward entry picks target.exitDir even across 90° turn");

        // 3. Reverse entry on a through-portal (heading SOUTH = owEast.exitDir) -> continues along target.entryDir (WEST)
        assertEquals(Side.WEST,
            PortalTransferManager.resolvePortalExitSide(null, owEast, neSouth, Side.SOUTH,
                Rail.Shape.EAST_WEST, true, true),
            "reverse through-portal entry continues in target.entryDir when track exists");

        // 4. Reverse entry on a one-sided destination (only EAST has rail) -> still exits EAST
        assertEquals(Side.EAST,
            PortalTransferManager.resolvePortalExitSide(null, owEast, neSouth, Side.SOUTH,
                Rail.Shape.EAST_WEST, true, false),
            "one-sided target still exits along only continuing side EAST");
    }

    // --- 5. Straight track & parallel twin validation ----------------------------------------

    private static void testStraightTrackAndParallelTwinValidation() {
        // Trigger rail shape check
        assertTrue(PortalValidation.isFlatStraight(Rail.Shape.NORTH_SOUTH), "NORTH_SOUTH is flat straight");
        assertTrue(PortalValidation.isFlatStraight(Rail.Shape.EAST_WEST), "EAST_WEST is flat straight");
        assertTrue(!PortalValidation.isFlatStraight(Rail.Shape.NORTH_EAST), "curve rejected");
        assertTrue(!PortalValidation.isFlatStraight(Rail.Shape.ASCENDING_NORTH), "slope rejected");

        // Consecutive straight rail counting
        assertEquals(0, PortalValidation.countConsecutiveStraight(Rail.Shape.NORTH_SOUTH, List.of()), "0 rails -> 0");
        assertEquals(2, PortalValidation.countConsecutiveStraight(Rail.Shape.NORTH_SOUTH,
            List.of(Rail.Shape.NORTH_SOUTH, Rail.Shape.NORTH_SOUTH, Rail.Shape.NORTH_EAST)),
            "curve at step 3 -> only 2 straight");
        assertEquals(1, PortalValidation.countConsecutiveStraight(Rail.Shape.EAST_WEST,
            List.of(Rail.Shape.EAST_WEST, Rail.Shape.ASCENDING_EAST, Rail.Shape.EAST_WEST)),
            "slope at step 2 -> only 1 straight");
        assertEquals(2, PortalValidation.countConsecutiveStraight(Rail.Shape.EAST_WEST,
            List.of(Rail.Shape.EAST_WEST, Rail.Shape.EAST_WEST, Rail.Shape.NORTH_SOUTH)),
            "perpendicular rail at step 3 -> only 2 straight");
        assertEquals(3, PortalValidation.countConsecutiveStraight(Rail.Shape.NORTH_SOUTH,
            List.of(Rail.Shape.NORTH_SOUTH, Rail.Shape.NORTH_SOUTH, Rail.Shape.NORTH_SOUTH)),
            "3 straight rails -> 3");

        // Straight runout validation messages
        assertTrue(PortalValidation.validateStraightRunout(Side.NORTH, 0, false) != null, "0 blocks rejected");
        assertTrue(PortalValidation.validateStraightRunout(Side.NORTH, 2, false).contains("不足 3 格"),
            "2 blocks rejected with Chinese hint");
        assertTrue(PortalValidation.validateStraightRunout(Side.EAST, 2, true).contains("相邻平行轨道"),
            "twin rail <3 blocks rejected with twin-specific Chinese hint");
        assertEquals(null, PortalValidation.validateStraightRunout(Side.SOUTH, 3, false), "3 blocks passes");
        assertEquals(null, PortalValidation.validateStraightRunout(Side.WEST, 4, true), "4 blocks passes");

        // Exit direction resolution: one-sided vs through-portal vs sideways sign
        PortalValidation.DirectionResult oneSided = PortalValidation.resolveExitDirection(
            Rail.Shape.NORTH_SOUTH, null, false, 0, true, 3);
        assertTrue(oneSided.valid() && oneSided.exitDir() == Side.SOUTH,
            "one-sided track resolves exitDir even with sideways sign");

        PortalValidation.DirectionResult throughFacingNorth = PortalValidation.resolveExitDirection(
            Rail.Shape.NORTH_SOUTH, Side.NORTH, true, 3, true, 3);
        assertTrue(throughFacingNorth.valid() && throughFacingNorth.exitDir() == Side.NORTH,
            "through-portal resolves exitDir from sign facing");

        PortalValidation.DirectionResult throughAmbiguous = PortalValidation.resolveExitDirection(
            Rail.Shape.NORTH_SOUTH, null, true, 3, true, 3);
        assertTrue(!throughAmbiguous.valid() && throughAmbiguous.errorMessage().contains("无法判断出门方向"),
            "through-portal with sideways sign rejected with clear fix");

        // Sign facing projection onto axis
        assertEquals(Side.SOUTH, PortalValidation.projectFacingToAxis(BlockFace.SOUTH, Rail.Shape.NORTH_SOUTH),
            "SOUTH projects onto NS");
        assertEquals(null, PortalValidation.projectFacingToAxis(BlockFace.EAST, Rail.Shape.NORTH_SOUTH),
            "EAST perpendicular to NS -> null");
        assertEquals(null, PortalValidation.projectFacingToAxis(BlockFace.NORTH_EAST, Rail.Shape.NORTH_SOUTH),
            "45° diagonal -> null");
        assertEquals(Side.NORTH, PortalValidation.projectFacingToAxis(BlockFace.NORTH_NORTH_EAST, Rail.Shape.NORTH_SOUTH),
            "NNE projects onto NORTH along NS");

        // Parallel twin detection
        PortalValidation.TwinCheck single = PortalValidation.evaluateParallelTwin(
            Rail.Shape.NORTH_SOUTH, Side.SOUTH, null, false, 0, null, false, 0);
        assertEquals(PortalValidation.TwinStatus.SINGLE, single.status(), "no adjacent rail -> SINGLE");
        assertEquals(null, single.twinSide(), "SINGLE has null twinSide");

        PortalValidation.TwinCheck dual = PortalValidation.evaluateParallelTwin(
            Rail.Shape.NORTH_SOUTH, Side.SOUTH, Rail.Shape.NORTH_SOUTH, false, 3, null, false, 0);
        assertEquals(PortalValidation.TwinStatus.DUAL, dual.status(), "parallel left rail -> DUAL");
        assertEquals(Side.EAST, dual.twinSide(), "SOUTH.left() == EAST");

        PortalValidation.TwinCheck nonParallelCurve = PortalValidation.evaluateParallelTwin(
            Rail.Shape.NORTH_SOUTH, Side.SOUTH, Rail.Shape.NORTH_EAST, false, 0, null, false, 0);
        assertEquals(PortalValidation.TwinStatus.NON_PARALLEL_FALLBACK_SINGLE, nonParallelCurve.status(),
            "curved adjacent rail -> NON_PARALLEL_FALLBACK_SINGLE");
        assertEquals(null, nonParallelCurve.twinSide(), "non-parallel does not bind twin");

        PortalValidation.TwinCheck nonParallelPerp = PortalValidation.evaluateParallelTwin(
            Rail.Shape.NORTH_SOUTH, Side.SOUTH, null, false, 0, Rail.Shape.EAST_WEST, false, 0);
        assertEquals(PortalValidation.TwinStatus.NON_PARALLEL_FALLBACK_SINGLE, nonParallelPerp.status(),
            "perpendicular adjacent rail -> NON_PARALLEL_FALLBACK_SINGLE");

        PortalValidation.TwinCheck triple = PortalValidation.evaluateParallelTwin(
            Rail.Shape.NORTH_SOUTH, Side.SOUTH, Rail.Shape.NORTH_SOUTH, false, 3,
            Rail.Shape.NORTH_SOUTH, false, 1);
        assertEquals(PortalValidation.TwinStatus.AMBIGUOUS_TRIPLE_PICKED_DUAL, triple.status(),
            "triple parallel rails picks valid twin with warning");
        assertEquals(Side.EAST, triple.twinSide(), "prefers side with >= 3 straight rails");
    }

    // --- 6. Turn angle validation (<= 90° allowed, > 90° rejected) ---------------------------

    private static void testPairAngleValidationAndRegistryReject() {
        assertEquals(0, PortalValidation.angleDegrees(Side.NORTH, Side.NORTH), "0° same dir");
        assertEquals(90, PortalValidation.angleDegrees(Side.NORTH, Side.EAST), "90° clockwise");
        assertEquals(90, PortalValidation.angleDegrees(Side.NORTH, Side.WEST), "90° counter-clockwise");
        assertEquals(180, PortalValidation.angleDegrees(Side.NORTH, Side.SOUTH), "180° opposite");

        // 0°: OW entry=NORTH / exit=SOUTH, NE entry=SOUTH / exit=NORTH
        assertTrue(PortalValidation.isValidPairAngles(Side.NORTH, Side.SOUTH, Side.SOUTH, Side.NORTH), "0° valid");
        assertEquals(null, PortalValidation.validatePairAnglesMessage("p", Side.NORTH, Side.SOUTH, Side.SOUTH, Side.NORTH),
            "0° no error");

        // 90°: OW entry=NORTH / exit=SOUTH, NE entry=WEST / exit=EAST
        assertTrue(PortalValidation.isValidPairAngles(Side.NORTH, Side.SOUTH, Side.WEST, Side.EAST), "+90° valid");
        assertTrue(PortalValidation.isValidPairAngles(Side.NORTH, Side.SOUTH, Side.EAST, Side.WEST), "-90° valid");

        // 180°: OW entry=NORTH / exit=SOUTH, NE entry=NORTH / exit=SOUTH -> REJECTED!
        assertTrue(!PortalValidation.isValidPairAngles(Side.NORTH, Side.SOUTH, Side.NORTH, Side.SOUTH),
            "180° rejected");
        String err180 = PortalValidation.validatePairAnglesMessage("bad", Side.NORTH, Side.SOUTH, Side.NORTH, Side.SOUTH);
        assertTrue(err180 != null && err180.contains("180°") && err180.contains("未登记/未配对"),
            "180° error explains conflict and fix in Chinese");

        // Registry also refuses to pair two sides with 180° conflict
        PortalRegistry reg = new PortalRegistry(null, null);
        BlockKey owR = new BlockKey(OVERWORLD, 0, 64, 0);
        BlockKey owS = new BlockKey(OVERWORLD, 0, 66, 0);
        BlockKey neR = new BlockKey(NETHER, 0, 120, 0);
        BlockKey neS = new BlockKey(NETHER, 0, 122, 0);
        reg.putGroup(owS, new PortalSign("Flip"), World.Environment.NORMAL, Side.SOUTH, owR, null, 100L);
        reg.putGroup(neS, new PortalSign("Flip"), World.Environment.NETHER, Side.SOUTH, neR, null, 200L);
        assertEquals(0, reg.activePairs().size(), "180° conflict sides must NOT pair in registry");
        assertEquals(null, reg.activePairById("flip"), "no active pair on 180° conflict");

        // Fixing NE exitDir from SOUTH to NORTH immediately allows pairing
        reg.putGroup(neS, new PortalSign("Flip"), World.Environment.NETHER, Side.NORTH, neR, null, 300L);
        assertEquals(1, reg.activePairs().size(), "0° fixed sides pair cleanly");
    }

    // --- 7. Auto mode portal gating ----------------------------------------------------------

    private static void testAutoModePortalGating() {
        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);

        String sA = TrackNodes.station(new BlockKey(OVERWORLD, 0, 64, 0));
        String sB = TrackNodes.station(new BlockKey(OVERWORLD, 800, 64, 0));
        String p1Ow = TrackNodes.portal(new BlockKey(OVERWORLD, 10, 64, 0));
        String p2Ow = TrackNodes.portal(new BlockKey(OVERWORLD, 790, 64, 0));
        String p1Ne = TrackNodes.portal(new BlockKey(NETHER, 1, 120, 0));
        String p2Ne = TrackNodes.portal(new BlockKey(NETHER, 100, 120, 0));

        // Scenario 1: Short Overworld (A --10--> P1_OW --30--> B = 40 blocks = 5s) vs Nether via P1 (18.5s)
        // AUTO chooses Overworld straight THROUGH P1_OW! Stepping onto P1_OW must return FALSE (pass through).
        List<TrackEdge> shortOwGraph = List.of(
            railEdge("a_p1", OVERWORLD, sA, p1Ow, 0, 64, 0, 10, 64, 0, 10),
            railEdge("p1_b", OVERWORLD, p1Ow, sB, 10, 64, 0, 40, 64, 0, 30),
            railEdge("p2_b", OVERWORLD, p2Ow, sB, 790, 64, 0, 800, 64, 0, 10),
            railEdge("ne_main", NETHER, p1Ne, p2Ne, 1, 120, 0, 100, 120, 0, 100),
            TrackEdge.portal("portal:p1:lane0", "portal:p1", p1Ow, p1Ne, 2.0),
            TrackEdge.portal("portal:p2:lane0", "portal:p2", p2Ow, p2Ne, 2.0)
        );
        Router shortRouter = new Router(() -> shortOwGraph, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);
        Router.Route shortPlan = shortRouter.find(sA, null, List.of(sB), RouteMode.AUTO);
        assertTrue(shortPlan != null && !shortPlan.usesPortal(), "short AUTO stays in Overworld");
        assertTrue(!TripPlanner.shouldTriggerAutoPortal(p1Ow, "portal:p1", OVERWORLD, shortPlan, null, false),
            "AUTO staying in Overworld MUST pass through P1 without teleporting (via planned route)");

        // Even with NO planned route (empty cart), next-hop query from P1_OW picks rail p1_b -> FALSE!
        Router.Route shortFromP1 = shortRouter.find(p1Ow, null, List.of(sB), RouteMode.AUTO);
        assertTrue(!TripPlanner.shouldTriggerAutoPortal(p1Ow, "portal:p1", OVERWORLD, null, shortFromP1, false),
            "AUTO empty cart at P1 sees rail next-hop -> passes through");

        // Scenario 2: Long Overworld (A --10--> P1_OW --780--> P2_OW --10--> B = 100s) vs Nether (18.5s)
        // AUTO chooses Nether via P1_OW -> P1_NE -> P2_NE -> P2_OW -> B!
        List<TrackEdge> longOwGraph = List.of(
            railEdge("a_p1", OVERWORLD, sA, p1Ow, 0, 64, 0, 10, 64, 0, 10),
            railEdge("p1_p2_ow", OVERWORLD, p1Ow, p2Ow, 10, 64, 0, 790, 64, 0, 780),
            railEdge("p2_b", OVERWORLD, p2Ow, sB, 790, 64, 0, 800, 64, 0, 10),
            railEdge("ne_main", NETHER, p1Ne, p2Ne, 1, 120, 0, 100, 120, 0, 100),
            TrackEdge.portal("portal:p1:lane0", "portal:p1", p1Ow, p1Ne, 2.0),
            TrackEdge.portal("portal:p2:lane0", "portal:p2", p2Ow, p2Ne, 2.0)
        );
        Router longRouter = new Router(() -> longOwGraph, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);
        Router.Route longPlan = longRouter.find(sA, null, List.of(sB), RouteMode.AUTO);
        assertTrue(longPlan != null && longPlan.usesPortal(), "long AUTO chooses Nether");
        assertTrue(TripPlanner.shouldTriggerAutoPortal(p1Ow, "portal:p1", OVERWORLD, longPlan, null, false),
            "AUTO choosing P1 triggers at P1_OW");
        assertTrue(!TripPlanner.shouldTriggerAutoPortal(p2Ow, "portal:p2", OVERWORLD, longPlan, null, false),
            "AUTO plan departs P2 from NETHER, NOT OVERWORLD -> does NOT falsely trigger at P2_OW");
        assertTrue(TripPlanner.shouldTriggerAutoPortal(p2Ne, "portal:p2", NETHER, longPlan, null, false),
            "AUTO triggers at P2_NE to exit back to Overworld");
        assertTrue(!TripPlanner.shouldTriggerAutoPortal(p1Ne, "portal:p1", NETHER, longPlan, null, false),
            "AUTO plan departs P1 from OVERWORLD, NOT NETHER -> does NOT falsely trigger at P1_NE");

        // Empty cart next-hop from P1_OW -> first arc is portal:p1 -> TRUE!
        Router.Route longFromP1 = longRouter.find(p1Ow, null, List.of(sB), RouteMode.AUTO);
        assertTrue(TripPlanner.shouldTriggerAutoPortal(p1Ow, "portal:p1", OVERWORLD, null, longFromP1, false),
            "AUTO empty cart at P1 sees portal next-hop -> triggers");

        // Scenario 3: Unselected portal P_mid on the way to selected portal P3
        String pMidOw = TrackNodes.portal(new BlockKey(OVERWORLD, 5, 64, 0));
        String pMidNe = TrackNodes.portal(new BlockKey(NETHER, 500, 120, 0)); // far detour in Nether!
        List<TrackEdge> detourPortalGraph = List.of(
            railEdge("a_pmid", OVERWORLD, sA, pMidOw, 0, 64, 0, 5, 64, 0, 5),
            railEdge("pmid_p1", OVERWORLD, pMidOw, p1Ow, 5, 64, 0, 10, 64, 0, 5),
            railEdge("p1_p2_ow", OVERWORLD, p1Ow, p2Ow, 10, 64, 0, 790, 64, 0, 780),
            railEdge("p2_b", OVERWORLD, p2Ow, sB, 790, 64, 0, 800, 64, 0, 10),
            railEdge("ne_pmid_p2", NETHER, pMidNe, p2Ne, 500, 120, 0, 100, 120, 0, 400),
            railEdge("ne_p1_p2", NETHER, p1Ne, p2Ne, 1, 120, 0, 100, 120, 0, 100),
            TrackEdge.portal("portal:pmid:lane0", "portal:pmid", pMidOw, pMidNe, 2.0),
            TrackEdge.portal("portal:p1:lane0", "portal:p1", p1Ow, p1Ne, 2.0),
            TrackEdge.portal("portal:p2:lane0", "portal:p2", p2Ow, p2Ne, 2.0)
        );
        Router detourRouter = new Router(() -> detourPortalGraph, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);
        Router.Route detourPlan = detourRouter.find(sA, null, List.of(sB), RouteMode.AUTO);
        assertTrue(detourPlan != null && detourPlan.usesPortal(), "AUTO uses faster P1 portal");
        assertTrue(!TripPlanner.shouldTriggerAutoPortal(pMidOw, "portal:pmid", OVERWORLD, detourPlan, null, false),
            "AUTO skips slower unselected portal pMidOw along the way");
        assertTrue(TripPlanner.shouldTriggerAutoPortal(p1Ow, "portal:p1", OVERWORLD, detourPlan, null, false),
            "AUTO triggers at chosen portal p1Ow");

        // Scenario 4: No route (unloaded chunks): only trigger if destination exists exclusively in other world
        assertTrue(!TripPlanner.shouldTriggerAutoPortal(p1Ow, "portal:p1", OVERWORLD, null, null, false),
            "unloaded fallback stays in current world when destination exists here");
        assertTrue(TripPlanner.shouldTriggerAutoPortal(p1Ow, "portal:p1", OVERWORLD, null, null, true),
            "unloaded fallback crosses portal when destination only exists in opposite world");
    }

    // --- Helpers -----------------------------------------------------------------------------

    private static TrackEdge railEdge(String id, UUID world, String a, String b,
                                      int x0, int y0, int z0, int x1, int y1, int z1, double travelBlocks) {
        TrackEdge e = new TrackEdge(id, a, b, world);
        double[] byCopper = new double[TrackEdge.TIERS];
        byCopper[0] = travelBlocks;
        e.setGeometry(List.of(new PathMath.P(x0, y0, z0), new PathMath.P(x1, y1, z1)),
            (int) Math.round(travelBlocks) + 1, byCopper);
        e.aToB = true;
        e.bToA = true;
        return e;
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
