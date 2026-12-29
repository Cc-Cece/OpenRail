package dev.openrail;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/**
 * Optional Vault economy integration for minecart ticket fares.
 * Never imports Vault classes directly so the plugin runs cleanly without Vault installed.
 */
public interface EconomyService {

    String FREE_PERMISSION = "openrail.fare.free";
    double DEFAULT_FAST_MULTIPLIER = 2.0;
    double DEFAULT_SLOW_MULTIPLIER = 0.5;

    record PriceQuote(boolean valid, boolean free, long exactLongAmount, double totalAmount) {
        static PriceQuote invalid() {
            return new PriceQuote(false, false, 0L, 0.0);
        }

        static PriceQuote freeQuote() {
            return new PriceQuote(true, true, 0L, 0.0);
        }

        static PriceQuote ofLong(long amount) {
            return new PriceQuote(true, amount <= 0L, amount, (double) amount);
        }

        static PriceQuote ofDouble(double amount) {
            return new PriceQuote(true, amount <= 0.0, 0L, amount);
        }
    }

    record ChargeResult(boolean success, double amount, String formattedAmount, String failureMessage) {
        static ChargeResult free() {
            return new ChargeResult(true, 0.0, "", null);
        }

        static ChargeResult paid(double amount, String formatted) {
            return new ChargeResult(true, amount, formatted, null);
        }

        static ChargeResult failed(String reason) {
            return new ChargeResult(false, 0.0, "", reason);
        }
    }

    record RefundResult(boolean refunded, double amount, String formattedAmount) {
        static RefundResult none() {
            return new RefundResult(false, 0.0, "");
        }
    }

    double fare();

    default double fastMultiplier() {
        return DEFAULT_FAST_MULTIPLIER;
    }

    default double slowMultiplier() {
        return DEFAULT_SLOW_MULTIPLIER;
    }

    /** Computes the effective unit fare for a cart with optional bound speed compared against cruise speed. */
    default double unitFare(Double boundSpeedBps, double cruiseSpeedBps) {
        return calculateUnitFare(fare(), boundSpeedBps, cruiseSpeedBps, fastMultiplier(), slowMultiplier());
    }

    /** Per-route-tier pricing policy ({@code economy.route-pricing} etc.). */
    default RoutePricing routePricing() {
        return RoutePricing.DEFAULTS;
    }

    /**
     * Unit fare for the route tier actually sold: tier multiplier/fixed price per
     * {@link RoutePricing}, with fast/slow speed stacking. {@code usesPortal} prices
     * {@code auto} through a portal at the portal price.
     */
    default double unitFare(Double boundSpeedBps, double cruiseSpeedBps,
                            RouteMode actualMode, boolean usesPortal) {
        return routePricing().unitFare(fare(), actualMode, usesPortal,
            boundSpeedBps, cruiseSpeedBps, fastMultiplier(), slowMultiplier());
    }

    boolean isAvailable();

    /** Returns true if {@code player} pays 0 for tickets (via sign, permission, config, or missing Vault). */
    boolean isFree(Player player, boolean signFree);

    /** Formats a currency amount for player-facing messages. */
    String format(double amount);

    /**
     * Checks whether {@code player} can afford {@code amount} without withdrawing funds.
     * Returns {@link ChargeResult#free()} if free/affordable, or {@link ChargeResult#failed(String)}
     * with a Chinese insufficient-balance message using {@code actionLabel}.
     */
    default ChargeResult checkBalance(Player player, double amount, String actionLabel) {
        return ChargeResult.free();
    }

    /** Charges {@code player} for a single ticket (unless free via sign, permission, config, or missing Vault). */
    default ChargeResult charge(Player player, boolean signFree) {
        return charge(player, signFree, 1L);
    }

    /** Charges {@code player} for {@code quantity} tickets at the base fare atomically; rejects on insufficient balance. */
    default ChargeResult charge(Player player, boolean signFree, long quantity) {
        return charge(player, signFree, quantity, fare());
    }

    /** Charges {@code player} for {@code quantity} tickets at {@code unitFare} atomically; rejects on insufficient balance. */
    ChargeResult charge(Player player, boolean signFree, long quantity, double unitFare);

    /** Refunds the flat fare to {@code player} (e.g. when a bound cart's destination no longer exists). */
    default RefundResult refund(Player player) {
        return refund(player, fare());
    }

