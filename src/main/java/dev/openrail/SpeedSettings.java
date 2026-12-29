package dev.openrail;

import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

/**
 * Combined speed settings: global cruise speed, optional global hard cap, curve/junction slowdown cap,
 * arrival auto-brake toggle, and copper-speed integration.
 *
 * <p>Speed combination logic (all values in blocks/second; 1 block/tick = 20 blocks/second):
 * <ol>
 *   <li>Copper multipliers apply to {@link CopperSpeedSettings#baseMaxSpeed()} (vanilla 0.4 b/t = 8 b/s).</li>
 *   <li>If a cart has a bound speed ({@code /dest <station> <amount> <speed>}), its straight-track target speed is
 *       that bound speed, overriding {@code [speed]} signs, copper acceleration, and global cruise speed.</li>
 *   <li>Otherwise, if a cart has an active {@code [speed]} sign limit, its target track speed is that sign's value.</li>
 *   <li>Otherwise, its target track speed is {@code max(cruiseSpeedBps, copperSpeedBps)}, so default
 *       {@code cruise-speed: 8.0} keeps vanilla 8 b/s on ordinary track and preserves upstream copper speed-ups.</li>
 *   <li>If {@code speed.max-speed > 0}, the result is capped at {@code maxSpeedBps} (including copper speed-ups).</li>
 *   <li>On or approaching a curve or junction (or during destination station braking), the safety layer takes highest
 *       priority and caps speed regardless of bound speed or {@code [speed]} signs.</li>
 * </ol>
 */
public final class SpeedSettings {

    public static final double TICKS_PER_SECOND = 20.0;
    public static final double MIN_BPT = 0.05; // 1 block/s
    public static final double MAX_BPT = 1.5;  // 30 blocks/s (vanilla velocity ceiling)
    public static final double DEFAULT_CRUISE_SPEED_BPS = 8.0;
    public static final double MIN_BOUND_SPEED_BPS = 2.0;
    public static final double MAX_BOUND_SPEED_BPS = 30.0;
    public static final double DEFAULT_ACCELERATION_BPS2 = 4.0;
    public static final double DEFAULT_DECELERATION_BPS2 = 4.0;
    public static final double MAX_ACCEL_BPS2 = 600.0;

    private final CopperSpeedSettings copper;
    private final double cruiseSpeedBps;
    private final double maxSpeedBps;
    private final double curveMaxSpeedBps;
    private final boolean autoBrake;
    private final SpeedMode speedMode;
    private final double accelerationBps2;
    private final double decelerationBps2;

    public SpeedSettings(CopperSpeedSettings copper, double cruiseSpeedBps, double maxSpeedBps,
                         double curveMaxSpeedBps, boolean autoBrake) {
        this(copper, cruiseSpeedBps, maxSpeedBps, curveMaxSpeedBps, autoBrake,
            SpeedMode.PLUGIN, DEFAULT_ACCELERATION_BPS2, DEFAULT_DECELERATION_BPS2);
    }

    public SpeedSettings(CopperSpeedSettings copper, double cruiseSpeedBps, double maxSpeedBps,
                         double curveMaxSpeedBps, boolean autoBrake, SpeedMode speedMode,
                         double accelerationBps2, double decelerationBps2) {
        this.copper = copper;
        this.cruiseSpeedBps = cruiseSpeedBps;
        this.maxSpeedBps = maxSpeedBps;
        this.curveMaxSpeedBps = curveMaxSpeedBps;
        this.autoBrake = autoBrake;
        this.speedMode = speedMode == null ? SpeedMode.PLUGIN : speedMode;
        this.accelerationBps2 = isValidAcceleration(accelerationBps2) ? accelerationBps2 : DEFAULT_ACCELERATION_BPS2;
        this.decelerationBps2 = isValidAcceleration(decelerationBps2) ? decelerationBps2 : DEFAULT_DECELERATION_BPS2;
    }

    public static SpeedSettings load(CopperSpeedSettings copper, ConfigurationSection speedSection,
                                     ConfigurationSection arrivalSection, Logger log) {
        return load(copper, speedSection, arrivalSection, SpeedMode.PLUGIN, log);
    }

    public static SpeedSettings load(CopperSpeedSettings copper, ConfigurationSection speedSection,
                                     ConfigurationSection arrivalSection, SpeedMode speedMode, Logger log) {
        double defaultCruise = copper.baseMaxSpeed() * TICKS_PER_SECOND;
        double cruise = speedSection == null ? defaultCruise : speedSection.getDouble("cruise-speed", defaultCruise);
        if (!Double.isFinite(cruise) || cruise < SpeedSign.MIN_SPEED_BPS || cruise > SpeedSign.MAX_SPEED_BPS) {
            if (log != null) {
                log.warning("speed.cruise-speed 必须在 " + SpeedSign.MIN_SPEED_BPS + " 到 " + SpeedSign.MAX_SPEED_BPS
                    + " 之间，已恢复默认值 " + defaultCruise);
            }
            cruise = defaultCruise;
        }
        double maxSpeed = speedSection == null ? 0.0 : speedSection.getDouble("max-speed", 0.0);
        if (!Double.isFinite(maxSpeed) || maxSpeed < 0.0) {
            maxSpeed = 0.0;
        } else if (maxSpeed > SpeedSign.MAX_SPEED_BPS) {
            maxSpeed = SpeedSign.MAX_SPEED_BPS;
        }
        double curveMax = speedSection == null ? 8.0 : speedSection.getDouble("curve-max-speed", 8.0);
        if (!Double.isFinite(curveMax) || curveMax < 0.0) {
            curveMax = 8.0;
        } else if (curveMax > SpeedSign.MAX_SPEED_BPS) {
            curveMax = SpeedSign.MAX_SPEED_BPS;
        }
        double acceleration = readAcceleration(speedSection, "acceleration", DEFAULT_ACCELERATION_BPS2, log);
        double deceleration = readAcceleration(speedSection, "deceleration", DEFAULT_DECELERATION_BPS2, log);
        boolean autoBrake = arrivalSection == null || arrivalSection.getBoolean("auto-brake", true);
        return new SpeedSettings(copper, cruise, maxSpeed, curveMax, autoBrake, speedMode, acceleration, deceleration);
    }

