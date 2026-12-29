package dev.openrail;

import java.util.List;

/** Unit tests for [dest] sign line-3 free+speed options and canonical line formatting (sneak-edit). */
public final class DestSignEditTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("legacyFormats", DestSignEditTest::testLegacy);
        run("freeAndSpeedCombos", DestSignEditTest::testCombos);
        run("invalidOptions", DestSignEditTest::testInvalid);
        run("formatRoundTrip", DestSignEditTest::testRoundTrip);
        System.out.println("DestSignEditTest summary: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            throw new AssertionError(failed + " test(s) failed");
        }
    }

    private static void testLegacy() {
        DestSign s = DestSign.parse(List.of("[dest]", "工业区", "", "")).orElseThrow();
        check(!s.free() && s.boundSpeedBps() == null && s.routeMode() == RouteMode.NORMAL, "blank legacy");
        s = DestSign.parse(List.of("[dest]", "工业区", "free", "p")).orElseThrow();
        check(s.free() && s.boundSpeedBps() == null && s.routeMode() == RouteMode.P, "free legacy");
    }

    private static void testCombos() {
        DestSign s = DestSign.parse(List.of("[dest]", "工业区", "free 30", "p-direct")).orElseThrow();
        check(s.free() && s.boundSpeedBps() == 30.0, "free 30");
        s = DestSign.parse(List.of("[dest]", "工业区", "15", "auto")).orElseThrow();
        check(!s.free() && s.boundSpeedBps() == 15.0, "speed only");
        s = DestSign.parse(List.of("[dest]", "工业区", "8 free", "")).orElseThrow();
        check(s.free() && s.boundSpeedBps() == 8.0, "speed free order");
    }

    private static void testInvalid() {
        check(DestSign.parse(List.of("[dest]", "工业区", "fast", "")).isEmpty(), "bad token rejected");
        check(DestSign.parse(List.of("[dest]", "工业区", "99", "")).isEmpty(), "out of range rejected");
        check(DestSign.parse(List.of("[dest]", "工业区", "free free", "")).isEmpty(), "dup free rejected");
        DestSign.ReadResult r = DestSign.parseResult(List.of("[dest]", "工业区", "free 99", "p"));
        check(r.invalidOptionsRaw() != null && r.rawFree(), "raw free kept for permission check");
    }

    private static void testRoundTrip() {
        List<String> lines = DestSign.formatLines("工业区", true, 30.0, RouteMode.P_NETHER);
        check(lines.equals(List.of("[dest]", "工业区", "free 30", "p-nether")), "canonical lines " + lines);
        DestSign s = DestSign.parse(lines).orElseThrow();
        check(s.free() && s.boundSpeedBps() == 30.0 && s.routeMode() == RouteMode.P_NETHER, "round trip");
        check(DestSign.formatOptionsLine(false, null).isEmpty(), "empty options");
    }

    private static void run(String name, Runnable test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable t) {
            failed++;
            System.out.println("FAIL " + name + ": " + t.getMessage());
        }
    }

    private static void check(boolean cond, String label) {
        if (!cond) {
            throw new AssertionError(label);
        }
    }
}
