package dev.openrail;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

/**
 * {@code /railmap info}: the line you're standing on (everyone).<br>
 * {@code /railmap wall [宽 高]}: generate a numbered map-wall schematic of the rail network.<br>
 * {@code /railmap retrace [force]}: follow every line again from the rails, e.g. after WorldEdit changed track (admin).
 */
public final class RailMapCommand implements TabExecutor {

    private static final double INFO_RANGE = 12;
    private static final List<String> WALL_SIZE_SUGGESTIONS = List.of("2", "3", "4", "6");

    private final TrackGraph graph;
    private final TrackRetracer retracer;
    private final TrackNodes nodes;
    private final SpeedSettings speed;
    private final MapWallManager mapWalls;

    public RailMapCommand(TrackGraph graph, TrackRetracer retracer, TrackNodes nodes, SpeedSettings speed,
                          MapWallManager mapWalls) {
        this.graph = graph;
        this.retracer = retracer;
        this.nodes = nodes;
        this.speed = speed;
        this.mapWalls = mapWalls;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "info" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "info" -> {
                if (sender instanceof Player player) {
                    info(player);
                } else {
                    sender.sendMessage(Component.text("Only players can use /railmap info.", NamedTextColor.RED));
                }
            }
            case "wall" -> handleWall(sender, args);
            case "retrace" -> {
                if (!sender.hasPermission("openrail.admin")) {
                    sender.sendMessage(Component.text("只有管理员才能执行该命令。", NamedTextColor.RED));
                    return true;
                }
                boolean force = false;
                if (args.length == 2) {
                    if (!args[1].equalsIgnoreCase("force")) {
                        return false;
                    }
                    force = true;
                } else if (args.length > 2) {
                    return false;
                }
                retracer.start(sender, force);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void handleWall(CommandSender sender, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("只有玩家才能使用 /railmap wall 生成地图墙。", NamedTextColor.RED));
            return;
        }
        if (mapWalls == null) {
            sender.sendMessage(Component.text("地图墙功能尚未初始化。", NamedTextColor.RED));
            return;
        }
        if (!mapWalls.permissions().canCreate(player)) {
            sender.sendMessage(Component.text("你没有权限使用 /railmap wall 生成铁路线路图地图墙。", NamedTextColor.RED));
            return;
        }

        Integer reqCols = null;
        Integer reqRows = null;
        if (args.length == 3) {
            try {
                reqCols = Integer.parseInt(args[1]);
                reqRows = Integer.parseInt(args[2]);
            } catch (NumberFormatException e) {
                player.sendMessage(Component.text("宽高必须为正整数，用法：/railmap wall [宽 高]", NamedTextColor.RED));
                return;
            }
            if (reqCols < 1 || reqRows < 1
                || reqCols > RailTopology.MAX_MANUAL_AXIS || reqRows > RailTopology.MAX_MANUAL_AXIS
                || reqCols * reqRows > RailTopology.MAX_MANUAL_TILES) {
                player.sendMessage(Component.text("地图墙尺寸超出允许范围（单边 1-" + RailTopology.MAX_MANUAL_AXIS
                    + "，总计不超过 " + RailTopology.MAX_MANUAL_TILES + " 张地图）。", NamedTextColor.RED));
                return;
            }
        } else if (args.length != 1) {
            player.sendMessage(Component.text("用法：/railmap wall [宽 高]（不填则自动推荐尺寸）", NamedTextColor.RED));
            return;
        }

        MapWallManager.WallCreationResult result = mapWalls.createWall(player, reqCols, reqRows);
        player.sendMessage(Component.text("已生成 " + result.cols() + "×" + result.rows()
            + " 铁路线路图地图墙（共 " + result.totalMaps() + " 张，含 " + result.stationCount()
            + " 个站点），按「线路图 列-行」从左到右、从上到下张贴。", NamedTextColor.GREEN));

        if (result.droppedCount() > 0) {
            player.sendMessage(Component.text("背包空间不足，已有 " + result.droppedCount()
                + " 张地图掉落在你脚下，请及时拾取。", NamedTextColor.YELLOW));
        }

        if (result.advice().requestedTooSmall()) {
            player.sendMessage(Component.text("提示：指定尺寸 " + result.cols() + "×" + result.rows()
                + " 下每站像素空间偏小，建议使用 /railmap wall "
                + result.advice().recommendedCols() + " " + result.advice().recommendedRows()
                + " 获得更清晰的显示效果。", NamedTextColor.YELLOW));
        }
    }

    private void info(Player player) {
        Location l = player.getLocation();
        TrackEdge e = graph.nearest(l.getWorld().getUID(), l.getX(), l.getY(), l.getZ(), INFO_RANGE);
        if (e == null) {
            player.sendMessage(Component.text("No line near you. A line is any track joining two stations or junctions.",
                NamedTextColor.YELLOW));
            return;
        }
        String a = nodes.displayName(e.a);
        String b = nodes.displayName(e.b);
        String arrow = e.aToB && e.bToA ? " <-> " : " -> ";
        String from = e.aToB ? a : b;
        String to = e.aToB ? b : a;
        player.sendMessage(Component.text(from + arrow + to, NamedTextColor.GOLD));
        player.sendMessage(Component.text(String.format("%,d blocks of track. %s.%s", e.railBlocks,
            TravelTime.estimate(e.travelBlocks, speed), e.aToB && e.bToA ? "" : " One way only."), NamedTextColor.WHITE));
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1) {
            List<String> options = new ArrayList<>(List.of("info"));
            if (sender instanceof Player player && mapWalls != null && mapWalls.permissions().canCreate(player)) {
                options.add("wall");
            }
            if (sender.hasPermission("openrail.admin")) {
                options.add("retrace");
            }
            options.removeIf(o -> !o.startsWith(args[0].toLowerCase(Locale.ROOT)));
            return options;
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("retrace") && sender.hasPermission("openrail.admin")) {
            String prefix = args[1].toLowerCase(Locale.ROOT);
            return "force".startsWith(prefix) ? List.of("force") : List.of();
        }
        if ((args.length == 2 || args.length == 3) && args[0].equalsIgnoreCase("wall")
            && sender instanceof Player player && mapWalls != null && mapWalls.permissions().canCreate(player)) {
            String prefix = args[args.length - 1];
            return WALL_SIZE_SUGGESTIONS.stream().filter(s -> s.startsWith(prefix)).toList();
        }
        return List.of();
    }
}
