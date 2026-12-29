package dev.openrail;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.logging.Level;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.block.Block;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

/**
 * Builder helper command {@code /portal tp <编号> [目标世界名]}:
 * <ul>
 *   <li>Works for both vehicle/rail ({@link PortalRegistry.PortalType#RAIL}) and pedestrian
 *       ({@link PortalRegistry.PortalType#WALK}) portals in ANY dimension.</li>
 *   <li>When the portal is already paired (same-dimension or cross-dimension) and no explicit target world is
 *       specified, teleports directly to a safe spot in front of the opposite portal.</li>
 *   <li>When the portal is not yet paired (construction mode):
 *       <ul>
 *         <li>Overworld &lt;-&gt; Nether pairs use vanilla 1:8 / 8:1 coordinate conversion ({@code ÷8} / {@code ×8}).</li>
 *         <li>All other world/dimension combinations (same-world, Overworld &lt;-&gt; The End, Nether &lt;-&gt; The End,
 *             Custom) use direct corresponding {@code (x, z)} coordinates.</li>
 *       </ul>
 *   </li>
 *   <li>Finds a safe landing height and grants brief Slow Falling, Fire Resistance, and Resistance / invulnerability.</li>
 * </ul>
 */
public final class PortalCommand implements TabExecutor {

    /** Maximum distance (blocks) from a registered portal side to execute {@code /portal tp <id>}. */
    static final double NEAR_PORTAL_RADIUS = 32.0;
    /** Horizontal search radius (blocks) around target (x, z) when looking for a safe standing column. */
    static final int SAFE_SEARCH_RADIUS = 4;
    /** Nether safe scan range below the bedrock ceiling (y=127) and above the lava sea (y=31). */
    static final int NETHER_SAFE_MIN_Y = 32;
    static final int NETHER_SAFE_MAX_Y = 122;
    static final int NETHER_FALLBACK_MIN_Y = 35;
    static final int NETHER_FALLBACK_MAX_Y = 120;

    private static final int SLOW_FALLING_TICKS = 20 * 8;
    private static final int FIRE_RESISTANCE_TICKS = 20 * 10;
    private static final int RESISTANCE_TICKS = 20 * 5;
    private static final int NO_DAMAGE_TICKS = 20 * 5;

    /** Result of converting Overworld <-> Nether X/Z coordinates (1:8 scale). */
    public record ConvertedCoord(int x, int z, World.Environment targetEnv) {
    }

    /** Classification of a block cell in a vertical safety scan. */
    public enum ColumnCell {
        SOLID_SAFE,
        CLEAR,
        HAZARDOUS
    }

    /** Resolved landing Y coordinate and whether the fallback (keep clamped Y) path was used. */
    public record SafeYResult(int y, boolean usedFallback) {
    }

    private final Plugin plugin;
    private final PortalRegistry portals;
    private final PortalSettings portalSettings;

