package dev.openrail;

import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

/**
 * Configurable creation permission rules for {@code [portal]} cross-dimension portal signs.
 *
 * <p>Reuses {@link DestSignPermissions.Rule} and {@link DestSignPermissions#parseRule} so {@code portal.create}
 * supports the exact same keyword ({@code everyone}, {@code builder}, {@code op}) and mixed list syntax
 * (e.g. {@code [op, shili]}), defaulting to {@code op} and warning + falling back to {@code op} on invalid values.
 *
 * <p>Also honors the direct permission node {@value #DIRECT_CREATE_PERMISSION} and builder permission nodes
 * {@value #BUILDER_GROUP_PERMISSION} / {@value #BUILDER_PERMISSION}.
 */
public final class PortalPermissions {

    public static final String CREATE_CONFIG_PATH = "portal.create";
    public static final String DIRECT_CREATE_PERMISSION = "openrail.portal.create";
    public static final String BUILDER_GROUP_PERMISSION = DestSignPermissions.BUILDER_GROUP_PERMISSION;
    public static final String BUILDER_PERMISSION = "openrail.portal.create.builder";

    private final DestSignPermissions.Rule createRule;

    public PortalPermissions(DestSignPermissions.Rule createRule) {
        this.createRule = createRule == null ? DestSignPermissions.Rule.OP : createRule;
    }

    public static PortalPermissions defaults() {
        return new PortalPermissions(DestSignPermissions.Rule.OP);
    }

    public static PortalPermissions load(ConfigurationSection config, Logger log) {
        Object raw = config == null ? null : config.get(CREATE_CONFIG_PATH);
        DestSignPermissions.Rule rule = DestSignPermissions.parseRule(
            raw, DestSignPermissions.Rule.OP, CREATE_CONFIG_PATH, log);
        return new PortalPermissions(rule);
    }

    public DestSignPermissions.Rule createRule() {
        return createRule;
    }

    /** Pure permission evaluation for creating a {@code [portal]} sign. */
    public boolean canCreate(boolean isOp, boolean isBuilder, boolean hasDirectCreatePerm, String playerName) {
        if (hasDirectCreatePerm) {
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
            hasDirectCreatePermission(player),
            player.getName());
    }

    public static boolean isBuilder(Player player) {
        return player != null
            && (player.hasPermission(BUILDER_GROUP_PERMISSION) || player.hasPermission(BUILDER_PERMISSION));
    }

    public static boolean hasDirectCreatePermission(Player player) {
        return player != null && player.hasPermission(DIRECT_CREATE_PERMISSION);
    }
}
