package dev.openrail;

import java.io.File;
import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.bukkit.Material;
import org.bukkit.World;

/**
 * Pure unit tests for OpenRail paired portals (1.4.1-neol):
 * <ul>
 *   <li>Automatic portal type detection ({@link PortalRegistry.PortalType#RAIL} vs {@link PortalRegistry.PortalType#WALK})</li>
 *   <li>Same-ID portal type conflict validation and registry enforcement</li>
 *   <li>Walk portal line-3 fill material parsing (English keywords + Chinese aliases + default/invalid)</li>
 *   <li>Walk frame scanning, interior fill block computation (sign exclusion), and player AABB overlap</li>
 *   <li>Dimension-agnostic pairing (same-world, cross-dimension Overworld/Nether/The End/Custom),
 *       same-world direct portal routing ({@code overworld}/{@code nether}/{@code auto}),
 *       same-world {@code auto} portal gating, persistence, and {@code /portal tp} coordinate conversion</li>
 * </ul>
 */
public final class PairedPortalTest {

    private static final UUID OVERWORLD = UUID.fromString("50000000-0000-0000-0000-000000000001");
    private static final UUID OVERWORLD_2 = UUID.fromString("50000000-0000-0000-0000-000000000002");
    private static final UUID NETHER = UUID.fromString("50000000-0000-0000-0000-000000000003");
    private static final UUID THE_END = UUID.fromString("50000000-0000-0000-0000-000000000004");
    private static final double EPS = 1e-6;

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("portalTypeAutoDetection", PairedPortalTest::testPortalTypeDetection);
        run("sameIdTypeConflictRejectionAndRegistryGuard", PairedPortalTest::testSameIdTypeConflict);
        run("fillMaterialParsingEnglishAndChineseAliases", PairedPortalTest::testFillMaterialParsing);
        run("walkFrameScanFillRegionAndPlayerIntersection", PairedPortalTest::testWalkFrameAndFillRegion);
        run("dimensionAgnosticPairingSameWorldAndCrossDimension", PairedPortalTest::testDimensionAgnosticPairing);
        run("sameWorldPortalRoutingAndAutoGating", PairedPortalTest::testSameWorldPortalRoutingAndAutoGating);
        run("walkPortalPersistenceAndEndDimensionSupport", PairedPortalTest::testWalkPortalPersistence);
        run("portalTpCoordinateConversionAcrossDimensions", PairedPortalTest::testPortalTpCrossDimensionConversion);

        System.out.println("PairedPortalTest summary: " + passed + " passed, " + failed + " failed");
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

    // --- 1. Automatic type detection ---------------------------------------------------------

    private static void testPortalTypeDetection() {
        assertEquals(PortalRegistry.PortalType.RAIL, PortalValidation.detectPortalType(true),
            "rail nearby -> RAIL (车用门)");
        assertEquals(PortalRegistry.PortalType.WALK, PortalValidation.detectPortalType(false),
            "no rail nearby -> WALK (人用门)");
        assertEquals("车用门", PortalRegistry.PortalType.RAIL.displayName(), "RAIL displayName");
        assertEquals("人用门", PortalRegistry.PortalType.WALK.displayName(), "WALK displayName");

        assertEquals(PortalRegistry.PortalType.RAIL, PortalRegistry.PortalType.parse("rail"), "parse rail");
        assertEquals(PortalRegistry.PortalType.WALK, PortalRegistry.PortalType.parse("WALK"), "parse WALK");
        assertEquals(PortalRegistry.PortalType.RAIL, PortalRegistry.PortalType.parse(""), "blank defaults to RAIL");
        assertEquals(PortalRegistry.PortalType.RAIL, PortalRegistry.PortalType.parse(null), "null defaults to RAIL");
        assertEquals(PortalRegistry.PortalType.RAIL, PortalRegistry.PortalType.parse("unknown"), "unknown defaults to RAIL");
    }

    // --- 2. Same-ID type conflict ------------------------------------------------------------

