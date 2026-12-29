package dev.openrail;

/**
 * Tag of a paired-portal teleport edge, derived automatically from the two portal ends' dimensions
 * when the pair is registered: same dimension = {@link #DIRECT} （直达门）, different dimensions =
 * {@link #NETHER} （地狱门）. Route tiers filter teleport edges by this tag.
 */
public enum PortalKind {
    DIRECT("direct", "直达门"),
    NETHER("nether", "地狱门");

    private final String id;
    private final String displayName;

    PortalKind(String id, String displayName) {
        this.id = id;
        this.displayName = displayName;
    }

    public String id() {
        return id;
    }

    public String displayName() {
        return displayName;
    }

    /** Same world/dimension on both ends is a direct portal; anything else is a nether (cross-dimension) portal. */
    static PortalKind of(boolean sameWorld) {
        return sameWorld ? DIRECT : NETHER;
    }
}
