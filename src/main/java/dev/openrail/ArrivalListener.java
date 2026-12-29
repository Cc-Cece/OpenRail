package dev.openrail;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.Rail;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.event.vehicle.VehicleExitEvent;
import org.bukkit.event.vehicle.VehicleMoveEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.Vector;

/**
 * Handles destination station arrival: brings the cart to a full stop on the platform rail (if auto-brake is enabled),
 * clears active speed limits and destination data, notifies the rider, and—for destination-bound carts—forces riders
 * to dismount onto a safe platform spot before disposing of the cart according to {@link ArrivalDisposal}.
 * Non-destination stations are passed through without stopping.
 */
final class ArrivalListener implements Listener {

    private final Plugin plugin;
    private final DestinationStore store;
    private final CartDestination cartDestination;
    private final StationRegistry stations;
    private final TripPlanner planner;
    private final CopperSpeedSettings copper;
    private final TrafficSide trafficSide;
    private final ArrivalDisposal disposal;
    private final boolean clearOnArrival;
    private final boolean autoBrake;
    private final Map<UUID, String> lastStation = new HashMap<>(); // cart -> destination station it already arrived at
    private final Map<UUID, BlockKey> stoppedRail = new HashMap<>(); // cart -> rail where it just came to a stop
    private final Set<UUID> pendingDisposal = new HashSet<>(); // bound carts awaiting next-tick stop + dismount + disposal
    private Consumer<Minecart> onBoundArrival;

    ArrivalListener(Plugin plugin, DestinationStore store, CartDestination cartDestination, StationRegistry stations,
                    TripPlanner planner, CopperSpeedSettings copper, TrafficSide trafficSide, ArrivalDisposal disposal,
                    boolean clearOnArrival, boolean autoBrake) {
        this.plugin = plugin;
        this.store = store;
        this.cartDestination = cartDestination;
        this.stations = stations;
        this.planner = planner;
        this.copper = copper;
        this.trafficSide = trafficSide == null ? TrafficSide.RIGHT : trafficSide;
        this.disposal = disposal == null ? ArrivalDisposal.REMOVE : disposal;
        this.clearOnArrival = clearOnArrival;
        this.autoBrake = autoBrake;
    }

    /** Optional hook notified when a destination-bound cart arrives and enters disposal. */
    void setOnBoundArrival(Consumer<Minecart> onBoundArrival) {
        this.onBoundArrival = onBoundArrival;
    }

    /** Whether this cart was just brought to a stop on {@code rail} by arrival braking. */
    boolean justStoppedOn(Minecart cart, Block rail) {
        BlockKey stopped = stoppedRail.get(cart.getUniqueId());
        return stopped != null && stopped.equals(BlockKey.of(rail));
    }

