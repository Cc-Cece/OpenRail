package dev.openrail;

import java.util.Locale;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Vehicle;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.vehicle.VehicleEntityCollisionEvent;

/**
 * Disables entity collisions for destination-bound minecarts so they pass cleanly through mobs,
 * players, and other minecarts (both bound and normal) without stopping, bouncing back, pushing
 * normal minecarts away, or picking up mobs along the track.
 *
 * <p>Paper's {@code setCollidable(boolean)} only exists on {@code LivingEntity}, not on
 * {@link Minecart} / {@link Entity}. Cancelling {@link VehicleEntityCollisionEvent} on both sides
 * (whether the bound cart is the {@code vehicle}, the {@code entity}, or the vehicle carrying the
 * collided passenger) suppresses Paper's collision check ({@code AbstractMinecart#canCollideWith}),
 * entity pushing, and mob auto-pickup without affecting player right-click boarding or riding.
 *
 * <p>Because destination binding is stored in the minecart entity's persistent data container
 * ({@link CartDestination}), no-collision applies automatically on placement, boarding, and chunk
 * reloads / server restarts, and immediately restores normal collision if the cart's destination
 * is cleared.
 */
public final class BoundCartCollisionListener implements Listener {

    public static final String CONFIG_PATH = "collision.bound-cart-no-collision";
    public static final boolean DEFAULT_ENABLED = true;

    private final CartDestination cartDestination;
    private final boolean enabled;

    public BoundCartCollisionListener(CartDestination cartDestination, boolean enabled) {
        this.cartDestination = cartDestination;
        this.enabled = enabled;
    }

    public boolean isEnabled() {
        return enabled;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onVehicleEntityCollision(VehicleEntityCollisionEvent event) {
        if (!enabled) {
            return;
        }
        Vehicle vehicle = event.getVehicle();
        Entity entity = event.getEntity();
        boolean vehicleIsBoundCart = isBoundMinecart(vehicle);
        boolean entityIsBoundCart = isBoundMinecart(entity);
        boolean entityRidingBoundCart = isBoundMinecart(entity.getVehicle());
        if (shouldCancelEntityCollision(enabled, vehicleIsBoundCart, entityIsBoundCart, entityRidingBoundCart)) {
            event.setCancelled(true);
        }
    }

    private boolean isBoundMinecart(Entity entity) {
        return entity instanceof Minecart cart && cartDestination.hasDestination(cart);
    }

    /**
     * Pure collision-suppression predicate for unit testing and runtime dispatch:
     * cancels entity collision when the feature is enabled and either colliding side is a
     * destination-bound minecart (or a passenger currently seated inside one).
     */
    static boolean shouldCancelEntityCollision(boolean featureEnabled,
                                               boolean vehicleIsBoundCart,
                                               boolean entityIsBoundCart,
                                               boolean entityRidingBoundCart) {
        if (!featureEnabled) {
            return false;
        }
        return vehicleIsBoundCart || entityIsBoundCart || entityRidingBoundCart;
    }

    /** Reads {@value #CONFIG_PATH} from config, falling back to {@value #DEFAULT_ENABLED} with a warning on invalid values. */
    static boolean readEnabled(ConfigurationSection config, Logger log) {
        if (config == null || !config.contains(CONFIG_PATH)) {
            return DEFAULT_ENABLED;
        }
        return parseEnabled(config.get(CONFIG_PATH), CONFIG_PATH, DEFAULT_ENABLED, log);
    }

    /** Pure parser for boolean collision toggle values with fault tolerance and warning logging. */
    static boolean parseEnabled(Object raw, String configPath, boolean defaultValue, Logger log) {
        if (raw == null) {
            return defaultValue;
        }
        if (raw instanceof Boolean b) {
            return b;
        }
        if (raw instanceof String s) {
            String normalized = s.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(normalized)) {
                return true;
            }
            if ("false".equals(normalized)) {
                return false;
            }
        }
        if (log != null) {
            log.warning(configPath + " 配置值无效（" + raw + "），仅支持 true 或 false，已回退为默认值 "
                + defaultValue + "。");
        }
        return defaultValue;
    }
}
