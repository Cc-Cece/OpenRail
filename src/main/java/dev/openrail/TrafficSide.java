package dev.openrail;

import java.util.Locale;

/**
 * Which side of a double-track railway carts should prefer to travel on.
 * In Minecraft's horizontal plane (North = -Z, East = +X, South = +Z, West = -X):
 * for heading (hx, hz), the right-hand normal is (-hz, hx) and the left-hand normal is (hz, -hx).
 */
public enum TrafficSide {
    RIGHT,
    LEFT;

    public static TrafficSide parse(String raw) {
        if (raw != null && raw.trim().toLowerCase(Locale.ROOT).equals("left")) {
            return LEFT;
        }
        return RIGHT;
    }

    /**
     * Positive when offset {@code (ox, oz)} lies on the preferred side of travel direction {@code (hx, hz)},
     * negative when on the opposite (wrong-way) side, and ~0 when collinear or degenerate.
     */
    public double sideScore(double hx, double hz, double ox, double oz) {
        double hLen = Math.hypot(hx, hz);
        if (hLen < 1e-6) {
            return 0.0;
        }
        double ux = hx / hLen;
        double uz = hz / hLen;
        double tx = this == RIGHT ? -uz : uz;
        double tz = this == RIGHT ? ux : -ux;
        return ox * tx + oz * tz;
    }
}
