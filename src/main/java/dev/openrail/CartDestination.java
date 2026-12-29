package dev.openrail;

import java.util.List;
import java.util.UUID;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/**
 * Persistent data stored directly on a {@link Minecart} entity (survives chunk unloads and server restarts):
 * <ul>
 *   <li>bound destination station key &amp; display name</li>
 *   <li>buyer UUID</li>
 *   <li>bound straight-track speed (blocks/second, optional)</li>
 *   <li>bound {@link RouteMode} ({@code overworld} / {@code nether} / {@code auto})</li>
 *   <li>cross-dimension portal traversal &amp; anti-bounce arrival state</li>
 *   <li>active {@code [speed]} sign speed limit (blocks/second)</li>
 * </ul>
 */
public final class CartDestination {

    private final NamespacedKey destKey;
    private final NamespacedKey destNameKey;
    private final NamespacedKey buyerKey;
    private final NamespacedKey boundSpeedKey;
    private final NamespacedKey routeModeKey;
    private final NamespacedKey portalTraversedKey;
    private final NamespacedKey portalArrivedRailKey;
    private final NamespacedKey portalArrivedLeftKey;
    private final NamespacedKey portalArrivedAtKey;
    private final NamespacedKey speedLimitKey;

    public CartDestination(Plugin plugin) {
        this.destKey = new NamespacedKey(plugin, "cart_dest");
        this.destNameKey = new NamespacedKey(plugin, "cart_dest_name");
        this.buyerKey = new NamespacedKey(plugin, "cart_buyer");
        this.boundSpeedKey = new NamespacedKey(plugin, "cart_bound_speed");
        this.routeModeKey = new NamespacedKey(plugin, "cart_route_mode");
        this.portalTraversedKey = new NamespacedKey(plugin, "cart_portal_traversed");
        this.portalArrivedRailKey = new NamespacedKey(plugin, "portal_arrived_rail");
        this.portalArrivedLeftKey = new NamespacedKey(plugin, "portal_arrived_left");
        this.portalArrivedAtKey = new NamespacedKey(plugin, "portal_arrived_at");
        this.speedLimitKey = new NamespacedKey(plugin, "speed_limit");
    }

    public void setDestination(Minecart cart, String stationKey, String displayName) {
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        String normalized = DestinationStore.normalize(stationKey);
        String name = (displayName == null || displayName.isBlank()) ? stationKey : displayName.trim();
        pdc.set(destKey, PersistentDataType.STRING, normalized);
        pdc.set(destNameKey, PersistentDataType.STRING, name);
        cart.customName(Component.text("矿车 → " + name, NamedTextColor.AQUA));
    }

    /** Normalized lower-case destination station key bound to this cart, or null. */
    public String getDestination(Minecart cart) {
        String raw = cart.getPersistentDataContainer().get(destKey, PersistentDataType.STRING);
        return (raw == null || raw.isBlank()) ? null : DestinationStore.normalize(raw);
    }

    /** Display name of the bound destination, or null if none. */
    public String getDestinationName(Minecart cart) {
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        String name = pdc.get(destNameKey, PersistentDataType.STRING);
        if (name != null && !name.isBlank()) {
            return name;
        }
        return getDestination(cart);
    }

    public boolean hasDestination(Minecart cart) {
        return getDestination(cart) != null;
    }

    public void clearDestination(Minecart cart) {
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        boolean had = pdc.has(destKey, PersistentDataType.STRING);
        pdc.remove(destKey);
        pdc.remove(destNameKey);
        pdc.remove(buyerKey);
        pdc.remove(boundSpeedKey);
        pdc.remove(routeModeKey);
        pdc.remove(portalTraversedKey);
        pdc.remove(portalArrivedRailKey);
        pdc.remove(portalArrivedLeftKey);
        pdc.remove(portalArrivedAtKey);
        if (had) {
            cart.customName(null);
        }
    }

    public void setBuyer(Minecart cart, UUID buyer) {
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        if (buyer == null) {
            pdc.remove(buyerKey);
        } else {
            pdc.set(buyerKey, PersistentDataType.STRING, buyer.toString());
        }
    }