    private static void testSameIdTypeConflict() {
        // Pure consistency check
        assertEquals(null, PortalValidation.validateTypeConsistency("g1",
            PortalRegistry.PortalType.RAIL, PortalRegistry.PortalType.RAIL), "RAIL + RAIL allowed");
        assertEquals(null, PortalValidation.validateTypeConsistency("g1",
            PortalRegistry.PortalType.WALK, PortalRegistry.PortalType.WALK), "WALK + WALK allowed");
        assertEquals(null, PortalValidation.validateTypeConsistency("g1",
            PortalRegistry.PortalType.WALK, null), "no existing side allowed");

        String railVsWalk = PortalValidation.validateTypeConsistency("g1",
            PortalRegistry.PortalType.RAIL, PortalRegistry.PortalType.WALK);
        assertTrue(railVsWalk != null && railVsWalk.contains("类型冲突") && railVsWalk.contains("车用门")
            && railVsWalk.contains("人用门"), "RAIL vs WALK returns Chinese conflict error: " + railVsWalk);

        String walkVsRail = PortalValidation.validateTypeConsistency("g1",
            PortalRegistry.PortalType.WALK, PortalRegistry.PortalType.RAIL);
        assertTrue(walkVsRail != null && walkVsRail.contains("类型冲突") && walkVsRail.contains("人用门")
            && walkVsRail.contains("车用门"), "WALK vs RAIL returns Chinese conflict error: " + walkVsRail);

        // Registry conflict lookup + pairing guard
        PortalRegistry reg = new PortalRegistry(null, null);
        BlockKey railKey = new BlockKey(OVERWORLD, 10, 64, 10);
        BlockKey railSign = new BlockKey(OVERWORLD, 10, 66, 10);
        BlockKey walkSign = new BlockKey(OVERWORLD, 200, 66, 200);
        reg.putGroup(railSign, new PortalSign("MixId"), World.Environment.NORMAL, Side.NORTH, railKey, null, 1000L);

        PortalRegistry.PortalSide conflict = reg.findTypeConflict("mixid", PortalRegistry.PortalType.WALK, walkSign);
        assertTrue(conflict != null && conflict.isRailPortal(), "findTypeConflict flags existing RAIL side");
        assertEquals(null, reg.findTypeConflict("mixid", PortalRegistry.PortalType.RAIL, walkSign),
            "same type RAIL has no conflict");
        assertEquals(null, reg.findTypeConflict("mixid", PortalRegistry.PortalType.WALK, railSign),
            "excluding self sign reports no conflict");

        // Even if a mixed RAIL + WALK pair were loaded directly, recomputePairs must NOT pair them!
        reg.putWalk(walkSign, new PortalSign("MIXID", "water"), World.Environment.NORMAL, Side.SOUTH,
            PortalCurtain.defaultWalkCurtain(walkSign, Side.SOUTH), PortalFill.WATER, List.of(), 2000L);
        assertEquals(0, reg.activePairs().size(), "RAIL and WALK sides with same ID must NEVER pair");
        assertEquals(null, reg.activePairById("mixid"), "no active pair on mismatched types");
    }

    // --- 3. Fill material parsing ------------------------------------------------------------

