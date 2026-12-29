package dev.openrail;

import java.awt.Color;
import java.util.Locale;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

/**
 * Fault-tolerant configuration for web-map integrations ({@code web-map.*} in {@code config.yml},
 * with backwards-compatible fallback to legacy {@code bluemap.*} settings).
 */
public final class WebMapSettings {

    public static final String ROOT = "web-map";
    public static final String DEFAULT_STATIONS_LABEL = "Rail Stations";
    public static final String DEFAULT_LINES_LABEL = "Rail Lines";
    public static final String DEFAULT_LINE_COLOR = "#c96f35";
    public static final int DEFAULT_LINE_WIDTH = 4;

    private final boolean enabled;
    private final boolean blueMapEnabled;
    private final boolean pl3xMapEnabled;
    private final boolean squaremapEnabled;
    private final boolean dynmapEnabled;
    private final String stationsLabel;
    private final String linesLabel;
    private final String lineColorHex;
    private final int lineWidth;

    public WebMapSettings(boolean enabled, boolean blueMapEnabled, boolean pl3xMapEnabled,
                          boolean squaremapEnabled, boolean dynmapEnabled,
                          String stationsLabel, String linesLabel, String lineColorHex, int lineWidth) {
        this.enabled = enabled;
        this.blueMapEnabled = blueMapEnabled;
        this.pl3xMapEnabled = pl3xMapEnabled;
        this.squaremapEnabled = squaremapEnabled;
        this.dynmapEnabled = dynmapEnabled;
        this.stationsLabel = (stationsLabel == null || stationsLabel.isBlank()) ? DEFAULT_STATIONS_LABEL : stationsLabel;
        this.linesLabel = (linesLabel == null || linesLabel.isBlank()) ? DEFAULT_LINES_LABEL : linesLabel;
        this.lineColorHex = normalizeHexColor(lineColorHex, DEFAULT_LINE_COLOR);
        this.lineWidth = Math.max(1, lineWidth);
    }

    public static WebMapSettings defaults() {
        return new WebMapSettings(true, true, true, true, true,
            DEFAULT_STATIONS_LABEL, DEFAULT_LINES_LABEL, DEFAULT_LINE_COLOR, DEFAULT_LINE_WIDTH);
    }

    public static WebMapSettings load(ConfigurationSection config, Logger log) {
        boolean enabled = MapWallSettings.readBoolean(config, "web-map.enabled", true, log);
        boolean blueMapToggle = MapWallSettings.readBoolean(config, "web-map.bluemap", true, log);
        // Backwards compatibility: honor legacy bluemap.enabled: false if set.
        boolean legacyBlueMap = MapWallSettings.readBoolean(config, "bluemap.enabled", true, log);
        boolean blueMap = blueMapToggle && legacyBlueMap;
        boolean pl3xMap = MapWallSettings.readBoolean(config, "web-map.pl3xmap", true, log);
        boolean squaremap = MapWallSettings.readBoolean(config, "web-map.squaremap", true, log);
        boolean dynmap = MapWallSettings.readBoolean(config, "web-map.dynmap", true, log);

        String stationsLabel = readString(config, "web-map.stations-label",
            readString(config, "bluemap.stations-label", DEFAULT_STATIONS_LABEL));
        String linesLabel = readString(config, "web-map.lines-label",
            readString(config, "bluemap.lines-label", DEFAULT_LINES_LABEL));
        String rawColor = readString(config, "web-map.line-color",
            readString(config, "bluemap.line-color", DEFAULT_LINE_COLOR));
        String lineColor = normalizeHexColor(rawColor, DEFAULT_LINE_COLOR);
        if (log != null && rawColor != null && !rawColor.trim().equalsIgnoreCase(lineColor)
            && !("#" + rawColor.trim()).equalsIgnoreCase(lineColor)) {
            log.warning("web-map.line-color 配置值非法（" + rawColor + "），已回退默认值 " + DEFAULT_LINE_COLOR + "。");
        }
        int lineWidth = config != null && config.contains("web-map.line-width")
            ? MapWallSettings.readPositiveInt(config, "web-map.line-width", DEFAULT_LINE_WIDTH, log)
            : MapWallSettings.readPositiveInt(config, "bluemap.line-width", DEFAULT_LINE_WIDTH, log);

        return new WebMapSettings(enabled, blueMap, pl3xMap, squaremap, dynmap,
            stationsLabel, linesLabel, lineColor, lineWidth);
    }

    public boolean enabled() {
        return enabled;
    }

    public boolean isBlueMapActive() {
        return enabled && blueMapEnabled;
    }

    public boolean isPl3xMapActive() {
        return enabled && pl3xMapEnabled;
    }

    public boolean isSquaremapActive() {
        return enabled && squaremapEnabled;
    }

    public boolean isDynmapActive() {
        return enabled && dynmapEnabled;
    }

    public String stationsLabel() {
        return stationsLabel;
    }

    public String linesLabel() {
        return linesLabel;
    }

    public String lineColorHex() {
        return lineColorHex;
    }

    public int lineColorRgb() {
        return parseRgb(lineColorHex, 0xC96F35);
    }

    public int lineColorArgb() {
        return 0xFF000000 | lineColorRgb();
    }

    public Color lineColorAwt() {
        return new Color(lineColorRgb());
    }

    public int lineWidth() {
        return lineWidth;
    }

    static String normalizeHexColor(String raw, String fallback) {
        if (raw == null) {
            return fallback;
        }
        String s = raw.trim();
        if (s.startsWith("#")) {
            s = s.substring(1);
        }
        if (s.length() == 6 && isHex(s)) {
            return "#" + s.toLowerCase(Locale.ROOT);
        }
        return fallback;
    }

    static int parseRgb(String hex, int fallback) {
        if (hex == null) {
            return fallback;
        }
        String s = hex.trim();
        if (s.startsWith("#")) {
            s = s.substring(1);
        }
        if (s.length() != 6 || !isHex(s)) {
            return fallback;
        }
        return Integer.parseInt(s, 16);
    }

    private static boolean isHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String readString(ConfigurationSection config, String path, String fallback) {
        if (config == null || !config.contains(path)) {
            return fallback;
        }
        String val = config.getString(path);
        return (val == null || val.isBlank()) ? fallback : val;
    }
}