    /** Whether this bound cart has arrived and is awaiting next-tick dismount and disposal. */
    boolean isPendingDisposal(Minecart cart) {
        return cart != null && pendingDisposal.contains(cart.getUniqueId());
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onMove(VehicleMoveEvent event) {
        if (!(event.getVehicle() instanceof Minecart cart)) {
            return;
        }
        UUID cartId = cart.getUniqueId();
        if (pendingDisposal.contains(cartId)) {
            cart.setVelocity(new Vector(0, 0, 0));
            return;
        }
        Player rider = RailUtil.rider(cart);
        boolean hadCartDest = cartDestination.hasDestination(cart);
        if (rider == null && !hadCartDest) {
            return;
        }
        Block rail = RailUtil.railAt(event.getTo());
        Station station = rail == null ? null : stations.at(BlockKey.of(rail));
        if (station == null) {
            lastStation.remove(cartId);
            stoppedRail.remove(cartId);
            return;
        }
        String destKey = cartDestination.effectiveDestination(cart, rider, store);
        if (destKey == null || !destKey.equals(station.key())) {
            // Passing a non-destination station: never stop or clear destination.
            return;
        }
        if (station.key().equals(lastStation.put(cartId, station.key()))) {
            return;
        }

        // Capture arrival state before clearing PDC and zeroing velocity.
        Side arrivalHeading = travelSide(cart, rail, event.getFrom(), event.getTo());
        UUID buyer = hadCartDest ? cartDestination.getBuyer(cart) : null;
        boolean hadRider = rider != null;
        BlockKey railKey = BlockKey.of(rail);

        // Clear active [speed] limit on arrival and restore base maxSpeed.
        cartDestination.clearSpeedLimit(cart);
        cart.setMaxSpeed(copper.baseMaxSpeed());

        if (hadCartDest) {
            cartDestination.clearDestination(cart);
            if (rider != null) {
                planner.clear(rider);
                if (clearOnArrival) {
                    List<String> riderDest = store.get(rider);
                    if (!riderDest.isEmpty() && riderDest.getFirst().equals(station.key())) {
                        store.clear(rider);
                    }
                }
            }
        } else if (clearOnArrival && rider != null) {
            store.clear(rider);
            planner.clear(rider);
        }

        if (rider != null) {
            rider.sendMessage(Component.text("已到达目的地「" + station.name() + "」。", NamedTextColor.GREEN));
        }

        // Arrived at the destination station!
        if (hadCartDest) {
            stoppedRail.put(cartId, railKey);
            pendingDisposal.add(cartId);
            if (onBoundArrival != null) {
                onBoundArrival.accept(cart);
            }
            cart.setVelocity(new Vector(0, 0, 0));
            // Confirm full stop on next tick, then force dismount to a safe platform spot and dispose of the cart.
            plugin.getServer().getScheduler().runTask(plugin, () ->
                finishBoundArrival(cart, rail, station, arrivalHeading, buyer, hadRider, rider));
        } else if (autoBrake) {
            stoppedRail.put(cartId, railKey);
            cart.setVelocity(new Vector(0, 0, 0));
            // Confirm stop on next tick in case arrival rail gave residual velocity (e.g. powered rail).
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                if (!cart.isValid()) {
                    return;
                }
                Block now = RailUtil.railAt(cart.getLocation());
                if (now != null && railKey.equals(BlockKey.of(now))) {
                    cart.setVelocity(new Vector(0, 0, 0));
                }
                stoppedRail.remove(cartId);
            });
        }
    }

    private void finishBoundArrival(Minecart cart, Block rail, Station station, Side arrivalHeading,
                                    UUID buyer, boolean hadRider, Player arrivalRider) {
        UUID cartId = cart.getUniqueId();
        try {
            if (!cart.isValid()) {
                return;
            }
            cart.setVelocity(new Vector(0, 0, 0));

            Location safeLoc = PlatformDismount.findSafeLocation(rail, station, stations, arrivalHeading, trafficSide);

            // Dismount passengers while the cart is still valid on the platform rail so vanilla dismount works as fallback.
            List<Entity> passengers = List.copyOf(cart.getPassengers());
            for (Entity passenger : passengers) {
                cart.removePassenger(passenger);
            }

            // Remove the bound minecart entity in both disposal modes.
            cart.remove();

            // Place dismounted player(s) onto the safe platform spot (or keep vanilla dismount position when safeLoc is null).
            if (safeLoc != null) {
                for (Entity passenger : passengers) {
                    if (passenger instanceof Player p && p.isOnline() && p.isValid() && !p.isDead()) {
                        Location target = safeLoc.clone();
                        target.setYaw(p.getLocation().getYaw());
                        target.setPitch(p.getLocation().getPitch());
                        p.setFallDistance(0f);
                        p.setVelocity(new Vector(0, 0, 0));
                        p.teleport(target);
                    }
                }
            }

            if (disposal == ArrivalDisposal.RETURN_ITEM) {
                returnMinecartItem(safeLoc, rail, station, buyer, hadRider, arrivalRider);
            }
        } finally {
            pendingDisposal.remove(cartId);
            stoppedRail.remove(cartId);
            lastStation.remove(cartId);
        }
    }

    private void returnMinecartItem(Location safeLoc, Block rail, Station station,
                                    UUID buyer, boolean hadRider, Player arrivalRider) {
        ItemStack plainCart = new ItemStack(Material.MINECART, 1);
        if (!hadRider) {
            PlatformDismount.dropOnPlatform(safeLoc, rail, plainCart);
            return;
        }
        Player buyerPlayer = buyer == null ? null : plugin.getServer().getPlayer(buyer);
        if (buyerPlayer == null || !buyerPlayer.isOnline()) {
            PlatformDismount.dropOnPlatform(safeLoc, rail, plainCart);
            return;
        }
        Map<Integer, ItemStack> overflow = buyerPlayer.getInventory().addItem(plainCart);
        if (overflow.isEmpty()) {
            if (arrivalRider != null && buyerPlayer.getUniqueId().equals(arrivalRider.getUniqueId())) {
                buyerPlayer.sendMessage(Component.text("已将普通矿车退还至背包。", NamedTextColor.GRAY));
            } else {
                buyerPlayer.sendMessage(Component.text("你购买的矿车已到达「" + station.name()
                    + "」，已将普通矿车退还至背包。", NamedTextColor.GRAY));
            }
        } else {
            for (ItemStack extra : overflow.values()) {
                PlatformDismount.dropOnPlatform(safeLoc, rail, extra);
            }
            buyerPlayer.sendMessage(Component.text("背包已满，在「" + station.name()
                + "」退还的普通矿车已掉落在站台。", NamedTextColor.YELLOW));
        }
    }

    private static Side travelSide(Minecart cart, Block rail, Location from, Location to) {
        double dx = to.getX() - from.getX();
        double dz = to.getZ() - from.getZ();
        Rail.Shape shape = RailUtil.shapeOf(rail);
        if (shape != null) {
            Side fromMove = bestRailSide(shape, dx, dz);
            if (fromMove != null) {
                return fromMove;
            }
            Vector vel = cart.getVelocity();
            Side fromVel = bestRailSide(shape, vel.getX(), vel.getZ());
            if (fromVel != null) {
                return fromVel;
            }
        }
        Side dom = Side.dominant(dx, dz);
        if (dom != null) {
            return dom;
        }
        Vector vel = cart.getVelocity();
        return Side.dominant(vel.getX(), vel.getZ());
    }

    private static Side bestRailSide(Rail.Shape shape, double vx, double vz) {
        Side best = null;
        double bestDot = 1e-4;
        for (Side s : RailShapes.sides(shape)) {
            double dot = s.dx * vx + s.dz * vz;
            if (dot > bestDot) {
                best = s;
                bestDot = dot;
            }
        }
        return best;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onExit(VehicleExitEvent event) {
        UUID id = event.getVehicle().getUniqueId();
        if (pendingDisposal.contains(id)) {
            return;
        }
        lastStation.remove(id);
        stoppedRail.remove(id);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDestroy(VehicleDestroyEvent event) {
        UUID id = event.getVehicle().getUniqueId();
        pendingDisposal.remove(id);
        lastStation.remove(id);
        stoppedRail.remove(id);
    }
}