    /** UUID of the player who bought/acquired this destination-bound cart, or null if unknown. */
    public UUID getBuyer(Minecart cart) {
        String raw = cart.getPersistentDataContainer().get(buyerKey, PersistentDataType.STRING);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    public void clearBuyer(Minecart cart) {
        cart.getPersistentDataContainer().remove(buyerKey);
    }

    /**
     * Effective destination for a ridden cart: cart's bound PDC destination takes priority;
     * falls back to the rider's {@link DestinationStore} if the cart itself has none.
     */
    public String effectiveDestination(Minecart cart, Player rider, DestinationStore store) {
        String bound = getDestination(cart);
        if (bound != null) {
            return bound;
        }
        if (rider == null || store == null) {
            return null;
        }
        List<String> list = store.get(rider);
        return list.isEmpty() ? null : list.getFirst();
    }

    public void setBoundSpeed(Minecart cart, Double speedBps) {
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        if (!SpeedSettings.isValidBoundSpeed(speedBps)) {
            pdc.remove(boundSpeedKey);
        } else {
            pdc.set(boundSpeedKey, PersistentDataType.DOUBLE, speedBps);
        }
    }

    /** Bound straight-track speed (blocks/second) stored on this cart, or null for a normal cart. */
    public Double getBoundSpeed(Minecart cart) {
        Double raw = cart.getPersistentDataContainer().get(boundSpeedKey, PersistentDataType.DOUBLE);
        return SpeedSettings.isValidBoundSpeed(raw) ? raw : null;
    }

    public void clearBoundSpeed(Minecart cart) {
        cart.getPersistentDataContainer().remove(boundSpeedKey);
    }

    public void setRouteMode(Minecart cart, RouteMode mode) {
        RouteMode value = mode == null ? RouteMode.OVERWORLD : mode;
        cart.getPersistentDataContainer().set(routeModeKey, PersistentDataType.STRING, value.id());
    }

    /** Bound route mode for this cart (defaults to {@link RouteMode#OVERWORLD} for legacy/unset carts). */
    public RouteMode getRouteMode(Minecart cart) {
        String raw = cart.getPersistentDataContainer().get(routeModeKey, PersistentDataType.STRING);
        return RouteMode.parseOrDefault(raw, RouteMode.OVERWORLD);
    }

    public void setPortalTraversed(Minecart cart, boolean traversed) {
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        if (traversed) {
            pdc.set(portalTraversedKey, PersistentDataType.BYTE, (byte) 1);
        } else {
            pdc.remove(portalTraversedKey);
        }
    }

    public boolean isPortalTraversed(Minecart cart) {
        Byte raw = cart.getPersistentDataContainer().get(portalTraversedKey, PersistentDataType.BYTE);
        return raw != null && raw != 0;
    }

    /**
     * Effective routing mode for this cart in its current world, accounting for whether a {@link RouteMode#NETHER}
     * trip has already traversed a portal.
     */
    public RouteMode effectiveRouteMode(Minecart cart, TripPlanner planner) {
        RouteMode configured = getRouteMode(cart);
        if (configured != RouteMode.NETHER || !isPortalTraversed(cart)) {
            return configured;
        }
        String dest = getDestination(cart);
        UUID worldId = cart.getWorld().getUID();
        boolean destHere = planner != null && planner.hasDestinationInWorld(dest, worldId);
        return TripPlanner.effectiveRouteMode(configured, true, destHere);
    }

    /** Stamps anti-bounce state when a cart arrives on (or stops with failure on) a portal trigger rail. */
    public void setPortalArrival(Minecart cart, BlockKey rail, long arrivedAtMs) {
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        if (rail == null) {
            clearPortalArrival(cart);
            return;
        }
        pdc.set(portalArrivedRailKey, PersistentDataType.STRING, rail.toString());
        pdc.set(portalArrivedLeftKey, PersistentDataType.BYTE, (byte) 0);
        pdc.set(portalArrivedAtKey, PersistentDataType.LONG, arrivedAtMs);
    }

    public BlockKey getPortalArrivalRail(Minecart cart) {
        String raw = cart.getPersistentDataContainer().get(portalArrivedRailKey, PersistentDataType.STRING);
        return raw == null || raw.isBlank() ? null : BlockKey.parse(raw);
    }

    public boolean hasLeftPortalArrivalRail(Minecart cart) {
        Byte raw = cart.getPersistentDataContainer().get(portalArrivedLeftKey, PersistentDataType.BYTE);
        return raw != null && raw != 0;
    }

    public void markLeftPortalArrivalRail(Minecart cart) {
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        if (pdc.has(portalArrivedRailKey, PersistentDataType.STRING)) {
            pdc.set(portalArrivedLeftKey, PersistentDataType.BYTE, (byte) 1);
        }
    }

    public long getPortalArrivalTimeMs(Minecart cart) {
        Long raw = cart.getPersistentDataContainer().get(portalArrivedAtKey, PersistentDataType.LONG);
        return raw == null ? 0L : raw;
    }

    public void clearPortalArrival(Minecart cart) {
        PersistentDataContainer pdc = cart.getPersistentDataContainer();
        pdc.remove(portalArrivedRailKey);
        pdc.remove(portalArrivedLeftKey);
        pdc.remove(portalArrivedAtKey);
    }

    public void setSpeedLimit(Minecart cart, double speedBps) {
        cart.getPersistentDataContainer().set(speedLimitKey, PersistentDataType.DOUBLE, speedBps);
    }

    public Double getSpeedLimit(Minecart cart) {
        return cart.getPersistentDataContainer().get(speedLimitKey, PersistentDataType.DOUBLE);
    }

    public void clearSpeedLimit(Minecart cart) {
        cart.getPersistentDataContainer().remove(speedLimitKey);
    }
}