    /** Refunds {@code amount} to {@code player} (e.g. when a speed-bound cart's destination no longer exists). */
    RefundResult refund(Player player, double amount);

    /**
     * Computes unit fare for a cart:
     * <ul>
     *   <li>Normal cart ({@code boundSpeedBps == null}): {@code baseFare}</li>
     *   <li>Fast cart ({@code boundSpeedBps > cruiseSpeedBps}): {@code baseFare * fastMultiplier}</li>
     *   <li>Slow cart ({@code boundSpeedBps <= cruiseSpeedBps}): {@code ceil(baseFare * slowMultiplier)}</li>
     * </ul>
     * Uses {@link BigDecimal} to avoid binary floating-point overshoot in {@code ceil}.
     */
    static double calculateUnitFare(double baseFare, Double boundSpeedBps, double cruiseSpeedBps,
                                    double fastMultiplier, double slowMultiplier) {
        if (!Double.isFinite(baseFare) || baseFare <= 0.0) {
            return 0.0;
        }
        if (boundSpeedBps == null || !Double.isFinite(boundSpeedBps)) {
            return baseFare;
        }
        double cruise = (Double.isFinite(cruiseSpeedBps) && cruiseSpeedBps > 0.0)
            ? cruiseSpeedBps
            : SpeedSettings.DEFAULT_CRUISE_SPEED_BPS;
        if (boundSpeedBps > cruise) {
            if (!Double.isFinite(fastMultiplier) || fastMultiplier <= 0.0) {
                return 0.0;
            }
            return BigDecimal.valueOf(baseFare)
                .multiply(BigDecimal.valueOf(fastMultiplier))
                .doubleValue();
        }
        if (!Double.isFinite(slowMultiplier) || slowMultiplier <= 0.0) {
            return 0.0;
        }
        return BigDecimal.valueOf(baseFare)
            .multiply(BigDecimal.valueOf(slowMultiplier))
            .setScale(0, RoundingMode.CEILING)
            .doubleValue();
    }

