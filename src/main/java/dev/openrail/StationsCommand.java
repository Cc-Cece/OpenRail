package dev.openrail;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

/**
 * {@code /stations [search] [page]}: lists logical stations in your world (same-name platforms merged into
 * one entry), nearest first, with distance and compass direction. Click a station to suggest {@code /dest <name>}.
 */
public final class StationsCommand implements TabExecutor {

    static final int PAGE_SIZE = 8;
    private static final String[] COMPASS = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};

    private record StationGroup(Station representative, List<Station> platforms, double distance) {
    }

    private final StationRegistry stations;

    public StationsCommand(StationRegistry stations) {
        this.stations = stations;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String search = null;
        int page = 1;
        for (String arg : args) {
            if (arg.matches("\\d+")) {
                page = Math.max(1, Integer.parseInt(arg));
            } else {
                search = DestinationStore.normalize(arg);
            }
        }
        final String filter = search;

        Location here = sender instanceof Player p ? p.getLocation() : null;
        List<StationGroup> listed = new ArrayList<>();
        int elsewhere = 0;

        for (Map.Entry<String, List<Station>> entry : stations.grouped().entrySet()) {
            String key = entry.getKey();
            if (filter != null && !key.contains(filter)) {
                continue;
            }
            List<Station> allPlatforms = entry.getValue();
            if (here != null) {
                List<Station> inWorld = allPlatforms.stream()
                    .filter(s -> s.location().isIn(here.getWorld())).toList();
                if (inWorld.isEmpty()) {
                    elsewhere++;
                    continue;
                }
                Station nearest = inWorld.stream()
                    .min(Comparator.comparingDouble(s -> s.location().horizontalDistance(here)))
                    .orElseThrow();
                listed.add(new StationGroup(nearest, inWorld, nearest.location().horizontalDistance(here)));
            } else {
                listed.add(new StationGroup(allPlatforms.getFirst(), allPlatforms, 0));
            }
        }

        if (here != null) {
            listed.sort(Comparator.comparingDouble(StationGroup::distance));
        } else {
            listed.sort(Comparator.comparing(g -> g.representative().key()));
        }

        if (listed.isEmpty()) {
            String what = filter == null ? "No stations" : "No stations matching '" + filter + "'";
            sender.sendMessage(Component.text(what + (here != null ? " in this world." : "."), NamedTextColor.YELLOW));
            return true;
        }

        int pages = (listed.size() + PAGE_SIZE - 1) / PAGE_SIZE;
        page = Math.min(page, pages);
        int from = (page - 1) * PAGE_SIZE;

        String title = "Stations" + (filter != null ? " matching '" + filter + "'" : "")
            + (here != null ? ", nearest first" : "") + " (" + listed.size() + ")";
        sender.sendMessage(Component.text(title + (pages > 1 ? "  page " + page + "/" + pages : ""), NamedTextColor.GOLD));

        for (int i = from; i < Math.min(from + PAGE_SIZE, listed.size()); i++) {
            sender.sendMessage(line(i + 1, listed.get(i), here));
        }

        if (page < pages) {
            String next = "/" + label + (filter != null ? " " + filter : "") + " " + (page + 1);
            sender.sendMessage(Component.text("Next page: " + next, NamedTextColor.GRAY)
                .clickEvent(ClickEvent.runCommand(next)));
        }
        if (elsewhere > 0) {
            sender.sendMessage(Component.text("+ " + elsewhere + " station(s) in other worlds.", NamedTextColor.GRAY));
        }
        return true;
    }

    private Component line(int number, StationGroup group, Location here) {
        Station s = group.representative();
        BlockKey loc = s.location();
        StringBuilder text = new StringBuilder().append(number).append(". ").append(s.name());
        if (here != null) {
            text.append(" - ").append(Math.round(group.distance())).append(" blocks ")
                .append(direction(here, loc));
        }
        StringBuilder hoverText = new StringBuilder();
        if (group.platforms().size() == 1) {
            hoverText.append(loc.x()).append(", ").append(loc.y()).append(", ").append(loc.z());
        } else {
            hoverText.append("站台数：").append(group.platforms().size());
            for (Station p : group.platforms()) {
                BlockKey pk = p.location();
                hoverText.append("\n  ").append(pk.x()).append(", ").append(pk.y()).append(", ").append(pk.z());
            }
        }
        String desc = group.platforms().stream()
            .map(Station::description).filter(d -> !d.isEmpty()).findFirst().orElse("");
        if (!desc.isEmpty()) {
            hoverText.append("\n").append(desc);
        }
        hoverText.append("\n点击填充 /dest ").append(s.key());

        Component line = Component.text(text.toString(), NamedTextColor.WHITE)
            .hoverEvent(HoverEvent.showText(Component.text(hoverText.toString(), NamedTextColor.GRAY)))
            .clickEvent(ClickEvent.suggestCommand("/dest " + s.key()));
        if (group.platforms().size() > 1) {
            line = line.append(Component.text(" (" + group.platforms().size() + "站台)", NamedTextColor.GRAY));
        }
        return line;
    }

    /** Compass direction from a location to a block (north is -Z, east is +X). */
    static String direction(Location from, BlockKey to) {
        double dx = to.x() + 0.5 - from.getX();
        double dz = to.z() + 0.5 - from.getZ();
        if (Math.abs(dx) < 1 && Math.abs(dz) < 1) {
            return "(here)";
        }
        double degrees = Math.toDegrees(Math.atan2(dx, -dz)); // 0 = north, 90 = east
        int index = (int) Math.floorMod(Math.round(degrees / 45.0), 8L);
        return COMPASS[index];
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (args.length != 1) {
            return List.of();
        }
        String prefix = args[0].toLowerCase(Locale.ROOT);
        return stations.names().stream().filter(n -> n.startsWith(prefix)).toList();
    }
}