    public PortalCommand(Plugin plugin, PortalRegistry portals, PortalSettings portalSettings) {
        this.plugin = plugin;
        this.portals = portals;
        this.portalSettings = portalSettings == null ? PortalSettings.defaults() : portalSettings;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("只有玩家才能使用 /portal tp 命令。", NamedTextColor.RED));
            return true;
        }
        if (!portalSettings.permissions().canTp(player)) {
            player.sendMessage(Component.text("你没有权限使用 /portal tp 施工辅助传送命令。", NamedTextColor.RED));
            return true;
        }
        if ((args.length != 2 && args.length != 3) || !args[0].equalsIgnoreCase("tp")) {
            player.sendMessage(Component.text(
                "用法：/portal tp <传送门编号> [目标世界名]（请站在已登记的传送门一侧执行）",
                NamedTextColor.YELLOW));
            return true;
        }
        String rawId = args[1].trim();
        String normId = PortalSign.normalizeId(rawId);
        if (normId.isEmpty()) {
            player.sendMessage(Component.text("请填写有效的传送门编号，用法：/portal tp <传送门编号> [目标世界名]",
                NamedTextColor.RED));
            return true;
        }

        World currentWorld = player.getWorld();
        World.Environment env = currentWorld.getEnvironment();

        PortalRegistry.PortalSide nearestHere = findNearestSideInWorld(currentWorld.getUID(), normId, player.getLocation());
        if (nearestHere == null) {
            List<PortalRegistry.PortalSide> otherSides = portals.findSidesById(rawId, null);
            if (!otherSides.isEmpty()) {
                player.sendMessage(Component.text("当前世界未找到已登记的传送门「" + rawId
                    + "」（该编号已登记在其他世界）。请站在已登记的一侧执行 /portal tp。", NamedTextColor.RED));
            } else {
                player.sendMessage(Component.text("当前世界未找到编号为「" + rawId
                    + "」的已登记传送门，请先放置 [portal] 牌完成登记后再执行。", NamedTextColor.RED));
            }
            return true;
        }

        double distSq = minDistanceSquaredToSide(player.getLocation(), nearestHere);
        if (distSq > NEAR_PORTAL_RADIUS * NEAR_PORTAL_RADIUS) {
            BlockKey ak = nearestHere.anchor();
            player.sendMessage(Component.text("请先站到当前世界已登记的传送门「" + nearestHere.id()
                + "」旁（" + Math.round(NEAR_PORTAL_RADIUS) + " 格内，当前坐标 "
                + ak.x() + ", " + ak.y() + ", " + ak.z() + "）再执行 /portal tp。", NamedTextColor.YELLOW));
            return true;
        }

        String portalId = nearestHere.id();
        PortalRegistry.PortalPair activePair = portals.activePairForSign(nearestHere.sign());
        PortalRegistry.PortalSide partnerSide = activePair == null ? null : activePair.partnerSideOf(nearestHere.sign());

        // Case 1: Already paired and no explicit override target world -> teleport directly to opposite portal!
        if (args.length == 2 && partnerSide != null) {
            World partnerWorld = Bukkit.getWorld(partnerSide.world());
            if (partnerWorld == null) {
                player.sendMessage(Component.text("对侧传送门所在世界未加载，无法传送。", NamedTextColor.RED));
                return true;
            }
            BlockKey partnerAnchor = partnerSide.anchor();
            boolean sameWorld = partnerWorld.getUID().equals(currentWorld.getUID());
            String destLabel = sameWorld ? "对侧传送门" : dimensionName(partnerSide.environment()) + "对侧传送门";
            player.sendMessage(Component.text("正在加载" + destLabel + "（"
                + partnerAnchor.x() + ", " + partnerAnchor.y() + ", " + partnerAnchor.z()
                + "）区块，准备传送...", NamedTextColor.AQUA));

            partnerWorld.getChunkAtAsync(partnerAnchor.x() >> 4, partnerAnchor.z() >> 4, true).whenComplete((chunk, ex) -> {
                if (ex != null || chunk == null) {
                    plugin.getLogger().log(Level.WARNING, "Failed to load chunk for /portal tp " + portalId, ex);
                    if (player.isOnline()) {
                        player.sendMessage(Component.text("目标区块加载失败，请稍后重试。", NamedTextColor.RED));
                    }
                    return;
                }
                if (!player.isOnline() || player.isDead()) {
                    return;
                }
                Location destLoc;
                if (partnerSide.isWalkPortal()) {
                    destLoc = PortalWalkManager.findWalkPortalLandingLocation(partnerWorld, partnerSide);
                } else {
                    Block destRail = partnerWorld.getBlockAt(partnerAnchor.x(), partnerAnchor.y(), partnerAnchor.z());
                    destLoc = PortalWalkManager.findWalkLandingLocation(destRail, partnerSide.exitDir(), TrafficSide.RIGHT);
                }
                destLoc.setYaw(PortalWalkManager.yawForDirection(partnerSide.exitDir(), player.getLocation().getYaw()));
                destLoc.setPitch(0.0f);

                if (player.isInsideVehicle()) {
                    player.leaveVehicle();
                }
                player.setFallDistance(0f);
                player.setFireTicks(0);
                player.setVelocity(new Vector(0.0, 0.0, 0.0));
                player.setPortalCooldown(100);

                if (!player.teleport(destLoc)) {
                    player.sendMessage(Component.text("传送被其他插件或世界限制拦截，未能到达" + destLabel + "。",
                        NamedTextColor.RED));
                    return;
                }

                applyLandingProtection(player);
                partnerWorld.playSound(destLoc, Sound.BLOCK_PORTAL_TRAVEL, 0.5f, 1.0f);
                partnerWorld.spawnParticle(Particle.PORTAL,
                    destLoc.getX(), destLoc.getY() + 1.0, destLoc.getZ(), 28, 0.5, 0.7, 0.5, 0.15);

                String posText = destLoc.getBlockX() + ", " + destLoc.getBlockY() + ", " + destLoc.getBlockZ();
                player.sendMessage(Component.text("已传送至" + destLabel + "「" + portalId + "」前安全位置（"
                    + posText + "），已附加短暂保护。", NamedTextColor.GREEN));
            });
            return true;
        }

        // Case 2: Unpaired construction mode (or explicit target world name in args[2]).
        World targetWorld;
        if (args.length == 3) {
            targetWorld = Bukkit.getWorld(args[2].trim());
            if (targetWorld == null) {
                player.sendMessage(Component.text("未找到已加载的目标世界「" + args[2].trim() + "」。",
                    NamedTextColor.RED));
                return true;
            }
        } else if (env == World.Environment.NORMAL) {
            targetWorld = findOppositeWorld(currentWorld, World.Environment.NETHER);
        } else if (env == World.Environment.NETHER) {
            targetWorld = findOppositeWorld(currentWorld, World.Environment.NORMAL);
        } else {
            World overworld = findOppositeWorld(currentWorld, World.Environment.NORMAL);
            targetWorld = overworld != null ? overworld : currentWorld;
        }

        if (targetWorld == null) {
            player.sendMessage(Component.text("未找到已加载的目标世界，请使用 /portal tp " + portalId
                + " <目标世界名> 指定目标世界。", NamedTextColor.RED));
            return true;
        }

        BlockKey srcAnchor = nearestHere.anchor();
        ConvertedCoord converted = convertCoordinates(
            srcAnchor.x(), srcAnchor.z(), env, targetWorld.getEnvironment());
        if (converted == null) {
            player.sendMessage(Component.text("无法计算目标坐标。", NamedTextColor.RED));
            return true;
        }

        int targetX = clampToWorldBorder(converted.x(), targetWorld, true);
        int targetZ = clampToWorldBorder(converted.z(), targetWorld, false);
        int sourceY = srcAnchor.y();
        boolean sameWorld = targetWorld.getUID().equals(currentWorld.getUID());
        String targetDimName = sameWorld ? targetWorld.getName() : dimensionName(targetWorld.getEnvironment());

        player.sendMessage(Component.text("正在加载" + targetDimName + "对应坐标（"
            + targetX + ", " + targetZ + "）区块，准备传送...", NamedTextColor.AQUA));

        targetWorld.getChunkAtAsync(targetX >> 4, targetZ >> 4, true).whenComplete((chunk, ex) -> {
            if (ex != null || chunk == null) {
                plugin.getLogger().log(Level.WARNING, "Failed to load chunk for /portal tp " + portalId, ex);
                if (player.isOnline()) {
                    player.sendMessage(Component.text("目标区块加载失败，请稍后重试。", NamedTextColor.RED));
                }
                return;
            }
            if (!player.isOnline() || player.isDead()) {
                return;
            }
            LandingTarget landing = findSafeLanding(targetWorld, targetX, targetZ, sourceY);
            Location destLoc = new Location(targetWorld,
                landing.x() + 0.5, landing.y(), landing.z() + 0.5,
                player.getLocation().getYaw(), player.getLocation().getPitch());

            if (player.isInsideVehicle()) {
                player.leaveVehicle();
            }
            player.setFallDistance(0f);
            player.setFireTicks(0);
            player.setVelocity(new Vector(0.0, 0.0, 0.0));
            player.setPortalCooldown(100);

            if (!player.teleport(destLoc)) {
                player.sendMessage(Component.text("传送被其他插件或世界限制拦截，未能进入" + targetDimName + "。",
                    NamedTextColor.RED));
                return;
            }

            applyLandingProtection(player);
            targetWorld.playSound(destLoc, Sound.BLOCK_PORTAL_TRAVEL, 0.5f, 1.0f);
            targetWorld.spawnParticle(Particle.PORTAL,
                destLoc.getX(), destLoc.getY() + 1.0, destLoc.getZ(), 28, 0.5, 0.7, 0.5, 0.15);

            String posText = landing.x() + ", " + landing.y() + ", " + landing.z();
            String typeLabel = nearestHere.type().displayName();
            if (landing.usedFallback()) {
                player.sendMessage(Component.text("已传送至" + targetDimName + "对应坐标（" + posText
                    + "）。附近未检测到现成安全地面，已为你附加缓降与短暂防火/无敌保护，请迅速垫脚并在附近建造同编号「"
                    + portalId + "」的" + typeLabel + " [portal] 牌完成配对！", NamedTextColor.YELLOW));
            } else {
                player.sendMessage(Component.text("已传送至" + targetDimName + "对应安全落点（" + posText
                    + "），已附加短暂缓降与防火/无敌保护。请在此处建造同编号「"
                    + portalId + "」的" + typeLabel + " [portal] 牌完成配对！", NamedTextColor.GREEN));
            }
        });
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player) || !portalSettings.permissions().canTp(player)) {
            return List.of();
        }
        if (args.length == 1) {
            String prefix = args[0].toLowerCase(Locale.ROOT);
            return "tp".startsWith(prefix) ? List.of("tp") : List.of();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("tp")) {
            return completePortalIds(portals.allSides(), player.getWorld().getEnvironment(), args[1]);
        }
        if (args.length == 3 && args[0].equalsIgnoreCase("tp")) {
            String prefix = args[2].toLowerCase(Locale.ROOT);
            List<String> worlds = new ArrayList<>();
            for (World w : Bukkit.getWorlds()) {
                if (w.getName().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                    worlds.add(w.getName());
                }
            }
            return worlds;
        }
        return List.of();
    }

    // --- Pure static helpers (unit-tested) ---------------------------------------------------

    /**
     * Converts Overworld <-> Nether X/Z coordinates using vanilla 1:8 scale:
     * Overworld -> Nether divides by 8 (floor division so negative coords align cleanly),
     * Nether -> Overworld multiplies by 8. Returns {@code null} for non-Overworld/Nether environments
     * (use {@link #convertCoordinates(int, int, World.Environment, World.Environment)} for arbitrary pairs).
     */
    public static ConvertedCoord convertCoordinates(int srcX, int srcZ, World.Environment fromEnv) {
        if (fromEnv == World.Environment.NORMAL) {
            return new ConvertedCoord(Math.floorDiv(srcX, 8), Math.floorDiv(srcZ, 8), World.Environment.NETHER);
        }
        if (fromEnv == World.Environment.NETHER) {
            return new ConvertedCoord(srcX * 8, srcZ * 8, World.Environment.NORMAL);
        }
        return null;
    }

    /**
     * Converts X/Z coordinates between arbitrary source and target environments:
     * <ul>
     *   <li>{@code NORMAL -> NETHER}: floor-divide by 8 (1:8 scale).</li>
     *   <li>{@code NETHER -> NORMAL}: multiply by 8 (8:1 scale).</li>
     *   <li>Any other pair (same-dimension, Overworld/Nether &lt;-&gt; The End, Custom): keeps exact {@code (srcX, srcZ)}.</li>
     * </ul>
     */
    public static ConvertedCoord convertCoordinates(int srcX, int srcZ,
                                                    World.Environment fromEnv, World.Environment toEnv) {
        if (fromEnv == null || toEnv == null) {
            return null;
        }
        if (fromEnv == World.Environment.NORMAL && toEnv == World.Environment.NETHER) {
            return new ConvertedCoord(Math.floorDiv(srcX, 8), Math.floorDiv(srcZ, 8), World.Environment.NETHER);
        }
        if (fromEnv == World.Environment.NETHER && toEnv == World.Environment.NORMAL) {
            return new ConvertedCoord(srcX * 8, srcZ * 8, World.Environment.NORMAL);
        }
        return new ConvertedCoord(srcX, srcZ, toEnv);
    }

    /**
     * Pure 1D vertical column scanner that finds the highest Y in {@code [minScanY..maxScanY]} where
     * {@code y - 1} is {@link ColumnCell#SOLID_SAFE} and both {@code y} and {@code y + 1} are
     * {@link ColumnCell#CLEAR}. Returns {@code null} if no safe landing exists in the range.
     */
    public static Integer findHighestSafeLandingY(int minScanY, int maxScanY, IntFunction<ColumnCell> column) {
        if (column == null || minScanY > maxScanY) {
            return null;
        }
        for (int y = maxScanY; y >= minScanY; y--) {
            if (column.apply(y - 1) == ColumnCell.SOLID_SAFE
                && column.apply(y) == ColumnCell.CLEAR
                && column.apply(y + 1) == ColumnCell.CLEAR) {
                return y;
            }
        }
        return null;
    }

    /**
     * Resolves the final landing Y coordinate: uses {@code highestSafeY} when available, otherwise keeps
     * {@code sourceY} clamped into a safe altitude band for {@code targetEnv} (with Slow Falling protection).
     */
    public static SafeYResult resolveTargetY(World.Environment targetEnv, int sourceY,
                                             int worldMinY, int worldMaxY, Integer highestSafeY) {
        if (highestSafeY != null) {
            return new SafeYResult(highestSafeY, false);
        }
        int minAllowed;
        int maxAllowed;
        if (targetEnv == World.Environment.NETHER) {
            minAllowed = Math.max(worldMinY + 2, NETHER_FALLBACK_MIN_Y);
            maxAllowed = Math.min(worldMaxY - 3, NETHER_FALLBACK_MAX_Y);
        } else {
            minAllowed = worldMinY + 2;
            maxAllowed = worldMaxY - 3;
        }
        if (minAllowed > maxAllowed) {
            minAllowed = worldMinY + 1;
            maxAllowed = Math.max(minAllowed, worldMaxY - 2);
        }
        int clamped = Math.max(minAllowed, Math.min(maxAllowed, sourceY));
        return new SafeYResult(clamped, true);
    }

    /** Tab-completes registered portal IDs, prioritizing sides registered in {@code currentEnv}. */
    public static List<String> completePortalIds(Collection<PortalRegistry.PortalSide> sides,
                                                 World.Environment currentEnv, String prefix) {
        if (sides == null || sides.isEmpty()) {
            return List.of();
        }
        String lowerPrefix = prefix == null ? "" : prefix.trim().toLowerCase(Locale.ROOT);
        Map<String, String> sameEnv = new LinkedHashMap<>();
        Map<String, String> otherEnv = new LinkedHashMap<>();
        List<PortalRegistry.PortalSide> sorted = new ArrayList<>(sides);
        sorted.sort(Comparator.comparing(PortalRegistry.PortalSide::normalizedId));
        for (PortalRegistry.PortalSide side : sorted) {
            String norm = side.normalizedId();
            if (norm.isEmpty() || !norm.startsWith(lowerPrefix)) {
                continue;
            }
            if (currentEnv != null && side.environment() == currentEnv) {
                sameEnv.putIfAbsent(norm, side.id());
            } else {
                otherEnv.putIfAbsent(norm, side.id());
            }
        }
        if (!sameEnv.isEmpty()) {
            return List.copyOf(sameEnv.values());
        }
        return List.copyOf(otherEnv.values());
    }

    // --- Live-world helpers ------------------------------------------------------------------

    private record LandingTarget(int x, int y, int z, boolean usedFallback) {
    }

    private PortalRegistry.PortalSide findNearestSideInWorld(UUID worldId, String normId, Location playerLoc) {
        PortalRegistry.PortalSide best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (PortalRegistry.PortalSide side : portals.allSides()) {
            if (!side.world().equals(worldId) || !side.normalizedId().equals(normId)) {
                continue;
            }
            double dSq = minDistanceSquaredToSide(playerLoc, side);
            if (best == null || dSq < bestDistSq) {
                best = side;
                bestDistSq = dSq;
            }
        }
        return best;
    }

    private static double minDistanceSquaredToSide(Location loc, PortalRegistry.PortalSide side) {
        double best = Double.MAX_VALUE;
        if (side.anchor() != null) {
            best = Math.min(best, distSq(loc, side.anchor()));
        }
        if (side.primary() != null) {
            best = Math.min(best, distSq(loc, side.primary().rail()));
        }
        if (side.sign() != null) {
            best = Math.min(best, distSq(loc, side.sign()));
        }
        return best;
    }

    private static double distSq(Location loc, BlockKey key) {
        double dx = loc.getX() - (key.x() + 0.5);
        double dy = loc.getY() - (key.y() + 0.5);
        double dz = loc.getZ() - (key.z() + 0.5);
        return dx * dx + dy * dy + dz * dz;
    }

    private static World findOppositeWorld(World currentWorld, World.Environment targetEnv) {
        String name = currentWorld.getName();
        if (targetEnv == World.Environment.NETHER) {
            World byName = Bukkit.getWorld(name + "_nether");
            if (byName != null && byName.getEnvironment() == World.Environment.NETHER) {
                return byName;
            }
        } else if (targetEnv == World.Environment.NORMAL && name.endsWith("_nether")) {
            String base = name.substring(0, name.length() - "_nether".length());
            World byName = Bukkit.getWorld(base);
            if (byName != null && byName.getEnvironment() == World.Environment.NORMAL) {
                return byName;
            }
        }
        for (World w : Bukkit.getWorlds()) {
            if (w.getEnvironment() == targetEnv && !w.getUID().equals(currentWorld.getUID())) {
                return w;
            }
        }
        return null;
    }

    private static int clampToWorldBorder(int coord, World world, boolean isX) {
        WorldBorder border = world.getWorldBorder();
        double half = Math.max(16.0, border.getSize() * 0.5 - 4.0);
        double center = isX ? border.getCenter().getX() : border.getCenter().getZ();
        int min = (int) Math.ceil(center - half);
        int max = (int) Math.floor(center + half);
        return Math.max(min, Math.min(max, coord));
    }

    private static LandingTarget findSafeLanding(World world, int targetX, int targetZ, int sourceY) {
        World.Environment env = world.getEnvironment();
        int worldMinY = world.getMinHeight();
        int worldMaxY = world.getMaxHeight();
        int minScanY = env == World.Environment.NETHER
            ? Math.max(worldMinY + 1, NETHER_SAFE_MIN_Y)
            : worldMinY + 1;
        int maxScanY = env == World.Environment.NETHER
            ? Math.min(worldMaxY - 2, NETHER_SAFE_MAX_Y)
            : worldMaxY - 2;

        // 1. Check exact converted (targetX, targetZ) column first.
        Integer exactSafe = scanColumn(world, targetX, targetZ, minScanY, maxScanY);
        if (exactSafe != null) {
            return new LandingTarget(targetX, exactSafe, targetZ, false);
        }

        // 2. Search expanding rings around (targetX, targetZ) within SAFE_SEARCH_RADIUS in loaded chunks.
        for (int r = 1; r <= SAFE_SEARCH_RADIUS; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) {
                        continue;
                    }
                    int cx = targetX + dx;
                    int cz = targetZ + dz;
                    if (!world.isChunkLoaded(cx >> 4, cz >> 4)) {
                        continue;
                    }
                    Integer safe = scanColumn(world, cx, cz, minScanY, maxScanY);
                    if (safe != null) {
                        return new LandingTarget(cx, safe, cz, false);
                    }
                }
            }
        }

        // 3. Fallback: keep clamped source Y (with Slow Falling + Fire Resistance + Resistance).
        SafeYResult fallback = resolveTargetY(env, sourceY, worldMinY, worldMaxY, null);
        return new LandingTarget(targetX, fallback.y(), targetZ, true);
    }

    private static Integer scanColumn(World world, int x, int z, int minScanY, int maxScanY) {
        int startMax = maxScanY;
        if (world.getEnvironment() == World.Environment.NORMAL) {
            int highest = world.getHighestBlockYAt(x, z);
            startMax = Math.min(maxScanY, Math.max(minScanY, highest + 2));
        }
        return findHighestSafeLandingY(minScanY, startMax, y -> classifyBlock(world.getBlockAt(x, y, z)));
    }

    private static ColumnCell classifyBlock(Block block) {
        Material type = block.getType();
        if (block.isLiquid() || isHazardous(type)) {
            return ColumnCell.HAZARDOUS;
        }
        if (block.getBlockData() instanceof Waterlogged w && w.isWaterlogged()) {
            return ColumnCell.HAZARDOUS;
        }
        if (block.isPassable()) {
            return ColumnCell.CLEAR;
        }
        if (Tag.RAILS.isTagged(type)) {
            return ColumnCell.HAZARDOUS;
        }
        Collection<BoundingBox> boxes = block.getCollisionShape().getBoundingBoxes();
        if (boxes.isEmpty()) {
            return ColumnCell.CLEAR;
        }
        for (BoundingBox box : boxes) {
            if (box.getMaxY() > 1.001) {
                return ColumnCell.HAZARDOUS; // reject fences/walls
            }
        }
        return ColumnCell.SOLID_SAFE;
    }

    private static boolean isHazardous(Material type) {
        return switch (type) {
            case LAVA, WATER, FIRE, SOUL_FIRE, CAMPFIRE, SOUL_CAMPFIRE,
                 CACTUS, MAGMA_BLOCK, SWEET_BERRY_BUSH, WITHER_ROSE,
                 POWDER_SNOW, POINTED_DRIPSTONE, COBWEB,
                 NETHER_PORTAL, END_PORTAL, END_GATEWAY -> true;
            default -> false;
        };
    }

    private static void applyLandingProtection(Player player) {
        player.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, SLOW_FALLING_TICKS, 0, true, true, true));
        player.addPotionEffect(new PotionEffect(PotionEffectType.FIRE_RESISTANCE, FIRE_RESISTANCE_TICKS, 0, true, true, true));
        player.addPotionEffect(new PotionEffect(PotionEffectType.RESISTANCE, RESISTANCE_TICKS, 4, true, true, true));
        player.setNoDamageTicks(Math.max(player.getNoDamageTicks(), NO_DAMAGE_TICKS));
    }

    private static String dimensionName(World.Environment env) {
        if (env == null) {
            return "目标维度";
        }
        return switch (env) {
            case NORMAL -> "主世界";
            case NETHER -> "地狱";
            case THE_END -> "末地";
            default -> "目标维度";
        };
    }
}
