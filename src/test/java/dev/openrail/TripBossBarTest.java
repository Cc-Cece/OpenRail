package dev.openrail;

import java.util.UUID;

import org.bukkit.boss.BarColor;

/**
 * Unit tests for BossBar ETA formatting, displacement-based horizontal speed calculation and sampling,
 * effective speed resolution, progress clamping, warning color threshold, and smooth fallback decrement logic.
 */
public final class TripBossBarTest {

    private static final double EPS = 1e-6;
    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("formatDurationUnderMinute", TripBossBarTest::testFormatDurationUnderMinute);
        run("formatDurationMinutesAndHours", TripBossBarTest::testFormatDurationMinutesAndHours);
        run("displacementSpeedBps", TripBossBarTest::testDisplacementSpeedBps);
        run("sessionSpeedSamplingLifecycle", TripBossBarTest::testSessionSpeedSamplingLifecycle);
        run("formatSpeedOneDecimalAndEdgeCases", TripBossBarTest::testFormatSpeedOneDecimalAndEdgeCases);
        run("formatTitleExamplesAndEdgeCases", TripBossBarTest::testFormatTitleExamplesAndEdgeCases);
        run("computeProgressClamping", TripBossBarTest::testComputeProgressClamping);
        run("selectColorWarningThreshold", TripBossBarTest::testSelectColorWarningThreshold);
        run("resolveEffectiveSpeedBps", TripBossBarTest::testResolveEffectiveSpeedBps);
        run("resolveEffectiveSpeedBpsWithBoundSpeed", TripBossBarTest::testResolveEffectiveSpeedBpsWithBoundSpeed);
        run("estimateSecondsAvoidsDivZero", TripBossBarTest::testEstimateSecondsAvoidsDivZero);
        run("decrementRemainingNeverNegative", TripBossBarTest::testDecrementRemainingNeverNegative);
        run("selectDisplayedSpeedBpsPluginVsVanilla", TripBossBarTest::testSelectDisplayedSpeedBpsPluginVsVanilla);

        System.out.println("TripBossBarTest summary: " + passed + " passed, " + failed + " failed");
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

    private static void testFormatDurationUnderMinute() {
        assertEquals("0 秒", TripBossBarManager.formatDuration(0.0), "0s");
        assertEquals("0 秒", TripBossBarManager.formatDuration(-5.0), "negative clamps to 0s");
        assertEquals("0 秒", TripBossBarManager.formatDuration(Double.NaN), "NaN clamps to 0s");
        assertEquals("0 秒", TripBossBarManager.formatDuration(0.4), "0.4 rounds to 0s");
        assertEquals("1 秒", TripBossBarManager.formatDuration(0.6), "0.6 rounds to 1s");
        assertEquals("10 秒", TripBossBarManager.formatDuration(10.0), "10s");
        assertEquals("59 秒", TripBossBarManager.formatDuration(59.4), "59.4 rounds to 59s");
        assertEquals("1 分", TripBossBarManager.formatDuration(59.6), "59.6 rounds to 60s -> 1 分");
    }

    private static void testFormatDurationMinutesAndHours() {
        assertEquals("1 分", TripBossBarManager.formatDuration(60.0), "exact 1 min");
        assertEquals("1 分 1 秒", TripBossBarManager.formatDuration(61.0), "61s");
        assertEquals("2 分 30 秒", TripBossBarManager.formatDuration(150.0), "150s");
        assertEquals("59 分 59 秒", TripBossBarManager.formatDuration(3599.0), "3599s");
        assertEquals("1 小时", TripBossBarManager.formatDuration(3600.0), "exact 1 hour");
        assertEquals("1 小时 5 分", TripBossBarManager.formatDuration(3900.0), "1h 5m");
        assertEquals("1 小时 1 分 1 秒", TripBossBarManager.formatDuration(3661.0), "1h 1m 1s");
        assertEquals("1 小时 0 分 5 秒", TripBossBarManager.formatDuration(3605.0), "1h 0m 5s");
    }

