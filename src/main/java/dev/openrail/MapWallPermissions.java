package dev.openrail;

import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

/**
 * Configurable creation permission rules for {@code /railmap wall}.
 *
 * <p>Reuses {@link DestSignPermissions.Rule} and {@link DestSignPermissions#parseRule} so {@code map-wall.create}
 * supports {@code everyone}, {@code builder}, {@code op}, and mixed player whitelists (e.g. {@code [op, shili]}),
 * defaulting to {@code op} and warning + falling back to {@code op} on invalid values.
 *
 * <p>Also honors explicit grants of {@value #DIRECT_PERMISSION} (defined in {@code plugin.yml} with default {@code op})
 * and builder permission nodes {@value #BUILDER_GROUP_PERMISSION} / {@value #BUILDER_PERMISSION}.
 */
public final class MapWallPermissions {

    public static final String CREATE_CONFIG_PATH = "map-wall.create";
    public static final String DIRECT_PERMISSION = "openrail.railmap.wall";
    public static final String BUILDER_GROUP_PERMISSION = DestSignPermissions.BUILDER_GROUP_PERMISSION;
    public static final String BUILDER_PERMISSION = "openrail.railmap.wall.builder";

    private final DestSignPermissions.Rule createRule;

    public MapWallPermissions(DestSignPermissions.Rule createRule) {
        this.createRule = createRule == null ? DestSignPermissions.Rule.OP : createRule;
    }

    public static MapWallPermissions defaults() {
        return new MapWallPermissions(DestSignPermissions.Rule.OP);
    }

    public static MapWallPermissions load(ConfigurationSection config, Logger log) {
        Object raw = config == null ? null : config.get(CREATE_CONFIG_PATH);
        DestSignPermissions.Rule rule = DestSignPermissions.parseRule(
            raw, DestSignPermissions.Rule.OP, CREATE_CONFIG_PATH, log);
        return new MapWallPermissions(rule);
    }

    public DestSignPermissions.Rule createRule() {
        return createRule;
    }

    /** Pure permission evaluation for executing {@code /railmap wall}. */
    public boolean canCreate(boolean isOp, boolean isBuilder, boolean hasExplicitDirectPerm, String playerName) {
        if (hasExplicitDirectPerm) {
            return true;
        }
        return createRule.matches(isOp, isBuilder, playerName);
    }

    public boolean canCreate(Player player) {
        if (player == null) {
            return false;
        }
        return canCreate(
            player.isOp(),
            isBuilder(player),
            hasExplicitDirectPermission(player),
            player.getName());
    }

    public static boolean isBuilder(Player player) {
        return player != null
            && (player.hasPermission(BUILDER_GROUP_PERMISSION) || player.hasPermission(BUILDER_PERMISSION));
    }

    /**
     * Checks whether {@value #DIRECT_PERMISSION} is explicitly granted to the player (e.g. via LuckPerms).
     * Checking {@code isPermissionSet} ensures that {@code map-wall.create: [shili]} or {@code builder}
     * is respected even though {@value #DIRECT_PERMISSION} defaults to {@code op} in {@code plugin.yml},
     * while default {@code map-wall.create: op} still allows all OPs via {@code isOp}.
     */
    public static boolean hasExplicitDirectPermission(Player player) {
        return player != null
            && player.isPermissionSet(DIRECT_PERMISSION)
            && player.hasPermission(DIRECT_PERMISSION);
    }
}