    private static void testFillMaterialParsing() {
        // English keywords
        assertEquals(PortalFill.WATER, PortalFill.parse("water"), "water");
        assertEquals(PortalFill.WATER, PortalFill.parse("  WATER  "), "WATER trimmed");
        assertEquals(PortalFill.LAVA, PortalFill.parse("lava"), "lava");
        assertEquals(PortalFill.COBWEB, PortalFill.parse("cobweb"), "cobweb");
        assertEquals(PortalFill.COBWEB, PortalFill.parse("WEB"), "web alias");
        assertEquals(PortalFill.END, PortalFill.parse("end"), "end");
        assertEquals(PortalFill.END, PortalFill.parse("end_gateway"), "end_gateway");
        assertEquals(PortalFill.END, PortalFill.parse("end_portal"), "end_portal");
        assertEquals(PortalFill.PARTICLE, PortalFill.parse("particle"), "particle");
        assertEquals(PortalFill.PARTICLE, PortalFill.parse("particles"), "particles");

        // Chinese aliases
        assertEquals(PortalFill.WATER, PortalFill.parse("水"), "水");
        assertEquals(PortalFill.LAVA, PortalFill.parse("岩浆"), "岩浆");
        assertEquals(PortalFill.LAVA, PortalFill.parse("熔岩"), "熔岩");
        assertEquals(PortalFill.COBWEB, PortalFill.parse("蛛网"), "蛛网");
        assertEquals(PortalFill.COBWEB, PortalFill.parse("蜘蛛网"), "蜘蛛网");
        assertEquals(PortalFill.END, PortalFill.parse("末地"), "末地");
        assertEquals(PortalFill.END, PortalFill.parse("末地星空"), "末地星空");
        assertEquals(PortalFill.END, PortalFill.parse("星空"), "星空");
        assertEquals(PortalFill.PARTICLE, PortalFill.parse("粒子"), "粒子");
        assertEquals(PortalFill.PARTICLE, PortalFill.parse("光幕"), "光幕");

        // Invalid / blank
        assertEquals(null, PortalFill.parse(""), "empty -> null");
        assertEquals(null, PortalFill.parse("   "), "blank -> null");
        assertEquals(null, PortalFill.parse(null), "null -> null");
        assertEquals(null, PortalFill.parse("diamond"), "unknown -> null");
        assertEquals(PortalFill.PARTICLE, PortalFill.parseOrDefault("diamond", PortalFill.PARTICLE),
            "unknown falls back to PARTICLE");
        assertEquals(PortalFill.PARTICLE, PortalFill.parseOrDefault("", PortalFill.PARTICLE),
            "blank falls back to PARTICLE");

        // Underlying Bukkit materials
        assertEquals(Material.WATER, PortalFill.WATER.blockMaterial(), "WATER -> Material.WATER");
        assertEquals(Material.LAVA, PortalFill.LAVA.blockMaterial(), "LAVA -> Material.LAVA");
        assertEquals(Material.COBWEB, PortalFill.COBWEB.blockMaterial(), "COBWEB -> Material.COBWEB");
        assertEquals(Material.END_GATEWAY, PortalFill.END.blockMaterial(), "END -> Material.END_GATEWAY");
        assertEquals(null, PortalFill.PARTICLE.blockMaterial(), "PARTICLE -> null");
        assertTrue(PortalFill.WATER.fillsBlocks() && PortalFill.LAVA.fillsBlocks()
            && PortalFill.COBWEB.fillsBlocks() && PortalFill.END.fillsBlocks(), "block fills return fillsBlocks=true");
        assertTrue(!PortalFill.PARTICLE.fillsBlocks(), "PARTICLE returns fillsBlocks=false");

        // PortalSign line 3 parsing
        PortalSign sDefault = PortalSign.parse(List.of("[portal]", "Walk-1")).orElseThrow();
        assertTrue(!sDefault.hasFillLine(), "2-line sign has no fill line");
        assertEquals(null, sDefault.parsedFill(), "2-line parsedFill is null");
        assertEquals(PortalFill.PARTICLE, sDefault.effectiveWalkFill(), "2-line defaults to PARTICLE");

        PortalSign sLava = PortalSign.parse(List.of("[portal]", "Walk-2", "岩浆")).orElseThrow();
        assertTrue(sLava.hasFillLine(), "3-line sign has fill line");
        assertEquals(PortalFill.LAVA, sLava.parsedFill(), "3-line parses 岩浆 -> LAVA");
        assertEquals(PortalFill.LAVA, sLava.effectiveWalkFill(), "effectiveWalkFill is LAVA");

        PortalSign sBad = PortalSign.parse(List.of("[portal]", "Walk-3", "备注文字")).orElseThrow();
        assertTrue(sBad.hasFillLine(), "note text sets hasFillLine");
        assertEquals(null, sBad.parsedFill(), "note text does not parse as fill");
        assertEquals(PortalFill.PARTICLE, sBad.effectiveWalkFill(), "note text falls back to PARTICLE");
    }

    // --- 4. Walk frame scanning, fill region & player AABB -----------------------------------