    static double readAcceleration(ConfigurationSection speedSection, String key, double defaultValue, Logger log) {
        if (speedSection == null || !speedSection.contains(key)) {
            return defaultValue;
        }
        Object raw = speedSection.get(key);
        double parsed = Double.NaN;
        if (raw instanceof Number n) {
            parsed = n.doubleValue();
        } else if (raw instanceof String s) {
            try {
                parsed = Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                parsed = Double.NaN;
            }
        }
        if (!isValidAcceleration(parsed)) {
            if (log != null) {
                log.warning("speed." + key + " 配置值无效（" + raw + "），必须大于 0 且不超过 " + MAX_ACCEL_BPS2
                    + "，已恢复默认值 " + defaultValue + "。");
            }
            return defaultValue;
        }
        return parsed;
    }

    static boolean isValidAcceleration(double value) {
        return Double.isFinite(value) && value > 0.0 && value <= MAX_ACCEL_BPS2;
    }

    public CopperSpeedSettings copper() {
        return copper;
    }

    public double cruiseSpeedBps() {
        return cruiseSpeedBps;
    }

    public double maxSpeedBps() {
        return maxSpeedBps;
    }

    public double curveMaxSpeedBps() {
        return curveMaxSpeedBps;
    }

    public boolean autoBrake() {
        return autoBrake;
    }

    public SpeedMode speedMode() {
        return speedMode;
    }

    public double accelerationBps2() {
        return accelerationBps2;
    }

    public double decelerationBps2() {
        return decelerationBps2;
    }

    /** Effective top speed (blocks/second) for a track block with optional copper and active [speed] limit. */
    public double effectiveSpeedBps(OxidationState copperState, Double activeSignLimitBps) {
        return effectiveSpeedBps(copperState, activeSignLimitBps, null);
    }

    /**
     * Effective top speed (blocks/second) for a track block with priority:
     * bound speed &gt; active {@code [speed]} sign limit &gt; {@code max(cruise-speed, copper)}.
     */
    public double effectiveSpeedBps(OxidationState copperState, Double activeSignLimitBps, Double boundSpeedBps) {
        double bps;
        if (isValidBoundSpeed(boundSpeedBps)) {
            bps = boundSpeedBps;
        } else if (activeSignLimitBps != null) {
            bps = activeSignLimitBps;
        } else {
            double copperBps = (copper.enabled() && copperState != null)
                ? copper.baseMaxSpeed() * TICKS_PER_SECOND * copper.multiplier(copperState)
                : 0.0;
            bps = Math.max(cruiseSpeedBps, copperBps);
        }
        if (maxSpeedBps > 0.0) {
            bps = Math.min(bps, maxSpeedBps);
        }
        return clampBps(bps);
    }

    /** Effective top speed (blocks/second) given a precomputed copper multiplier (1.0 = no copper). */
    public double effectiveSpeedBps(double copperMultiplier, Double activeSignLimitBps) {
        return effectiveSpeedBps(copperMultiplier, activeSignLimitBps, null);
    }

    /**
     * Effective top speed (blocks/second) given a precomputed copper multiplier (1.0 = no copper),
     * with priority: bound speed &gt; active {@code [speed]} sign limit &gt; {@code max(cruise-speed, copper)}.
     */
    public double effectiveSpeedBps(double copperMultiplier, Double activeSignLimitBps, Double boundSpeedBps) {
        double bps;
        if (isValidBoundSpeed(boundSpeedBps)) {
            bps = boundSpeedBps;
        } else if (activeSignLimitBps != null) {
            bps = activeSignLimitBps;
        } else {
            double copperBps = (copper.enabled() && copperMultiplier > 1.0)
                ? copper.baseMaxSpeed() * TICKS_PER_SECOND * copperMultiplier
                : 0.0;
            bps = Math.max(cruiseSpeedBps, copperBps);
        }
        if (maxSpeedBps > 0.0) {
            bps = Math.min(bps, maxSpeedBps);
        }
        return clampBps(bps);
    }

    public static boolean isValidBoundSpeed(Double speedBps) {
        return speedBps != null
            && Double.isFinite(speedBps)
            && speedBps >= MIN_BOUND_SPEED_BPS
            && speedBps <= MAX_BOUND_SPEED_BPS;
    }

    public double curveMaxSpeedBpt() {
        return curveMaxSpeedBps <= 0.0 ? Double.POSITIVE_INFINITY : clampBpt(curveMaxSpeedBps / TICKS_PER_SECOND);
    }

    public static double clampBps(double bps) {
        return Math.max(MIN_BPT * TICKS_PER_SECOND, Math.min(MAX_BPT * TICKS_PER_SECOND, bps));
    }

    public static double clampBpt(double bpt) {
        return Math.max(MIN_BPT, Math.min(MAX_BPT, bpt));
    }
}
