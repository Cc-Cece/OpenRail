package dev.openrail;

import java.util.List;
import java.util.UUID;

import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Unit and end-to-end routing tests for parallel double-track pairing, traffic-side wrong-side penalties,
 * real/inferred isolation, and configuration fallback handling.
 */
public final class ParallelTrackPenaltyTest {

    private static final UUID WORLD_A = UUID.fromString("11111111-1111-1111-1111-111111111111");
    private static final UUID WORLD_B = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final double EPS = 1e-6;

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("straightDoubleTrackRightSouthAndNorth", ParallelTrackPenaltyTest::testStraightDoubleTrackRightSouthAndNorth);
        run("straightDoubleTrackLeftMirror", ParallelTrackPenaltyTest::testStraightDoubleTrackLeftMirror);
        run("eastWestDoubleTrack", ParallelTrackPenaltyTest::testEastWestDoubleTrack);
        run("diagonalDoubleTrack", ParallelTrackPenaltyTest::testDiagonalDoubleTrack);
        run("singleTrackNoPenalty", ParallelTrackPenaltyTest::testSingleTrackNoPenalty);
        run("segmentedTrunkAndBranch", ParallelTrackPenaltyTest::testSegmentedTrunkAndBranch);
        run("oneWayOppositeDirectionPair", ParallelTrackPenaltyTest::testOneWayOppositeDirectionPair);
        run("inferredDoesNotPolluteRealEdge", ParallelTrackPenaltyTest::testInferredDoesNotPolluteRealEdge);
        run("passingLoopSameEndpoints", ParallelTrackPenaltyTest::testPassingLoopSameEndpoints);
        run("nonPairingFarCrossingStaggeredWorldHeight", ParallelTrackPenaltyTest::testNonPairingCases);
        run("symmetricThreeTrackCorridor", ParallelTrackPenaltyTest::testSymmetricThreeTrackCorridor);
        run("zeroPenaltyConfigDisablesPenalty", ParallelTrackPenaltyTest::testZeroPenaltyConfig);
        run("configValidationAndFallbacks", ParallelTrackPenaltyTest::testConfigValidationAndFallbacks);
        run("routerEndToEndDoubleTrackAndCrossover", ParallelTrackPenaltyTest::testRouterEndToEndDoubleTrackAndCrossover);

        System.out.println("ParallelTrackPenaltyTest summary: " + passed + " passed, " + failed + " failed");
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

    // --- Pure function tests -----------------------------------------------------------------