    private static void testWalkFrameAndFillRegion() {
        // Case A: Classic 4×5 frame (pillars at u=0,3; sill at v=0; lintel at v=4) -> interior [1..2]×[1..3] (2×3)
        Set<Long> full4x5 = new HashSet<>();
        for (int u = 0; u <= 3; u++) {
            full4x5.add(pack(u, 0));
            full4x5.add(pack(u, 4));
        }
        for (int v = 1; v <= 3; v++) {
            full4x5.add(pack(0, v));
            full4x5.add(pack(3, v));
        }
        PortalCurtain.ScanResult r4x5 = PortalCurtain.scanWalkFrameBoundingBox2D(
            1, 4, 8, (u, v) -> full4x5.contains(pack(u, v)));
        assertTrue(r4x5 != null && r4x5.completeFrame(), "classic 4x5 walk frame recognized");
        assertEquals(1, r4x5.minU(), "4x5 minU=1");
        assertEquals(2, r4x5.maxU(), "4x5 maxU=2");
        assertEquals(1, r4x5.minV(), "4x5 minV=1");
        assertEquals(3, r4x5.maxV(), "4x5 maxV=3");
        assertEquals(2, r4x5.width(), "4x5 interior width=2");
        assertEquals(3, r4x5.height(), "4x5 interior height=3");

        // Case B: Cornerless 3×4 frame with bottom sill (u=0..2, v=0..3, no corners) -> interior [1..1]×[1..2] (1×2)
        List<PortalCurtain.Point2D> cornerless3x4 = List.of(
            new PortalCurtain.Point2D(1, 0),
            new PortalCurtain.Point2D(0, 1), new PortalCurtain.Point2D(0, 2),
            new PortalCurtain.Point2D(2, 1), new PortalCurtain.Point2D(2, 2),
            new PortalCurtain.Point2D(1, 3));
        PortalCurtain.ScanResult r3x4 = PortalCurtain.inferWalkFrameBoundingBox2D(cornerless3x4);
        assertTrue(r3x4 != null && r3x4.completeFrame(), "cornerless 3x4 walk frame recognized");
        assertEquals(1, r3x4.width(), "3x4 interior width=1");
        assertEquals(2, r3x4.height(), "3x4 interior height=2");

        // Case C: Floorless arch resting on ground (pillars at u=0,3 for v=1..3; lintel at v=4 for u=1..2)
        List<PortalCurtain.Point2D> arch = List.of(
            new PortalCurtain.Point2D(0, 1), new PortalCurtain.Point2D(0, 3),
            new PortalCurtain.Point2D(3, 1), new PortalCurtain.Point2D(3, 3),
            new PortalCurtain.Point2D(1, 4), new PortalCurtain.Point2D(2, 4));
        PortalCurtain.ScanResult rArch = PortalCurtain.inferWalkFrameBoundingBox2D(arch);
        assertTrue(rArch != null && rArch.completeFrame(), "floorless arch recognized");
        assertEquals(1, rArch.minU(), "arch minU=1");
        assertEquals(2, rArch.maxU(), "arch maxU=2");
        assertEquals(1, rArch.minV(), "arch starts at v=1 (no bottom sill)");
        assertEquals(3, rArch.maxV(), "arch ends below lintel v=3");

        // Case D: Invalid frames (too narrow / too short / single block) -> null
        assertEquals(null, PortalCurtain.inferWalkFrameBoundingBox2D(List.of(
            new PortalCurtain.Point2D(0, 0), new PortalCurtain.Point2D(1, 0), new PortalCurtain.Point2D(0, 3))),
            "adjacent pillars with 0 interior width -> null");
        assertEquals(null, PortalCurtain.inferWalkFrameBoundingBox2D(List.of(
            new PortalCurtain.Point2D(0, 0), new PortalCurtain.Point2D(1, 0), new PortalCurtain.Point2D(2, 0),
            new PortalCurtain.Point2D(0, 1), new PortalCurtain.Point2D(2, 1),
            new PortalCurtain.Point2D(0, 2), new PortalCurtain.Point2D(1, 2), new PortalCurtain.Point2D(2, 2))),
            "height 1 (<2) -> null");

        // Case E: computeFillBlocks excludes sign inside curtain and keeps all blocks when sign is outside
        PortalCurtain curtainX = new PortalCurtain(PortalCurtain.PlaneAxis.X, 10, 11, 64, 66, 20, 20, true);
        BlockKey signOutside = new BlockKey(OVERWORLD, 10, 67, 21);
        List<BlockKey> all6 = PortalCurtain.computeFillBlocks(OVERWORLD, curtainX, signOutside);
        assertEquals(6, all6.size(), "2×3 curtain with outside sign produces 6 fill blocks");
        assertTrue(all6.contains(new BlockKey(OVERWORLD, 10, 64, 20)), "contains (10,64,20)");
        assertTrue(all6.contains(new BlockKey(OVERWORLD, 11, 66, 20)), "contains (11,66,20)");

        BlockKey signInside = new BlockKey(OVERWORLD, 10, 66, 20);
        List<BlockKey> fiveWithoutSign = PortalCurtain.computeFillBlocks(OVERWORLD, curtainX, signInside);
        assertEquals(5, fiveWithoutSign.size(), "sign inside curtain is excluded from fill blocks");
        assertTrue(!fiveWithoutSign.contains(signInside), "sign block itself is never overwritten");

        // Case F: Player AABB intersection
        assertTrue(curtainX.intersectsPlayerBox(10.5, 64.0, 20.5), "player standing inside curtain intersects");
        assertTrue(curtainX.intersectsPlayerBox(10.5, 63.0, 20.5), "player head entering bottom of curtain intersects");
        assertTrue(curtainX.intersectsPlayerBox(10.5, 64.0, 19.8), "player body touching z=20 face intersects");
        assertTrue(!curtainX.intersectsPlayerBox(10.5, 64.0, 19.5), "player 0.5 blocks in front does not intersect");
        assertTrue(!curtainX.intersectsPlayerBox(10.5, 64.0, 21.5), "player 0.5 blocks behind does not intersect");
        assertTrue(!curtainX.intersectsPlayerBox(10.5, 67.1, 20.5), "player standing on top lintel does not intersect");
    }

