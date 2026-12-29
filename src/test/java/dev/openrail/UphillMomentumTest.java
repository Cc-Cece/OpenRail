package dev.openrail;

import org.bukkit.block.data.Rail;

/**
 * Unit tests for uphill slope detection ({@link RailShapes#ascendingSide}, {@link CopperSpeedListener#isUphill})
 * and momentum-trimming gating ({@link CopperSpeedListener#shouldTrimMomentum}):
 * four-direction uphill skips trimming, downhill/flat/curved rails keep trimming, and active destination
 * braking preserves trimming even on uphill slopes.
 */
public final class UphillMomentumTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("uphillFourDirectionsSkipTrim", UphillMomentumTest::testUphillFourDirectionsSkipTrim);
        run("downhillFourDirectionsKeepTrim", UphillMomentumTest::testDownhillFourDirectionsKeepTrim);
        run("flatAndCurvedRailsKeepTrim", UphillMomentumTest::testFlatAndCurvedRailsKeepTrim);
        run("brakingAlwaysKeepsTrimIncludingUphill", UphillMomentumTest::testBrakingAlwaysKeepsTrimIncludingUphill);
        run("nullSafetyDefaultsToTrim", UphillMomentumTest::testNullSafetyDefaultsToTrim);
        run("ascendingSideConsistencyWithRailShapes", UphillMomentumTest::testAscendingSideConsistencyWithRailShapes);

        System.out.println("UphillMomentumTest summary: " + passed + " passed, " + failed + " failed");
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

    private static void testUphillFourDirectionsSkipTrim() {
        assertUphillSkipped(Rail.Shape.ASCENDING_EAST, Side.EAST);
        assertUphillSkipped(Rail.Shape.ASCENDING_WEST, Side.WEST);
        assertUphillSkipped(Rail.Shape.ASCENDING_NORTH, Side.NORTH);
        assertUphillSkipped(Rail.Shape.ASCENDING_SOUTH, Side.SOUTH);
    }

    private static void assertUphillSkipped(Rail.Shape shape, Side uphillSide) {
        assertEquals(uphillSide, RailShapes.ascendingSide(shape), shape + " ascendingSide");
        assertTrue(CopperSpeedListener.isUphill(shape, uphillSide), shape + " moving " + uphillSide + " is uphill");
        assertTrue(!CopperSpeedListener.shouldTrimMomentum(shape, uphillSide, false),
            shape + " moving " + uphillSide + " without braking skips trim");
    }

    private static void testDownhillFourDirectionsKeepTrim() {
        assertDownhillTrimmed(Rail.Shape.ASCENDING_EAST, Side.WEST);
        assertDownhillTrimmed(Rail.Shape.ASCENDING_WEST, Side.EAST);
        assertDownhillTrimmed(Rail.Shape.ASCENDING_NORTH, Side.SOUTH);
        assertDownhillTrimmed(Rail.Shape.ASCENDING_SOUTH, Side.NORTH);

        // Perpendicular sides on slopes are not uphill and still allow trimming
        assertTrue(!CopperSpeedListener.isUphill(Rail.Shape.ASCENDING_EAST, Side.NORTH),
            "ASCENDING_EAST moving NORTH is not uphill");
        assertTrue(CopperSpeedListener.shouldTrimMomentum(Rail.Shape.ASCENDING_EAST, Side.NORTH, false),
            "ASCENDING_EAST moving NORTH keeps trim");
        assertTrue(!CopperSpeedListener.isUphill(Rail.Shape.ASCENDING_NORTH, Side.EAST),
            "ASCENDING_NORTH moving EAST is not uphill");
        assertTrue(CopperSpeedListener.shouldTrimMomentum(Rail.Shape.ASCENDING_NORTH, Side.EAST, false),
            "ASCENDING_NORTH moving EAST keeps trim");
    }

    private static void assertDownhillTrimmed(Rail.Shape shape, Side downhillSide) {
        assertTrue(!CopperSpeedListener.isUphill(shape, downhillSide), shape + " moving " + downhillSide + " is downhill");
        assertTrue(CopperSpeedListener.shouldTrimMomentum(shape, downhillSide, false),
            shape + " moving " + downhillSide + " keeps trim");
    }

    private static void testFlatAndCurvedRailsKeepTrim() {
        Rail.Shape[] nonAscending = {
            Rail.Shape.NORTH_SOUTH,
            Rail.Shape.EAST_WEST,
            Rail.Shape.NORTH_EAST,
            Rail.Shape.NORTH_WEST,
            Rail.Shape.SOUTH_EAST,
            Rail.Shape.SOUTH_WEST
        };
        for (Rail.Shape shape : nonAscending) {
            assertEquals(null, RailShapes.ascendingSide(shape), shape + " has no ascendingSide");
            for (Side side : Side.values()) {
                assertTrue(!CopperSpeedListener.isUphill(shape, side), shape + " moving " + side + " is not uphill");
                assertTrue(CopperSpeedListener.shouldTrimMomentum(shape, side, false),
                    shape + " moving " + side + " without braking keeps trim");
                assertTrue(CopperSpeedListener.shouldTrimMomentum(shape, side, true),
                    shape + " moving " + side + " with braking keeps trim");
            }
        }
    }

    private static void testBrakingAlwaysKeepsTrimIncludingUphill() {
        // Explicit four-direction uphill check when braking = true
        assertTrue(CopperSpeedListener.shouldTrimMomentum(Rail.Shape.ASCENDING_EAST, Side.EAST, true),
            "ASCENDING_EAST uphill with braking keeps trim");
        assertTrue(CopperSpeedListener.shouldTrimMomentum(Rail.Shape.ASCENDING_WEST, Side.WEST, true),
            "ASCENDING_WEST uphill with braking keeps trim");
        assertTrue(CopperSpeedListener.shouldTrimMomentum(Rail.Shape.ASCENDING_NORTH, Side.NORTH, true),
            "ASCENDING_NORTH uphill with braking keeps trim");
        assertTrue(CopperSpeedListener.shouldTrimMomentum(Rail.Shape.ASCENDING_SOUTH, Side.SOUTH, true),
            "ASCENDING_SOUTH uphill with braking keeps trim");

        // Exhaustive check across all shapes and sides when braking = true
        for (Rail.Shape shape : Rail.Shape.values()) {
            for (Side side : Side.values()) {
                assertTrue(CopperSpeedListener.shouldTrimMomentum(shape, side, true),
                    shape + " moving " + side + " with braking must always trim");
            }
        }
    }

    private static void testNullSafetyDefaultsToTrim() {
        assertEquals(null, RailShapes.ascendingSide(null), "null shape ascendingSide is null");
        assertTrue(!CopperSpeedListener.isUphill(null, Side.EAST), "null shape is not uphill");
        assertTrue(!CopperSpeedListener.isUphill(Rail.Shape.ASCENDING_EAST, null), "null out is not uphill");
        assertTrue(!CopperSpeedListener.isUphill(null, null), "null shape and out is not uphill");

        assertTrue(CopperSpeedListener.shouldTrimMomentum(null, Side.EAST, false), "null shape defaults to trim");
        assertTrue(CopperSpeedListener.shouldTrimMomentum(Rail.Shape.ASCENDING_EAST, null, false), "null out defaults to trim");
        assertTrue(CopperSpeedListener.shouldTrimMomentum(null, null, false), "null shape and out defaults to trim");
        assertTrue(CopperSpeedListener.shouldTrimMomentum(null, null, true), "null shape and out with braking trims");
    }

    private static void testAscendingSideConsistencyWithRailShapes() {
        for (Rail.Shape shape : Rail.Shape.values()) {
            Side asc = RailShapes.ascendingSide(shape);
            assertEquals(RailShapes.isAscending(shape), asc != null,
                shape + " ascendingSide presence matches isAscending");
            if (asc != null) {
                assertTrue(RailShapes.joins(shape, asc), shape + " joins its ascending side " + asc);
                assertTrue(RailShapes.joins(shape, asc.opposite()),
                    shape + " joins its descending side " + asc.opposite());
            }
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
