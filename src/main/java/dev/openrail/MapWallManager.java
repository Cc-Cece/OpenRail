package dev.openrail;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.MapMeta;
import org.bukkit.map.MapCanvas;
import org.bukkit.map.MapRenderer;
import org.bukkit.map.MapView;
import org.bukkit.plugin.Plugin;

/**
 * Creates, persists, and automatically refreshes schematic rail-network map walls ({@code /railmap wall}).
 *
 * <p>Issued walls are saved in {@code plugins/OpenRail/map-walls.yml} so that custom renderers re-attach
 * automatically across server restarts. When {@code map-wall.auto-update} is enabled, any change to stations,
 * portals, tracked rails, or a completed {@code /railmap retrace} coalesces a layout refresh and updates
 * all registered map tiles automatically.
 */
public final class MapWallManager {

    private static final long REFRESH_DELAY_TICKS = 20L;

    public record WallCreationResult(int cols, int rows, int totalMaps, int droppedCount,
                                     RailTopology.SizeAdvice advice, int stationCount) {
    }

    private record WallRecord(String id, int cols, int rows, List<Integer> mapIds) {
    }

    private record SizeKey(int cols, int rows) {
    }

    private final Plugin plugin;
    private final File file;
    private final StationRegistry stations;
    private final PortalRegistry portals;
    private final TrackGraph tracks;
    private final MapWallSettings settings;

    private final Map<String, WallRecord> walls = new LinkedHashMap<>();
    private final Map<SizeKey, BufferedImage> imageCache = new HashMap<>();
    private final AtomicInteger revision = new AtomicInteger(1);

    private RailTopology.Layout cachedLayout;
    private boolean refreshQueued;
    private boolean running;
    private boolean dirty;

    public MapWallManager(Plugin plugin, File dataFolder, StationRegistry stations, PortalRegistry portals,
                          TrackGraph tracks, MapWallSettings settings) {
        this.plugin = plugin;
        this.file = dataFolder == null ? null : new File(dataFolder, "map-walls.yml");
        this.stations = stations;
        this.portals = portals;
        this.tracks = tracks;
        this.settings = settings == null ? MapWallSettings.defaults() : settings;
    }

    public MapWallPermissions permissions() {
        return settings.permissions();
    }

    public MapWallSettings settings() {
        return settings;
    }

    /** Loads persisted map walls, attaches renderers, and subscribes to network changes when auto-update is on. */
    public void start() {
        running = true;
        load();
        rebuildLayoutSnapshot();
        reattachAllWalls();

        if (settings.autoUpdate()) {
            stations.addListener(this::requestRefresh);
            if (portals != null) {
                portals.addListener(this::requestRefresh);
            }
            if (tracks != null) {
                tracks.addListener(this::requestRefresh);
            }
        }
    }

    public void shutdown() {
        running = false;
        saveIfDirty();
        imageCache.clear();
    }