    // --- 5. Dimension-agnostic pairing -------------------------------------------------------

    private static void testDimensionAgnosticPairing() {
        PortalRegistry reg = new PortalRegistry(null, null);

        // Pair 1: Same-world Overworld <-> Overworld RAIL pair
        BlockKey owR1 = new BlockKey(OVERWORLD, 0, 64, 0);
        BlockKey owS1 = new BlockKey(OVERWORLD, 0, 66, 0);
        BlockKey owR2 = new BlockKey(OVERWORLD, 5000, 64, 0);
        BlockKey owS2 = new BlockKey(OVERWORLD, 5000, 66, 0);
        reg.putGroup(owS1, new PortalSign("Metro-Express"), World.Environment.NORMAL, Side.SOUTH, owR1, null, 100L);
        reg.putGroup(owS2, new PortalSign("metro-express"), World.Environment.NORMAL, Side.NORTH, owR2, null, 200L);

        PortalRegistry.PortalPair metro = reg.activePairById("METRO-EXPRESS");
        assertTrue(metro != null && metro.isRailPortal(), "same-world RAIL pair is active");
        assertEquals(owR2, metro.partnerOf(owR1).rail(), "owR1 -> owR2");
        assertEquals(owR1, metro.partnerOf(owR2).rail(), "owR2 -> owR1");
        assertEquals(owS2, metro.partnerSideOf(owS1).sign(), "partnerSideOf(owS1) == owS2");

        // Pair 2: Overworld <-> The End WALK pair (with different fill materials allowed on each side)
        BlockKey endWalkA = new BlockKey(OVERWORLD, 100, 66, 100);
        BlockKey endWalkB = new BlockKey(THE_END, 50, 62, -30);
        reg.putWalk(endWalkA, new PortalSign("EndGate", "end"), World.Environment.NORMAL, Side.SOUTH,
            PortalCurtain.defaultWalkCurtain(endWalkA, Side.SOUTH), PortalFill.END, List.of(), 300L);
        reg.putWalk(endWalkB, new PortalSign("endgate", "water"), World.Environment.THE_END, Side.NORTH,
            PortalCurtain.defaultWalkCurtain(endWalkB, Side.NORTH), PortalFill.WATER, List.of(), 400L);

        PortalRegistry.PortalPair endPair = reg.activePairById("endgate");
        assertTrue(endPair != null && endPair.isWalkPortal(), "Overworld <-> The End WALK pair is active");
        assertEquals(endWalkB, endPair.partnerSideOf(endWalkA).sign(), "OW walk -> End walk");
        assertEquals(endWalkA, endPair.partnerSideOf(endWalkB).sign(), "End walk -> OW walk");
        assertEquals(endPair, reg.activePairForSign(endWalkA), "activePairForSign works on WALK portal");

        // Pair 3: Two distinct NORMAL worlds (e.g. Multiverse) WALK pair
        BlockKey w1Sign = new BlockKey(OVERWORLD, 300, 66, 300);
        BlockKey w2Sign = new BlockKey(OVERWORLD_2, 10, 70, 10);
        reg.putWalk(w1Sign, new PortalSign("WorldHop", "lava"), World.Environment.NORMAL, Side.EAST,
            PortalCurtain.defaultWalkCurtain(w1Sign, Side.EAST), PortalFill.LAVA, List.of(), 500L);
        reg.putWalk(w2Sign, new PortalSign("worldhop", "cobweb"), World.Environment.NORMAL, Side.WEST,
            PortalCurtain.defaultWalkCurtain(w2Sign, Side.WEST), PortalFill.COBWEB, List.of(), 600L);
        assertTrue(reg.activePairById("worldhop") != null, "NORMAL <-> NORMAL distinct worlds pair");

        // Pair 4: Nether <-> The End RAIL pair
        BlockKey neEndR1 = new BlockKey(NETHER, 10, 100, 10);
        BlockKey neEndS1 = new BlockKey(NETHER, 10, 102, 10);
        BlockKey neEndR2 = new BlockKey(THE_END, 20, 60, 20);
        BlockKey neEndS2 = new BlockKey(THE_END, 20, 62, 20);
        reg.putGroup(neEndS1, new PortalSign("NetherEnd"), World.Environment.NETHER, Side.EAST, neEndR1, null, 700L);
        reg.putGroup(neEndS2, new PortalSign("netherend"), World.Environment.THE_END, Side.WEST, neEndR2, null, 800L);
        assertTrue(reg.activePairById("netherend") != null, "Nether <-> The End RAIL pair is active");

        // buildPortalEdges emits edges ONLY for RAIL pairs (2 RAIL pairs: metro + netherend; 0 for WALK pairs!)
        List<TrackEdge> edges = reg.buildPortalEdges(2.5);
        assertEquals(2, edges.size(), "only the 2 RAIL pairs produce TrackEdges (WALK pairs excluded)");
        for (TrackEdge edge : edges) {
            assertTrue(edge.portal, "edge is portal");
            assertClose(2.5, edge.portalCostSeconds, "edge cost matches transfer-delay + overhead");
        }
    }

