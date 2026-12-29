package dev.openrail;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Logger;
import java.util.regex.Pattern;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

/**
 * Configurable creation permission rules for {@code [dest]} fixed-destination ticket signs:
 * <ul>
 *   <li>{@code dest-sign.create} (default {@code everyone}): who may create normal {@code [dest]} signs.</li>
 *   <li>{@code dest-sign.free-create} (default {@code op}): additional requirement for free {@code [dest]} signs
 *       (line 3 = {@code free}); a free sign requires both {@code create} and {@code free-create}.</li>
 * </ul>
 *
 * <p>Each setting accepts a keyword ({@code everyone}, {@code builder}, {@code op}) or a YAML list of keywords
 * and/or case-insensitive player names (e.g. {@code [Ceceport, shili]} or {@code [op, shili]}).
 * {@code builder} matches players holding either {@code group.builder} (LuckPerms builder group without a hard
 * LuckPerms API dependency) or {@code openrail.dest.create.builder}.
 *
 * <p>For backwards compatibility, players holding the legacy permission node {@code openrail.dest.create} are
 * allowed to create both normal and {@code free} {@code [dest]} signs, matching previous behavior.
 */
public final class DestSignPermissions {

    public static final String CREATE_CONFIG_PATH = "dest-sign.create";
    public static final String FREE_CREATE_CONFIG_PATH = "dest-sign.free-create";
    public static final String LEGACY_CREATE_PERMISSION = "openrail.dest.create";
    public static final String BUILDER_GROUP_PERMISSION = "group.builder";
    public static final String BUILDER_PERMISSION = "openrail.dest.create.builder";

    /** Standard Java Edition username (1–16 chars) or Bedrock/Floodgate prefixed username (leading dot). */
    private static final Pattern PLAYER_NAME_PATTERN = Pattern.compile("^\\.?[A-Za-z0-9_]{1,16}$");

    /** Immutable parsed rule for one permission setting. */
    public record Rule(boolean everyone, boolean builder, boolean op, Set<String> playerNamesLower) {

        public static final Rule EVERYONE = new Rule(true, false, false, Set.of());
        public static final Rule BUILDER = new Rule(false, true, false, Set.of());
        public static final Rule OP = new Rule(false, false, true, Set.of());

        public Rule {
            playerNamesLower = playerNamesLower == null ? Set.of() : Set.copyOf(playerNamesLower);
        }

        /** Pure rule evaluation; player name comparison is case-insensitive. */
        public boolean matches(boolean isOp, boolean isBuilder, String playerName) {
            if (everyone) {
                return true;
            }
            if (op && isOp) {
                return true;
            }
            if (builder && isBuilder) {
                return true;
            }
            if (playerName != null && !playerName.isBlank() && !playerNamesLower.isEmpty()) {
                return playerNamesLower.contains(playerName.trim().toLowerCase(Locale.ROOT));
            }
            return false;
        }

        /** Human-readable description for warning logs. */
        public String describe() {
            List<String> parts = new ArrayList<>();
            if (everyone) {
                parts.add("everyone");
            }
            if (builder) {
                parts.add("builder");
            }
            if (op) {
                parts.add("op");
            }
            parts.addAll(playerNamesLower);
            if (parts.size() == 1 && playerNamesLower.isEmpty()) {
                return parts.getFirst();
            }
            return parts.toString();
        }
    }

    private final Rule createRule;
    private final Rule freeCreateRule;

    public DestSignPermissions(Rule createRule, Rule freeCreateRule) {
        this.createRule = createRule == null ? Rule.EVERYONE : createRule;
        this.freeCreateRule = freeCreateRule == null ? Rule.OP : freeCreateRule;
    }

    public static DestSignPermissions defaults() {
        return new DestSignPermissions(Rule.EVERYONE, Rule.OP);
    }

    public static DestSignPermissions load(ConfigurationSection config, Logger log) {
        Object rawCreate = config == null ? null : config.get(CREATE_CONFIG_PATH);
        Object rawFreeCreate = config == null ? null : config.get(FREE_CREATE_CONFIG_PATH);
        Rule create = parseRule(rawCreate, Rule.EVERYONE, CREATE_CONFIG_PATH, log);
        Rule freeCreate = parseRule(rawFreeCreate, Rule.OP, FREE_CREATE_CONFIG_PATH, log);
        return new DestSignPermissions(create, freeCreate);
    }

    public Rule createRule() {
        return createRule;
    }

    public Rule freeCreateRule() {
        return freeCreateRule;
    }

