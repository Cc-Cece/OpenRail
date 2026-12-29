package dev.openrail;

import java.util.Locale;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

/**
 * Global speed-control mode for destination-bound minecarts:
 * <ul>
 *   <li>{@link #PLUGIN} (default): destination-bound carts are driven by the plugin's constant-speed model
 *       (smooth acceleration/deceleration unaffected by gravity, friction, momentum, or powered rails);
 *       normal carts remain untouched.</li>
 *   <li>{@link #VANILLA}: restores the original vanilla physics and momentum-trimming logic in
 *       {@link CopperSpeedListener}.</li>
 * </ul>
 */
public enum SpeedMode {
    PLUGIN,
    VANILLA;

    public static final String CONFIG_PATH = "speed-mode";

    /** Reads {@value #CONFIG_PATH} from config, falling back to {@link #PLUGIN} with a warning on invalid values. */
    public static SpeedMode read(ConfigurationSection config, Logger log) {
        if (config == null || !config.contains(CONFIG_PATH)) {
            return PLUGIN;
        }
        return parse(config.get(CONFIG_PATH), log);
    }

    public static SpeedMode parse(String raw, Logger log) {
        return parse((Object) raw, log);
    }

    public static SpeedMode parse(Object raw, Logger log) {
        if (raw == null) {
            return PLUGIN;
        }
        if (raw instanceof String s) {
            String normalized = s.trim().toLowerCase(Locale.ROOT);
            if ("plugin".equals(normalized)) {
                return PLUGIN;
            }
            if ("vanilla".equals(normalized)) {
                return VANILLA;
            }
        }
        if (log != null) {
            log.warning(CONFIG_PATH + " 配置值无效：\"" + raw
                + "\"，仅支持 plugin 或 vanilla，已回退为默认值 plugin。");
        }
        return PLUGIN;
    }
}
