package dev.openrail;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/**
 * Factory and reader for destination-bound minecart items issued by
 * {@code /dest <station> [amount] [speed] [route]}.
 * Items sharing the same destination, bound speed, and route mode share identical metadata with no unique ID
 * and have max stack size 64 so they stack cleanly while items with different speeds or routes stay separate.
 */
public final class BoundMinecartItem {

    private final NamespacedKey destKey;
    private final NamespacedKey destNameKey;
    private final NamespacedKey buyerKey;
    private final NamespacedKey boundSpeedKey;
    private final NamespacedKey routeModeKey;

    public BoundMinecartItem(Plugin plugin) {
        this.destKey = new NamespacedKey(plugin, "cart_dest");
        this.destNameKey = new NamespacedKey(plugin, "cart_dest_name");
        this.buyerKey = new NamespacedKey(plugin, "cart_buyer");
        this.boundSpeedKey = new NamespacedKey(plugin, "cart_bound_speed");
        this.routeModeKey = new NamespacedKey(plugin, "cart_route_mode");
    }

    public ItemStack create(String stationKey, String displayName) {
        return create(stationKey, displayName, null, null, RouteMode.NORMAL);
    }

    public ItemStack create(String stationKey, String displayName, UUID buyer) {
        return create(stationKey, displayName, buyer, null, RouteMode.NORMAL);
    }

    public ItemStack create(String stationKey, String displayName, UUID buyer, Double boundSpeedBps) {
        return create(stationKey, displayName, buyer, boundSpeedBps, RouteMode.NORMAL);
    }

    public ItemStack create(String stationKey, String displayName, UUID buyer, Double boundSpeedBps,
                            RouteMode routeMode) {
        String normalized = DestinationStore.normalize(stationKey);
        String name = (displayName == null || displayName.isBlank()) ? stationKey : displayName.trim();
        RouteMode mode = routeMode == null ? RouteMode.NORMAL : routeMode;
        boolean hasSpeed = SpeedSettings.isValidBoundSpeed(boundSpeedBps);
        ItemStack item = new ItemStack(Material.MINECART, 1);
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text("矿车 → " + name, NamedTextColor.AQUA)
            .decoration(TextDecoration.ITALIC, false));

        List<Component> lore = new ArrayList<>(4);
        lore.add(Component.text("目的地：" + name, NamedTextColor.GRAY)
            .decoration(TextDecoration.ITALIC, false));
        lore.add(Component.text("路线：" + mode.displayName() + "（" + mode.id() + "）", routeColor(mode))
            .decoration(TextDecoration.ITALIC, false));
        if (hasSpeed) {
            lore.add(Component.text("速度 " + formatSpeed(boundSpeedBps) + " 格/秒", NamedTextColor.GOLD)
                .decoration(TextDecoration.ITALIC, false));
        }
        lore.add(Component.text("放置到轨道并上车即可自动发车导航", NamedTextColor.DARK_GRAY)
            .decoration(TextDecoration.ITALIC, false));
        meta.lore(lore);

        meta.setMaxStackSize(64);
        PersistentDataContainer pdc = meta.getPersistentDataContainer();
        pdc.set(destKey, PersistentDataType.STRING, normalized);
        pdc.set(destNameKey, PersistentDataType.STRING, name);
        pdc.set(routeModeKey, PersistentDataType.STRING, mode.id());
        if (buyer != null) {
            pdc.set(buyerKey, PersistentDataType.STRING, buyer.toString());
        }
        if (hasSpeed) {
            pdc.set(boundSpeedKey, PersistentDataType.DOUBLE, boundSpeedBps);
        }
        item.setItemMeta(meta);
        return item;
    }

    private static NamedTextColor routeColor(RouteMode mode) {
        return switch (mode) {
            case P_DIRECT -> NamedTextColor.GOLD;
            case P_NETHER -> NamedTextColor.LIGHT_PURPLE;
            case P -> NamedTextColor.LIGHT_PURPLE;
            case AUTO -> NamedTextColor.AQUA;
            case NORMAL -> NamedTextColor.GREEN;
        };
    }

    public RouteMode getRouteMode(ItemStack item) {
        if (item == null || item.getType() != Material.MINECART || !item.hasItemMeta()) {
            return RouteMode.NORMAL;
        }
        String raw = item.getItemMeta().getPersistentDataContainer().get(routeModeKey, PersistentDataType.STRING);
        return RouteMode.parseOrDefault(raw, RouteMode.NORMAL);
    }

    public Double getBoundSpeed(ItemStack item) {
        if (item == null || item.getType() != Material.MINECART || !item.hasItemMeta()) {
            return null;
        }
        Double raw = item.getItemMeta().getPersistentDataContainer().get(boundSpeedKey, PersistentDataType.DOUBLE);
        return SpeedSettings.isValidBoundSpeed(raw) ? raw : null;
    }

    /** Formats a bound speed cleanly (e.g. {@code 20.0 -> "20"}, {@code 12.5 -> "12.5"}) for lore and messages. */
    public static String formatSpeed(double speedBps) {
        if (!Double.isFinite(speedBps)) {
            return "0";
        }
        return BigDecimal.valueOf(speedBps).stripTrailingZeros().toPlainString();
    }

    public String getDestination(ItemStack item) {
        if (item == null || item.getType() != Material.MINECART || !item.hasItemMeta()) {
            return null;
        }
        String raw = item.getItemMeta().getPersistentDataContainer().get(destKey, PersistentDataType.STRING);
        return (raw == null || raw.isBlank()) ? null : DestinationStore.normalize(raw);
    }

    public String getDestinationName(ItemStack item) {
        if (item == null || item.getType() != Material.MINECART || !item.hasItemMeta()) {
            return null;
        }
        PersistentDataContainer pdc = item.getItemMeta().getPersistentDataContainer();
        String name = pdc.get(destNameKey, PersistentDataType.STRING);
        if (name != null && !name.isBlank()) {
            return name;
        }
        return getDestination(item);
    }

    public UUID getBuyer(ItemStack item) {
        if (item == null || item.getType() != Material.MINECART || !item.hasItemMeta()) {
            return null;
        }
        String raw = item.getItemMeta().getPersistentDataContainer().get(buyerKey, PersistentDataType.STRING);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
