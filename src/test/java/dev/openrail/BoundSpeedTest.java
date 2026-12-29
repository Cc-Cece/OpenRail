package dev.openrail;

/**
 * Unit tests for minecart bound speed priority, safety layer precedence, speed range validation,
 * pricing multipliers, and canonical speed formatting.
 */
public final class BoundSpeedTest {

    private static final double EPS = 1e-6;
    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("prioritySafetyOverBoundSpeed", BoundSpeedTest::testPrioritySafetyOverBoundSpeed);
        run("priorityBoundSpeedOverSignAndCopperAndCruise", BoundSpeedTest::testPriorityBoundSpeedOverSignAndCopperAndCruise);
        run("priorityWithoutBoundSpeedUnchanged", BoundSpeedTest::testPriorityWithoutBoundSpeedUnchanged);
        run("globalMaxSpeedCap", BoundSpeedTest::testGlobalMaxSpeedCap);
        run("boundSpeedValidationAndFormatting", BoundSpeedTest::testBoundSpeedValidationAndFormatting);
        run("pricingFastSlowNormal", BoundSpeedTest::testPricingFastSlowNormal);

        System.out.println("BoundSpeedTest summary: " + passed + " passed, " + failed + " failed");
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

    private static void testPrioritySafetyOverBoundSpeed() {
        CopperSpeedSettings copper = new CopperSpeedSettings();
        SpeedSettings speed = new SpeedSettings(copper, 8.0, 0.0, 8.0, true);

        // Straight track: bound 30 runs at 30 b/s (1.5 b/t)
        assertClose(1.5, CopperSpeedListener.resolveTargetBpt(speed, 1.0, 10.0, 30.0, false, null),
            "Straight track bound 30 -> 1.5 b/t");

        // Curve/junction ahead: safety curve cap (8 b/s = 0.4 b/t) beats bound 30
        assertClose(0.4, CopperSpeedListener.resolveTargetBpt(speed, 1.0, 10.0, 30.0, true, null),
            "Curve cap beats bound 30 -> 0.4 b/t");

        // Slow bound speed (5 b/s = 0.25 b/t) on curve stays 5 b/s (never sped up to curve cap 8 b/s)
        assertClose(0.25, CopperSpeedListener.resolveTargetBpt(speed, 2.0, 30.0, 5.0, true, null),
            "Slow bound 5 stays 0.25 b/t on curve");

        // Destination arrival braking beats bound 30 and curve cap
        assertClose(0.15, CopperSpeedListener.resolveTargetBpt(speed, 2.0, 30.0, 30.0, true, 0.15),
            "Arrival braking beats curve cap and bound 30 -> 0.15 b/t");
        assertClose(0.18, CopperSpeedListener.resolveTargetBpt(speed, 1.0, null, 20.0, false, 0.18),
            "Arrival braking beats straight bound 20 -> 0.18 b/t");

        // Slow bound speed (2 b/s = 0.10 b/t) during final braking (brakeCap 0.12 b/t) stays 0.10 b/t
        assertClose(0.10, CopperSpeedListener.resolveTargetBpt(speed, 1.0, null, 2.0, false, 0.12),
            "Slow bound 2 never sped up by approach floor -> 0.10 b/t");
    }

    private static void testPriorityBoundSpeedOverSignAndCopperAndCruise() {
        CopperSpeedSettings copper = new CopperSpeedSettings();
        SpeedSettings speed = new SpeedSettings(copper, 8.0, 0.0, 8.0, true);

        // Spec examples: [speed] 30 + bound 10 -> 10; [speed] 10 + bound 30 -> 30
        assertClose(10.0, speed.effectiveSpeedBps(1.0, 30.0, 10.0), "Sign 30 + bound 10 -> 10");
        assertClose(30.0, speed.effectiveSpeedBps(1.0, 10.0, 30.0), "Sign 10 + bound 30 -> 30");
        assertClose(10.0, speed.effectiveSpeedBps(OxidationState.UNOXIDIZED, 30.0, 10.0),
            "OxidationState overload: sign 30 + bound 10 -> 10");
        assertClose(30.0, speed.effectiveSpeedBps(OxidationState.UNOXIDIZED, 10.0, 30.0),
            "OxidationState overload: sign 10 + bound 30 -> 30");

        // Bound speed overrides copper acceleration (unoxidized copper = 16 b/s) and cruise (8 b/s)
        assertClose(5.0, speed.effectiveSpeedBps(2.0, null, 5.0), "Copper 16 + bound 5 -> 5");
        assertClose(5.0, speed.effectiveSpeedBps(OxidationState.UNOXIDIZED, null, 5.0),
            "Unoxidized copper + bound 5 -> 5");
        assertClose(25.0, speed.effectiveSpeedBps(1.0, null, 25.0), "Cruise 8 + bound 25 -> 25");

        // Straight track b/t check through CopperSpeedListener.resolveTargetBpt
        assertClose(0.5, CopperSpeedListener.resolveTargetBpt(speed, 2.0, 30.0, 10.0, false, null),
            "resolveTargetBpt sign 30 + copper 16 + bound 10 -> 0.5 b/t (10 b/s)");
        assertClose(1.5, CopperSpeedListener.resolveTargetBpt(speed, 1.0, 10.0, 30.0, false, null),
            "resolveTargetBpt sign 10 + bound 30 -> 1.5 b/t (30 b/s)");
    }

