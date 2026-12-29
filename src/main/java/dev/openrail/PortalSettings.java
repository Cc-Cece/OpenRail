package dev.openrail;

import java.util.Locale;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

/**
 * Configuration settings for {@code [portal]} cross-dimension Nether Express transfers and fake light-curtain
 * particle rendering:
 * <ul>
 *   <li>{@code portal.create} (default {@code op})</li>
 *   <li>{@code portal.transfer-delay} (default {@code 1.0} seconds)</li>
 *   <li>{@code portal.transfer-overhead-seconds} (default {@code 1.0} seconds)</li>
 *   <li>{@code portal.retrigger-cooldown-seconds} (default {@code 2.0} seconds)</li>
 *   <li>{@code portal.particle.enabled} (default {@code true})</li>
 *   <li>{@code portal.particle.type} (default {@code both}: {@code dust} / {@code portal} / {@code both})</li>
 *   <li>{@code portal.particle.radius} (default {@code 48.0} blocks)</li>
 *   <li>{@code portal.particle.interval-ticks} (default {@code 4} ticks)</li>
 *   <li>{@code portal.particle.density} (default {@code 4.0} particles/block²/burst)</li>
 * </ul>
 * Every key has an in-code default so upgrading an existing {@code config.yml} works cleanly.
 */
public final class PortalSettings {

    public static final String TRANSFER_DELAY_PATH = "portal.transfer-delay";
    public static final String TRANSFER_OVERHEAD_PATH = "portal.transfer-overhead-seconds";
    public static final String RETRIGGER_COOLDOWN_PATH = "portal.retrigger-cooldown-seconds";
    public static final String FRAME_SCAN_RADIUS_PATH = "portal.frame-scan-radius";
    public static final String WALK_FARE_PATH = "portal.walk-fare";
    public static final String WALK_COOLDOWN_PATH = "portal.walk-cooldown-seconds";

    public static final String PARTICLE_ENABLED_PATH = "portal.particle.enabled";
    public static final String PARTICLE_TYPE_PATH = "portal.particle.type";
    public static final String PARTICLE_RADIUS_PATH = "portal.particle.radius";
    public static final String PARTICLE_INTERVAL_PATH = "portal.particle.interval-ticks";
    public static final String PARTICLE_DENSITY_PATH = "portal.particle.density";

    public static final double DEFAULT_TRANSFER_DELAY_SECONDS = 1.0;
    public static final double DEFAULT_TRANSFER_OVERHEAD_SECONDS = 1.0;
    public static final double DEFAULT_RETRIGGER_COOLDOWN_SECONDS = 2.0;
    public static final int DEFAULT_FRAME_SCAN_RADIUS = PortalCurtain.DEFAULT_FRAME_SCAN_RADIUS;
    public static final int MIN_FRAME_SCAN_RADIUS = 1;
    public static final int MAX_FRAME_SCAN_RADIUS = 32;
    public static final double DEFAULT_WALK_FARE = 0.0;
    public static final double MAX_WALK_FARE = 1_000_000.0;
    public static final double DEFAULT_WALK_COOLDOWN_SECONDS = 5.0;
    public static final double MAX_WALK_COOLDOWN_SECONDS = 3600.0;
    public static final double MAX_TRANSFER_DELAY_SECONDS = 60.0;
    public static final double MAX_TRANSFER_OVERHEAD_SECONDS = 600.0;
    public static final double MAX_RETRIGGER_COOLDOWN_SECONDS = 300.0;

    public static final boolean DEFAULT_PARTICLE_ENABLED = true;
    public static final ParticleType DEFAULT_PARTICLE_TYPE = ParticleType.BOTH;
    public static final double DEFAULT_PARTICLE_RADIUS = 48.0;
    public static final double MIN_PARTICLE_RADIUS = 1.0;
    public static final double MAX_PARTICLE_RADIUS = 256.0;
    public static final int DEFAULT_PARTICLE_INTERVAL_TICKS = 4;
    public static final int MIN_PARTICLE_INTERVAL_TICKS = 1;
    public static final int MAX_PARTICLE_INTERVAL_TICKS = 100;
    public static final double DEFAULT_PARTICLE_DENSITY = 4.0;
    public static final double MIN_PARTICLE_DENSITY = 0.5;
    public static final double MAX_PARTICLE_DENSITY = 30.0;

