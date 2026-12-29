package dev.openrail;

import java.util.List;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

/**
 * Handles boarding minecarts and replanning from the track once moving:
 * <ul>
 *   <li>When boarding a destination-bound minecart (destination stored in entity PDC), immediately plans the
 *       route from its current rail and auto-launches the cart towards the destination without needing commands.</li>
 *   <li>When moving on a track without a track-based plan yet, replans from the next node ahead.</li>
 * </ul>
 */
final class BoardingListener implements Listener {

    /** Initial launch velocity (blocks/tick before 0.75 ridden factor -> ~0.375 b/t). */
    private static final double LAUNCH_VELOCITY = 0.5;

    private final Plugin plugin;
    private final DestinationStore store;
    private final CartDestination cartDestination;
    private final StationRegistry stations;
    private final TripPlanner planner;
    private final TrackGraph graph;
    private final SpeedSettings speedSettings;
    private final ConstantSpeedController constantSpeed;
    private PortalTransferManager portalTransfer;

    BoardingListener(Plugin plugin, DestinationStore store, CartDestination cartDestination,
                     StationRegistry stations, TripPlanner planner, TrackGraph graph) {
        this(plugin, store, cartDestination, stations, planner, graph, null, null);
    }

    BoardingListener(Plugin plugin, DestinationStore store, CartDestination cartDestination,
                     StationRegistry stations, TripPlanner planner, TrackGraph graph,
                     SpeedSettings speedSettings, ConstantSpeedController constantSpeed) {
        this.plugin = plugin;
        this.store = store;
        this.cartDestination = cartDestination;
        this.stations = stations;
        this.planner = planner;
        this.graph = graph;
        this.speedSettings = speedSettings;
        this.constantSpeed = constantSpeed;
    }

    void setPortalTransfer(PortalTransferManager portalTransfer) {
        this.portalTransfer = portalTransfer;
    }

    @EventHandler(priority = EventPriority.LOW)
    public void onMove(VehicleMoveEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart)) {
            return;
        }
        if (portalTransfer != null && portalTransfer.isHeld(cart)) {
            return;
        }
        Player rider = RailUtil.rider(cart);
        if (rider == null) {
            return;
        }
        String dest = cartDestination.effectiveDestination(cart, rider, store);
        RouteMode mode = cartDestination.hasDestination(cart)
            ? cartDestination.effectiveRouteMode(cart, planner)
            : RouteMode.NORMAL;
        if (dest == null || !planner.needsTrackPlan(rider, dest, mode)) {
            return;
        }
        Location from = event.getFrom();
        Location to = event.getTo();
        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        Block rail = RailUtil.railAt(to);
        if (rail == null || dx * dx + dz * dz < 1e-6) {
            return;
        }
        List<TrackGraph.Ahead> ahead = graph.ahead(BlockKey.of(rail), dx, dz);
        if (!ahead.isEmpty()) { // otherwise not on a stretch between stations or junctions yet; try further on
            planner.fromTrack(rider, dest, mode, ahead);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEnter(VehicleEnterEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart) || !(event.getEntered() instanceof Player player)) {
            return;
        }
        if (portalTransfer != null && (portalTransfer.isPortalRemount(cart) || portalTransfer.isHeld(cart))) {
            return;
        }
        String boundDest = cartDestination.getDestination(cart);
        if (boundDest == null) {
            planner.boarded(player);
            return;
        }

        List<Station> destStations = stations.named(boundDest);
        if (destStations.isEmpty()) {
            String savedName = cartDestination.getDestinationName(cart);
            cartDestination.clearDestination(cart);
            player.sendMessage(Component.text("目的地站点「" + savedName + "」已不存在，已取消自动导航。",
                NamedTextColor.RED));
            return;
        }
        String destDisplay = destStations.getFirst().name();

        // Wait one tick so the player is seated as passenger before planning & launching.
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (!cart.isValid() || !player.isOnline() || RailUtil.rider(cart) != player) {
                return;
            }
            if (portalTransfer != null && (portalTransfer.isPortalRemount(cart) || portalTransfer.isHeld(cart))) {
                return;
            }
            String currentDest = cartDestination.getDestination(cart);
            if (currentDest == null || !currentDest.equals(boundDest)) {
                return;
            }
            Block rail = RailUtil.railAt(cart.getLocation());
            if (rail == null) {
                return;
            }
            RouteMode routeMode = cartDestination.effectiveRouteMode(cart, planner);
            TripPlanner.RailPlan plan = planner.planFromRail(rail, boundDest, routeMode);
            if (plan.reachability() == Reachability.UNREACHABLE) {
                if (routeMode == RouteMode.NORMAL
                    && planner.planFromRail(rail, boundDest, RouteMode.P).reachability() != Reachability.UNREACHABLE) {
                    player.sendMessage(Component.text("当前轨道通过普通路线（normal）无法通往目的地「" + destDisplay
                        + "」，但传送门路线可达，可尝试使用 p / p-direct / p-nether / auto 路线。", NamedTextColor.YELLOW));
                } else {
                    player.sendMessage(Component.text("当前轨道无法通往目的地「" + destDisplay + "」，请按左右键手动驾驶。",
                        NamedTextColor.YELLOW));
                }
                return;
            }
            if (plan.alreadyAtDestination()) {
                cartDestination.clearDestination(cart);
                planner.clear(player);
                player.sendMessage(Component.text("你已在目的地「" + destDisplay + "」站台。", NamedTextColor.GREEN));
                return;
            }
            if (plan.reachability() == Reachability.UNKNOWN) {
                planner.setPendingTrackPlan(player, boundDest, routeMode);
                if (plan.launchSide() != null && cart.getVelocity().lengthSquared() < 0.04) {
                    launchCart(cart, rail, plan.launchSide());
                    player.sendMessage(Component.text("正在前往「" + destDisplay + "」，自动发车已启动。", NamedTextColor.GREEN)
                        .append(Component.text(" 提示：路线含未加载区块，行驶中将自动补全导航。", NamedTextColor.YELLOW)));
                } else {
                    player.sendMessage(Component.text("前往「" + destDisplay + "」的路线含未加载区块，请先推动矿车发车，行驶中将自动补全导航。",
                        NamedTextColor.YELLOW));
                }
                return;
            }
            planner.setPlan(player, boundDest, routeMode, plan.route(), plan.blocksToStart());
            if (plan.launchSide() != null && cart.getVelocity().lengthSquared() < 0.04) {
                launchCart(cart, rail, plan.launchSide());
            }
            player.sendMessage(Component.text("正在前往「" + destDisplay + "」，自动发车导航已启动。",
                NamedTextColor.GREEN));
        });
    }

    private void launchCart(Minecart cart, Block rail, Side dir) {
        if (speedSettings != null && speedSettings.speedMode() == SpeedMode.PLUGIN && constantSpeed != null) {
            constantSpeed.startFromZero(cart, rail, dir);
        } else {
            cart.setVelocity(new Vector(dir.dx * LAUNCH_VELOCITY, 0.0, dir.dz * LAUNCH_VELOCITY));
        }
    }
}
