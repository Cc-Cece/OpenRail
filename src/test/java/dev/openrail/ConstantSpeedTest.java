package dev.openrail;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.bukkit.block.data.Rail;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.util.Vector;

/**
 * Unit tests for plugin constant-speed mode ({@link SpeedMode}, {@link SpeedSettings},
 * {@link ConstantSpeedController}, and {@link CopperSpeedListener#resolveTargetBps}):
 * <ul>
 *   <li>acceleration and deceleration smoothly approaching target speeds from 0</li>
 *   <li>target speed priority (safety braking &amp; curve cap &gt; bound speed &gt; [speed] sign &gt; cruise/copper)</li>
 *   <li>kinematic braking distance v^2/(2a) and discrete-tick non-overshooting trajectories</li>
 *   <li>velocity calibration for ridden (0.75) vs empty (1.0) carts, slopes, unpowered powered rails, and curves</li>
 *   <li>rail direction tracking across curves and mid-block junction switches</li>
 *   <li>vanilla mode non-takeover and normal (unbound) cart isolation</li>
 * </ul>
 */
public final class ConstantSpeedTest {

    private static final double EPS = 1e-6;
    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("speedModeParsingAndFallbacks", ConstantSpeedTest::testSpeedModeParsingAndFallbacks);
        run("accelerationDecelerationConfigValidation", ConstantSpeedTest::testAccelerationDecelerationConfigValidation);
        run("accelerationAndDecelerationApproachTarget", ConstantSpeedTest::testAccelerationAndDecelerationApproachTarget);
        run("targetSpeedPriority", ConstantSpeedTest::testTargetSpeedPriority);
        run("brakingDistanceAndTrajectorySimulation", ConstantSpeedTest::testBrakingDistanceAndTrajectorySimulation);
        run("velocityCalibrationRiddenEmptySlopesAndUnpoweredRail", ConstantSpeedTest::testVelocityCalibration);
        run("trackDirectionTransitionsAndJunctionSwitching", ConstantSpeedTest::testTrackDirectionTransitions);
        run("vanillaModeDoesNotTakeOverAndNormalCartUntouched", ConstantSpeedTest::testVanillaModeAndNormalCartIsolation);

        System.out.println("ConstantSpeedTest summary: " + passed + " passed, " + failed + " failed");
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

    private static void testSpeedModeParsingAndFallbacks() {
        CapturingLogger silentLog = new CapturingLogger();
        assertEquals(SpeedMode.PLUGIN, SpeedMode.parse((String) null, silentLog.logger), "null defaults to PLUGIN");
        assertEquals(SpeedMode.PLUGIN, SpeedMode.parse("plugin", silentLog.logger), "plugin -> PLUGIN");
        assertEquals(SpeedMode.PLUGIN, SpeedMode.parse("  PLUGIN  ", silentLog.logger), "case-insensitive PLUGIN");
        assertEquals(SpeedMode.VANILLA, SpeedMode.parse("vanilla", silentLog.logger), "vanilla -> VANILLA");
        assertEquals(SpeedMode.VANILLA, SpeedMode.parse("  Vanilla ", silentLog.logger), "case-insensitive VANILLA");
        assertEquals(0, silentLog.warnings.size(), "valid speed-mode values emit no warnings");

        YamlConfiguration cfgMissing = new YamlConfiguration();
        assertEquals(SpeedMode.PLUGIN, SpeedMode.read(cfgMissing, silentLog.logger), "missing key -> PLUGIN");
        YamlConfiguration cfgVanilla = new YamlConfiguration();
        cfgVanilla.set("speed-mode", "vanilla");
        assertEquals(SpeedMode.VANILLA, SpeedMode.read(cfgVanilla, silentLog.logger), "config speed-mode: vanilla");
        assertEquals(0, silentLog.warnings.size(), "missing or valid config emits no warnings");

        CapturingLogger warnLog = new CapturingLogger();
        assertEquals(SpeedMode.PLUGIN, SpeedMode.parse("auto", warnLog.logger), "unknown string falls back to PLUGIN");
        assertEquals(SpeedMode.PLUGIN, SpeedMode.parse("", warnLog.logger), "blank string falls back to PLUGIN");
        assertEquals(SpeedMode.PLUGIN, SpeedMode.parse(123, warnLog.logger), "number falls back to PLUGIN");
        assertEquals(SpeedMode.PLUGIN, SpeedMode.parse(Boolean.TRUE, warnLog.logger), "boolean falls back to PLUGIN");
        assertEquals(4, warnLog.warnings.size(), "4 invalid speed-mode values log 4 warnings");
    }

