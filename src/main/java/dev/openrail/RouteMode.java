package dev.openrail;

import java.util.List;
import java.util.Locale;

/**
 * Routing tier bound to a minecart item/entity or {@code [dest]} sign (five tiers):
 * <ul>
 *   <li>{@link #NORMAL} (default): plain track only; all portal teleport edges are disabled.</li>
 *   <li>{@link #P_DIRECT}: direct (same-dimension) portals preferred; never enters the Nether.</li>
 *   <li>{@link #P_NETHER}: nether (cross-dimension) portals preferred; never uses direct portals.</li>
 *   <li>{@link #P}: portal preferred; both direct and nether portals allowed (full name {@code portal}).</li>
 *   <li>{@link #AUTO}: choose the fastest route by total estimated time (including portal transfer cost).</li>
 * </ul>
 * Legacy values stay readable forever: {@code overworld} parses as {@link #NORMAL} and {@code nether}
 * as {@link #P_NETHER}, so old minecart items/entities with those PDC values keep working. New writes
 * always use the new tier ids.
 */
public enum RouteMode {
    NORMAL("normal", "普通路线"),
    P_DIRECT("p-direct", "直达门优先"),
    P_NETHER("p-nether", "地狱门优先"),
    P("p", "传送门优先"),
    AUTO("auto", "自动最快");

    /** The five tier ids offered by tab completion, in display order. */
    public static final List<String> IDS = List.of("normal", "p-direct", "p-nether", "p", "auto");

    /** Human-readable list of the five tiers for usage/error messages. */
    public static final String IDS_TEXT = "normal / p-direct / p-nether / p / auto";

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

    /** True for the three portal tiers ({@link #P_DIRECT}, {@link #P_NETHER}, {@link #P}). */
    public boolean isPortalTier() {
        return this == P_DIRECT || this == P_NETHER || this == P;
    }

    /**
     * Whether this tier may traverse a portal teleport edge tagged {@code kind}:
     * normal allows none, p-direct only direct, p-nether only nether, p/auto allow both.
     */
    public boolean allowsPortalKind(PortalKind kind) {
        if (kind == null) {
            return false;
        }
        return switch (this) {
            case NORMAL -> false;
            case P_DIRECT -> kind == PortalKind.DIRECT;
            case P_NETHER -> kind == PortalKind.NETHER;
            case P, AUTO -> true;
        };
    }

    /**
     * Fallback chain used by {@code routing.portal-mode: force} + {@code portal-fallback: fallback}
     * when this tier cannot be sold (no usable portal of the required kind): the next tiers to try,
     * in order. {@code p-direct -> p -> auto -> normal}, {@code p-nether -> p -> auto -> normal},
     * {@code p -> auto -> normal}; auto/normal have no fallback (they never require a portal).
     */
    public List<RouteMode> fallbackChain() {
        return switch (this) {
            case P_DIRECT, P_NETHER -> List.of(P, AUTO, NORMAL);
            case P -> List.of(AUTO, NORMAL);
            case AUTO, NORMAL -> List.of();
        };
    }

    /**
     * Parses a route tier case-insensitively (surrounding spaces tolerated), including the aliases
     * {@code portal} -&gt; {@link #P}, {@code overworld} -&gt; {@link #NORMAL} and
     * {@code nether} -&gt; {@link #P_NETHER}; returns {@code null} if unrecognized/blank.
     */
    public static RouteMode parse(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "normal", "overworld" -> NORMAL;
            case "p-direct" -> P_DIRECT;
            case "p-nether", "nether" -> P_NETHER;
            case "p", "portal" -> P;
            case "auto" -> AUTO;
            default -> null;
        };
    }

    /** Parses a route tier, returning {@code defaultMode} (or {@link #NORMAL}) if null/blank/invalid. */
    public static RouteMode parseOrDefault(String raw, RouteMode defaultMode) {
        RouteMode parsed = parse(raw);
        if (parsed != null) {
            return parsed;
        }
        return defaultMode == null ? NORMAL : defaultMode;
    }

    /** Tab-completion suggestions for route tier tokens matching {@code rawPrefix} (the five tiers only). */
    public static List<String> complete(String rawPrefix) {
        String prefix = rawPrefix == null ? "" : rawPrefix.trim().toLowerCase(Locale.ROOT);
        return IDS.stream().filter(id -> id.startsWith(prefix)).toList();
    }
}