    /** Requests a coalesced refresh of all auto-updating map walls (e.g. after station/portal changes or retrace). */
    public void requestRefresh() {
        if (!running || !settings.autoUpdate() || refreshQueued) {
            return;
        }
        refreshQueued = true;
        plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            refreshQueued = false;
            if (!running || !plugin.isEnabled()) {
                return;
            }
            refreshNow();
        }, REFRESH_DELAY_TICKS);
    }

    /** Rebuilds the topology layout and triggers redraw on all tracked map walls. Server thread. */
    void refreshNow() {
        if (!running) {
            return;
        }
        rebuildLayoutSnapshot();
        imageCache.clear();
        revision.incrementAndGet();
        pushUpdatesToOnlinePlayers();
    }

    /**
     * Generates a grid of numbered 128x128 map items for {@code player}, placing them in inventory
     * and dropping any overflow at the player's feet.
     */
    public WallCreationResult createWall(Player player, Integer requestedCols, Integer requestedRows) {
        RailTopology.Layout layout = buildLayout();
        cachedLayout = layout;

        int cols;
        int rows;
        RailTopology.SizeAdvice advice;
        if (requestedCols == null || requestedRows == null) {
            advice = RailTopology.recommendSize(layout);
            cols = advice.recommendedCols();
            rows = advice.recommendedRows();
        } else {
            cols = requestedCols;
            rows = requestedRows;
            advice = RailTopology.evaluateSize(layout, cols, rows);
        }

        // Render immediately so newly created maps display instantly and static mode gets its snapshot.
        BufferedImage fullImage = RailMapWallRenderer.render(layout, cols, rows, plugin.getLogger());
        if (settings.autoUpdate()) {
            imageCache.put(new SizeKey(cols, rows), fullImage);
        }

        int total = cols * rows;
        List<Integer> mapIds = new ArrayList<>(total);
        List<ItemStack> items = new ArrayList<>(total);
        World world = player.getWorld();

        for (int r = 0; r < rows; r++) {
            for (int c = 0; c < cols; c++) {
                MapView view = Bukkit.createMap(world);
                configureMapView(view);
                if (settings.autoUpdate()) {
                    view.addRenderer(new DynamicTileRenderer(cols, rows, c, r));
                } else {
                    BufferedImage staticSlice = RailMapWallRenderer.sliceTile(fullImage, c, r);
                    view.addRenderer(new StaticTileRenderer(staticSlice));
                }
                mapIds.add(view.getId());
                items.add(buildMapItem(view, c + 1, r + 1, cols, rows));
            }
        }

        if (settings.autoUpdate()) {
            String wallId = "wall-" + UUID.randomUUID().toString().substring(0, 8);
            walls.put(wallId, new WallRecord(wallId, cols, rows, List.copyOf(mapIds)));
            dirty = true;
            saveIfDirty();
        }

        int dropped = 0;
        for (ItemStack item : items) {
            Map<Integer, ItemStack> overflow = player.getInventory().addItem(item);
            for (ItemStack leftover : overflow.values()) {
                if (leftover != null && leftover.getAmount() > 0) {
                    world.dropItemNaturally(player.getLocation(), leftover);
                    dropped += leftover.getAmount();
                }
            }
        }

        return new WallCreationResult(cols, rows, total, dropped, advice, layout.nodes().size());
    }

    private static ItemStack buildMapItem(MapView view, int colOneBased, int rowOneBased, int cols, int rows) {
        ItemStack stack = new ItemStack(Material.FILLED_MAP, 1);
        if (stack.getItemMeta() instanceof MapMeta meta) {
            meta.setMapView(view);
            meta.displayName(Component.text("线路图 " + colOneBased + "-" + rowOneBased, NamedTextColor.GOLD)
                .decoration(TextDecoration.ITALIC, false));
            meta.lore(List.of(
                Component.text("地图墙 " + cols + "×" + rows + " · 第" + colOneBased + "列 第" + rowOneBased + "行",
                    NamedTextColor.GRAY).decoration(TextDecoration.ITALIC, false)));
            stack.setItemMeta(meta);
        }
        return stack;
    }

    private static void configureMapView(MapView view) {
        view.setScale(MapView.Scale.CLOSEST);
        view.setTrackingPosition(false);
        view.setUnlimitedTracking(false);
        view.setLocked(false);
        for (MapRenderer existing : List.copyOf(view.getRenderers())) {
            view.removeRenderer(existing);
        }
    }

    private void reattachAllWalls() {
        List<String> stale = new ArrayList<>();
        for (WallRecord wall : walls.values()) {
            int expected = wall.cols() * wall.rows();
            if (wall.mapIds().size() != expected) {
                stale.add(wall.id());
                continue;
            }
            boolean anyValid = false;
            for (int idx = 0; idx < expected; idx++) {
                int mapId = wall.mapIds().get(idx);
                MapView view = Bukkit.getMap(mapId);
                if (view == null) {
                    continue;
                }
                anyValid = true;
                int row = idx / wall.cols();
                int col = idx % wall.cols();
                configureMapView(view);
                if (settings.autoUpdate()) {
                    view.addRenderer(new DynamicTileRenderer(wall.cols(), wall.rows(), col, row));
                } else {
                    BufferedImage full = renderedImageFor(wall.cols(), wall.rows());
                    view.addRenderer(new StaticTileRenderer(RailMapWallRenderer.sliceTile(full, col, row)));
                }
            }
            if (!anyValid) {
                stale.add(wall.id());
            }
        }
        for (String id : stale) {
            walls.remove(id);
            dirty = true;
        }
    }

    private void pushUpdatesToOnlinePlayers() {
        if (walls.isEmpty()) {
            return;
        }
        var online = Bukkit.getOnlinePlayers();
        if (online.isEmpty()) {
            return;
        }
        for (WallRecord wall : walls.values()) {
            for (int mapId : wall.mapIds()) {
                MapView view = Bukkit.getMap(mapId);
                if (view == null) {
                    continue;
                }
                for (Player p : online) {
                    p.sendMap(view);
                }
            }
        }
    }

    private void rebuildLayoutSnapshot() {
        cachedLayout = buildLayout();
    }

    private RailTopology.Layout buildLayout() {
        return RailTopology.buildFromNetwork(stations, portals, tracks, MapWallManager::worldEnvironment,
            settings.breakThreshold());
    }

    private static World.Environment worldEnvironment(UUID worldId) {
        if (worldId == null) {
            return null;
        }
        World w = Bukkit.getWorld(worldId);
        return w == null ? null : w.getEnvironment();
    }

    private BufferedImage renderedImageFor(int cols, int rows) {
        SizeKey key = new SizeKey(cols, rows);
        BufferedImage existing = imageCache.get(key);
        if (existing != null) {
            return existing;
        }
        RailTopology.Layout layout = cachedLayout != null ? cachedLayout : buildLayout();
        cachedLayout = layout;
        BufferedImage rendered = RailMapWallRenderer.render(layout, cols, rows, plugin.getLogger());
        imageCache.put(key, rendered);
        return rendered;
    }

    private final class DynamicTileRenderer extends MapRenderer {

        private final int cols;
        private final int rows;
        private final int col;
        private final int row;
        private int lastRenderedRevision = -1;

        DynamicTileRenderer(int cols, int rows, int col, int row) {
            super(false);
            this.cols = cols;
            this.rows = rows;
            this.col = col;
            this.row = row;
        }

        @Override
        public void render(MapView map, MapCanvas canvas, Player player) {
            int curRev = revision.get();
            if (lastRenderedRevision == curRev) {
                return;
            }
            BufferedImage full = renderedImageFor(cols, rows);
            BufferedImage tile = RailMapWallRenderer.sliceTile(full, col, row);
            canvas.drawImage(0, 0, tile);
            lastRenderedRevision = curRev;
        }
    }

    private static final class StaticTileRenderer extends MapRenderer {

        private final BufferedImage tile;
        private boolean rendered;

        StaticTileRenderer(BufferedImage tile) {
            super(false);
            this.tile = tile;
        }

        @Override
        public void render(MapView map, MapCanvas canvas, Player player) {
            if (rendered) {
                return;
            }
            canvas.drawImage(0, 0, tile);
            rendered = true;
        }
    }

    // --- persistence -------------------------------------------------------------------------

    void load() {
        if (file == null || !file.exists()) {
            return;
        }
        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file);
        ConfigurationSection section = yaml.getConfigurationSection("walls");
        if (section == null) {
            return;
        }
        for (String id : section.getKeys(false)) {
            ConfigurationSection entry = section.getConfigurationSection(id);
            if (entry == null) {
                continue;
            }
            int cols = entry.getInt("cols", 0);
            int rows = entry.getInt("rows", 0);
            List<Integer> ids = entry.getIntegerList("map-ids");
            if (cols <= 0 || rows <= 0 || ids.size() != cols * rows) {
                continue;
            }
            walls.put(id, new WallRecord(id, cols, rows, List.copyOf(ids)));
        }
    }

    public void saveIfDirty() {
        if (!dirty || file == null) {
            return;
        }
        YamlConfiguration yaml = new YamlConfiguration();
        for (WallRecord wall : walls.values()) {
            String base = "walls." + wall.id();
            yaml.set(base + ".cols", wall.cols());
            yaml.set(base + ".rows", wall.rows());
            yaml.set(base + ".map-ids", wall.mapIds());
        }
        try {
            yaml.save(file);
            dirty = false;
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "Could not save " + file.getName(), e);
        }
    }
}
