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
    private final int maxSearchDepth;
    private final double destSignRadius;
    private final DestSignPermissions destSignPermissions;

    public SignListener(StationRegistry stations, int maxSearchDepth, double destSignRadius) {
        this(stations, maxSearchDepth, destSignRadius, DestSignPermissions.defaults());
    }

    public SignListener(StationRegistry stations, int maxSearchDepth, double destSignRadius,
                        DestSignPermissions destSignPermissions) {
        this.stations = stations;
        this.maxSearchDepth = Math.max(1, maxSearchDepth);
        this.destSignRadius = destSignRadius;
        this.destSignPermissions = destSignPermissions == null ? DestSignPermissions.defaults() : destSignPermissions;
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
        boolean isFree = lines.size() > 2 && DestSign.isFreeTag(lines.get(2));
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
        DestSign sign = DestSign.parse(lines).orElseThrow();
        String freeNote = sign.free() ? "（福利站·免费）" : "";
        player.sendMessage(Component.text("已创建前往「" + sign.destination() + "」的固定目的地牌" + freeNote + "。", NamedTextColor.GREEN));
        if (stations.named(sign.destination()).isEmpty()) {
            player.sendMessage(Component.text("提示：目标站点「" + sign.destination() + "」目前尚未登记，登记后即可正常发车。",
                NamedTextColor.YELLOW));
        }
        if (stations.findNearest(event.getBlock().getLocation(), destSignRadius) == null) {
            player.sendMessage(Component.text("提示：此牌附近 " + Math.round(destSignRadius)
                + " 格内未找到所属站点，请在站点附近放置 [station] 牌后再使用。", NamedTextColor.YELLOW));
        }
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