    private static void testAccelerationDecelerationConfigValidation() {
        CopperSpeedSettings copper = new CopperSpeedSettings();

        // Missing keys default to 4.0 / 4.0 and PLUGIN mode
        CapturingLogger silentLog = new CapturingLogger();
        YamlConfiguration emptyCfg = new YamlConfiguration();
        SpeedSettings defaults = SpeedSettings.load(copper, emptyCfg.getConfigurationSection("speed"), null,
            SpeedMode.read(emptyCfg, silentLog.logger), silentLog.logger);
        assertEquals(SpeedMode.PLUGIN, defaults.speedMode(), "default speed-mode is PLUGIN");
        assertClose(4.0, defaults.accelerationBps2(), "default acceleration = 4.0");
        assertClose(4.0, defaults.decelerationBps2(), "default deceleration = 4.0");
        assertEquals(0, silentLog.warnings.size(), "defaults emit no warnings");

        // Custom valid values (numeric and numeric string)
        YamlConfiguration customCfg = new YamlConfiguration();
        customCfg.set("speed-mode", "vanilla");
        customCfg.set("speed.acceleration", 6.5);
        customCfg.set("speed.deceleration", "2.5");
        SpeedSettings custom = SpeedSettings.load(copper, customCfg.getConfigurationSection("speed"), null,
            SpeedMode.read(customCfg, silentLog.logger), silentLog.logger);
        assertEquals(SpeedMode.VANILLA, custom.speedMode(), "custom speed-mode = VANILLA");
        assertClose(6.5, custom.accelerationBps2(), "custom acceleration = 6.5");
        assertClose(2.5, custom.decelerationBps2(), "custom deceleration = 2.5");
        assertEquals(0, silentLog.warnings.size(), "valid custom values emit no warnings");

        // Invalid values warn and fall back to 4.0
        CapturingLogger warnLog = new CapturingLogger();
        YamlConfiguration badCfg = new YamlConfiguration();
        badCfg.set("speed.acceleration", 0.0);
        badCfg.set("speed.deceleration", -4.0);
        SpeedSettings bad1 = SpeedSettings.load(copper, badCfg.getConfigurationSection("speed"), null,
            SpeedMode.PLUGIN, warnLog.logger);
        assertClose(4.0, bad1.accelerationBps2(), "zero acceleration falls back to 4.0");
        assertClose(4.0, bad1.decelerationBps2(), "negative deceleration falls back to 4.0");

        YamlConfiguration badCfg2 = new YamlConfiguration();
        badCfg2.set("speed.acceleration", "fast");
        badCfg2.set("speed.deceleration", 9999.0);
        SpeedSettings bad2 = SpeedSettings.load(copper, badCfg2.getConfigurationSection("speed"), null,
            SpeedMode.PLUGIN, warnLog.logger);
        assertClose(4.0, bad2.accelerationBps2(), "non-numeric acceleration falls back to 4.0");
        assertClose(4.0, bad2.decelerationBps2(), "excessive deceleration falls back to 4.0");
        assertEquals(4, warnLog.warnings.size(), "4 invalid accel/decel values log 4 warnings");
    }

