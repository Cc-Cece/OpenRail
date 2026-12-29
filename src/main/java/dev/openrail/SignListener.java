package dev.openrail;

import java.util.List;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;

/** Gates junction, station, speed and destination sign creation behind permissions and gives builders feedback. */
public final class SignListener implements Listener {

    private final StationRegistry stations;
    private final PortalRegistry portals;
    private final int maxSearchDepth;
    private final int frameScanRadius;
    private final double destSignRadius;
    private final DestSignPermissions destSignPermissions;
    private final PortalPermissions portalPermissions;

    public SignListener(StationRegistry stations, int maxSearchDepth, double destSignRadius) {
        this(stations, null, maxSearchDepth, PortalCurtain.DEFAULT_FRAME_SCAN_RADIUS, destSignRadius,
            DestSignPermissions.defaults(), PortalPermissions.defaults());
    }

    public SignListener(StationRegistry stations, int maxSearchDepth, double destSignRadius,
                        DestSignPermissions destSignPermissions) {
        this(stations, null, maxSearchDepth, PortalCurtain.DEFAULT_FRAME_SCAN_RADIUS, destSignRadius,
            destSignPermissions, PortalPermissions.defaults());
    }

    public SignListener(StationRegistry stations, PortalRegistry portals, int maxSearchDepth, double destSignRadius,
                        DestSignPermissions destSignPermissions, PortalPermissions portalPermissions) {
        this(stations, portals, maxSearchDepth, PortalCurtain.DEFAULT_FRAME_SCAN_RADIUS, destSignRadius,
            destSignPermissions, portalPermissions);
    }