    // --- 6. Same-world portal routing & AUTO gating ------------------------------------------

    private static void testSameWorldPortalRoutingAndAutoGating() {
        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);

        // Same world (OVERWORLD):
        //   Station A (0,0) -- 800 blocks (100s) --> Station B (800,0)
        //   Direct same-world portal P1: A -- 8 blocks (1s) --> P1_A (0,8) ==[2s]==> P1_B (800,8) -- 8 blocks (1s) --> B
        //   Direct rail = 100s; Portal route = 1 + 2 + 1 = 4s (1 portal edge, NO Nether transit!)
        String sA = TrackNodes.station(new BlockKey(OVERWORLD, 0, 64, 0));
        String sB = TrackNodes.station(new BlockKey(OVERWORLD, 800, 64, 0));
        String p1A = TrackNodes.portal(new BlockKey(OVERWORLD, 0, 64, 8));
        String p1B = TrackNodes.portal(new BlockKey(OVERWORLD, 800, 64, 8));

        List<TrackEdge> edges = List.of(
            railEdge("ow_direct", OVERWORLD, sA, sB, 0, 64, 0, 800, 64, 0, 800),
            railEdge("a_to_p1a", OVERWORLD, sA, p1A, 0, 64, 0, 0, 64, 8, 8),
            railEdge("p1b_to_b", OVERWORLD, p1B, sB, 800, 64, 8, 800, 64, 0, 8),
            TrackEdge.portal("portal:p1:lane0", "portal:p1", p1A, p1B, 2.0)
        );
        Router router = new Router(() -> edges, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);

        // OVERWORLD mode ignores portal edges -> 800 blocks / 100s
        Router.Route ow = router.find(sA, null, List.of(sB), RouteMode.NORMAL);
        assertTrue(ow != null && !ow.usesPortal(), "OVERWORLD skips same-world portal edge");
        assertClose(100.0, ow.seconds(), "OVERWORLD takes 100s rail");

        // p-direct uses the 1-hop same-world (direct) portal; p-nether must NOT use a direct portal.
        Router.Route ne = router.find(sA, null, List.of(sB), RouteMode.P_DIRECT);
        assertTrue(ne != null && ne.usesPortal(), "p-direct traverses same-world portal edge directly");
        Router.Route pn = router.find(sA, null, List.of(sB), RouteMode.P_NETHER);
        assertTrue(pn != null && !pn.usesPortal(), "p-nether never uses a direct portal (prefer falls back to rail)");
        assertEquals(1, ne.portalCount(), "1 portal crossed (no Nether transit required)");
        assertClose(2.0, ne.portalSeconds(), "portal cost = 2.0s");
        assertClose(16.0, ne.travelBlocks(), "rail distance = 8 + 8 = 16 blocks");
        assertClose(4.0, ne.seconds(), "total time = 1 + 2 + 1 = 4.0s");