    private static void testAccelerationAndDecelerationApproachTarget() {
        // Start from 0 toward 8.0 b/s at a=4.0 b/s^2 (+0.2 b/s per tick -> exact 8.0 in 40 ticks / 2.0 s)
        double v = 0.0;
        v = ConstantSpeedController.stepSpeedBps(v, 8.0, 4.0, 4.0);
        assertClose(0.2, v, "tick 1 from 0 at a=4 -> 0.2 b/s");
        for (int i = 2; i <= 20; i++) {
            v = ConstantSpeedController.stepSpeedBps(v, 8.0, 4.0, 4.0);
        }
        assertClose(4.0, v, "tick 20 (1.0s) -> 4.0 b/s");
        for (int i = 21; i <= 40; i++) {
            v = ConstantSpeedController.stepSpeedBps(v, 8.0, 4.0, 4.0);
        }
        assertClose(8.0, v, "tick 40 (2.0s) reaches exact 8.0 b/s");
        v = ConstantSpeedController.stepSpeedBps(v, 8.0, 4.0, 4.0);
        assertClose(8.0, v, "never overshoots target 8.0 b/s");

        // Decelerate from 20.0 to 8.0 at d=4.0 (-0.2 b/s per tick -> 60 ticks / 3.0 s)
        v = 20.0;
        for (int i = 1; i <= 60; i++) {
            v = ConstantSpeedController.stepSpeedBps(v, 8.0, 4.0, 4.0);
        }
        assertClose(8.0, v, "20 -> 8 in 60 ticks at d=4");
        v = ConstantSpeedController.stepSpeedBps(v, 8.0, 4.0, 4.0);
        assertClose(8.0, v, "never undershoots target 8.0 b/s");

        // Asymmetric accel (2.0 -> +0.1/tick) and decel (8.0 -> -0.4/tick)
        assertClose(0.1, ConstantSpeedController.stepSpeedBps(0.0, 10.0, 2.0, 8.0), "asymmetric accel +0.1/tick");
        assertClose(9.6, ConstantSpeedController.stepSpeedBps(10.0, 2.0, 2.0, 8.0), "asymmetric decel -0.4/tick");

        // Decelerate to full stop 0.0 never goes negative
        assertClose(0.0, ConstantSpeedController.stepSpeedBps(0.1, 0.0, 4.0, 4.0), "decel to 0 clamps cleanly at 0");
        assertClose(0.0, ConstantSpeedController.stepSpeedBps(-1.0, 0.0, 4.0, 4.0), "negative current clamps to 0");
        assertClose(30.0, ConstantSpeedController.stepSpeedBps(29.95, 50.0, 4.0, 4.0), "target capped at 30.0 b/s");
    }

    private static void testTargetSpeedPriority() {
        CopperSpeedSettings copper = new CopperSpeedSettings();
        SpeedSettings speed = new SpeedSettings(copper, 8.0, 0.0, 8.0, true, SpeedMode.PLUGIN, 4.0, 4.0);
        SpeedSettings capped = new SpeedSettings(copper, 8.0, 16.0, 8.0, true, SpeedMode.PLUGIN, 4.0, 4.0);

        // 1. Arrival braking (including 0.0 stop) > curve cap > bound speed > [speed] sign > cruise/copper
        assertClose(0.0, CopperSpeedListener.resolveTargetBps(speed, 2.0, 25.0, 30.0, 8.0, 0.0),
            "Arrival full stop 0.0 beats everything");
        assertClose(3.5, CopperSpeedListener.resolveTargetBps(speed, 2.0, 25.0, 30.0, 8.0, 3.5),
            "Arrival braking cap 3.5 beats curve cap 8 and bound 30");

        // 2. Curve/junction cap beats bound speed, [speed] sign, and copper
        assertClose(8.0, CopperSpeedListener.resolveTargetBps(speed, 2.0, 20.0, 30.0, 8.0, null),
            "Curve cap 8 beats bound 30 and sign 20");
        assertClose(5.0, CopperSpeedListener.resolveTargetBps(speed, 2.0, 20.0, 5.0, 8.0, null),
            "Slow bound 5 is never sped up by curve cap 8");
        assertClose(5.0, CopperSpeedListener.resolveTargetBps(speed, 1.0, null, 5.0, null, 12.0),
            "Slow bound 5 is never sped up by higher brake envelope 12");

        // 3. Bound speed > [speed] sign > cruise/copper
        assertClose(10.0, CopperSpeedListener.resolveTargetBps(speed, 2.0, 30.0, 10.0, null, null),
            "Bound 10 overrides [speed] 30 and copper 16");
        assertClose(30.0, CopperSpeedListener.resolveTargetBps(speed, 1.0, 10.0, 30.0, null, null),
            "Bound 30 overrides [speed] 10 and cruise 8");

        // 4. [speed] sign > cruise/copper when no bound speed
        assertClose(12.0, CopperSpeedListener.resolveTargetBps(speed, 2.0, 12.0, null, null, null),
            "[speed] 12 overrides copper 16 and cruise 8");
        assertClose(4.0, CopperSpeedListener.resolveTargetBps(speed, 1.0, 4.0, null, null, null),
            "[speed] 4 overrides cruise 8");

        // 5. No bound speed, no sign -> global cruise 8 on normal rail, copper on copper rail
        assertClose(8.0, CopperSpeedListener.resolveTargetBps(speed, 1.0, null, null, null, null),
            "Plain rail defaults to global cruise 8");
        assertClose(16.0, CopperSpeedListener.resolveTargetBps(speed, 2.0, null, null, null, null),
            "Unoxidized copper rail -> 16");

        // 6. Global max-speed caps straight-track speeds
        assertClose(16.0, CopperSpeedListener.resolveTargetBps(capped, 1.0, null, 25.0, null, null),
            "Global max-speed 16 caps bound 25");
        assertClose(16.0, CopperSpeedListener.resolveTargetBps(capped, 1.0, 22.0, null, null, null),
            "Global max-speed 16 caps [speed] 22");
    }

