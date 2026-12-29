package dev.openrail;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Unit tests for {@link BoundCartCollisionListener}: collision-cancellation pure predicate across
 * bound/normal cart and passenger combinations, toggle off behavior, and boolean config parsing.
 */
public final class BoundCartCollisionTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("collisionSuppressionWhenEnabled", BoundCartCollisionTest::testCollisionSuppressionWhenEnabled);
        run("collisionSuppressionWhenDisabled", BoundCartCollisionTest::testCollisionSuppressionWhenDisabled);
        run("configToggleParsingAndFaultTolerance", BoundCartCollisionTest::testConfigToggleParsing);

        System.out.println("BoundCartCollisionTest summary: " + passed + " passed, " + failed + " failed");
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

    private static void testCollisionSuppressionWhenEnabled() {
        // Bound cart hits mob / player / other entity
        assertTrue(BoundCartCollisionListener.shouldCancelEntityCollision(true, true, false, false),
            "bound cart vs mob/player cancels collision");

        // Two bound carts passing head-on or overtaking
        assertTrue(BoundCartCollisionListener.shouldCancelEntityCollision(true, true, true, false),
            "bound cart vs bound cart cancels collision");

        // Normal cart collides with bound cart (symmetric protection so normal cart isn't pushed and bound cart isn't stopped)
        assertTrue(BoundCartCollisionListener.shouldCancelEntityCollision(true, false, true, false),
            "normal cart vs bound cart cancels collision");

        // Normal cart overlaps a player currently riding a bound cart
        assertTrue(BoundCartCollisionListener.shouldCancelEntityCollision(true, false, false, true),
            "normal cart vs passenger of bound cart cancels collision");

        // Bound cart vs passenger of another bound cart
        assertTrue(BoundCartCollisionListener.shouldCancelEntityCollision(true, true, false, true),
            "bound cart vs passenger of bound cart cancels collision");

        // Normal cart vs normal cart, mob, or player -> collision unchanged
        assertTrue(!BoundCartCollisionListener.shouldCancelEntityCollision(true, false, false, false),
            "normal cart vs normal entity preserves vanilla collision");
    }

    private static void testCollisionSuppressionWhenDisabled() {
        boolean[] flags = {false, true};
        for (boolean vBound : flags) {
            for (boolean eBound : flags) {
                for (boolean eRidingBound : flags) {
                    assertTrue(!BoundCartCollisionListener.shouldCancelEntityCollision(false, vBound, eBound, eRidingBound),
                        "disabled toggle never cancels collision (" + vBound + "," + eBound + "," + eRidingBound + ")");
                }
            }
        }
    }

    private static void testConfigToggleParsing() {
        CapturingLogger silentLog = new CapturingLogger();
        assertTrue(BoundCartCollisionListener.parseEnabled(null, BoundCartCollisionListener.CONFIG_PATH, true, silentLog.logger),
            "null uses default true");
        assertTrue(!BoundCartCollisionListener.parseEnabled(null, BoundCartCollisionListener.CONFIG_PATH, false, silentLog.logger),
            "null uses default false");
        assertTrue(BoundCartCollisionListener.parseEnabled(Boolean.TRUE, BoundCartCollisionListener.CONFIG_PATH, false, silentLog.logger),
            "Boolean.TRUE -> true");
        assertTrue(!BoundCartCollisionListener.parseEnabled(Boolean.FALSE, BoundCartCollisionListener.CONFIG_PATH, true, silentLog.logger),
            "Boolean.FALSE -> false");
        assertTrue(BoundCartCollisionListener.parseEnabled("true", BoundCartCollisionListener.CONFIG_PATH, false, silentLog.logger),
            "\"true\" -> true");
        assertTrue(!BoundCartCollisionListener.parseEnabled("  FALSE  ", BoundCartCollisionListener.CONFIG_PATH, true, silentLog.logger),
            "\"  FALSE  \" -> false");
        assertEquals(0, silentLog.warnings.size(), "valid values should not warn");

        CapturingLogger warnLog = new CapturingLogger();
        assertTrue(BoundCartCollisionListener.parseEnabled("yes", BoundCartCollisionListener.CONFIG_PATH, true, warnLog.logger),
            "invalid string \"yes\" falls back to default true");
        assertTrue(BoundCartCollisionListener.parseEnabled(123, BoundCartCollisionListener.CONFIG_PATH, true, warnLog.logger),
            "invalid number falls back to default true");
        assertTrue(!BoundCartCollisionListener.parseEnabled(List.of("true"), BoundCartCollisionListener.CONFIG_PATH, false, warnLog.logger),
            "invalid list falls back to default false");
        assertEquals(3, warnLog.warnings.size(), "3 invalid toggle values should log 3 warnings");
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