    /**
     * Pure permission check for creating a {@code [dest]} sign:
     * <ul>
     *   <li>Legacy {@code openrail.dest.create} permission allows both normal and {@code free} signs.</li>
     *   <li>Normal sign requires {@code createRule}.</li>
     *   <li>Free sign requires both {@code createRule} and {@code freeCreateRule}.</li>
     * </ul>
     */
    public boolean canCreate(boolean freeSign, boolean isOp, boolean isBuilder,
                             boolean hasLegacyCreatePerm, String playerName) {
        if (hasLegacyCreatePerm) {
            return true;
        }
        if (!createRule.matches(isOp, isBuilder, playerName)) {
            return false;
        }
        return !freeSign || freeCreateRule.matches(isOp, isBuilder, playerName);
    }

    public boolean canCreate(Player player, boolean freeSign) {
        if (player == null) {
            return false;
        }
        return canCreate(freeSign, player.isOp(), isBuilder(player), hasLegacyCreatePermission(player), player.getName());
    }

    public static boolean isBuilder(Player player) {
        return player != null
            && (player.hasPermission(BUILDER_GROUP_PERMISSION) || player.hasPermission(BUILDER_PERMISSION));
    }

    public static boolean hasLegacyCreatePermission(Player player) {
        return player != null && player.hasPermission(LEGACY_CREATE_PERMISSION);
    }

    /**
     * Parses a raw YAML value into a {@link Rule}. Unrecognized scalar strings, empty/all-invalid lists,
     * or unsupported value types log a warning and fall back to {@code defaultRule}.
     */
    public static Rule parseRule(Object raw, Rule defaultRule, String configPath, Logger log) {
        Rule fallback = defaultRule == null ? Rule.OP : defaultRule;
        if (raw == null) {
            return fallback;
        }
        if (raw instanceof String s) {
            String normalized = s.trim().toLowerCase(Locale.ROOT);
            return switch (normalized) {
                case "everyone" -> Rule.EVERYONE;
                case "builder" -> Rule.BUILDER;
                case "op" -> Rule.OP;
                default -> {
                    if (log != null) {
                        log.warning(configPath + " 配置值无法识别：\"" + s
                            + "\"，仅支持 everyone / builder / op 或列表写法如 [Ceceport, shili] / [op, shili]，已回退为默认值 "
                            + fallback.describe() + "。");
                    }
                    yield fallback;
                }
            };
        }
        if (raw instanceof List<?> list) {
            if (list.isEmpty()) {
                if (log != null) {
                    log.warning(configPath + " 配置列表为空，已回退为默认值 " + fallback.describe() + "。");
                }
                return fallback;
            }
            boolean allowEveryone = false;
            boolean allowBuilder = false;
            boolean allowOp = false;
            Set<String> players = new LinkedHashSet<>();
            int validCount = 0;
            for (Object entry : list) {
                if (!(entry instanceof String rawEntry)) {
                    if (log != null) {
                        log.warning(configPath + " 列表中包含无法识别的非字符串项（" + entry + "），已忽略。");
                    }
                    continue;
                }
                String trimmed = rawEntry.trim();
                String lower = trimmed.toLowerCase(Locale.ROOT);
                if (lower.isEmpty()) {
                    if (log != null) {
                        log.warning(configPath + " 列表中包含空白项，已忽略。");
                    }
                    continue;
                }
                switch (lower) {
                    case "everyone" -> {
                        allowEveryone = true;
                        validCount++;
                    }
                    case "builder" -> {
                        allowBuilder = true;
                        validCount++;
                    }
                    case "op" -> {
                        allowOp = true;
                        validCount++;
                    }
                    default -> {
                        if (PLAYER_NAME_PATTERN.matcher(trimmed).matches()) {
                            players.add(lower);
                            validCount++;
                        } else if (log != null) {
                            log.warning(configPath + " 列表中包含无法识别的项：\"" + rawEntry + "\"，已忽略。");
                        }
                    }
                }
            }
            if (validCount == 0) {
                if (log != null) {
                    log.warning(configPath + " 列表中没有有效配置项，已回退为默认值 " + fallback.describe() + "。");
                }
                return fallback;
            }
            return new Rule(allowEveryone, allowBuilder, allowOp, players);
        }
        if (log != null) {
            log.warning(configPath + " 配置值类型无效（" + raw
                + "），仅支持 everyone / builder / op 或列表写法如 [Ceceport, shili]，已回退为默认值 "
                + fallback.describe() + "。");
        }
        return fallback;
    }
}
