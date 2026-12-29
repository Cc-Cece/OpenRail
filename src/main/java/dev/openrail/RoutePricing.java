package dev.openrail;

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;

/**
 * Per-route-tier ticket pricing from {@code config.yml}:
 * <pre>
 * economy:
 *   route-pricing: multiplier   # multiplier (default) / fixed
 *   route-multipliers:          # multiplier mode: base fare x tier multiplier
 *     normal: 1.0
 *     p-direct: 2.0
 *     p-nether: 2.0
 *     p: 2.0
 *     auto: 1.0
 *   route-fixed-prices:         # fixed mode: standalone price per tier
 *     normal: 5
 *     p-direct: 12
 *     p-nether: 8
 *     p: 10
 *     auto: 5
 *   fixed-speed-multiplier: true  # fixed mode: whether fast/slow speed multipliers still stack
 * </pre>
 * Pricing always follows the tier actually sold: {@code auto} pays the portal price ({@code p} tier)
 * when its chosen route crosses a portal and the {@code auto} price otherwise; a downgraded sale
 * pays the downgraded tier. Speed multipliers (fast x2 / slow x0.5 by default) stack on top in
 * multiplier mode, and in fixed mode only when {@code fixed-speed-multiplier} is true.
 * Free signs / the free permission still override everything to 0 (handled by {@link EconomyService}).
 */
