package dev.openrail;

import java.util.List;
import java.util.Locale;

/**
 * Routing mode bound to a minecart item/entity or {@code [dest]} sign:
 * <ul>
 *   <li>{@link #OVERWORLD} (default): stay in the current dimension; cross-dimension portal edges are disabled.</li>
 *   <li>{@link #NETHER}: force travel via the Nether Express; route must cross at least one portal pair.</li>
 *   <li>{@link #AUTO}: choose the fastest route by total estimated time (including portal transfer cost).</li>
 * </ul>
 */
public enum RouteMode {
    OVERWORLD("overworld", "主世界"),
    NETHER("nether", "地狱快线"),
    AUTO("auto", "自动最快");

    public static final List<String> IDS = List.of("overworld", "nether", "auto");

    private final String id;
    private final String displayName;

    RouteMode(String id, String displayName) {
        this.id = id;
        this.displayName = displayName;
    }

    public String id() {
        return id;
    }

    /** Chinese human-readable label for lore and messages. */
    public String displayName() {
        return displayName;
    }

    /** Parses a route mode case-insensitively, or returns {@code null} if unrecognized/blank. */
    public static RouteMode parse(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "overworld" -> OVERWORLD;
            case "nether" -> NETHER;
            case "auto" -> AUTO;
            default -> null;
        };
    }

    /** Parses a route mode, returning {@code defaultMode} (or {@link #OVERWORLD}) if null/blank/invalid. */
    public static RouteMode parseOrDefault(String raw, RouteMode defaultMode) {
        RouteMode parsed = parse(raw);
        if (parsed != null) {
            return parsed;
        }
        return defaultMode == null ? OVERWORLD : defaultMode;
    }

    /** Tab-completion suggestions for route mode tokens matching {@code rawPrefix}. */
    public static List<String> complete(String rawPrefix) {
        String prefix = rawPrefix == null ? "" : rawPrefix.trim().toLowerCase(Locale.ROOT);
        return IDS.stream().filter(id -> id.startsWith(prefix)).toList();
    }
}