    public SignListener(StationRegistry stations, PortalRegistry portals, int maxSearchDepth, int frameScanRadius,
                        double destSignRadius, DestSignPermissions destSignPermissions, PortalPermissions portalPermissions) {
        this.stations = stations;
        this.portals = portals;
        this.maxSearchDepth = Math.max(1, maxSearchDepth);
        this.frameScanRadius = Math.max(1, frameScanRadius);
        this.destSignRadius = destSignRadius;
        this.destSignPermissions = destSignPermissions == null ? DestSignPermissions.defaults() : destSignPermissions;
        this.portalPermissions = portalPermissions == null ? PortalPermissions.defaults() : portalPermissions;
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSignChange(SignChangeEvent event) {
        List<String> lines = event.lines().stream().map(PlainTextComponentSerializer.plainText()::serialize).toList();
        if (lines.isEmpty()) {
            return;
        }
        String header = lines.getFirst();
        if (StationSign.isHeader(header)) {
            onStationSign(event, lines);
        } else if (JunctionSign.isHeader(header)) {
            onJunctionSign(event);
        } else if (SpeedSign.isHeader(header)) {
            onSpeedSign(event, lines);
        } else if (DestSign.isHeader(header)) {
            onDestSign(event, lines);
        } else if (PortalSign.isHeader(header)) {
            onPortalSign(event, lines);
        }
    }

    private void onJunctionSign(SignChangeEvent event) {
        Player player = event.getPlayer();
        if (!player.hasPermission("openrail.junction.create")) {
            event.setCancelled(true);
            player.sendMessage(Component.text("你没有权限创建分岔牌。", NamedTextColor.RED));
            return;
        }
        Block rail = SignIndexListener.findRailBelow(event.getBlock(), maxSearchDepth, true);
        if (rail == null) {
            player.sendMessage(Component.text("[junction] 分岔牌下方 1–" + maxSearchDepth
                + " 格内必须有一条普通铁轨（不能是动力/探测/激活铁轨，且中间不能被实体方块遮挡）。", NamedTextColor.YELLOW));
            return;
        }
        int distance = event.getBlock().getY() - rail.getY();
        player.sendMessage(Component.text("分岔口已登记（下方 " + distance + " 格处轨道）。", NamedTextColor.GREEN));
    }

    private void onSpeedSign(SignChangeEvent event, List<String> lines) {
        Player player = event.getPlayer();
        if (!player.hasPermission("openrail.speed.create")) {
            event.setCancelled(true);
            player.sendMessage(Component.text("你没有权限创建限速牌。", NamedTextColor.RED));
            return;
        }
        double speed = lines.size() > 1 ? SpeedSign.parseSpeed(lines.get(1)) : Double.NaN;
        if (Double.isNaN(speed)) {
            player.sendMessage(Component.text("限速牌第二行必须填写有效限速值（格/秒，范围 "
                + SpeedSign.MIN_SPEED_BPS + "–" + SpeedSign.MAX_SPEED_BPS + "）。", NamedTextColor.RED));
            return;
        }
        Block rail = SignIndexListener.findRailBelow(event.getBlock(), maxSearchDepth, false);
        if (rail == null) {
            player.sendMessage(Component.text("[speed] 限速牌下方 1–" + maxSearchDepth
                + " 格内未找到铁轨，放置铁轨后将自动生效。", NamedTextColor.YELLOW));
            return;
        }
        player.sendMessage(Component.text("限速牌已登记：限速 " + formatSpeed(speed) + " 格/秒。", NamedTextColor.GREEN));
    }

    private void onDestSign(SignChangeEvent event, List<String> lines) {
        Player player = event.getPlayer();
        DestSign.OptionsLineResult options = DestSign.parseOptionsLine(lines.size() > 2 ? lines.get(2) : "");
        boolean isFree = options.free();
        if (!destSignPermissions.canCreate(player, false)) {
            event.setCancelled(true);
            player.sendMessage(Component.text("你没有权限创建 [dest] 固定目的地牌。", NamedTextColor.RED));
            return;
        }
        if (isFree && !destSignPermissions.canCreate(player, true)) {
            event.setCancelled(true);
            player.sendMessage(Component.text("你没有权限创建免费的 [dest] 福利牌。", NamedTextColor.RED));
            return;
        }
        String destLine = lines.size() > 1 ? lines.get(1) : "";
        StationSign.Problem problem = StationSign.validate(destLine);
        if (problem != null) {
            player.sendMessage(Component.text("目的地牌格式无效：第二行必须填写有效的目标站名（不能含空格）。", NamedTextColor.RED));
            return;
        }
        String routeLine = lines.size() > 3 ? lines.get(3) : "";
        DestSign.RouteLineResult routeResult = DestSign.parseRouteLine(routeLine);
        if (!routeResult.valid()) {
            player.sendMessage(Component.text("目的地牌第四行路线「" + routeLine.trim()
                + "」无效，请留空（默认 normal）或填写 " + RouteMode.IDS_TEXT + "。", NamedTextColor.RED));
            return;
        }
        if (!options.valid()) {
            player.sendMessage(Component.text("目的地牌第三行「" + options.raw() + "」无效："
                + options.errorMessage(), NamedTextColor.RED));
            return;
        }
        DestSign sign = DestSign.parse(lines).orElseThrow();
        String freeNote = sign.free() ? "（福利站·免费）" : "";
        String speedNote = sign.boundSpeedBps() != null
            ? "（速度 " + BoundMinecartItem.formatSpeed(sign.boundSpeedBps()) + " 格/秒）" : "";
        String routeNote = "（路线：" + sign.routeMode().displayName() + "）";
        player.sendMessage(Component.text("已创建前往「" + sign.destination() + "」的固定目的地牌"
            + freeNote + speedNote + routeNote + "。潜行右键牌子可编辑。", NamedTextColor.GREEN));
        if (stations.named(sign.destination()).isEmpty()) {
            player.sendMessage(Component.text("提示：目标站点「" + sign.destination() + "」目前尚未登记，登记后即可正常发车。",
                NamedTextColor.YELLOW));
        }
        if (stations.findNearest(event.getBlock().getLocation(), destSignRadius) == null) {
            player.sendMessage(Component.text("提示：此牌附近 " + Math.round(destSignRadius)
                + " 格内未找到所属站点，请在站点附近放置 [station] 牌后再使用。", NamedTextColor.YELLOW));
        }
    }

    private void onPortalSign(SignChangeEvent event, List<String> lines) {
        Player player = event.getPlayer();
        if (!portalPermissions.canCreate(player)) {
            event.setCancelled(true);
            player.sendMessage(Component.text("你没有权限创建 [portal] 传送门牌。", NamedTextColor.RED));
            return;
        }
        String idLine = lines.size() > 1 ? lines.get(1) : "";
        String idError = PortalSign.validateId(idLine);
        if (idError != null) {
            event.setCancelled(true);
            player.sendMessage(Component.text(idError, NamedTextColor.RED));
            return;
        }
        org.bukkit.World world = event.getBlock().getWorld();
        org.bukkit.World.Environment env = world.getEnvironment();
        PortalSign sign = PortalSign.parse(lines).orElseThrow();
        PortalValidation.Result validation = PortalValidation.validateInWorld(
            event.getBlock(), sign, env, portals, maxSearchDepth, frameScanRadius);
        if (!validation.valid()) {
            event.setCancelled(true);
            player.sendMessage(Component.text(validation.errorMessage(), NamedTextColor.RED));
            return;
        }
        for (String warning : validation.warnings()) {
            player.sendMessage(Component.text(warning, NamedTextColor.YELLOW));
        }

        BlockKey signKey = BlockKey.of(event.getBlock());
        PortalCurtain curtain = validation.curtain();
        String curtainNote = curtain == null
            ? ""
            : (curtain.scannedFromFrame()
                ? "，门框光幕 " + curtain.width() + "×" + curtain.height()
                : "，默认光幕 " + curtain.width() + "×" + curtain.height());

        String detailNote;
        if (validation.isWalkPortal()) {
            String fillNote = "填充材质：" + validation.fillMaterial().displayName();
            detailNote = "人用门，" + fillNote + curtainNote;
        } else {
            BlockKey railKey = validation.primaryRail();
            String trackNote = validation.trackCount() >= 2
                ? "车用门（" + validation.trackCount() + " 轨），出门方向向"
                    + PortalValidation.directionName(validation.exitDir())
                : "车用门（单轨），出门方向向" + PortalValidation.directionName(validation.exitDir());
            detailNote = "触发轨 " + railKey.x() + ", " + railKey.y() + ", " + railKey.z()
                + "，" + trackNote + curtainNote;
        }

        if (portals != null) {
            List<PortalRegistry.PortalSide> others = portals.findSidesById(sign.id(), signKey);
            if (others.size() >= 2) {
                PortalRegistry.PortalSide first = others.getFirst();
                BlockKey fk = first.anchor();
                player.sendMessage(Component.text("警告：编号「" + sign.id() + "」已存在 " + others.size()
                    + " 个已登记传送门（最早位于 " + fk.x() + ", " + fk.y() + ", " + fk.z()
                    + "），系统将优先使用最早登记的一对配对；若需替换请先拆除旧牌。", NamedTextColor.YELLOW));
                player.sendMessage(Component.text("传送门「" + sign.id() + "」已登记（" + detailNote + "）。",
                    NamedTextColor.GREEN));
            } else if (others.size() == 1) {
                PortalRegistry.PortalSide partner = others.getFirst();
                BlockKey pk = partner.anchor();
                String laneNote = (validation.isDualTrack() && partner.isDualTrack())
                    ? "（多轨落点已按相对位置自动对应，左对左右对右）"
                    : "";
                String relationNote = partner.world().equals(world.getUID())
                    ? "同世界另一端"
                    : dimensionName(partner.environment()) + "传送门";
                player.sendMessage(Component.text("传送门「" + sign.id() + "」已登记（" + detailNote
                    + "），并已自动与" + relationNote + "（"
                    + pk.x() + ", " + pk.y() + ", " + pk.z() + "）配对" + laneNote + "！",
                    NamedTextColor.GREEN));
            } else {
                player.sendMessage(Component.text("传送门「" + sign.id() + "」已登记（" + detailNote
                    + "），等待在任意位置（同维度或跨维度）建造同编号的"
                    + validation.portalType().displayName() + " [portal] 牌完成配对。",
                    NamedTextColor.GREEN));
            }
        } else {
            player.sendMessage(Component.text("传送门「" + sign.id() + "」已登记（" + detailNote + "）。",
                NamedTextColor.GREEN));
        }
    }

    private static String dimensionName(org.bukkit.World.Environment env) {
        if (env == null) {
            return "另一世界";
        }
        return switch (env) {
            case NORMAL -> "主世界";
            case NETHER -> "地狱";
            case THE_END -> "末地";
            default -> "其他维度";
        };
    }

    private void onStationSign(SignChangeEvent event, List<String> lines) {
        Player player = event.getPlayer();
        if (!player.hasPermission("openrail.station.create")) {
            event.setCancelled(true);
            player.sendMessage(Component.text("你没有权限创建站点牌。", NamedTextColor.RED));
            return;
        }
        StationSign.Problem problem = StationSign.validate(lines.size() > 1 ? lines.get(1) : "");
        if (problem != null) {
            player.sendMessage(Component.text("Not a valid station sign: " + problem.message, NamedTextColor.RED));
            return;
        }
        StationSign sign = StationSign.parse(lines).orElseThrow();
        Block rail = SignIndexListener.findRailBelow(event.getBlock(), maxSearchDepth, false);
        if (rail == null) {
            player.sendMessage(Component.text("提示：[station] 站牌需放在轨道上方 " + maxSearchDepth
                + " 格内（中间不能被实体方块遮挡），放置铁轨后将自动登记。", NamedTextColor.YELLOW));
            return;
        }
        int distance = event.getBlock().getY() - rail.getY();
        BlockKey railKey = BlockKey.of(rail);
        BlockKey signKey = BlockKey.of(event.getBlock());
        List<Station> others = stations.named(sign.name()).stream()
            .filter(s -> !s.rail().equals(railKey) && !s.sign().equals(signKey)).toList();
        if (others.isEmpty()) {
            player.sendMessage(Component.text("站点「" + sign.name() + "」已登记（下方 " + distance
                + " 格处轨道）。玩家可使用 /dest " + sign.key() + " 购票前往。", NamedTextColor.GREEN));
            return;
        }
        int totalPlatforms = others.size() + 1;
        player.sendMessage(Component.text("已为站点「" + sign.name() + "」合并登记第 " + totalPlatforms
            + " 个站台（下方 " + distance + " 格处轨道）。", NamedTextColor.GREEN));
    }

    private static String formatSpeed(double speed) {
        return speed == Math.rint(speed) ? Long.toString(Math.round(speed)) : Double.toString(speed);
    }
}