record RoutePricing(PricingMode mode, Map<RouteMode, Double> multipliers,
                    Map<RouteMode, Double> fixedPrices, boolean fixedSpeedMultiplier) {

    enum PricingMode {
        MULTIPLIER,
        FIXED
    }

    static final RoutePricing DEFAULTS = new RoutePricing(
        PricingMode.MULTIPLIER, defaultMultipliers(), defaultFixedPrices(), true);

    RoutePricing {
        if (mode == null) {
            mode = PricingMode.MULTIPLIER;
        }
        multipliers = sanitize(multipliers, defaultMultipliers());
        fixedPrices = sanitize(fixedPrices, defaultFixedPrices());
    }

    private static Map<RouteMode, Double> defaultMultipliers() {
        Map<RouteMode, Double> map = new EnumMap<>(RouteMode.class);
        map.put(RouteMode.NORMAL, 1.0);
        map.put(RouteMode.P_DIRECT, 2.0);
        map.put(RouteMode.P_NETHER, 2.0);
        map.put(RouteMode.P, 2.0);
        map.put(RouteMode.AUTO, 1.0);
        return map;
    }

    private static Map<RouteMode, Double> defaultFixedPrices() {
        Map<RouteMode, Double> map = new EnumMap<>(RouteMode.class);
        map.put(RouteMode.NORMAL, 5.0);
        map.put(RouteMode.P_DIRECT, 12.0);
        map.put(RouteMode.P_NETHER, 8.0);
        map.put(RouteMode.P, 10.0);
        map.put(RouteMode.AUTO, 5.0);
        return map;
    }

    private static Map<RouteMode, Double> sanitize(Map<RouteMode, Double> values,
                                                   Map<RouteMode, Double> defaults) {
        Map<RouteMode, Double> out = new EnumMap<>(defaults);
        if (values != null) {
            for (Map.Entry<RouteMode, Double> e : values.entrySet()) {
                Double v = e.getValue();
                if (e.getKey() != null && v != null && Double.isFinite(v) && v >= 0.0) {
                    out.put(e.getKey(), v);
                }
            }
        }
        return Map.copyOf(out);
    }

    /**
     * The tier whose price applies for a sale of {@code actualMode} whose chosen route
     * {@code usesPortal}: auto-through-portal pays as {@code p}; a portal tier that somehow did
     * not cross a portal pays as {@code normal} (defensive; resolution normally rewrites it).
     */
    static RouteMode pricingTier(RouteMode actualMode, boolean usesPortal) {
        RouteMode mode = actualMode == null ? RouteMode.NORMAL : actualMode;
        if (mode == RouteMode.AUTO) {
            return usesPortal ? RouteMode.P : RouteMode.AUTO;
        }
        if (mode.isPortalTier() && !usesPortal) {
            return RouteMode.NORMAL;
        }
        return mode;
    }

    /**
     * Unit fare for one cart of the actually-sold tier. {@code baseFare} is {@code economy.fare}
     * (only used in multiplier mode). Speed stacking reuses
     * {@link EconomyService#calculateUnitFare} so fast/slow semantics stay identical.
     */
    double unitFare(double baseFare, RouteMode actualMode, boolean usesPortal,
                    Double boundSpeedBps, double cruiseSpeedBps,
                    double fastMultiplier, double slowMultiplier) {
        RouteMode tier = pricingTier(actualMode, usesPortal);
        if (mode == PricingMode.FIXED) {
            double price = fixedPrices.getOrDefault(tier, 0.0);
            if (!fixedSpeedMultiplier) {
                return price;
            }
            return EconomyService.calculateUnitFare(
                price, boundSpeedBps, cruiseSpeedBps, fastMultiplier, slowMultiplier);
        }
        double base = Double.isFinite(baseFare) && baseFare > 0.0 ? baseFare : 0.0;
        double tierBase = base * multipliers.getOrDefault(tier, 1.0);
        return EconomyService.calculateUnitFare(
            tierBase, boundSpeedBps, cruiseSpeedBps, fastMultiplier, slowMultiplier);
    }

    /** Reads the {@code economy.route-*} keys; invalid values warn and fall back to defaults. */
    static RoutePricing load(ConfigurationSection config, Logger log) {
        if (config == null) {
            return DEFAULTS;
        }
        PricingMode mode = parseMode(config.get("economy.route-pricing"), log);
        Map<RouteMode, Double> multipliers = new EnumMap<>(RouteMode.class);
        Map<RouteMode, Double> fixed = new EnumMap<>(RouteMode.class);
        for (RouteMode tier : RouteMode.values()) {
            Double mult = readNonNegative(config, "economy.route-multipliers." + tier.id(), log);
            if (mult != null) {
                multipliers.put(tier, mult);
            }
            Double price = readNonNegative(config, "economy.route-fixed-prices." + tier.id(), log);
            if (price != null) {
                fixed.put(tier, price);
            }
        }
        boolean fixedSpeed = true;
        Object rawFixedSpeed = config.get("economy.fixed-speed-multiplier");
        if (rawFixedSpeed instanceof Boolean b) {
            fixedSpeed = b;
        } else if (rawFixedSpeed != null) {
            if (log != null) {
                log.warning("economy.fixed-speed-multiplier 配置值无效（" + rawFixedSpeed
                    + "），必须为 true 或 false，已回退默认值 true。");
            }
        }
        return new RoutePricing(mode, multipliers, fixed, fixedSpeed);
    }

    static PricingMode parseMode(Object raw, Logger log) {
        if (raw == null) {
            return PricingMode.MULTIPLIER;
        }
        if (raw instanceof String s) {
            String normalized = s.trim().toLowerCase(Locale.ROOT);
            if ("multiplier".equals(normalized)) {
                return PricingMode.MULTIPLIER;
            }
            if ("fixed".equals(normalized)) {
                return PricingMode.FIXED;
            }
        }
        if (log != null) {
            log.warning("economy.route-pricing 配置值无效：\"" + raw
                + "\"，仅支持 multiplier 或 fixed，已回退为默认值 multiplier。");
        }
        return PricingMode.MULTIPLIER;
    }

    private static Double readNonNegative(ConfigurationSection config, String path, Logger log) {
        if (!config.contains(path)) {
            return null;
        }
        Object raw = config.get(path);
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
        if (!Double.isFinite(value) || value < 0.0) {
            if (log != null) {
                log.warning(path + " 配置值无效（" + raw + "），必须为非负数，已回退该档默认值。");
            }
            return null;
        }
        return value;
    }
}