        // AUTO picks faster same-world portal (4s < 100s)
        Router.Route auto = router.find(sA, null, List.of(sB), RouteMode.AUTO);
        assertTrue(auto != null && auto.usesPortal(), "AUTO chooses faster same-world portal");
        assertClose(4.0, auto.seconds(), "AUTO time = 4.0s");

        // Same-world AUTO portal gating: triggers at P1_A (and its 1-block twin), MUST NOT trigger at P1_B!
        String p1ATwin = TrackNodes.portal(new BlockKey(OVERWORLD, 1, 64, 8));
        assertTrue(TripPlanner.shouldTriggerAutoPortal(p1A, "portal:p1", OVERWORLD, auto, null, false),
            "same-world AUTO triggers at departure end P1_A");
        assertTrue(TripPlanner.shouldTriggerAutoPortal(p1ATwin, "portal:p1", OVERWORLD, auto, null, false),
            "same-world AUTO triggers at dual-track twin adjacent to P1_A");
        assertTrue(!TripPlanner.shouldTriggerAutoPortal(p1B, "portal:p1", OVERWORLD, auto, null, false),
            "same-world AUTO MUST NOT falsely trigger at arrival end P1_B");

        // Short direct rail (16 blocks = 2s) vs same-world portal (4s): AUTO picks rail, NETHER still uses portal!
        List<TrackEdge> shortEdges = List.of(
            railEdge("ow_short", OVERWORLD, sA, sB, 0, 64, 0, 16, 64, 0, 16),
            railEdge("a_to_p1a", OVERWORLD, sA, p1A, 0, 64, 0, 0, 64, 8, 8),
            railEdge("p1b_to_b", OVERWORLD, p1B, sB, 800, 64, 8, 800, 64, 0, 8),
            TrackEdge.portal("portal:p1:lane0", "portal:p1", p1A, p1B, 2.0)
        );
        Router shortRouter = new Router(() -> shortEdges, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);
        Router.Route autoRail = shortRouter.find(sA, null, List.of(sB), RouteMode.AUTO);
        assertTrue(autoRail != null && !autoRail.usesPortal(), "AUTO chooses faster 2s rail over 4s portal");
        shortRouter.setRoutingSettings(new RoutingSettings(
            RoutingSettings.PortalMode.FORCE, RoutingSettings.PortalFallback.FALLBACK, 0.5));
        Router.Route forcePortal = shortRouter.find(sA, null, List.of(sB), RouteMode.P_DIRECT);
        assertTrue(forcePortal != null && forcePortal.usesPortal(), "force p-direct still forces same-world portal");

