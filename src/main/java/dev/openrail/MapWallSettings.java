package dev.openrail;

import java.util.Locale;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

/**
 * Fault-tolerant configuration for the map wall feature ({@code map-wall.*} in {@code config.yml}).
 */
public final class MapWallSettings {

    public static final int DEFAULT_BREAK_THRESHOLD = 1000;
    public static final boolean DEFAULT_AUTO_UPDATE = true;
    public static final String BREAK_THRESHOLD_PATH = "map-wall.break-threshold";
    public static final String AUTO_UPDATE_PATH = "map-wall.auto-update";

    private final int breakThreshold;
    private final boolean autoUpdate;
    private final MapWallPermissions permissions;

    public MapWallSettings(int breakThreshold, boolean autoUpdate, MapWallPermissions permissions) {
        this.breakThreshold = breakThreshold > 0 ? breakThreshold : DEFAULT_BREAK_THRESHOLD;
        this.autoUpdate = autoUpdate;
        this.permissions = permissions == null ? MapWallPermissions.defaults() : permissions;
    }

    public static MapWallSettings defaults() {
        return new MapWallSettings(DEFAULT_BREAK_THRESHOLD, DEFAULT_AUTO_UPDATE, MapWallPermissions.defaults());
    }

    public static MapWallSettings load(ConfigurationSection config, Logger log) {
        int threshold = readPositiveInt(config, BREAK_THRESHOLD_PATH, DEFAULT_BREAK_THRESHOLD, log);
        boolean autoUpdate = readBoolean(config, AUTO_UPDATE_PATH, DEFAULT_AUTO_UPDATE, log);
        MapWallPermissions perms = MapWallPermissions.load(config, log);
        return new MapWallSettings(threshold, autoUpdate, perms);
    }

    public int breakThreshold() {
        return breakThreshold;
    }

    public boolean autoUpdate() {
        return autoUpdate;
    }

    public MapWallPermissions permissions() {
        return permissions;
    }

    static int readPositiveInt(ConfigurationSection config, String path, int defaultValue, Logger log) {
        if (config == null || !config.contains(path)) {
            return defaultValue;
        }
        Object raw = config.get(path);
        if (raw == null) {
            return defaultValue;
        }
        int parsed;
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d) || d != Math.rint(d) || d < 1 || d > Integer.MAX_VALUE) {
                warn(log, path, raw, defaultValue);
                return defaultValue;
            }
            parsed = (int) d;
        } else if (raw instanceof String s) {
            try {
                parsed = Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                warn(log, path, raw, defaultValue);
                return defaultValue;
            }
        } else {
            warn(log, path, raw, defaultValue);
            return defaultValue;
        }
        if (parsed <= 0) {
            warn(log, path, raw, defaultValue);
            return defaultValue;
        }
        return parsed;
    }

    static boolean readBoolean(ConfigurationSection config, String path, boolean defaultValue, Logger log) {
        if (config == null || !config.contains(path)) {
            return defaultValue;
        }
        Object raw = config.get(path);
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s) {
            String lower = s.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(lower)) {
                return true;
            }
            if ("false".equals(lower)) {
                return false;
            }
        }
        warn(log, path, raw, defaultValue);
        return defaultValue;
    }

    private static void warn(Logger log, String path, Object raw, Object fallback) {
        if (log != null) {
            log.warning(path + " 配置值非法（" + raw + "），已回退默认值 " + fallback + "。");
        }
    }
}
