package dev.openrail;

import java.util.Locale;

import org.bukkit.Material;

/**
 * Interior fill material for pedestrian ({@link PortalRegistry.PortalType#WALK}) {@code [portal]} frames,
 * parsed from line 3 of the sign (supporting English keywords and Chinese aliases).
 *
 * <ul>
 *   <li>{@link #WATER} ({@code water} / {@code 水}): fills frame interior with stationary {@link Material#WATER}.</li>
 *   <li>{@link #LAVA} ({@code lava} / {@code 岩浆}): fills frame interior with stationary {@link Material#LAVA}
 *       (with fire/lava immunity while inside).</li>
 *   <li>{@link #COBWEB} ({@code cobweb} / {@code 蛛网}): fills frame interior with {@link Material#COBWEB}.</li>
 *   <li>{@link #END} ({@code end} / {@code 末地}): fills frame interior with {@link Material#END_GATEWAY}
 *       (starry void cube with vanilla teleport suppressed).</li>
 *   <li>{@link #PARTICLE} ({@code particle} / {@code 粒子} / blank): no block fill; renders particle light curtain.</li>
 * </ul>
 */
public enum PortalFill {
    WATER("water", "水", Material.WATER),
    LAVA("lava", "岩浆", Material.LAVA),
    COBWEB("cobweb", "蛛网", Material.COBWEB),
    END("end", "末地星空", Material.END_GATEWAY),
    PARTICLE("particle", "粒子光幕", null);

    private final String id;
    private final String displayName;
    private final Material blockMaterial;

    PortalFill(String id, String displayName, Material blockMaterial) {
        this.id = id;
        this.displayName = displayName;
        this.blockMaterial = blockMaterial;
    }

    /** Canonical lowercase identifier persisted in {@code portals.yml}. */
    public String id() {
        return id;
    }

    /** Human-readable Chinese label for builder feedback. */
    public String displayName() {
        return displayName;
    }

    /** Block material placed inside the frame interior, or {@code null} for {@link #PARTICLE}. */
    public Material blockMaterial() {
        return blockMaterial;
    }

    /** Whether this fill mode places real blocks inside the portal frame interior. */
    public boolean fillsBlocks() {
        return blockMaterial != null;
    }

    /**
     * Parses a fill material keyword or Chinese alias case-insensitively.
     * Returns {@code null} for blank or unrecognized input.
     */
    public static PortalFill parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "water", "水" -> WATER;
            case "lava", "岩浆", "熔岩" -> LAVA;
            case "cobweb", "web", "蛛网", "蜘蛛网" -> COBWEB;
            case "end", "end_gateway", "end_portal", "末地", "末地星空", "星空" -> END;
            case "particle", "particles", "粒子", "光幕" -> PARTICLE;
            default -> null;
        };
    }

    /** Parses a fill material, returning {@code defaultFill} (or {@link #PARTICLE}) when blank or unrecognized. */
    public static PortalFill parseOrDefault(String raw, PortalFill defaultFill) {
        PortalFill parsed = parse(raw);
        if (parsed != null) {
            return parsed;
        }
        return defaultFill == null ? PARTICLE : defaultFill;
    }
}