        // Degenerate bounce via dead-end same-world portal is still forbidden!
        String deadEnd = TrackNodes.portal(new BlockKey(OVERWORLD, 9999, 64, 9999));
        List<TrackEdge> bounceOnly = List.of(
            railEdge("a_p1a", OVERWORLD, sA, p1A, 0, 64, 0, 0, 64, 8, 8),
            railEdge("p1a_b", OVERWORLD, p1A, sB, 0, 64, 8, 16, 64, 8, 16),
            TrackEdge.portal("portal:dead:lane0", "portal:dead", p1A, deadEnd, 2.0)
        );
        Router bounceRouter = new Router(() -> bounceOnly, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);
        bounceRouter.setRoutingSettings(new RoutingSettings(
            RoutingSettings.PortalMode.FORCE, RoutingSettings.PortalFallback.FALLBACK, 0.5));
        assertEquals(null, bounceRouter.find(sA, null, List.of(sB), RouteMode.P_DIRECT),
            "same-portal bounce P1_A -> deadEnd -> P1_A -> B is forbidden");
    }

    // --- 7. Walk portal persistence ----------------------------------------------------------

    private static void testWalkPortalPersistence() {
        try {
            File tmpDir = Files.createTempDirectory("openrail-walk-portal-persist").toFile();
            tmpDir.deleteOnExit();

            PortalRegistry reg1 = new PortalRegistry(null, tmpDir);
            BlockKey signA = new BlockKey(OVERWORLD, 10, 67, 21);
            BlockKey signB = new BlockKey(THE_END, 50, 65, -29);
            PortalCurtain curtainA = new PortalCurtain(PortalCurtain.PlaneAxis.X, 10, 11, 64, 66, 20, 20, true);
            PortalCurtain curtainB = new PortalCurtain(PortalCurtain.PlaneAxis.X, 50, 51, 62, 64, -30, -30, true);
            List<BlockKey> filledA = PortalCurtain.computeFillBlocks(OVERWORLD, curtainA, signA);
            List<BlockKey> filledB = PortalCurtain.computeFillBlocks(THE_END, curtainB, signB);

            reg1.putWalk(signA, new PortalSign("StarWalk", "end"), World.Environment.NORMAL, Side.SOUTH,
                curtainA, PortalFill.END, filledA, 1000L);
            reg1.putWalk(signB, new PortalSign("starwalk", "lava"), World.Environment.THE_END, Side.NORTH,
                curtainB, PortalFill.LAVA, filledB, 2000L);
            reg1.saveIfDirty();

            PortalRegistry reg2 = new PortalRegistry(null, tmpDir);
            reg2.load();
            PortalRegistry.PortalPair restored = reg2.activePairById("STARWALK");
            assertTrue(restored != null && restored.isWalkPortal(), "WALK pair restored across OW <-> THE_END");

            PortalRegistry.PortalSide sideA = reg2.sideForSign(signA);
            PortalRegistry.PortalSide sideB = reg2.sideForSign(signB);
            assertTrue(sideA != null && sideA.isWalkPortal(), "sideA is WALK");
            assertEquals(PortalFill.END, sideA.fill(), "sideA fill END restored");
            assertEquals(filledA, sideA.filledBlocks(), "sideA exact filledBlocks restored");
            assertEquals(curtainA, sideA.curtain(), "sideA curtain restored");

            assertTrue(sideB != null && sideB.isWalkPortal(), "sideB is WALK");
            assertEquals(PortalFill.LAVA, sideB.fill(), "sideB fill LAVA restored");
            assertEquals(filledB, sideB.filledBlocks(), "sideB exact filledBlocks restored");
            assertEquals(World.Environment.THE_END, sideB.environment(), "THE_END environment persisted");

            new File(tmpDir, "portals.yml").delete();
        } catch (Exception e) {
            throw new AssertionError("Walk portal persistence test failed", e);
        }
    }

    // --- 8. /portal tp coordinate conversion across dimensions -------------------------------

    private static void testPortalTpCrossDimensionConversion() {
        // Overworld <-> Nether still scales 1:8 / 8:1
        assertEquals(new PortalCommand.ConvertedCoord(10, -2, World.Environment.NETHER),
            PortalCommand.convertCoordinates(80, -9, World.Environment.NORMAL, World.Environment.NETHER),
            "NORMAL -> NETHER divides by 8");
        assertEquals(new PortalCommand.ConvertedCoord(80, -96, World.Environment.NORMAL),
            PortalCommand.convertCoordinates(10, -12, World.Environment.NETHER, World.Environment.NORMAL),
            "NETHER -> NORMAL multiplies by 8");

        // All other dimension pairs preserve direct (x, z) coordinates without 8x scaling
        assertEquals(new PortalCommand.ConvertedCoord(120, -45, World.Environment.NORMAL),
            PortalCommand.convertCoordinates(120, -45, World.Environment.NORMAL, World.Environment.NORMAL),
            "NORMAL -> NORMAL direct coords");
        assertEquals(new PortalCommand.ConvertedCoord(120, -45, World.Environment.THE_END),
            PortalCommand.convertCoordinates(120, -45, World.Environment.NORMAL, World.Environment.THE_END),
            "NORMAL -> THE_END direct coords");
        assertEquals(new PortalCommand.ConvertedCoord(120, -45, World.Environment.NORMAL),
            PortalCommand.convertCoordinates(120, -45, World.Environment.THE_END, World.Environment.NORMAL),
            "THE_END -> NORMAL direct coords");
        assertEquals(new PortalCommand.ConvertedCoord(120, -45, World.Environment.THE_END),
            PortalCommand.convertCoordinates(120, -45, World.Environment.NETHER, World.Environment.THE_END),
            "NETHER -> THE_END direct coords");
        assertEquals(null, PortalCommand.convertCoordinates(0, 0, null, World.Environment.NORMAL),
            "null fromEnv -> null");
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

    private static long pack(int u, int v) {
        return (((long) u) << 32) | (v & 0xffffffffL);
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