    private static void testBrakingDistanceAndTrajectorySimulation() {
        // Exact kinematic v^2 / (2a)
        assertClose(8.0, ConstantSpeedController.stoppingDistance(8.0, 4.0), "8 b/s at d=4 -> 8.0 blocks");
        assertClose(50.0, ConstantSpeedController.stoppingDistance(20.0, 4.0), "20 b/s at d=4 -> 50.0 blocks");
        assertClose(112.5, ConstantSpeedController.stoppingDistance(30.0, 4.0), "30 b/s at d=4 -> 112.5 blocks");
        assertClose(42.0, ConstantSpeedController.brakingDistance(20.0, 8.0, 4.0), "20 -> 8 at d=4 -> 42.0 blocks");
        assertClose(104.5, ConstantSpeedController.brakingDistance(30.0, 8.0, 4.0), "30 -> 8 at d=4 -> 104.5 blocks");
        assertClose(0.0, ConstantSpeedController.brakingDistance(6.0, 8.0, 4.0), "v <= vEnd -> 0.0 blocks");

        // Envelope speed sqrt(vEnd^2 + 2 a d)
        assertClose(20.0, ConstantSpeedController.brakingEnvelopeSpeedBps(50.0, 0.0, 4.0), "d=50, a=4 -> 20.0 b/s");
        assertClose(20.0, ConstantSpeedController.brakingEnvelopeSpeedBps(42.0, 8.0, 4.0), "d=42, vEnd=8, a=4 -> 20.0 b/s");
        assertClose(0.0, ConstantSpeedController.computeDestinationBrakeCapBps(0, 0.5, 4.0), "dist=0 -> 0.0 full stop");
        assertEquals(null, ConstantSpeedController.computeDestinationBrakeCapBps(-1, 0.5, 4.0), "dist=-1 -> null");

        // Discrete-tick station braking simulation across speeds & decelerations: never overshoots station rail!
        CopperSpeedSettings copper = new CopperSpeedSettings();
        double[] decels = {2.0, 4.0, 8.0};
        double[] initialSpeeds = {2.0, 8.0, 20.0, 30.0};
        for (double decel : decels) {
            SpeedSettings speed = new SpeedSettings(copper, 8.0, 0.0, 8.0, true, SpeedMode.PLUGIN, decel, decel);
            for (double v0 : initialSpeeds) {
                int stationBlock = Math.max(10, (int) Math.ceil(ConstantSpeedController.stoppingDistance(v0, decel)) + 20);
                double x = 0.5;
                double v = v0;
                boolean arrived = false;
                for (int tick = 0; tick < 2000; tick++) {
                    int bx = (int) Math.floor(x);
                    int distToDest = Math.max(0, stationBlock - bx);
                    double rem = (bx + 1.0) - x;
                    Double brakeCap = ConstantSpeedController.computeDestinationBrakeCapBps(distToDest, rem, decel);
                    double target = CopperSpeedListener.resolveTargetBps(speed, 1.0, null, v0, null, brakeCap);
                    if (distToDest == 0) {
                        assertClose(0.0, target, "On station rail target must be 0.0");
                        assertTrue(x >= stationBlock && x < stationBlock + 1.0,
                            "Cart must land inside station block [" + stationBlock + "," + (stationBlock + 1) + "), got x=" + x);
                        assertTrue(v <= Math.min(v0, 1.5) + EPS,
                            "Cart must enter station slowly (v0=" + v0 + ", decel=" + decel + ", arrivalV=" + v + ")");
                        arrived = true;
                        break;
                    }
                    double nextV = ConstantSpeedController.stepSpeedBps(v, target, decel, decel);
                    assertTrue(v - nextV <= decel * ConstantSpeedController.DT + EPS,
                        "Deceleration per tick must respect configured deceleration");
                    v = nextV;
                    x += v * ConstantSpeedController.DT;
                }
                assertTrue(arrived, "Cart must reach station without stalling (v0=" + v0 + ", decel=" + decel + ")");
            }
        }

        // Discrete-tick curve slowdown simulation: reaches <= 8.0 b/s BEFORE entering the curve block!
        SpeedSettings speed30 = new SpeedSettings(copper, 8.0, 0.0, 8.0, true, SpeedMode.PLUGIN, 4.0, 4.0);
        int curveBlock = 120;
        double x = 0.5;
        double v = 30.0;
        boolean reachedCurve = false;
        for (int tick = 0; tick < 1000; tick++) {
            int bx = (int) Math.floor(x);
            int distToCurve = Math.max(0, curveBlock - bx);
            double rem = (bx + 1.0) - x;
            if (distToCurve == 0) {
                assertTrue(v <= 8.0 + EPS, "Cart must slow to <= 8.0 b/s before entering curve, got " + v);
                reachedCurve = true;
                break;
            }
            Double curveCap = ConstantSpeedController.computeCurveCapBps(distToCurve, rem, 8.0, 4.0);
            double target = CopperSpeedListener.resolveTargetBps(speed30, 1.0, null, 30.0, curveCap, null);
            v = ConstantSpeedController.stepSpeedBps(v, target, 4.0, 4.0);
            x += v * ConstantSpeedController.DT;
        }
        assertTrue(reachedCurve, "Cart must reach curve block smoothly");
    }