    private static void testDisplacementSpeedBps() {
        // Basic displacement speed (e.g. 30 blocks in 1.0s = 30.0 b/s)
        assertClose(30.0, TripBossBarManager.displacementSpeedBps(30.0, 0.0, 1.0), "30 blocks X in 1s -> 30.0 b/s");
        assertClose(30.0, TripBossBarManager.displacementSpeedBps(0.0, -30.0, 1.0), "-30 blocks Z in 1s -> 30.0 b/s");
        assertClose(5.0, TripBossBarManager.displacementSpeedBps(3.0, 4.0, 1.0), "diagonal 3-4-5 in 1s -> 5.0 b/s");

        // dt scaling
        assertClose(30.0, TripBossBarManager.displacementSpeedBps(15.0, 0.0, 0.5), "15 blocks in 0.5s -> 30.0 b/s");
        assertClose(15.0, TripBossBarManager.displacementSpeedBps(30.0, 0.0, 2.0), "30 blocks in 2.0s -> 15.0 b/s");
        assertClose(20.0, TripBossBarManager.displacementSpeedBps(3.0, 4.0, 0.25), "5 blocks in 0.25s -> 20.0 b/s");

        // Stationary
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(0.0, 0.0, 1.0), "stationary -> 0.0");
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(-0.0, 0.0, 0.5), "negative zero stationary -> 0.0");

        // Non-positive dt
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(10.0, 0.0, 0.0), "dt=0 -> 0.0");
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(10.0, 0.0, -1.0), "negative dt -> 0.0");

        // Non-finite inputs and overflow
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(Double.NaN, 0.0, 1.0), "NaN dx -> 0.0");
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(0.0, Double.POSITIVE_INFINITY, 1.0), "Inf dz -> 0.0");
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(Double.NEGATIVE_INFINITY, 0.0, 1.0), "-Inf dx -> 0.0");
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(10.0, 0.0, Double.NaN), "NaN dt -> 0.0");
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(10.0, 0.0, Double.POSITIVE_INFINITY), "Inf dt -> 0.0");
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(Double.MAX_VALUE, Double.MAX_VALUE, 1.0), "hypot overflow -> 0.0");
        assertClose(0.0, TripBossBarManager.displacementSpeedBps(1e308, 0.0, 1e-10), "div overflow -> 0.0");
    }

    private static void testSessionSpeedSamplingLifecycle() {
        UUID worldA = new UUID(0L, 1L);
        UUID worldB = new UUID(0L, 2L);
        UUID cart1 = new UUID(0L, 10L);
        UUID cart2 = new UUID(0L, 20L);
        TripBossBarManager.Session session = new TripBossBarManager.Session(null, cart1, "alpha");

        long t0 = 1_000_000_000L;
        // First sample displays 0.0 and anchors baseline
        assertClose(0.0, session.sampleSpeedBps(worldA, 0.0, 0.0, t0), "first sample -> 0.0");

        // dt < 0.2s keeps previous displayed speed (0.0) and does NOT move baseline
        long tShort = t0 + 100_000_000L; // +0.1s
        assertClose(0.0, session.sampleSpeedBps(worldA, 1.0, 0.0, tShort), "dt=0.1s keeps previous speed");

        // Next sample at t0 + 1.0s uses original baseline (0.0, t0): 30.0 / 1.0 = 30.0 (not 29.0 / 0.9)
        long t1 = t0 + 1_000_000_000L;
        assertClose(30.0, session.sampleSpeedBps(worldA, 30.0, 0.0, t1), "dt=1.0s from original baseline -> 30.0");

        // Subsequent short interval dt < 0.2s preserves 30.0 and keeps t1 baseline
        long t1Short = t1 + 150_000_000L; // +0.15s
        assertClose(30.0, session.sampleSpeedBps(worldA, 30.0, 0.0, t1Short), "dt=0.15s keeps last speed 30.0");

        // Exact threshold dt = 0.2s updates baseline and speed: (36.0 - 30.0) / 0.2 = 30.0
        long t2 = t1 + 200_000_000L;
        assertClose(30.0, session.sampleSpeedBps(worldA, 36.0, 0.0, t2), "dt=0.2s threshold updates speed -> 30.0");

        // Stationary for 1.0s -> 0.0
        long t3 = t2 + 1_000_000_000L;
        assertClose(0.0, session.sampleSpeedBps(worldA, 36.0, 0.0, t3), "stationary -> 0.0");

        // Moving again: 10 blocks in 0.5s -> 20.0
        long t4 = t3 + 500_000_000L;
        assertClose(20.0, session.sampleSpeedBps(worldA, 36.0, 10.0, t4), "10 blocks in 0.5s -> 20.0");

        // World change resets baseline and speed to 0.0
        long t5 = t4 + 1_000_000_000L;
        assertClose(0.0, session.sampleSpeedBps(worldB, 1000.0, 1000.0, t5), "world change -> 0.0");
        long t6 = t5 + 1_000_000_000L;
        assertClose(12.0, session.sampleSpeedBps(worldB, 1012.0, 1000.0, t6), "after world change -> 12.0");

        // Cart / destination change resets baseline and speed to 0.0
        session.resetTrip(cart2, "beta");
        assertClose(0.0, session.lastDisplayedSpeedBps, "resetTrip clears displayed speed");
        long t7 = t6 + 1_000_000_000L;
        assertClose(0.0, session.sampleSpeedBps(worldB, 1050.0, 1000.0, t7), "first sample after resetTrip -> 0.0");
        long t8 = t7 + 500_000_000L;
        assertClose(10.0, session.sampleSpeedBps(worldB, 1054.0, 1003.0, t8), "diagonal 5 blocks in 0.5s -> 10.0");

        // Non-finite position or null world resets safely to 0.0
        long t9 = t8 + 1_000_000_000L;
        assertClose(0.0, session.sampleSpeedBps(worldB, Double.NaN, 1003.0, t9), "NaN position resets -> 0.0");
        long t10 = t9 + 1_000_000_000L;
        assertClose(0.0, session.sampleSpeedBps(worldB, 1060.0, 1003.0, t10), "re-anchor after NaN -> 0.0");
        long t11 = t10 + 1_000_000_000L;
        assertClose(0.0, session.sampleSpeedBps(null, 1070.0, 1003.0, t11), "null world resets -> 0.0");

        // Negative System.nanoTime() origin works cleanly
        TripBossBarManager.Session negSession = new TripBossBarManager.Session(null, cart1, "alpha");
        assertClose(0.0, negSession.sampleSpeedBps(worldA, 0.0, 0.0, -500_000_000L), "negative nanoTime first sample -> 0.0");
        assertClose(16.0, negSession.sampleSpeedBps(worldA, 16.0, 0.0, 500_000_000L), "negative-to-positive 1.0s -> 16.0");
    }

    private static void testFormatSpeedOneDecimalAndEdgeCases() {
        assertEquals("0.0 格/秒", TripBossBarManager.formatSpeed(0.0), "stationary 0.0");
        assertEquals("0.0 格/秒", TripBossBarManager.formatSpeed(-0.0), "negative zero -> 0.0");
        assertEquals("0.0 格/秒", TripBossBarManager.formatSpeed(-4.2), "negative clamps to 0.0");
        assertEquals("0.0 格/秒", TripBossBarManager.formatSpeed(Double.NaN), "NaN clamps to 0.0");
        assertEquals("0.0 格/秒", TripBossBarManager.formatSpeed(Double.POSITIVE_INFINITY), "Inf clamps to 0.0");
        assertEquals("8.0 格/秒", TripBossBarManager.formatSpeed(8.0), "exact integer speed");
        assertEquals("12.3 格/秒", TripBossBarManager.formatSpeed(12.34), "rounds down to 1 decimal");
        assertEquals("12.4 格/秒", TripBossBarManager.formatSpeed(12.36), "rounds up to 1 decimal");
    }

    private static void testFormatTitleExamplesAndEdgeCases() {
        assertEquals(
            "mulingyehua · 剩余 1240 格 · 约 2 分 30 秒 · 8.0 格/秒",
            TripBossBarManager.formatTitle("mulingyehua", 1240.0, 150.0, 8.0),
            "Prompt example format");
        assertEquals(
            "mulingyehua · 剩余 80 格 · 约 10 秒 · 12.4 格/秒",
            TripBossBarManager.formatTitle("mulingyehua", 79.6, 10.0, 12.36),
            "Under 1 minute title with 1-decimal speed");
        assertEquals(
            "中央车站 · 剩余 0 格 · 约 0 秒 · 0.0 格/秒",
            TripBossBarManager.formatTitle(" 中央车站 ", -3.2, -1.0,
                TripBossBarManager.displacementSpeedBps(0.0, 0.0, 1.0)),
            "Trim name, clamp negative blocks/time, stationary 0.0");
        assertEquals(
            "未知站点 · 剩余 12 格 · 约 2 秒 · 0.0 格/秒",
            TripBossBarManager.formatTitle("   ", 12.0, 1.5, -2.0),
            "Blank destination fallback and negative speed clamped to 0.0");
    }

    private static void testComputeProgressClamping() {
        assertClose(1.0, TripBossBarManager.computeProgress(1000.0, 1000.0), "Full at departure");
        assertClose(0.5, TripBossBarManager.computeProgress(500.0, 1000.0), "Halfway");
        assertClose(0.0, TripBossBarManager.computeProgress(0.0, 1000.0), "Empty at arrival");
        assertClose(1.0, TripBossBarManager.computeProgress(1400.0, 1000.0), "Detour clamped to 1.0");
        assertClose(0.0, TripBossBarManager.computeProgress(-10.0, 1000.0), "Negative remaining clamped to 0.0");
        assertClose(0.0, TripBossBarManager.computeProgress(100.0, 0.0), "Zero total returns 0.0");
        assertClose(0.0, TripBossBarManager.computeProgress(100.0, -50.0), "Negative total returns 0.0");
        assertClose(0.0, TripBossBarManager.computeProgress(Double.NaN, 100.0), "NaN remaining returns 0.0");
        assertClose(0.0, TripBossBarManager.computeProgress(100.0, Double.NaN), "NaN total returns 0.0");
    }

    private static void testSelectColorWarningThreshold() {
        assertEquals(BarColor.BLUE, TripBossBarManager.selectColor(120.0), "120s is BLUE");
        assertEquals(BarColor.BLUE, TripBossBarManager.selectColor(11.0), "11s is BLUE");
        assertEquals(BarColor.BLUE, TripBossBarManager.selectColor(10.6), "10.6s (displays 11s) is BLUE");
        assertEquals(BarColor.YELLOW, TripBossBarManager.selectColor(10.4), "10.4s (displays 10s) is YELLOW");
        assertEquals(BarColor.YELLOW, TripBossBarManager.selectColor(10.0), "10.0s is YELLOW");
        assertEquals(BarColor.YELLOW, TripBossBarManager.selectColor(5.0), "5s is YELLOW");
        assertEquals(BarColor.YELLOW, TripBossBarManager.selectColor(0.0), "0s is YELLOW");
        assertEquals(BarColor.BLUE, TripBossBarManager.selectColor(Double.NaN), "NaN defaults to BLUE");
    }

    private static void testResolveEffectiveSpeedBps() {
        CopperSpeedSettings copper = new CopperSpeedSettings();
        SpeedSettings defaultSpeed = new SpeedSettings(copper, 8.0, 0.0, 8.0, true);
        SpeedSettings fastCapped = new SpeedSettings(copper, 12.0, 14.0, 8.0, true);

        // No active [speed] limit -> cruise speed
        assertClose(8.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, null), "Default cruise");
        assertClose(12.0, TripBossBarManager.resolveEffectiveSpeedBps(fastCapped, null), "Custom cruise");

        // Active [speed] limit respected & capped by global max-speed
        assertClose(16.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 16.0), "Active sign 16 b/s");
        assertClose(4.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 4.0), "Active slow sign 4 b/s");
        assertClose(14.0, TripBossBarManager.resolveEffectiveSpeedBps(fastCapped, 20.0), "Capped by max-speed");

        // Zero, negative, NaN, or ultra-low speed falls back to cruise speed (never div-by-zero)
        assertClose(8.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 0.0), "Zero limit -> cruise");
        assertClose(8.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, -3.0), "Negative limit -> cruise");
        assertClose(8.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 0.05), "Near-zero limit -> cruise");
        assertClose(12.0, TripBossBarManager.resolveEffectiveSpeedBps(fastCapped, Double.NaN), "NaN limit -> cruise");
        assertClose(8.0, TripBossBarManager.resolveEffectiveSpeedBps(null, null), "Null settings -> vanilla 8 b/s");
    }

    private static void testResolveEffectiveSpeedBpsWithBoundSpeed() {
        CopperSpeedSettings copper = new CopperSpeedSettings();
        SpeedSettings defaultSpeed = new SpeedSettings(copper, 8.0, 0.0, 8.0, true);
        SpeedSettings cappedSpeed = new SpeedSettings(copper, 8.0, 16.0, 8.0, true);

        // Bound speed overrides both [speed] sign and cruise speed
        assertClose(20.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, null, 20.0), "Bound 20 over cruise 8");
        assertClose(5.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, null, 5.0), "Bound 5 under cruise 8");
        assertClose(10.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 30.0, 10.0), "Bound 10 overrides sign 30");
        assertClose(30.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 10.0, 30.0), "Bound 30 overrides sign 10");

        // Respects global max-speed cap when configured
        assertClose(16.0, TripBossBarManager.resolveEffectiveSpeedBps(cappedSpeed, 10.0, 25.0), "Bound 25 capped by max-speed 16");
        assertClose(10.0, TripBossBarManager.resolveEffectiveSpeedBps(cappedSpeed, 20.0, 10.0), "Bound 10 under max-speed 16");

        // Null or invalid bound speed falls back to sign / cruise
        assertClose(15.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 15.0, null), "Null bound -> sign 15");
        assertClose(8.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, null, null), "Null bound & sign -> cruise 8");
        assertClose(15.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 15.0, 0.0), "Invalid 0 bound -> sign 15");
        assertClose(8.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, null, Double.NaN), "NaN bound -> cruise 8");

        // ETA uses bound speed directly
        double fastEta = TripBossBarManager.estimateSeconds(
            600.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 10.0, 20.0), 8.0);
        assertClose(30.0, fastEta, "600 blocks at bound 20 b/s -> 30s");
        double slowEta = TripBossBarManager.estimateSeconds(
            600.0, TripBossBarManager.resolveEffectiveSpeedBps(defaultSpeed, 30.0, 5.0), 8.0);
        assertClose(120.0, slowEta, "600 blocks at bound 5 b/s -> 120s");
    }

    private static void testEstimateSecondsAvoidsDivZero() {
        assertClose(155.0, TripBossBarManager.estimateSeconds(1240.0, 8.0, 8.0), "1240 / 8 = 155s");
        assertClose(100.0, TripBossBarManager.estimateSeconds(1200.0, 12.0, 8.0), "1200 / 12 = 100s");
        assertClose(100.0, TripBossBarManager.estimateSeconds(800.0, 0.0, 8.0), "Zero speed uses cruise fallback");
        assertClose(100.0, TripBossBarManager.estimateSeconds(800.0, 0.01, 8.0), "Ultra-low speed uses cruise fallback");
        assertClose(100.0, TripBossBarManager.estimateSeconds(800.0, -5.0, 8.0), "Negative speed uses cruise fallback");
        assertClose(100.0, TripBossBarManager.estimateSeconds(800.0, 0.0, 0.0), "Both zero uses vanilla 8 b/s");
        assertClose(0.0, TripBossBarManager.estimateSeconds(0.0, 8.0, 8.0), "0 blocks -> 0s");
        assertClose(0.0, TripBossBarManager.estimateSeconds(-10.0, 8.0, 8.0), "Negative blocks -> 0s");
        assertClose(0.0, TripBossBarManager.estimateSeconds(Double.NaN, 8.0, 8.0), "NaN blocks -> 0s");
    }

    private static void testDecrementRemainingNeverNegative() {
        assertClose(92.0, TripBossBarManager.decrementRemaining(100.0, 8.0), "100 - 8 = 92");
        assertClose(0.0, TripBossBarManager.decrementRemaining(5.0, 8.0), "Clamps to 0 instead of negative");
        assertClose(100.0, TripBossBarManager.decrementRemaining(100.0, -4.0), "Negative move ignored");
        assertClose(100.0, TripBossBarManager.decrementRemaining(100.0, Double.NaN), "NaN move ignored");
        assertClose(0.0, TripBossBarManager.decrementRemaining(-1.0, 3.0), "Negative cached clamps to 0");
    }

    private static void testSelectDisplayedSpeedBpsPluginVsVanilla() {
        // Plugin mode uses the constant-speed scalar parameter directly when available
        assertClose(20.0, TripBossBarManager.selectDisplayedSpeedBps(SpeedMode.PLUGIN, 20.0, 7.8),
            "Plugin mode prefers constant-speed parameter");
        assertClose(0.0, TripBossBarManager.selectDisplayedSpeedBps(SpeedMode.PLUGIN, 0.0, 4.2),
            "Plugin mode displays exact 0.0 when stopped");
        assertClose(0.0, TripBossBarManager.selectDisplayedSpeedBps(SpeedMode.PLUGIN, -2.0, 4.2),
            "Plugin mode clamps negative controlled speed to 0.0");

        // Plugin mode falls back to displacement sample when cart is not tracked or non-finite
        assertClose(7.8, TripBossBarManager.selectDisplayedSpeedBps(SpeedMode.PLUGIN, null, 7.8),
            "Plugin mode falls back to sampled speed when null");
        assertClose(7.8, TripBossBarManager.selectDisplayedSpeedBps(SpeedMode.PLUGIN, Double.NaN, 7.8),
            "Plugin mode falls back to sampled speed when NaN");

        // Vanilla mode always uses displacement-sampled speed and ignores constant-speed value
        assertClose(7.8, TripBossBarManager.selectDisplayedSpeedBps(SpeedMode.VANILLA, 20.0, 7.8),
            "Vanilla mode ignores constant-speed parameter");
        assertClose(0.0, TripBossBarManager.selectDisplayedSpeedBps(SpeedMode.VANILLA, 20.0, -1.0),
            "Vanilla mode clamps negative sampled speed to 0.0");
        assertClose(0.0, TripBossBarManager.selectDisplayedSpeedBps(null, 20.0, Double.NaN),
            "Null mode + NaN sampled speed -> 0.0");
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
}
