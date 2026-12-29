package dev.openrail;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.entity.minecart.RideableMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.util.Vector;

/**
 * Handles right-clicking {@code [dest]} fixed-destination signs:
 * validates the optional line-4 {@link RouteMode}, locates the sign's nearest owning station,
 * selects the preferred traffic-side platform track towards the destination under that route mode,
 * checks for an existing idle empty cart, charges the fare, and spawns a bound minecart ready to
 * auto-launch when boarded.
 */
public final class DestSignListener implements Listener {

    private final StationRegistry stations;
    private final TripPlanner planner;
    private final EconomyService economy;
    private final CartDestination cartDestination;
    private final double stationRadius;
    private final DestSignEditMenu editMenu;
    private final double cruiseSpeedBps;

    public DestSignListener(StationRegistry stations, TripPlanner planner, EconomyService economy,
                            CartDestination cartDestination, double stationRadius) {
        this(stations, planner, economy, cartDestination, stationRadius, null,
            SpeedSettings.DEFAULT_CRUISE_SPEED_BPS);
    }

    public DestSignListener(StationRegistry stations, TripPlanner planner, EconomyService economy,
                            CartDestination cartDestination, double stationRadius,
                            DestSignEditMenu editMenu, double cruiseSpeedBps) {
        this.stations = stations;
        this.planner = planner;
        this.economy = economy;
        this.cartDestination = cartDestination;
        this.stationRadius = Math.max(1.0, stationRadius);
        this.editMenu = editMenu;
        this.cruiseSpeedBps = cruiseSpeedBps > 0 ? cruiseSpeedBps : SpeedSettings.DEFAULT_CRUISE_SPEED_BPS;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK || event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Block clicked = event.getClickedBlock();
        if (clicked == null) {
            return;
        }
        DestSign.ReadResult read = DestSign.readResult(clicked);
        if (!read.isDestSign()) {
            return;
        }
        // Always prevent the vanilla sign-edit GUI from opening on [dest] signs.
        event.setCancelled(true);

        Player player = event.getPlayer();
        if (player.isSneaking() && editMenu != null) {
            editMenu.open(player, clicked, read);
            return;
        }
        if (read.invalidOptionsRaw() != null) {
            player.sendMessage(Component.text("此购票牌第三行「" + read.invalidOptionsRaw() + "」无效："
                + read.optionsErrorMessage() + "潜行右键可打开编辑菜单修正。", NamedTextColor.RED));
            return;
        }
        if (read.invalidRouteRaw() != null) {
            player.sendMessage(Component.text("此购票牌第四行路线「" + read.invalidRouteRaw()
                + "」无效，仅支持 " + RouteMode.IDS_TEXT + "（或留空默认 normal）。", NamedTextColor.RED));
            return;
        }
        DestSign sign = read.sign();
        if (sign == null) {
            return;
        }
        RouteMode routeMode = sign.routeMode();

        List<Station> destStations = stations.named(sign.destination());
        if (destStations.isEmpty()) {
            player.sendMessage(Component.text("目的地站点「" + sign.destination() + "」不存在，无法发车。", NamedTextColor.RED));
            return;
        }
        String destDisplay = destStations.getFirst().name();

        Station owningStation = stations.findNearest(clicked.getLocation(), stationRadius);
        if (owningStation == null) {
            player.sendMessage(Component.text("此牌附近 " + Math.round(stationRadius)
                + " 格内未找到所属站点，无法发车。", NamedTextColor.RED));
            return;
        }
        if (owningStation.key().equals(sign.destinationKey())) {
            player.sendMessage(Component.text("当前站点已经是目的地「" + destDisplay + "」了。", NamedTextColor.YELLOW));
            return;
        }

        List<Station> homePlatforms = stations.clusterPlatforms(owningStation, Math.max(64.0, stationRadius * 2.0));
        // Resolve the sign's tier under the global portal policy (prefer fallback / force
        // fallback-chain / strict rejection); ticket, cart tier and price follow the actual tier.
        Map<RouteMode, TripPlanner.PlatformPlan> plansByTier = new EnumMap<>(RouteMode.class);
        RouteResolver.Resolution resolution = RouteResolver.resolve(routeMode, planner.routingSettings(),
            tier -> {
                TripPlanner.PlatformPlan plan = plansByTier.computeIfAbsent(tier,
                    t -> planner.selectDeparturePlatform(homePlatforms, sign.destinationKey(), t));
                return switch (plan.reachability()) {
                    case REACHABLE -> RouteResolver.Probe.reachable(
                        plan.choice() != null && plan.choice().route() != null
                            && plan.choice().route().usesPortal());
                    case UNKNOWN -> RouteResolver.Probe.unknown();
                    case UNREACHABLE -> RouteResolver.Probe.unreachable();
                };
            }, destDisplay);
        if (!resolution.ok()) {
            player.sendMessage(Component.text("从本站「" + owningStation.name() + "」"
                + resolution.errorMessage(), NamedTextColor.RED));
            return;
        }
        RouteMode actualMode = resolution.actualMode();
        TripPlanner.PlatformPlan platformPlan = plansByTier.get(actualMode);
        if (platformPlan == null || platformPlan.choice() == null) {
            player.sendMessage(Component.text("从本站「" + owningStation.name()
                + "」无法通过轨道到达目的地「" + destDisplay + "」，未扣费。", NamedTextColor.RED));
            return;
        }

        TripPlanner.PlatformChoice choice = platformPlan.choice();
        Block platformRail = choice.rail();
        Location spawnCenter = new Location(platformRail.getWorld(),
            platformRail.getX() + 0.5, platformRail.getY() + 0.0625, platformRail.getZ() + 0.5);

        // Do not spawn another cart if an idle empty cart is already waiting on this platform rail.
        Minecart existing = findIdleEmptyCart(spawnCenter);
        if (existing != null) {
            String existingDest = cartDestination.getDestinationName(existing);
            if (existingDest != null) {
                player.sendMessage(Component.text("站台轨道上已有前往「" + existingDest + "」的待发空车，请勿重复生成。",
                    NamedTextColor.YELLOW));
            } else {
                player.sendMessage(Component.text("站台轨道上已有待发空车，请先上车或移开后再生成。",
                    NamedTextColor.YELLOW));
            }
            return;
        }

        double unitFare = economy.unitFare(sign.boundSpeedBps(), cruiseSpeedBps,
            actualMode, resolution.usesPortal());
        EconomyService.ChargeResult charge = economy.charge(player, sign.free(), 1L, unitFare);
        if (!charge.success()) {
            player.sendMessage(Component.text(charge.failureMessage(), NamedTextColor.RED));
            return;
        }

        RideableMinecart cart = platformRail.getWorld().spawn(spawnCenter, RideableMinecart.class);
        cart.setVelocity(new Vector(0, 0, 0));
        cartDestination.setDestination(cart, sign.destinationKey(), destDisplay);
        cartDestination.setRouteMode(cart, actualMode);
        if (sign.boundSpeedBps() != null) {
            cartDestination.setBoundSpeed(cart, sign.boundSpeedBps());
        }
        cartDestination.setBuyer(cart, player.getUniqueId());

        String routeTag = "（路线：" + actualMode.displayName() + "（" + actualMode.id() + "））"
            + (sign.boundSpeedBps() != null ? "（速度 " + BoundMinecartItem.formatSpeed(sign.boundSpeedBps()) + " 格/秒）" : "");
        String priceText = charge.amount() > 0.0 ? "（已扣票价 " + charge.formattedAmount() + "）" : "（免费）";
        if (resolution.notice() != null) {
            player.sendMessage(Component.text(resolution.notice(), NamedTextColor.YELLOW));
        }
        if (platformPlan.reachability() == Reachability.UNKNOWN) {
            player.sendMessage(Component.text("已在站台生成前往「" + destDisplay + "」的矿车"
                    + routeTag + priceText + "，请上车自动发车。", NamedTextColor.GREEN)
                .append(Component.text(" 提示：路线含未加载区块，行驶中将自动补全路线。", NamedTextColor.YELLOW)));
        } else {
            player.sendMessage(Component.text("已在站台生成前往「" + destDisplay + "」的矿车"
                + routeTag + priceText + "，请上车自动发车。", NamedTextColor.GREEN));
        }
    }

    private static Minecart findIdleEmptyCart(Location railCenter) {
        for (Entity entity : railCenter.getWorld().getNearbyEntities(railCenter, 1.5, 1.5, 1.5)) {
            if (entity instanceof Minecart cart
                && cart.getPassengers().isEmpty()
                && cart.getVelocity().lengthSquared() < 0.01) {
                return cart;
            }
        }
        return null;
    }
}