    /** Reads a non-negative multiplier from {@code primaryPath} (or {@code fallbackPath} if unset). */
    static double readMultiplier(ConfigurationSection config, String primaryPath, String fallbackPath,
                                 double defaultValue, Logger log) {
        if (config == null) {
            return defaultValue;
        }
        String path = null;
        if (config.contains(primaryPath, true)) {
            path = primaryPath;
        } else if (fallbackPath != null && config.contains(fallbackPath, true)) {
            path = fallbackPath;
        } else if (config.contains(primaryPath)) {
            path = primaryPath;
        } else if (fallbackPath != null && config.contains(fallbackPath)) {
            path = fallbackPath;
        }
        if (path == null) {
            return defaultValue;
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
                log.warning(path + " 配置值无效（" + raw + "），必须为非负数，已恢复默认值 " + defaultValue);
            }
            return defaultValue;
        }
        return value;
    }

    /**
     * Computes {@code unitFare * quantity} with {@code long} overflow protection.
     * Uses exact {@code long} multiplication for integer fares, and {@link BigDecimal} bounded by
     * {@link Long#MAX_VALUE} for fractional fares.
     */
    static PriceQuote calculateTotalPrice(double unitFare, long quantity) {
        if (quantity <= 0L) {
            return PriceQuote.invalid();
        }
        if (!Double.isFinite(unitFare) || unitFare <= 0.0) {
            return PriceQuote.freeQuote();
        }
        if (unitFare == Math.rint(unitFare) && unitFare <= (double) Long.MAX_VALUE) {
            long unitLong = (long) unitFare;
            if ((double) unitLong == unitFare) {
                try {
                    long total = Math.multiplyExact(unitLong, quantity);
                    return PriceQuote.ofLong(total);
                } catch (ArithmeticException e) {
                    return PriceQuote.invalid();
                }
            }
        }
        BigDecimal totalBd = BigDecimal.valueOf(unitFare).multiply(BigDecimal.valueOf(quantity));
        if (totalBd.compareTo(BigDecimal.valueOf(Long.MAX_VALUE)) > 0) {
            return PriceQuote.invalid();
        }
        double total = totalBd.doubleValue();
        if (!Double.isFinite(total)) {
            return PriceQuote.invalid();
        }
        return PriceQuote.ofDouble(total);
    }

    /** Formats a numeric amount cleanly without scientific notation or redundant trailing decimals. */
    static String formatPlainAmount(double amount) {
        if (!Double.isFinite(amount) || amount <= 0.0) {
            return "0";
        }
        return BigDecimal.valueOf(amount).stripTrailingZeros().toPlainString();
    }

    /** Hooks Vault Economy if available; otherwise logs a warning and returns a free no-op implementation. */
    static EconomyService create(Plugin plugin, double rawFare) {
        return create(plugin, rawFare, DEFAULT_FAST_MULTIPLIER, DEFAULT_SLOW_MULTIPLIER);
    }

    /** Hooks Vault Economy if available; otherwise logs a warning and returns a free no-op implementation. */
    static EconomyService create(Plugin plugin, double rawFare, double rawFastMultiplier, double rawSlowMultiplier) {
        return create(plugin, rawFare, rawFastMultiplier, rawSlowMultiplier, RoutePricing.DEFAULTS);
    }

    /** Hooks Vault Economy if available; otherwise logs a warning and returns a free no-op implementation. */
    static EconomyService create(Plugin plugin, double rawFare, double rawFastMultiplier, double rawSlowMultiplier,
                                 RoutePricing routePricing) {
        double fare = Double.isFinite(rawFare) && rawFare > 0.0 ? rawFare : 0.0;
        double fastMult = Double.isFinite(rawFastMultiplier) && rawFastMultiplier >= 0.0
            ? rawFastMultiplier : DEFAULT_FAST_MULTIPLIER;
        double slowMult = Double.isFinite(rawSlowMultiplier) && rawSlowMultiplier >= 0.0
            ? rawSlowMultiplier : DEFAULT_SLOW_MULTIPLIER;
        if (plugin.getServer().getPluginManager().getPlugin("Vault") == null) {
            plugin.getLogger().warning("未检测到 Vault 插件，乘车票价将默认免费。");
            return new FreeEconomy(fare, fastMult, slowMult, routePricing);
        }
        try {
            EconomyService hooked = VaultEconomyBridge.hook(plugin, fare, fastMult, slowMult, routePricing);
            if (hooked != null) {
                return hooked;
            }
            plugin.getLogger().warning("检测到 Vault 但未找到已注册的经济插件，乘车票价将默认免费。");
            return new FreeEconomy(fare, fastMult, slowMult, routePricing);
        } catch (Throwable t) {
            plugin.getLogger().log(Level.WARNING, "接入 Vault 经济系统失败，乘车票价将默认免费。", t);
            return new FreeEconomy(fare, fastMult, slowMult, routePricing);
        }
    }

    final class FreeEconomy implements EconomyService {
        private final double fare;
        private final double fastMultiplier;
        private final double slowMultiplier;
        private final RoutePricing routePricing;

        FreeEconomy(double fare) {
            this(fare, DEFAULT_FAST_MULTIPLIER, DEFAULT_SLOW_MULTIPLIER);
        }

        FreeEconomy(double fare, double fastMultiplier, double slowMultiplier) {
            this(fare, fastMultiplier, slowMultiplier, RoutePricing.DEFAULTS);
        }

        FreeEconomy(double fare, double fastMultiplier, double slowMultiplier, RoutePricing routePricing) {
            this.fare = fare;
            this.fastMultiplier = fastMultiplier;
            this.slowMultiplier = slowMultiplier;
            this.routePricing = routePricing == null ? RoutePricing.DEFAULTS : routePricing;
        }

        @Override
        public double fare() {
            return fare;
        }

        @Override
        public double fastMultiplier() {
            return fastMultiplier;
        }

        @Override
        public double slowMultiplier() {
            return slowMultiplier;
        }

        @Override
        public RoutePricing routePricing() {
            return routePricing;
        }

        @Override
        public boolean isAvailable() {
            return false;
        }

        @Override
        public boolean isFree(Player player, boolean signFree) {
            return true;
        }

        @Override
        public String format(double amount) {
            return EconomyService.formatPlainAmount(amount);
        }

        @Override
        public ChargeResult charge(Player player, boolean signFree, long quantity, double unitFare) {
            if (quantity <= 0L) {
                return ChargeResult.failed("数量必须大于 0。");
            }
            return ChargeResult.free();
        }

        @Override
        public RefundResult refund(Player player, double amount) {
            return RefundResult.none();
        }
    }
}