    private static void testStraightDoubleTrackRightSouthAndNorth() {
        // West track at x=0 (z=0..100), East track at x=2 (z=0..100), both bidirectional.
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("west", WORLD_A, 0, 64, 0, 0, 64, 100, 100, false),  // 0: West South
            straightArc("west", WORLD_A, 0, 64, 100, 0, 64, 0, 100, false),  // 1: West North
            straightArc("east", WORLD_A, 2, 64, 0, 2, 64, 100, 100, false),  // 2: East South
            straightArc("east", WORLD_A, 2, 64, 100, 2, 64, 0, 100, false)   // 3: East North
        );
        double[] p = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.5);
        assertClose(0.0, p[0], "RIGHT South West track should have no penalty");
        assertClose(50.0, p[1], "RIGHT North West track should be penalized");
        assertClose(50.0, p[2], "RIGHT South East track should be penalized");
        assertClose(0.0, p[3], "RIGHT North East track should have no penalty");
    }

    private static void testStraightDoubleTrackLeftMirror() {
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("west", WORLD_A, 0, 64, 0, 0, 64, 100, 100, false),  // 0: West South
            straightArc("west", WORLD_A, 0, 64, 100, 0, 64, 0, 100, false),  // 1: West North
            straightArc("east", WORLD_A, 2, 64, 0, 2, 64, 100, 100, false),  // 2: East South
            straightArc("east", WORLD_A, 2, 64, 100, 2, 64, 0, 100, false)   // 3: East North
        );
        double[] p = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.LEFT, 0.5);
        assertClose(50.0, p[0], "LEFT South West track should be penalized");
        assertClose(0.0, p[1], "LEFT North West track should have no penalty");
        assertClose(0.0, p[2], "LEFT South East track should have no penalty");
        assertClose(50.0, p[3], "LEFT North East track should be penalized");
    }

    private static void testEastWestDoubleTrack() {
        // North track at z=0 (x=0..80), South track at z=3 (x=0..80).
        // Facing East (+X), right is South (+Z). Facing West (-X), right is North (-Z).
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("north", WORLD_A, 0, 64, 0, 80, 64, 0, 80, false),  // 0: North track Eastbound (wrong)
            straightArc("north", WORLD_A, 80, 64, 0, 0, 64, 0, 80, false),  // 1: North track Westbound (right)
            straightArc("south", WORLD_A, 0, 64, 3, 80, 64, 3, 80, false),  // 2: South track Eastbound (right)
            straightArc("south", WORLD_A, 80, 64, 3, 0, 64, 3, 80, false)   // 3: South track Westbound (wrong)
        );
        double[] p = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.5);
        assertClose(40.0, p[0], "RIGHT Eastbound North track should be penalized");
        assertClose(0.0, p[1], "RIGHT Westbound North track should have no penalty");
        assertClose(0.0, p[2], "RIGHT Eastbound South track should have no penalty");
        assertClose(40.0, p[3], "RIGHT Westbound South track should be penalized");
    }

    private static void testDiagonalDoubleTrack() {
        // SE heading (+100, +100): right-hand normal points SW (-X, +Z).
        // Track A (0,0)->(100,100) is SW of Track B (3,0)->(103,100).
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("sw", WORLD_A, 0, 64, 0, 100, 64, 100, 100, false),  // 0: SW track SE (right)
            straightArc("sw", WORLD_A, 100, 64, 100, 0, 64, 0, 100, false),  // 1: SW track NW (wrong)
            straightArc("ne", WORLD_A, 3, 64, 0, 103, 64, 100, 100, false),  // 2: NE track SE (wrong)
            straightArc("ne", WORLD_A, 103, 64, 100, 3, 64, 0, 100, false)   // 3: NE track NW (right)
        );
        double[] p = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.5);
        assertClose(0.0, p[0], "Diagonal SW track SE should have no penalty");
        assertClose(50.0, p[1], "Diagonal SW track NW should be penalized");
        assertClose(50.0, p[2], "Diagonal NE track SE should be penalized");
        assertClose(0.0, p[3], "Diagonal NE track NW should have no penalty");
    }

    private static void testSingleTrackNoPenalty() {
        // One bidirectional physical edge -> must not pair with its own reverse arc.
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("single", WORLD_A, 0, 64, 0, 0, 64, 120, 120, false),
            straightArc("single", WORLD_A, 0, 64, 120, 0, 64, 0, 120, false)
        );
        double[] pr = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.5);
        double[] pl = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.LEFT, 0.5);
        assertClose(0.0, pr[0], "Single track South (RIGHT) should have no penalty");
        assertClose(0.0, pr[1], "Single track North (RIGHT) should have no penalty");
        assertClose(0.0, pl[0], "Single track South (LEFT) should have no penalty");
        assertClose(0.0, pl[1], "Single track North (LEFT) should have no penalty");
    }

    private static void testSegmentedTrunkAndBranch() {
        // West trunk is uninterrupted z=0..100; East trunk is split at z=30 into e1 (0..30) and e2 (30..100),
        // with a single-track perpendicular branch going East from (3, 64, 30) to (53, 64, 30).
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("w", WORLD_A, 0, 64, 0, 0, 64, 100, 100, false),     // 0: W South (right)
            straightArc("w", WORLD_A, 0, 64, 100, 0, 64, 0, 100, false),     // 1: W North (wrong -> 50)
            straightArc("e1", WORLD_A, 3, 64, 0, 3, 64, 30, 30, false),      // 2: E1 South (wrong -> 15)
            straightArc("e1", WORLD_A, 3, 64, 30, 3, 64, 0, 30, false),      // 3: E1 North (right)
            straightArc("e2", WORLD_A, 3, 64, 30, 3, 64, 100, 70, false),    // 4: E2 South (wrong -> 35)
            straightArc("e2", WORLD_A, 3, 64, 100, 3, 64, 30, 70, false),    // 5: E2 North (right)
            straightArc("br", WORLD_A, 3, 64, 30, 53, 64, 30, 50, false),    // 6: Branch East (single -> 0)
            straightArc("br", WORLD_A, 53, 64, 30, 3, 64, 30, 50, false)     // 7: Branch West (single -> 0)
        );
        double[] p = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.5);
        assertClose(0.0, p[0], "Uninterrupted West South should have no penalty");
        assertClose(50.0, p[1], "Uninterrupted West North should be penalized by 100 * 0.5");
        assertClose(15.0, p[2], "Split East segment 1 South should be penalized by 30 * 0.5");
        assertClose(0.0, p[3], "Split East segment 1 North should have no penalty");
        assertClose(35.0, p[4], "Split East segment 2 South should be penalized by 70 * 0.5");
        assertClose(0.0, p[5], "Split East segment 2 North should have no penalty");
        assertClose(0.0, p[6], "Single-track branch East should have no penalty");
        assertClose(0.0, p[7], "Single-track branch West should have no penalty");
    }

    private static void testOneWayOppositeDirectionPair() {
        // West track is one-way South (real South, inferred North); East track is one-way North (real North, inferred South).
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("west", WORLD_A, 0, 64, 0, 0, 64, 60, 60, false),  // 0: West South (real, right)
            straightArc("west", WORLD_A, 0, 64, 60, 0, 64, 0, 60, true),   // 1: West North (inferred, wrong)
            straightArc("east", WORLD_A, 2, 64, 0, 2, 64, 60, 60, true),   // 2: East South (inferred, wrong)
            straightArc("east", WORLD_A, 2, 64, 60, 2, 64, 0, 60, false)   // 3: East North (real, right)
        );
        double[] pRight = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.5);
        assertClose(0.0, pRight[0], "One-way West South (real) matches RIGHT");
        assertClose(30.0, pRight[1], "One-way West North (inferred) penalized for RIGHT");
        assertClose(30.0, pRight[2], "One-way East South (inferred) penalized for RIGHT");
        assertClose(0.0, pRight[3], "One-way East North (real) matches RIGHT");

        // Under LEFT traffic, the two real opposite-direction tracks are both on the wrong side!
        double[] pLeft = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.LEFT, 0.5);
        assertClose(30.0, pLeft[0], "One-way West South (real) penalized under LEFT via opposite-direction peer");
        assertClose(0.0, pLeft[1], "One-way West North (inferred) right-side under LEFT");
        assertClose(0.0, pLeft[2], "One-way East South (inferred) right-side under LEFT");
        assertClose(30.0, pLeft[3], "One-way East North (real) penalized under LEFT via opposite-direction peer");
    }

    private static void testInferredDoesNotPolluteRealEdge() {
        // Real track at x=0, inferred-only ghost track at x=2. Real arcs must ignore inferred-only tracks.
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("real", WORLD_A, 0, 64, 0, 0, 64, 50, 50, false),   // 0: Real South
            straightArc("real", WORLD_A, 0, 64, 50, 0, 64, 0, 50, false),   // 1: Real North
            straightArc("ghost", WORLD_A, 2, 64, 0, 2, 64, 50, 50, true),   // 2: Inferred South
            straightArc("ghost", WORLD_A, 2, 64, 50, 2, 64, 0, 50, true)    // 3: Inferred North
        );
        double[] p = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.5);
        assertClose(0.0, p[0], "Real South must not be polluted by inferred-only peer");
        assertClose(0.0, p[1], "Real North must not be polluted by inferred-only peer");
        assertClose(25.0, p[2], "Inferred South can still compare against real peer");
        assertClose(0.0, p[3], "Inferred North is on right side of real peer");
    }

    private static void testPassingLoopSameEndpoints() {
        // Two passing-loop tracks sharing exact endpoints (0,64,0) and (0,64,40).
        List<PathMath.P> westPts = List.of(
            new PathMath.P(0, 64, 0), new PathMath.P(-2, 64, 2),
            new PathMath.P(-2, 64, 38), new PathMath.P(0, 64, 40));
        List<PathMath.P> eastPts = List.of(
            new PathMath.P(0, 64, 0), new PathMath.P(2, 64, 2),
            new PathMath.P(2, 64, 38), new PathMath.P(0, 64, 40));
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            new ParallelTrackPenalty.OrientedTrack("w", WORLD_A, westPts, 40, false),             // 0: W South (right)
            new ParallelTrackPenalty.OrientedTrack("w", WORLD_A, westPts.reversed(), 40, false),  // 1: W North (wrong)
            new ParallelTrackPenalty.OrientedTrack("e", WORLD_A, eastPts, 40, false),             // 2: E South (wrong)
            new ParallelTrackPenalty.OrientedTrack("e", WORLD_A, eastPts.reversed(), 40, false)   // 3: E North (right)
        );
        double[] p = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.5);
        assertClose(0.0, p[0], "Passing loop West South should have no penalty");
        assertClose(20.0, p[1], "Passing loop West North should be penalized");
        assertClose(20.0, p[2], "Passing loop East South should be penalized");
        assertClose(0.0, p[3], "Passing loop East North should have no penalty");
    }

    private static void testNonPairingCases() {
        // 1. Far apart (> 8 blocks): x=0 and x=10
        double[] far = ParallelTrackPenalty.computePenalties(List.of(
            straightArc("a", WORLD_A, 0, 64, 0, 0, 64, 100, 100, false),
            straightArc("b", WORLD_A, 10, 64, 0, 10, 64, 100, 100, false)
        ), TrafficSide.RIGHT, 0.5);
        assertClose(0.0, far[0], "Far track a should not pair");
        assertClose(0.0, far[1], "Far track b should not pair");

        // Boundary check: lateral distance 8.0 pairs, 9.0 does not.
        double[] at8 = ParallelTrackPenalty.computePenalties(List.of(
            straightArc("a", WORLD_A, 0, 64, 0, 0, 64, 50, 50, false),
            straightArc("b", WORLD_A, 8, 64, 0, 8, 64, 50, 50, false)
        ), TrafficSide.RIGHT, 0.5);
        assertClose(0.0, at8[0], "Boundary dist 8 West South right");
        assertClose(25.0, at8[1], "Boundary dist 8 East South penalized");

        double[] at9 = ParallelTrackPenalty.computePenalties(List.of(
            straightArc("a", WORLD_A, 0, 64, 0, 0, 64, 50, 50, false),
            straightArc("b", WORLD_A, 9, 64, 0, 9, 64, 50, 50, false)
        ), TrafficSide.RIGHT, 0.5);
        assertClose(0.0, at9[0], "Boundary dist 9 should not pair");
        assertClose(0.0, at9[1], "Boundary dist 9 should not pair");

        // 2. Crossing at 90 degrees and 45 degrees
        double[] crossing = ParallelTrackPenalty.computePenalties(List.of(
            straightArc("ns", WORLD_A, 0, 64, 0, 0, 64, 100, 100, false),
            straightArc("ew", WORLD_A, -50, 64, 50, 50, 64, 50, 100, false),
            straightArc("diag", WORLD_A, -50, 64, 0, 50, 64, 100, 100, false)
        ), TrafficSide.RIGHT, 0.5);
        assertClose(0.0, crossing[0], "Crossing N-S should not pair");
        assertClose(0.0, crossing[1], "Crossing E-W should not pair");
        assertClose(0.0, crossing[2], "Crossing 45-deg should not pair");

        // 3. Staggered non-overlapping (and 1-block incidental overlap on 50-block tracks)
        double[] staggered = ParallelTrackPenalty.computePenalties(List.of(
            straightArc("a", WORLD_A, 0, 64, 0, 0, 64, 50, 50, false),
            straightArc("b", WORLD_A, 2, 64, 50, 2, 64, 100, 50, false),
            straightArc("c", WORLD_A, 2, 64, 49, 2, 64, 99, 50, false)
        ), TrafficSide.RIGHT, 0.5);
        assertClose(0.0, staggered[0], "Non-overlapping track a should not pair");
        assertClose(0.0, staggered[1], "End-to-end track b should not pair");
        assertClose(0.0, staggered[2], "1-block incidental overlap track c should not pair");

        // 4. Different worlds
        double[] diffWorld = ParallelTrackPenalty.computePenalties(List.of(
            straightArc("a", WORLD_A, 0, 64, 0, 0, 64, 50, 50, false),
            straightArc("b", WORLD_B, 2, 64, 0, 2, 64, 50, 50, false)
        ), TrafficSide.RIGHT, 0.5);
        assertClose(0.0, diffWorld[0], "Different worlds should not pair");
        assertClose(0.0, diffWorld[1], "Different worlds should not pair");

        // 5. Different elevations (surface y=64 vs subway y=20)
        double[] diffY = ParallelTrackPenalty.computePenalties(List.of(
            straightArc("surface", WORLD_A, 0, 64, 0, 0, 64, 50, 50, false),
            straightArc("subway", WORLD_A, 2, 20, 0, 2, 20, 50, 50, false)
        ), TrafficSide.RIGHT, 0.5);
        assertClose(0.0, diffY[0], "Different elevations should not pair");
        assertClose(0.0, diffY[1], "Different elevations should not pair");
    }

    private static void testSymmetricThreeTrackCorridor() {
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("west", WORLD_A, 0, 64, 0, 0, 64, 40, 40, false),  // 0: West South (right)
            straightArc("mid", WORLD_A, 2, 64, 0, 2, 64, 40, 40, false),   // 1: Center South (neutral)
            straightArc("east", WORLD_A, 4, 64, 0, 4, 64, 40, 40, false)   // 2: East South (wrong)
        );
        double[] p = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.5);
        assertClose(0.0, p[0], "3-track West South should have no penalty");
        assertClose(0.0, p[1], "3-track Center South should be neutral");
        assertClose(20.0, p[2], "3-track East South should be penalized");
    }

    private static void testZeroPenaltyConfig() {
        List<ParallelTrackPenalty.OrientedTrack> arcs = List.of(
            straightArc("west", WORLD_A, 0, 64, 0, 0, 64, 100, 100, false),
            straightArc("east", WORLD_A, 2, 64, 0, 2, 64, 100, 100, false)
        );
        double[] p = ParallelTrackPenalty.computePenalties(arcs, TrafficSide.RIGHT, 0.0);
        assertClose(0.0, p[0], "Zero penaltyPerBlock disables penalty");
        assertClose(0.0, p[1], "Zero penaltyPerBlock disables penalty");
    }

    private static void testConfigValidationAndFallbacks() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("routing.valid-pos", 1.25);
        cfg.set("routing.valid-zero", 0.0);
        cfg.set("routing.valid-str", "2.5");
        cfg.set("routing.neg", -0.5);
        cfg.set("routing.invalid-str", "abc");
        cfg.set("routing.invalid-bool", true);
        cfg.set("routing.nan", Double.NaN);
        cfg.set("routing.inf", Double.POSITIVE_INFINITY);

        assertClose(0.5, Router.readNonNegativeDouble(cfg, "routing.missing", 0.5, null), "Missing falls back to default");
        assertClose(1.25, Router.readNonNegativeDouble(cfg, "routing.valid-pos", 0.5, null), "Valid positive value");
        assertClose(0.0, Router.readNonNegativeDouble(cfg, "routing.valid-zero", 0.5, null), "Valid zero value");
        assertClose(2.5, Router.readNonNegativeDouble(cfg, "routing.valid-str", 0.5, null), "Numeric string parsed");
        assertClose(0.5, Router.readNonNegativeDouble(cfg, "routing.neg", 0.5, null), "Negative falls back to default");
        assertClose(5.0, Router.readNonNegativeDouble(cfg, "routing.invalid-str", 5.0, null), "Non-numeric falls back");
        assertClose(5.0, Router.readNonNegativeDouble(cfg, "routing.invalid-bool", 5.0, null), "Boolean falls back");
        assertClose(0.5, Router.readNonNegativeDouble(cfg, "routing.nan", 0.5, null), "NaN falls back");
        assertClose(0.5, Router.readNonNegativeDouble(cfg, "routing.inf", 0.5, null), "Infinity falls back");

        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);
        Router rFallback = new Router(List::of, null, speed, TrafficSide.RIGHT, -1.0, -0.5, Double.NaN);
        assertClose(0.5, rFallback.wrongSidePenaltyPerBlock(), "Router negative wrong-side per-block falls back to 0.5");
        assertClose(5.0, rFallback.platformWrongSidePenalty(), "Router NaN platform penalty falls back to 5.0");

        Router rCustom = new Router(List::of, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 12.0);
        assertClose(0.0, rCustom.wrongSidePenaltyPerBlock(), "Router accepts 0.0 per-block penalty");
        assertClose(12.0, rCustom.platformWrongSidePenalty(), "Router accepts custom platform penalty");
    }

    // --- End-to-end Router tests -------------------------------------------------------------

    private static void testRouterEndToEndDoubleTrackAndCrossover() {
        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);

        // Scenario A: Crossover switchback on a double-track line.
        // Cart starts on the wrong-side East track at z=0 heading South toward z=100.
        // At z=10 there is a 2-block crossover from East (2,64,10) to West (0,64,10).
        // Both tracks converge at destination station (0,64,100) / (2,64,100).
        String e0 = stationNode(2, 64, 0);
        String e10 = junctionNode(2, 64, 10);
        String w10 = junctionNode(0, 64, 10);
        String e100 = stationNode(2, 64, 100);
        String w100 = stationNode(0, 64, 100);

        List<TrackEdge> edges = List.of(
            edge("e_top", e0, e10, 2, 64, 0, 2, 64, 10, true, true),
            edge("w_top", stationNode(0, 64, 0), w10, 0, 64, 0, 0, 64, 10, true, true),
            edge("xover", w10, e10, 0, 64, 10, 2, 64, 10, true, true),
            edge("e_main", e10, e100, 2, 64, 10, 2, 64, 100, true, true),
            edge("w_main", w10, w100, 0, 64, 10, 0, 64, 100, true, true)
        );

        Router routerRight = new Router(() -> edges, null, speed, TrafficSide.RIGHT, 0.5, 0.5, 5.0);
        Router.Route southFromWrongSide = routerRight.find(e0, null, List.of(w100, e100));
        assertTrue(southFromWrongSide != null, "Southbound route from East start should exist");
        boolean tookWestMain = southFromWrongSide.arcs().stream().anyMatch(a -> "w_main".equals(a.edge().id));
        boolean tookCrossover = southFromWrongSide.arcs().stream().anyMatch(a -> "xover".equals(a.edge().id));
        assertTrue(tookCrossover && tookWestMain,
            "RIGHT traffic starting on East track should cross over at z=10 to West track");

        // Starting from West north-end heading South: stays on West track with zero wrong-side penalty.
        Router.Route southFromRightSide = routerRight.find(stationNode(0, 64, 0), null, List.of(w100, e100));
        assertTrue(southFromRightSide != null, "Southbound route from West start should exist");
        assertClose(southFromRightSide.seconds(), southFromRightSide.routingCost(),
            "RIGHT traffic on West track Southbound should incur 0 penalty");

        // Mirror check: LEFT traffic starting from West north-end crosses over to East track!
        Router routerLeft = new Router(() -> edges, null, speed, TrafficSide.LEFT, 0.5, 0.5, 5.0);
        Router.Route leftSouth = routerLeft.find(stationNode(0, 64, 0), null, List.of(w100, e100));
        assertTrue(leftSouth != null, "LEFT Southbound route should exist");
        boolean tookEastMain = leftSouth.arcs().stream().anyMatch(a -> "e_main".equals(a.edge().id));
        assertTrue(tookEastMain, "LEFT traffic starting on West track should cross over to East track");

        // Northbound under RIGHT traffic starting from West south-end crosses over at z=10?
        // Wait: going North from w100 -> w10 -> xover -> e10 -> e0 crosses over to East!
        Router.Route northFromWest = routerRight.find(w100, null, List.of(stationNode(0, 64, 0), e0));
        assertTrue(northFromWest != null, "Northbound route from West south-end should exist");
        boolean tookEastTop = northFromWest.arcs().stream().anyMatch(a -> "e_top".equals(a.edge().id));
        assertTrue(tookEastTop, "RIGHT traffic heading North should switch to East track when crossover allows");

        // Single-track line: routingCost equals seconds (0 wrong-side penalty).
        String sA = stationNode(100, 64, 0);
        String sB = stationNode(100, 64, 80);
        List<TrackEdge> single = List.of(edge("single", sA, sB, 100, 64, 0, 100, 64, 80, true, true));
        Router routerSingle = new Router(() -> single, null, speed, TrafficSide.RIGHT, 0.5, 0.5, 5.0);
        Router.Route singleSouth = routerSingle.find(sA, null, List.of(sB));
        Router.Route singleNorth = routerSingle.find(sB, null, List.of(sA));
        assertTrue(singleSouth != null && singleNorth != null, "Single-track routes should exist");
        assertClose(singleSouth.seconds(), singleSouth.routingCost(), "Single-track South has 0 penalty");
        assertClose(singleNorth.seconds(), singleNorth.routingCost(), "Single-track North has 0 penalty");
    }

    // --- Helpers -----------------------------------------------------------------------------

    private static ParallelTrackPenalty.OrientedTrack straightArc(
            String edgeId, UUID world, int x0, int y0, int z0, int x1, int y1, int z1,
            double lengthBlocks, boolean inferred) {
        return new ParallelTrackPenalty.OrientedTrack(
            edgeId, world, List.of(new PathMath.P(x0, y0, z0), new PathMath.P(x1, y1, z1)),
            lengthBlocks, inferred);
    }

    private static String stationNode(int x, int y, int z) {
        return TrackNodes.station(new BlockKey(WORLD_A, x, y, z));
    }

    private static String junctionNode(int x, int y, int z) {
        return TrackNodes.junction(new BlockKey(WORLD_A, x, y, z));
    }

    private static TrackEdge edge(String id, String a, String b, int x0, int y0, int z0, int x1, int y1, int z1,
                                  boolean aToB, boolean bToA) {
        TrackEdge e = new TrackEdge(id, a, b, WORLD_A);
        double travel = Math.max(Math.abs(x1 - x0), Math.abs(z1 - z0));
        double[] byCopper = new double[TrackEdge.TIERS];
        byCopper[0] = travel;
        e.setGeometry(List.of(new PathMath.P(x0, y0, z0), new PathMath.P(x1, y1, z1)), (int) travel + 1, byCopper);
        e.aToB = aToB;
        e.bToA = bToA;
        return e;
    }

    private static void assertClose(double expected, double actual, String msg) {
        if (Math.abs(expected - actual) > EPS) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void assertTrue(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError(msg);
        }
    }
}
