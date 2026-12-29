package dev.openrail;

import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

/**
 * Configurable permission rules for {@code [portal]} cross-dimension portals:
 * <ul>
 *   <li>{@code portal.create} (default {@code op}): who may create {@code [portal]} signs.</li>
 *   <li>{@code portal.tp} (default {@code op}): who may execute {@code /portal tp <id>}.</li>
 *   <li>{@code portal.walk.use} (default {@code everyone}): who may right-click a {@code [portal]} sign
 *       for walking teleportation.</li>
 * </ul>
 *
 * <p>Reuses {@link DestSignPermissions.Rule} and {@link DestSignPermissions#parseRule} so every setting
 * supports keywords ({@code everyone}, {@code builder}, {@code op}) and mixed list syntax
 * (e.g. {@code [op, shili]}), warning and falling back to its default on invalid values.
 */
public final class PortalPermissions {

    public static final String CREATE_CONFIG_PATH = "portal.create";
    public static final String TP_CONFIG_PATH = "portal.tp";
    public static final String WALK_USE_CONFIG_PATH = "portal.walk.use";

    public static final String DIRECT_CREATE_PERMISSION = "openrail.portal.create";
    public static final String BUILDER_GROUP_PERMISSION = DestSignPermissions.BUILDER_GROUP_PERMISSION;
    public static final String BUILDER_PERMISSION = "openrail.portal.create.builder";

    public static final String DIRECT_TP_PERMISSION = "openrail.portal.tp";
    public static final String SHORT_TP_PERMISSION = "portal.tp";
    public static final String TP_BUILDER_PERMISSION = "openrail.portal.tp.builder";

    public static final String DIRECT_WALK_PERMISSION = "openrail.portal.walk.use";
    public static final String SHORT_WALK_PERMISSION = "portal.walk.use";
    public static final String WALK_BUILDER_PERMISSION = "openrail.portal.walk.use.builder";

    private final DestSignPermissions.Rule createRule;
    private final DestSignPermissions.Rule tpRule;
    private final DestSignPermissions.Rule walkUseRule;

    public PortalPermissions(DestSignPermissions.Rule createRule) {
        this(createRule, DestSignPermissions.Rule.OP, DestSignPermissions.Rule.EVERYONE);
    }

    public PortalPermissions(DestSignPermissions.Rule createRule,
                             DestSignPermissions.Rule tpRule,
                             DestSignPermissions.Rule walkUseRule) {
        this.createRule = createRule == null ? DestSignPermissions.Rule.OP : createRule;
        this.tpRule = tpRule == null ? DestSignPermissions.Rule.OP : tpRule;
        this.walkUseRule = walkUseRule == null ? DestSignPermissions.Rule.EVERYONE : walkUseRule;
    }

    public static PortalPermissions defaults() {
        return new PortalPermissions(
            DestSignPermissions.Rule.OP,
            DestSignPermissions.Rule.OP,
            DestSignPermissions.Rule.EVERYONE);
    }

    public static PortalPermissions load(ConfigurationSection config, Logger log) {
        Object rawCreate = config == null ? null : config.get(CREATE_CONFIG_PATH);
        Object rawTp = config == null ? null : config.get(TP_CONFIG_PATH);
        Object rawWalk = config == null ? null : config.get(WALK_USE_CONFIG_PATH);
        DestSignPermissions.Rule create = DestSignPermissions.parseRule(
            rawCreate, DestSignPermissions.Rule.OP, CREATE_CONFIG_PATH, log);
        DestSignPermissions.Rule tp = DestSignPermissions.parseRule(
            rawTp, DestSignPermissions.Rule.OP, TP_CONFIG_PATH, log);
        DestSignPermissions.Rule walk = DestSignPermissions.parseRule(
            rawWalk, DestSignPermissions.Rule.EVERYONE, WALK_USE_CONFIG_PATH, log);
        return new PortalPermissions(create, tp, walk);
    }

    public DestSignPermissions.Rule createRule() {
        return createRule;
    }

    public DestSignPermissions.Rule tpRule() {
        return tpRule;
    }

    public DestSignPermissions.Rule walkUseRule() {
        return walkUseRule;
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

    /** Pure permission evaluation for executing {@code /portal tp <id>}. */
    public boolean canTp(boolean isOp, boolean isBuilder, boolean hasExplicitDirectPerm, String playerName) {
        if (hasExplicitDirectPerm) {
            return true;
        }
        return tpRule.matches(isOp, isBuilder, playerName);
    }

    public boolean canTp(Player player) {
        if (player == null) {
            return false;
        }
        return canTp(
            player.isOp(),
            isTpBuilder(player),
            hasExplicitDirectTpPermission(player),
            player.getName());
    }

    /** Pure permission evaluation for right-clicking a {@code [portal]} sign to walk-teleport. */
    public boolean canWalkUse(boolean isOp, boolean isBuilder, boolean hasExplicitDirectPerm, String playerName) {
        if (hasExplicitDirectPerm) {
            return true;
        }
        return walkUseRule.matches(isOp, isBuilder, playerName);
    }

    public boolean canWalkUse(Player player) {
        if (player == null) {
            return false;
        }
        return canWalkUse(
            player.isOp(),
            isWalkBuilder(player),
            hasExplicitDirectWalkPermission(player),
            player.getName());
    }

    public static boolean isBuilder(Player player) {
        return player != null
            && (player.hasPermission(BUILDER_GROUP_PERMISSION) || player.hasPermission(BUILDER_PERMISSION));
    }

    public static boolean isTpBuilder(Player player) {
        return player != null
            && (player.hasPermission(BUILDER_GROUP_PERMISSION)
                || player.hasPermission(BUILDER_PERMISSION)
                || player.hasPermission(TP_BUILDER_PERMISSION));
    }

    public static boolean isWalkBuilder(Player player) {
        return player != null
            && (player.hasPermission(BUILDER_GROUP_PERMISSION)
                || player.hasPermission(WALK_BUILDER_PERMISSION));
    }

    public static boolean hasDirectCreatePermission(Player player) {
        return player != null && player.hasPermission(DIRECT_CREATE_PERMISSION);
    }

    public static boolean hasExplicitDirectTpPermission(Player player) {
        return hasExplicitPermission(player, DIRECT_TP_PERMISSION)
            || hasExplicitPermission(player, SHORT_TP_PERMISSION);
    }

    public static boolean hasExplicitDirectWalkPermission(Player player) {
        return hasExplicitPermission(player, DIRECT_WALK_PERMISSION)
            || hasExplicitPermission(player, SHORT_WALK_PERMISSION);
    }

    private static boolean hasExplicitPermission(Player player, String node) {
        return player != null && player.isPermissionSet(node) && player.hasPermission(node);
    }
}
