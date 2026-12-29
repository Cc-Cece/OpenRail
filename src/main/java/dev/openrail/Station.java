package dev.openrail;

/**
 * A registered station platform: anchored to its platform rail block ({@code rail}), with its {@code [station]}
 * sign located {@code 1..maxDepth} blocks above it ({@code sign}).
 */
public record Station(BlockKey rail, BlockKey sign, String name, String description) {

    /** Platform anchor coordinate (the rail block). */
    public BlockKey location() {
        return rail;
    }

    /** Lower-case name, as matched against /dest. */
    public String key() {
        return DestinationStore.normalize(name);
    }
}
