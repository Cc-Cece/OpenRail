package dev.openrail;

import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;

/**
 * The only class referencing Vault API types. Loaded dynamically by {@link EconomyService#create}
 * only when Vault is present on the server.
 */
final class VaultEconomyBridge implements EconomyService {

    private final Economy economy;
    private final double fare;
    private final double fastMultiplier;
    private final double slowMultiplier;
    private final RoutePricing routePricing;

    private VaultEconomyBridge(Economy economy, double fare, double fastMultiplier, double slowMultiplier,
                               RoutePricing routePricing) {
        this.economy = economy;
        this.fare = fare;
        this.fastMultiplier = fastMultiplier;
        this.slowMultiplier = slowMultiplier;
        this.routePricing = routePricing == null ? RoutePricing.DEFAULTS : routePricing;
    }

    static EconomyService hook(Plugin plugin, double fare, double fastMultiplier, double slowMultiplier,
                               RoutePricing routePricing) {
        RegisteredServiceProvider<Economy> rsp = plugin.getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null || rsp.getProvider() == null) {
            return null;
        }
        Economy econ = rsp.getProvider();
        plugin.getLogger().info("已接入 Vault 经济系统（" + econ.getName() + "），当前乘车票价：" + econ.format(fare) + "。");
        return new VaultEconomyBridge(econ, fare, fastMultiplier, slowMultiplier, routePricing);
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
        return true;
    }

    @Override
    public boolean isFree(Player player, boolean signFree) {
        return signFree || fare <= 0.0 || player.hasPermission(FREE_PERMISSION);
    }

    @Override
    public String format(double amount) {
        return economy.format(amount);
    }

    @Override
    public ChargeResult checkBalance(Player player, double amount, String actionLabel) {
        if (!Double.isFinite(amount) || amount <= 0.0 || player.hasPermission(FREE_PERMISSION)) {
            return ChargeResult.free();
        }
        if (!economy.has(player, amount)) {
            double balance = economy.getBalance(player);
            String label = (actionLabel == null || actionLabel.isBlank()) ? "本次操作" : actionLabel;
            return ChargeResult.failed("余额不足！" + label + "需要 " + economy.format(amount)
                + "，当前余额 " + economy.format(balance) + "。");
        }
        return ChargeResult.free();
    }

    @Override
    public ChargeResult charge(Player player, boolean signFree, long quantity, double unitFare) {
        if (quantity <= 0L) {
            return ChargeResult.failed("数量必须大于 0。");
        }
        if (signFree || !Double.isFinite(unitFare) || unitFare <= 0.0 || player.hasPermission(FREE_PERMISSION)) {
            return ChargeResult.free();
        }
        PriceQuote quote = EconomyService.calculateTotalPrice(unitFare, quantity);
        if (!quote.valid()) {
            return ChargeResult.failed("数量过大，总价超出可计算范围。");
        }
        double total = quote.totalAmount();
        if (!economy.has(player, total)) {
            double balance = economy.getBalance(player);
            String needText = quantity == 1L
                ? "购票需要 " + economy.format(total)
                : "购买 " + quantity + " 辆需要 " + economy.format(total);
            return ChargeResult.failed("余额不足！" + needText
                + "，当前余额 " + economy.format(balance) + "。");
        }
        // Fare is withdrawn and destroyed (not deposited into any account).
        EconomyResponse resp = economy.withdrawPlayer(player, total);
        if (!resp.transactionSuccess()) {
            String reason = resp.errorMessage == null || resp.errorMessage.isBlank()
                ? "扣款失败，请稍后重试。"
                : "扣款失败：" + resp.errorMessage;
            return ChargeResult.failed(reason);
        }
        return ChargeResult.paid(total, economy.format(total));
    }

    @Override
    public RefundResult refund(Player player, double amount) {
        if (!Double.isFinite(amount) || amount <= 0.0 || player.hasPermission(FREE_PERMISSION)) {
            return RefundResult.none();
        }
        EconomyResponse resp = economy.depositPlayer(player, amount);
        if (!resp.transactionSuccess()) {
            return RefundResult.none();
        }
        return new RefundResult(true, amount, economy.format(amount));
    }
}
