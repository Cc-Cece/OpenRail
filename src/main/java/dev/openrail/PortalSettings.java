package dev.openrail;

import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

/**
 * Configuration settings for {@code [portal]} cross-dimension Nether Express transfers:
 * <ul>
 *   <li>{@code portal.create} (default {@code op})</li>
 *   <li>{@code portal.transfer-delay} (default {@code 1.0} seconds)</li>
 *   <li>{@code portal.transfer-overhead-seconds} (default {@code 1.0} seconds)</li>
 *   <li>{@code portal.retrigger-cooldown-seconds} (default {@code 2.0} seconds)</li>
 * </ul>
 * Every key has an in-code default so upgrading an existing {@code config.yml} works cleanly.
 */
public final class PortalSettings {

    public static final String TRANSFER_DELAY_PATH = "portal.transfer-delay";
    public static final String TRANSFER_OVERHEAD_PATH = "portal.transfer-overhead-seconds";
    public static final String RETRIGGER_COOLDOWN_PATH = "portal.retrigger-cooldown-seconds";

    public static final double DEFAULT_TRANSFER_DELAY_SECONDS = 1.0;
    public static final double DEFAULT_TRANSFER_OVERHEAD_SECONDS = 1.0;
    public static final double DEFAULT_RETRIGGER_COOLDOWN_SECONDS = 2.0;
    public static final double MAX_TRANSFER_DELAY_SECONDS = 60.0;
    public static final double MAX_TRANSFER_OVERHEAD_SECONDS = 600.0;
    public static final double MAX_RETRIGGER_COOLDOWN_SECONDS = 300.0;

    private final PortalPermissions permissions;
    private final double transferDelaySeconds;
    private final double transferOverheadSeconds;
    private final double retriggerCooldownSeconds;

    public PortalSettings(PortalPermissions permissions, double transferDelaySeconds,
                          double transferOverheadSeconds, double retriggerCooldownSeconds) {
        this.permissions = permissions == null ? PortalPermissions.defaults() : permissions;
        this.transferDelaySeconds = sanitizeBounded(
            transferDelaySeconds, 0.0, MAX_TRANSFER_DELAY_SECONDS, DEFAULT_TRANSFER_DELAY_SECONDS);
        this.transferOverheadSeconds = sanitizeBounded(
            transferOverheadSeconds, 0.0, MAX_TRANSFER_OVERHEAD_SECONDS, DEFAULT_TRANSFER_OVERHEAD_SECONDS);
        this.retriggerCooldownSeconds = sanitizeBounded(
            retriggerCooldownSeconds, 0.0, MAX_RETRIGGER_COOLDOWN_SECONDS, DEFAULT_RETRIGGER_COOLDOWN_SECONDS);
    }

    public static PortalSettings defaults() {
        return new PortalSettings(
            PortalPermissions.defaults(),
            DEFAULT_TRANSFER_DELAY_SECONDS,
            DEFAULT_TRANSFER_OVERHEAD_SECONDS,
            DEFAULT_RETRIGGER_COOLDOWN_SECONDS);
    }

    public static PortalSettings load(ConfigurationSection config, Logger log) {
        PortalPermissions permissions = PortalPermissions.load(config, log);
        double delay = readBoundedDouble(
            config, TRANSFER_DELAY_PATH, 0.0, MAX_TRANSFER_DELAY_SECONDS, DEFAULT_TRANSFER_DELAY_SECONDS, log);
        double overhead = readBoundedDouble(
            config, TRANSFER_OVERHEAD_PATH, 0.0, MAX_TRANSFER_OVERHEAD_SECONDS, DEFAULT_TRANSFER_OVERHEAD_SECONDS, log);
        double cooldown = readBoundedDouble(
            config, RETRIGGER_COOLDOWN_PATH, 0.0, MAX_RETRIGGER_COOLDOWN_SECONDS, DEFAULT_RETRIGGER_COOLDOWN_SECONDS, log);
        return new PortalSettings(permissions, delay, overhead, cooldown);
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
}