    private static void testVelocityCalibration() {
        // 1. Ridden cart (moveFactor = 0.75): actual displacement = clamp(0.75 * vel, maxSpeed=1.5)
        assertClose(0.75, ConstantSpeedController.moveFactor(true), "ridden move factor = 0.75");
        assertClose(1.0, ConstantSpeedController.moveFactor(false), "empty move factor = 1.0");

        double[] speeds = {0.2, 2.0, 8.0, 15.0, 20.0, 30.0};
        for (double bps : speeds) {
            double expectedBpt = bps / 20.0;

            // Ridden flat
            double velRidden = ConstantSpeedController.calibratedVelocityMagnitude(
                bps, true, Rail.Shape.EAST_WEST, Side.EAST, false);
            double actualRiddenBpt = Math.min(SpeedSettings.MAX_BPT, velRidden * 0.75);
            assertClose(expectedBpt, actualRiddenBpt, "Ridden flat " + bps + " b/s actual move = " + expectedBpt + " b/t");

            // Empty flat
            double velEmpty = ConstantSpeedController.calibratedVelocityMagnitude(
                bps, false, Rail.Shape.EAST_WEST, Side.EAST, false);
            double actualEmptyBpt = Math.min(SpeedSettings.MAX_BPT, velEmpty * 1.0);
            assertClose(expectedBpt, actualEmptyBpt, "Empty flat " + bps + " b/s actual move = " + expectedBpt + " b/t");
        }

        // Exact max speed 30 b/s -> ridden velocity = 2.0, empty velocity = 1.5, uncapped by MAX_BPT = 1.5
        assertClose(2.0, ConstantSpeedController.calibratedVelocityMagnitude(
            30.0, true, Rail.Shape.NORTH_SOUTH, Side.SOUTH, false), "30 b/s ridden -> vel 2.0");
        assertClose(1.5, ConstantSpeedController.calibratedVelocityMagnitude(
            30.0, false, Rail.Shape.NORTH_SOUTH, Side.SOUTH, false), "30 b/s empty -> vel 1.5");
        assertClose(0.0, ConstantSpeedController.calibratedVelocityMagnitude(
            0.0, true, Rail.Shape.NORTH_SOUTH, Side.SOUTH, false), "0 b/s -> vel 0.0");

        // 2. Slope compensation: after vanilla ±SLOPE_GRAVITY, uphill/downhill match flat exactly (including 30 b/s & 0.2 b/s)
        Rail.Shape[] slopes = {
            Rail.Shape.ASCENDING_EAST, Rail.Shape.ASCENDING_WEST,
            Rail.Shape.ASCENDING_NORTH, Rail.Shape.ASCENDING_SOUTH
        };
        for (Rail.Shape slope : slopes) {
            Side uphill = RailShapes.ascendingSide(slope);
            Side downhill = uphill.opposite();
            for (double bps : new double[] {0.2, 8.0, 20.0, 30.0}) {
                double expectedBpt = bps / 20.0;
                double velUp = ConstantSpeedController.calibratedVelocityMagnitude(bps, true, slope, uphill, false);
                // Vanilla subtracts SLOPE_GRAVITY then caps at 2.0 before multiplying by 0.75
                double postUp = Math.min(ConstantSpeedController.VANILLA_VELOCITY_CAP,
                    velUp - ConstantSpeedController.SLOPE_GRAVITY);
                assertClose(expectedBpt, postUp * 0.75, slope + " uphill " + bps + " b/s equals flat");

                double velDown = ConstantSpeedController.calibratedVelocityMagnitude(bps, true, slope, downhill, false);
                double postDown = Math.min(ConstantSpeedController.VANILLA_VELOCITY_CAP,
                    velDown + ConstantSpeedController.SLOPE_GRAVITY);
                assertClose(expectedBpt, postDown * 0.75, slope + " downhill " + bps + " b/s equals flat");
            }
        }

        // 3. Unpowered POWERED_RAIL compensation: overcomes 0.5x braking and <0.03 stop threshold
        double velUnpowered8 = ConstantSpeedController.calibratedVelocityMagnitude(
            8.0, true, Rail.Shape.EAST_WEST, Side.EAST, true);
        assertTrue(velUnpowered8 >= 0.03, "unpowered rail at 8 b/s stays above 0.03 stop threshold");
        assertClose(0.4, (velUnpowered8 * 0.5) * 0.75, "unpowered rail at 8 b/s achieves exact 0.4 b/t");

        double velUnpoweredStart = ConstantSpeedController.calibratedVelocityMagnitude(
            0.2, true, Rail.Shape.EAST_WEST, Side.EAST, true);
        assertTrue(velUnpoweredStart >= 0.03, "unpowered rail at tick-1 start stays above 0.03 so cart never stalls");

        // 4. Curve chord vector preserves exact magnitude along 45-degree diagonal
        Vector curveVec = ConstantSpeedController.velocityVector(1.0, Side.NORTH, Side.EAST);
        double invSqrt2 = 1.0 / Math.sqrt(2.0);
        assertClose(invSqrt2, curveVec.getX(), "NORTH->EAST curve chord vx = +1/sqrt(2)");
        assertClose(0.0, curveVec.getY(), "curve vy = 0");
        assertClose(invSqrt2, curveVec.getZ(), "NORTH->EAST curve chord vz = +1/sqrt(2)");
        assertClose(1.0, Math.hypot(curveVec.getX(), curveVec.getZ()), "curve chord magnitude preserved");

        Vector straightVec = ConstantSpeedController.velocityVector(0.8, Side.WEST, Side.EAST);
        assertClose(0.8, straightVec.getX(), "WEST->EAST straight vx = 0.8");
        assertClose(0.0, straightVec.getZ(), "WEST->EAST straight vz = 0.0");
    }