    public enum ParticleType {
        BOTH,
        DUST,
        PORTAL;

        public static ParticleType parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            return switch (raw.trim().toLowerCase(Locale.ROOT)) {
                case "both" -> BOTH;
                case "dust" -> DUST;
                case "portal" -> PORTAL;
                default -> null;
            };
        }
    }

    public record ParticleSettings(boolean enabled, ParticleType type, double radius,
                                   int intervalTicks, double density) {
        public ParticleSettings {
            type = type == null ? DEFAULT_PARTICLE_TYPE : type;
            radius = sanitizeBounded(radius, MIN_PARTICLE_RADIUS, MAX_PARTICLE_RADIUS, DEFAULT_PARTICLE_RADIUS);
            intervalTicks = (intervalTicks >= MIN_PARTICLE_INTERVAL_TICKS && intervalTicks <= MAX_PARTICLE_INTERVAL_TICKS)
                ? intervalTicks
                : DEFAULT_PARTICLE_INTERVAL_TICKS;
            density = sanitizeBounded(density, MIN_PARTICLE_DENSITY, MAX_PARTICLE_DENSITY, DEFAULT_PARTICLE_DENSITY);
        }

        public static ParticleSettings defaults() {
            return new ParticleSettings(
                DEFAULT_PARTICLE_ENABLED,
                DEFAULT_PARTICLE_TYPE,
                DEFAULT_PARTICLE_RADIUS,
                DEFAULT_PARTICLE_INTERVAL_TICKS,
                DEFAULT_PARTICLE_DENSITY);
        }

        public static ParticleSettings load(ConfigurationSection config, Logger log) {
            boolean enabled = readBoolean(config, PARTICLE_ENABLED_PATH, DEFAULT_PARTICLE_ENABLED, log);
            ParticleType type = readParticleType(config, PARTICLE_TYPE_PATH, DEFAULT_PARTICLE_TYPE, log);
            double radius = readBoundedDouble(
                config, PARTICLE_RADIUS_PATH, MIN_PARTICLE_RADIUS, MAX_PARTICLE_RADIUS, DEFAULT_PARTICLE_RADIUS, log);
            int interval = readBoundedInt(
                config, PARTICLE_INTERVAL_PATH, MIN_PARTICLE_INTERVAL_TICKS, MAX_PARTICLE_INTERVAL_TICKS,
                DEFAULT_PARTICLE_INTERVAL_TICKS, log);
            double density = readBoundedDouble(
                config, PARTICLE_DENSITY_PATH, MIN_PARTICLE_DENSITY, MAX_PARTICLE_DENSITY, DEFAULT_PARTICLE_DENSITY, log);
            return new ParticleSettings(enabled, type, radius, interval, density);
        }
    }

    private final PortalPermissions permissions;
    private final double transferDelaySeconds;
    private final double transferOverheadSeconds;
    private final double retriggerCooldownSeconds;
    private final int frameScanRadius;
    private final double walkFare;
    private final double walkCooldownSeconds;
    private final ParticleSettings particle;

    public PortalSettings(PortalPermissions permissions, double transferDelaySeconds,
                          double transferOverheadSeconds, double retriggerCooldownSeconds) {
        this(permissions, transferDelaySeconds, transferOverheadSeconds, retriggerCooldownSeconds,
            DEFAULT_FRAME_SCAN_RADIUS, DEFAULT_WALK_FARE, DEFAULT_WALK_COOLDOWN_SECONDS,
            ParticleSettings.defaults());
    }

    public PortalSettings(PortalPermissions permissions, double transferDelaySeconds,
                          double transferOverheadSeconds, double retriggerCooldownSeconds,
                          ParticleSettings particle) {
        this(permissions, transferDelaySeconds, transferOverheadSeconds, retriggerCooldownSeconds,
            DEFAULT_FRAME_SCAN_RADIUS, DEFAULT_WALK_FARE, DEFAULT_WALK_COOLDOWN_SECONDS,
            particle);
    }

    public PortalSettings(PortalPermissions permissions, double transferDelaySeconds,
                          double transferOverheadSeconds, double retriggerCooldownSeconds,
                          int frameScanRadius, double walkFare, double walkCooldownSeconds,
                          ParticleSettings particle) {
        this.permissions = permissions == null ? PortalPermissions.defaults() : permissions;
        this.transferDelaySeconds = sanitizeBounded(
            transferDelaySeconds, 0.0, MAX_TRANSFER_DELAY_SECONDS, DEFAULT_TRANSFER_DELAY_SECONDS);
        this.transferOverheadSeconds = sanitizeBounded(
            transferOverheadSeconds, 0.0, MAX_TRANSFER_OVERHEAD_SECONDS, DEFAULT_TRANSFER_OVERHEAD_SECONDS);
        this.retriggerCooldownSeconds = sanitizeBounded(
            retriggerCooldownSeconds, 0.0, MAX_RETRIGGER_COOLDOWN_SECONDS, DEFAULT_RETRIGGER_COOLDOWN_SECONDS);
        this.frameScanRadius = (frameScanRadius >= MIN_FRAME_SCAN_RADIUS && frameScanRadius <= MAX_FRAME_SCAN_RADIUS)
            ? frameScanRadius
            : DEFAULT_FRAME_SCAN_RADIUS;
        this.walkFare = sanitizeBounded(walkFare, 0.0, MAX_WALK_FARE, DEFAULT_WALK_FARE);
        this.walkCooldownSeconds = sanitizeBounded(
            walkCooldownSeconds, 0.0, MAX_WALK_COOLDOWN_SECONDS, DEFAULT_WALK_COOLDOWN_SECONDS);
        this.particle = particle == null ? ParticleSettings.defaults() : particle;
    }

    public static PortalSettings defaults() {
        return new PortalSettings(
            PortalPermissions.defaults(),
            DEFAULT_TRANSFER_DELAY_SECONDS,
            DEFAULT_TRANSFER_OVERHEAD_SECONDS,
            DEFAULT_RETRIGGER_COOLDOWN_SECONDS,
            DEFAULT_FRAME_SCAN_RADIUS,
            DEFAULT_WALK_FARE,
            DEFAULT_WALK_COOLDOWN_SECONDS,
            ParticleSettings.defaults());
    }

    public static PortalSettings load(ConfigurationSection config, Logger log) {
        PortalPermissions permissions = PortalPermissions.load(config, log);
        double delay = readBoundedDouble(
            config, TRANSFER_DELAY_PATH, 0.0, MAX_TRANSFER_DELAY_SECONDS, DEFAULT_TRANSFER_DELAY_SECONDS, log);
        double overhead = readBoundedDouble(
            config, TRANSFER_OVERHEAD_PATH, 0.0, MAX_TRANSFER_OVERHEAD_SECONDS, DEFAULT_TRANSFER_OVERHEAD_SECONDS, log);
        double cooldown = readBoundedDouble(
            config, RETRIGGER_COOLDOWN_PATH, 0.0, MAX_RETRIGGER_COOLDOWN_SECONDS, DEFAULT_RETRIGGER_COOLDOWN_SECONDS, log);
        int frameScanRadius = readBoundedInt(
            config, FRAME_SCAN_RADIUS_PATH, MIN_FRAME_SCAN_RADIUS, MAX_FRAME_SCAN_RADIUS, DEFAULT_FRAME_SCAN_RADIUS, log);
        double walkFare = readBoundedDouble(
            config, WALK_FARE_PATH, 0.0, MAX_WALK_FARE, DEFAULT_WALK_FARE, log);
        double walkCooldown = readBoundedDouble(
            config, WALK_COOLDOWN_PATH, 0.0, MAX_WALK_COOLDOWN_SECONDS, DEFAULT_WALK_COOLDOWN_SECONDS, log);
        ParticleSettings particle = ParticleSettings.load(config, log);
        return new PortalSettings(permissions, delay, overhead, cooldown, frameScanRadius, walkFare, walkCooldown, particle);
    }

    public PortalPermissions permissions() {
        return permissions;
    }

    public double transferDelaySeconds() {
        return transferDelaySeconds;
    }

    /** Server ticks to hold the bound cart on the trigger rail (at least 1 tick for safe event teardown). */
    public long transferDelayTicks() {
        return Math.max(1L, Math.round(transferDelaySeconds * SpeedSettings.TICKS_PER_SECOND));
    }

    public double transferOverheadSeconds() {
        return transferOverheadSeconds;
    }

    /** Routing edge cost (seconds) across a paired portal: {@code transfer-delay + transfer-overhead-seconds}. */
    public double portalEdgeCostSeconds() {
        return Math.max(0.05, transferDelaySeconds + transferOverheadSeconds);
    }

    public double retriggerCooldownSeconds() {
        return retriggerCooldownSeconds;
    }

    public long retriggerCooldownMs() {
        return Math.round(retriggerCooldownSeconds * 1000.0);
    }

    public int frameScanRadius() {
        return frameScanRadius;
    }

    public double walkFare() {
        return walkFare;
    }

    public double walkCooldownSeconds() {
        return walkCooldownSeconds;
    }

    public long walkCooldownMs() {
        return Math.round(walkCooldownSeconds * 1000.0);
    }

    public ParticleSettings particle() {
        return particle;
    }

    static double sanitizeBounded(double value, double min, double max, double defaultValue) {
        return Double.isFinite(value) && value >= min && value <= max ? value : defaultValue;
    }

    static double readBoundedDouble(ConfigurationSection config, String path,
                                    double min, double max, double defaultValue, Logger log) {
        if (config == null || !config.contains(path)) {
            return defaultValue;
        }
        Object raw = config.get(path);
        double value;
        if (raw instanceof Number n) {
            value = n.doubleValue();
        } else if (raw instanceof String s) {
            try {
                value = Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                value = Double.NaN;
            }
        } else {
            value = Double.NaN;
        }
        if (!Double.isFinite(value) || value < min || value > max) {
            if (log != null) {
                log.warning(path + " 配置值无效（" + raw + "），必须在 " + min + "–" + max
                    + " 之间，已回退默认值 " + defaultValue + "。");
            }
            return defaultValue;
        }
        return value;
    }

    static int readBoundedInt(ConfigurationSection config, String path,
                              int min, int max, int defaultValue, Logger log) {
        if (config == null || !config.contains(path)) {
            return defaultValue;
        }
        Object raw = config.get(path);
        Integer value = null;
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
                value = (int) Math.round(d);
            }
        } else if (raw instanceof String s) {
            try {
                value = Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                value = null;
            }
        }
        if (value == null || value < min || value > max) {
            if (log != null) {
                log.warning(path + " 配置值无效（" + raw + "），必须为 " + min + "–" + max
                    + " 之间的整数，已回退默认值 " + defaultValue + "。");
            }
            return defaultValue;
        }
        return value;
    }

    static boolean readBoolean(ConfigurationSection config, String path, boolean defaultValue, Logger log) {
        if (config == null || !config.contains(path)) {
            return defaultValue;
        }
        Object raw = config.get(path);
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s) {
            String trimmed = s.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(trimmed)) {
                return true;
            }
            if ("false".equals(trimmed)) {
                return false;
            }
        }
        if (log != null) {
            log.warning(path + " 配置值无效（" + raw + "），必须为 true 或 false，已回退默认值 " + defaultValue + "。");
        }
        return defaultValue;
    }

    static ParticleType readParticleType(ConfigurationSection config, String path,
                                         ParticleType defaultValue, Logger log) {
        if (config == null || !config.contains(path)) {
            return defaultValue;
        }
        Object raw = config.get(path);
        ParticleType parsed = raw instanceof String s ? ParticleType.parse(s) : null;
        if (parsed == null) {
            if (log != null) {
                log.warning(path + " 配置值无效（" + raw + "），仅支持 both / dust / portal，已回退默认值 "
                    + defaultValue.name().toLowerCase(Locale.ROOT) + "。");
            }
            return defaultValue;
        }
        return parsed;
    }
}
