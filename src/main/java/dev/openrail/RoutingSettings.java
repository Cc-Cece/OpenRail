package dev.openrail;

import java.util.Locale;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

/**
 * Global portal-routing policy from {@code config.yml}:
 * <pre>
 * routing:
 *   portal-mode: prefer        # prefer (default) / force
 *   portal-fallback: fallback  # fallback (default) / strict; only used when portal-mode is force
 *   portal-cost-factor: 0.5    # prefer mode: portal teleport edges cost this fraction when searching
 * </pre>
 * <ul>
 *   <li>{@link PortalMode#PREFER}: portal tiers search with discounted portal-edge cost
 *       ({@code portal-cost-factor}); if no usable portal exists or the detour is not worth it even
 *       discounted, the plain-track route is sold instead (ticket written as {@code normal}) with a
 *       chat notice.</li>
 *   <li>{@link PortalMode#FORCE} + {@link PortalFallback#FALLBACK}: a portal tier is only sold when
 *       the route really crosses a portal of the allowed kind; otherwise the sale automatically
 *       downgrades along the tier's fallback chain with a notice naming the actual tier.</li>
 *   <li>{@link PortalMode#FORCE} + {@link PortalFallback#STRICT}: no usable portal means the purchase
 *       fails with an error listing which tiers this line can actually buy; nothing is charged.</li>
 * </ul>
 * Invalid values fall back to the defaults with a log warning.
 */
record RoutingSettings(PortalMode portalMode, PortalFallback portalFallback, double portalCostFactor) {

    enum PortalMode {
        PREFER,
        FORCE
    }

    enum PortalFallback {
        FALLBACK,
        STRICT
    }

    static final double DEFAULT_PORTAL_COST_FACTOR = 0.5;
    static final RoutingSettings DEFAULTS = new RoutingSettings(
        PortalMode.PREFER, PortalFallback.FALLBACK, DEFAULT_PORTAL_COST_FACTOR);

    RoutingSettings {
        if (portalMode == null) {
            portalMode = PortalMode.PREFER;
        }
        if (portalFallback == null) {
            portalFallback = PortalFallback.FALLBACK;
        }
        if (!Double.isFinite(portalCostFactor) || portalCostFactor <= 0.0) {
            portalCostFactor = DEFAULT_PORTAL_COST_FACTOR;
        }
    }

    boolean isForce() {
        return portalMode == PortalMode.FORCE;
    }

    boolean isStrict() {
        return isForce() && portalFallback == PortalFallback.STRICT;
    }

    /** Reads {@code routing.portal-mode} / {@code routing.portal-fallback} / {@code routing.portal-cost-factor}. */
    static RoutingSettings load(ConfigurationSection config, Logger log) {
        if (config == null) {
            return DEFAULTS;
        }
        PortalMode mode = parsePortalMode(config.get("routing.portal-mode"), log);
        PortalFallback fallback = parsePortalFallback(config.get("routing.portal-fallback"), log);
        double factor = parseCostFactor(config.get("routing.portal-cost-factor"), log);
        return new RoutingSettings(mode, fallback, factor);
    }

    static PortalMode parsePortalMode(Object raw, Logger log) {
        if (raw == null) {
            return PortalMode.PREFER;
        }
        if (raw instanceof String s) {
            String normalized = s.trim().toLowerCase(Locale.ROOT);
            if ("prefer".equals(normalized)) {
                return PortalMode.PREFER;
            }
            if ("force".equals(normalized)) {
                return PortalMode.FORCE;
            }
        }
        if (log != null) {
            log.warning("routing.portal-mode 配置值无效：\"" + raw
                + "\"，仅支持 prefer 或 force，已回退为默认值 prefer。");
        }
        return PortalMode.PREFER;
    }

    static PortalFallback parsePortalFallback(Object raw, Logger log) {
        if (raw == null) {
            return PortalFallback.FALLBACK;
        }
        if (raw instanceof String s) {
            String normalized = s.trim().toLowerCase(Locale.ROOT);
            if ("fallback".equals(normalized)) {
                return PortalFallback.FALLBACK;
            }
            if ("strict".equals(normalized)) {
                return PortalFallback.STRICT;
            }
        }
        if (log != null) {
            log.warning("routing.portal-fallback 配置值无效：\"" + raw
                + "\"，仅支持 fallback 或 strict，已回退为默认值 fallback。");
        }
        return PortalFallback.FALLBACK;
    }

    static double parseCostFactor(Object raw, Logger log) {
        if (raw == null) {
            return DEFAULT_PORTAL_COST_FACTOR;
        }
        double value;
        if (raw instanceof Number n) {
            value = n.doubleValue();
        } else if (raw instanceof String s) {
            try {
                value = Double.parseDouble(s.trim());
            } catch (NumberFormatException e) {
                value = Double.NaN;
            }
        } else {
            value = Double.NaN;
        }
        if (!Double.isFinite(value) || value <= 0.0) {
            if (log != null) {
                log.warning("routing.portal-cost-factor 配置值无效（" + raw
                    + "），必须为正数，已回退默认值 " + DEFAULT_PORTAL_COST_FACTOR + "。");
            }
            return DEFAULT_PORTAL_COST_FACTOR;
        }
        return value;
    }
}