    private static void testTrackDirectionTransitions() {
        // 1. Entering NORTH_EAST curve while heading SOUTH -> entry=NORTH, heading=EAST
        ConstantSpeedController.TrackDirection enterCurve = ConstantSpeedController.resolveDirectionOnRail(
            Rail.Shape.NORTH_EAST, false, Rail.Shape.NORTH_SOUTH, Side.NORTH, Side.SOUTH,
            0.0, 0.5, 0.0, 0.4);
        assertEquals(Side.NORTH, enterCurve.entrySide(), "Enter NORTH_EAST heading SOUTH -> entry NORTH");
        assertEquals(Side.EAST, enterCurve.heading(), "Enter NORTH_EAST heading SOUTH -> exit EAST");

        // 2. Next tick still on same NORTH_EAST curve block -> preserves (NORTH, EAST), never reverses!
        ConstantSpeedController.TrackDirection stayCurve = ConstantSpeedController.resolveDirectionOnRail(
            Rail.Shape.NORTH_EAST, true, Rail.Shape.NORTH_EAST, Side.NORTH, Side.EAST,
            0.35, 0.35, 0.25, 0.25);
        assertEquals(Side.NORTH, stayCurve.entrySide(), "Stay on NORTH_EAST preserves entry NORTH");
        assertEquals(Side.EAST, stayCurve.heading(), "Stay on NORTH_EAST preserves heading EAST");

        // 3. Exiting curve onto EAST_WEST -> entry=WEST, heading=EAST
        ConstantSpeedController.TrackDirection exitCurve = ConstantSpeedController.resolveDirectionOnRail(
            Rail.Shape.EAST_WEST, false, Rail.Shape.NORTH_EAST, Side.NORTH, Side.EAST,
            0.35, 0.35, 0.25, 0.25);
        assertEquals(Side.WEST, exitCurve.entrySide(), "Exit onto EAST_WEST -> entry WEST");
        assertEquals(Side.EAST, exitCurve.heading(), "Exit onto EAST_WEST -> heading EAST");

        // 4. Mid-block junction switch: rail changes from NORTH_SOUTH to NORTH_EAST while entry=NORTH
        ConstantSpeedController.TrackDirection switched = ConstantSpeedController.resolveDirectionOnRail(
            Rail.Shape.NORTH_EAST, true, Rail.Shape.NORTH_SOUTH, Side.NORTH, Side.SOUTH,
            0.0, 0.5, 0.0, 0.4);
        assertEquals(Side.NORTH, switched.entrySide(), "Junction switch keeps entry NORTH");
        assertEquals(Side.EAST, switched.heading(), "Junction switch redirects heading to EAST");

        // 5. Entering outside of curve (heading EAST into NORTH_EAST) continues straight EAST
        ConstantSpeedController.TrackDirection outside = ConstantSpeedController.resolveDirectionOnRail(
            Rail.Shape.NORTH_EAST, false, Rail.Shape.EAST_WEST, Side.WEST, Side.EAST,
            0.5, 0.0, 0.4, 0.0);
        assertEquals(Side.WEST, outside.entrySide(), "Outside of curve entry WEST");
        assertEquals(Side.EAST, outside.heading(), "Outside of curve continues EAST");
    }

