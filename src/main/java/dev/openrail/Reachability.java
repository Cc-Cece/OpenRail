package dev.openrail;

/**
 * Three-state reachability result for route validation:
 * <ul>
 *   <li>{@link #REACHABLE}: confirmed reachable via a complete route in the current track graph.</li>
 *   <li>{@link #UNKNOWN}: no complete route yet, but unloaded chunks prevent ruling out a connection.</li>
 *   <li>{@link #UNREACHABLE}: confirmed unreachable (different world, or all relevant track is loaded and disconnected).</li>
 * </ul>
 */
public enum Reachability {
    REACHABLE,
    UNKNOWN,
    UNREACHABLE
}
