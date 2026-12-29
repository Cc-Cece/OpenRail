package dev.openrail;

import java.util.List;
import java.util.UUID;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.entity.minecart.RideableMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;

/**
 * Handles placing destination-bound minecart items onto rails:
 * <ul>
 *   <li>If the destination station no longer exists: reclaims 1 item and refunds the fare.</li>
 *   <li>If the clicked rail cannot reach the destination: rejects placement (item kept) and notifies.</li>
 *   <li>Otherwise spawns a minecart with the destination stored in its entity PDC.</li>
 * </ul>
 */
public final class BoundCartListener implements Listener {

    private final BoundMinecartItem itemFactory;
    private final CartDestination cartDestination;
    private final StationRegistry stations;
    private final TripPlanner planner;
    private final EconomyService economy;
    private final SpeedSettings speedSettings;

    public BoundCartListener(BoundMinecartItem itemFactory, CartDestination cartDestination,
                             StationRegistry stations, TripPlanner planner, EconomyService economy) {
        this(itemFactory, cartDestination, stations, planner, economy, null);
    }

    public BoundCartListener(BoundMinecartItem itemFactory, CartDestination cartDestination,
                             StationRegistry stations, TripPlanner planner, EconomyService economy,
                             SpeedSettings speedSettings) {
        this.itemFactory = itemFactory;
        this.cartDestination = cartDestination;
        this.stations = stations;
        this.planner = planner;
        this.economy = economy;
        this.speedSettings = speedSettings;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlaceBoundCart(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) {
            return;
        }
        ItemStack held = event.getItem();
        String destKey = itemFactory.getDestination(held);
        if (destKey == null) {
            return;
        }
        Block clicked = event.getClickedBlock();
        if (clicked == null || !Tag.RAILS.isTagged(clicked.getType())) {
            return;
        }

        // Take full control of placing this bound minecart.
        event.setCancelled(true);
        Player player = event.getPlayer();
        EquipmentSlot hand = event.getHand();
        String savedName = itemFactory.getDestinationName(held);
        UUID buyer = itemFactory.getBuyer(held);
        Double boundSpeed = itemFactory.getBoundSpeed(held);
        RouteMode routeMode = itemFactory.getRouteMode(held);

        // 1. Check whether the destination station still exists.
        List<Station> destStations = stations.named(destKey);
        if (destStations.isEmpty()) {
            consumeOne(player, hand);
            double cruise = speedSettings == null ? SpeedSettings.DEFAULT_CRUISE_SPEED_BPS : speedSettings.cruiseSpeedBps();
            double refundAmount = economy.unitFare(boundSpeed, cruise, routeMode, routeMode.isPortalTier());
            EconomyService.RefundResult refund = economy.refund(player, refundAmount);
            if (refund.refunded()) {
                player.sendMessage(Component.text("目的地站点「" + savedName + "」已不存在，已收回绑定矿车并退还票价 "
                    + refund.formattedAmount() + "。", NamedTextColor.YELLOW));
            } else {
                player.sendMessage(Component.text("目的地站点「" + savedName + "」已不存在，已收回绑定矿车。",
                    NamedTextColor.YELLOW));
            }
            return;
        }

        String destDisplay = destStations.getFirst().name();

        // 2. Check three-state reachability from this rail to the destination under the bound route mode.
        TripPlanner.RailPlan plan = planner.planFromRail(clicked, destKey, routeMode);
        if (plan.reachability() == Reachability.UNREACHABLE) {
            if (routeMode.isPortalTier()) {
                player.sendMessage(Component.text("此轨道无法经" + routeMode.displayName()
                    + "（" + routeMode.id() + "）到达目的地「" + destDisplay
                    + "」（未找到经过可用传送门的有效路径），无法放置该矿车。", NamedTextColor.RED));
            } else if (routeMode == RouteMode.NORMAL
                && planner.planFromRail(clicked, destKey, RouteMode.P).reachability() != Reachability.UNREACHABLE) {
                player.sendMessage(Component.text("此轨道通过普通路线（normal）无法到达目的地「" + destDisplay
                    + "」，但传送门路线可达，可改用 p / p-direct / p-nether / auto 路线矿车。", NamedTextColor.RED));
            } else {
                player.sendMessage(Component.text("此轨道无法到达目的地「" + destDisplay + "」，无法放置该矿车。",
                    NamedTextColor.RED));
            }
            return;
        }
        if (plan.alreadyAtDestination()) {
            player.sendMessage(Component.text("当前轨道已经在目的地「" + destDisplay + "」站台了。",
                NamedTextColor.YELLOW));
            return;
        }

        // 3. Consume item (except in Creative) and spawn the bound minecart on the rail.
        if (player.getGameMode() != GameMode.CREATIVE) {
            consumeOne(player, hand);
        }
        Location spawnLoc = new Location(clicked.getWorld(),
            clicked.getX() + 0.5, clicked.getY() + 0.0625, clicked.getZ() + 0.5);
        RideableMinecart cart = clicked.getWorld().spawn(spawnLoc, RideableMinecart.class);
        cart.setVelocity(new Vector(0, 0, 0));
        cartDestination.setDestination(cart, destKey, destDisplay);
        cartDestination.setRouteMode(cart, routeMode);
        if (boundSpeed != null) {
            cartDestination.setBoundSpeed(cart, boundSpeed);
        }
        if (buyer != null) {
            cartDestination.setBuyer(cart, buyer);
        }

        String speedTag = boundSpeed == null ? "" : "（速度 " + BoundMinecartItem.formatSpeed(boundSpeed) + " 格/秒）";
        String routeTag = "（路线：" + routeMode.displayName() + "）";
        if (plan.reachability() == Reachability.UNKNOWN) {
            player.sendMessage(Component.text("已放置前往「" + destDisplay + "」的绑定矿车" + speedTag + routeTag + "，上车即可发车。", NamedTextColor.GREEN)
                .append(Component.text(" 提示：路线含未加载区块，行驶中将自动补全路线。", NamedTextColor.YELLOW)));
        } else {
            player.sendMessage(Component.text("已放置前往「" + destDisplay + "」的绑定矿车" + speedTag + routeTag + "，上车即可自动发车导航。",
                NamedTextColor.GREEN));
        }
    }

    private static void consumeOne(Player player, EquipmentSlot hand) {
        if (hand == EquipmentSlot.OFF_HAND) {
            ItemStack item = player.getInventory().getItemInOffHand();
            if (item.getAmount() <= 1) {
                player.getInventory().setItemInOffHand(null);
            } else {
                item.setAmount(item.getAmount() - 1);
            }
        } else {
            ItemStack item = player.getInventory().getItemInMainHand();
            if (item.getAmount() <= 1) {
                player.getInventory().setItemInMainHand(null);
            } else {
                item.setAmount(item.getAmount() - 1);
            }
        }
    }
}