    private static void testVanillaModeAndNormalCartIsolation() {
        // ConstantSpeedController only takes over bound carts in PLUGIN mode
        assertTrue(ConstantSpeedController.shouldControl(SpeedMode.PLUGIN, true),
            "PLUGIN + bound cart -> controlled by constant speed");
        assertTrue(!ConstantSpeedController.shouldControl(SpeedMode.PLUGIN, false),
            "PLUGIN + normal cart -> NOT controlled (normal cart untouched)");
        assertTrue(!ConstantSpeedController.shouldControl(SpeedMode.VANILLA, true),
            "VANILLA + bound cart -> NOT controlled");
        assertTrue(!ConstantSpeedController.shouldControl(SpeedMode.VANILLA, false),
            "VANILLA + normal cart -> NOT controlled");

        // CopperSpeedListener bypasses ONLY bound carts in PLUGIN mode, keeping vanilla mode 100% intact
        assertTrue(CopperSpeedListener.shouldBypassForConstantSpeed(SpeedMode.PLUGIN, true),
            "PLUGIN + bound cart -> CopperSpeedListener yields to ConstantSpeedController");
        assertTrue(!CopperSpeedListener.shouldBypassForConstantSpeed(SpeedMode.PLUGIN, false),
            "PLUGIN + normal cart -> CopperSpeedListener retains normal handling");
        assertTrue(!CopperSpeedListener.shouldBypassForConstantSpeed(SpeedMode.VANILLA, true),
            "VANILLA + bound cart -> CopperSpeedListener retains vanilla physics & momentum trimming");
        assertTrue(!CopperSpeedListener.shouldBypassForConstantSpeed(SpeedMode.VANILLA, false),
            "VANILLA + normal cart -> CopperSpeedListener retains vanilla physics & momentum trimming");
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