    private static void testPriorityWithoutBoundSpeedUnchanged() {
        CopperSpeedSettings copper = new CopperSpeedSettings();
        SpeedSettings defaultSpeed = new SpeedSettings(copper, 8.0, 0.0, 8.0, true);
        SpeedSettings fastCruise = new SpeedSettings(copper, 12.0, 0.0, 8.0, true);

        // No bound speed, active [speed] sign -> sign wins over copper and cruise
        assertClose(12.0, defaultSpeed.effectiveSpeedBps(2.0, 12.0, null), "No bound, sign 12 overrides copper 16");
        assertClose(20.0, defaultSpeed.effectiveSpeedBps(1.0, 20.0, null), "No bound, sign 20 overrides cruise 8");
        assertClose(6.0, fastCruise.effectiveSpeedBps(1.0, 6.0, null), "No bound, sign 6 overrides cruise 12");

        // No bound speed, no sign -> max(cruise, copper)
        assertClose(8.0, defaultSpeed.effectiveSpeedBps(1.0, null, null), "Plain track -> cruise 8");
        assertClose(16.0, defaultSpeed.effectiveSpeedBps(2.0, null, null), "Unoxidized copper -> 16");
        assertClose(16.0, defaultSpeed.effectiveSpeedBps(OxidationState.UNOXIDIZED, null, null),
            "OxidationState unoxidized -> 16");
        assertClose(12.0, fastCruise.effectiveSpeedBps(OxidationState.OXIDIZED, null, null),
            "Cruise 12 > oxidized copper 8.8 -> 12");
    }

    private static void testGlobalMaxSpeedCap() {
        CopperSpeedSettings copper = new CopperSpeedSettings();
        SpeedSettings capped = new SpeedSettings(copper, 8.0, 16.0, 8.0, true);

        assertClose(16.0, capped.effectiveSpeedBps(1.0, null, 25.0), "Global max-speed 16 caps bound 25");
        assertClose(10.0, capped.effectiveSpeedBps(1.0, 30.0, 10.0), "Bound 10 under global max-speed 16");
        assertClose(16.0, capped.effectiveSpeedBps(1.0, 20.0, null), "Global max-speed 16 caps sign 20");
    }

    private static void testBoundSpeedValidationAndFormatting() {
        assertTrue(!SpeedSettings.isValidBoundSpeed(null), "null invalid");
        assertTrue(!SpeedSettings.isValidBoundSpeed(Double.NaN), "NaN invalid");
        assertTrue(!SpeedSettings.isValidBoundSpeed(Double.POSITIVE_INFINITY), "Inf invalid");
        assertTrue(!SpeedSettings.isValidBoundSpeed(1.99), "1.99 < 2 invalid");
        assertTrue(!SpeedSettings.isValidBoundSpeed(30.01), "30.01 > 30 invalid");
        assertTrue(SpeedSettings.isValidBoundSpeed(2.0), "2.0 valid");
        assertTrue(SpeedSettings.isValidBoundSpeed(8.0), "8.0 valid");
        assertTrue(SpeedSettings.isValidBoundSpeed(30.0), "30.0 valid");

        // Canonical formatting guarantees identical lore for equivalent numeric values (e.g. 20 and 20.0)
        assertEquals("20", BoundMinecartItem.formatSpeed(20.0), "20.0 -> 20");
        assertEquals("20", BoundMinecartItem.formatSpeed(DestCommand.parseSpeed("20.00").value()), "20.00 -> 20");
        assertEquals("12.5", BoundMinecartItem.formatSpeed(12.5), "12.5 -> 12.5");
        assertEquals("2", BoundMinecartItem.formatSpeed(2.0), "2.0 -> 2");
        assertEquals("30", BoundMinecartItem.formatSpeed(30.0), "30.0 -> 30");
    }

    private static void testPricingFastSlowNormal() {
        // Default config: fare=5, cruise=8, fast=2.0, slow=0.5
        assertClose(5.0, EconomyService.calculateUnitFare(5.0, null, 8.0, 2.0, 0.5), "Normal -> 5");
        assertClose(10.0, EconomyService.calculateUnitFare(5.0, 15.0, 8.0, 2.0, 0.5), "Fast -> 10");
        assertClose(3.0, EconomyService.calculateUnitFare(5.0, 8.0, 8.0, 2.0, 0.5), "Cruise-equal slow -> 3");
        assertClose(3.0, EconomyService.calculateUnitFare(5.0, 5.0, 8.0, 2.0, 0.5), "Slow -> 3");

        // Ceil check for odd/even/decimal fares
        assertClose(4.0, EconomyService.calculateUnitFare(7.0, 4.0, 8.0, 2.0, 0.5), "ceil(3.5) -> 4");
        assertClose(3.0, EconomyService.calculateUnitFare(6.0, 4.0, 8.0, 2.0, 0.5), "ceil(3.0) -> 3");
        assertClose(2.0, EconomyService.calculateUnitFare(2.5, 4.0, 8.0, 2.0, 0.5), "ceil(1.25) -> 2");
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
