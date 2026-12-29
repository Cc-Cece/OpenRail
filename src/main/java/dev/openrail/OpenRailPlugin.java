package dev.openrail;

import java.util.ArrayList;
import java.util.List;

import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

public final class OpenRailPlugin extends JavaPlugin {

    private static final long SAVE_INTERVAL_TICKS = 20L * 60;

    private JunctionRegistry junctions;
    private StationRegistry stations;
    private SpeedSignRegistry speedSigns;
    private PortalRegistry portals;
    private TrackGraph tracks;
    private TrackRetracer retracer;
    private MapWallManager mapWallManager;
    private WebMapManager webMapManager;
    private TripBossBarManager bossBarManager;
    private ConstantSpeedController constantSpeed;
    private PortalTransferManager portalTransfer;
    private PortalParticleManager portalParticles;
    private PortalFillManager portalFillManager;
    private PortalWalkManager portalWalk;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getDataFolder().mkdirs();

        DestinationStore store = new DestinationStore(this);
        CartDestination cartDestination = new CartDestination(this);
        BoundMinecartItem boundItem = new BoundMinecartItem(this);

        junctions = new JunctionRegistry(this, getDataFolder());
        junctions.load();
        stations = new StationRegistry(this, getDataFolder());
        stations.load();
        speedSigns = new SpeedSignRegistry(this, getDataFolder());
        speedSigns.load();
        portals = new PortalRegistry(this, getDataFolder());
        portals.load();

        CopperSpeedSettings copper = CopperSpeedSettings.load(getConfig().getConfigurationSection("copper-speed"), getLogger());
        SpeedMode speedMode = SpeedMode.read(getConfig(), getLogger());
        SpeedSettings speedSettings = SpeedSettings.load(
            copper,
            getConfig().getConfigurationSection("speed"),
            getConfig().getConfigurationSection("arrival"),
            speedMode,
            getLogger());
        int signSearchDepth = Math.max(1, getConfig().getInt("sign-search.max-depth", 3));
        double destSignRadius = Math.max(1.0, getConfig().getDouble("dest-sign.station-radius", 16.0));
        DestSignPermissions destSignPermissions = DestSignPermissions.load(getConfig(), getLogger());
        PortalSettings portalSettings = PortalSettings.load(getConfig(), getLogger());
        MapWallSettings mapWallSettings = MapWallSettings.load(getConfig(), getLogger());
        WebMapSettings webMapSettings = WebMapSettings.load(getConfig(), getLogger());
        boolean boundCartNoCollision = BoundCartCollisionListener.readEnabled(getConfig(), getLogger());
        TrafficSide trafficSide = TrafficSide.parse(getConfig().getString("routing.traffic-side", "right"));
        double fastMultiplier = EconomyService.readMultiplier(
            getConfig(), "economy.fast-multiplier", "fare.fast-multiplier",
            EconomyService.DEFAULT_FAST_MULTIPLIER, getLogger());
        double slowMultiplier = EconomyService.readMultiplier(
            getConfig(), "economy.slow-multiplier", "fare.slow-multiplier",
            EconomyService.DEFAULT_SLOW_MULTIPLIER, getLogger());
        RoutePricing routePricing = RoutePricing.load(getConfig(), getLogger());
        EconomyService economy = EconomyService.create(
            this, getConfig().getDouble("economy.fare", 5.0), fastMultiplier, slowMultiplier, routePricing);
        RoutingSettings routingSettings = RoutingSettings.load(getConfig(), getLogger());
        getLogger().info("路线档位策略：routing.portal-mode=" + routingSettings.portalMode().name().toLowerCase(java.util.Locale.ROOT)
            + "，portal-fallback=" + routingSettings.portalFallback().name().toLowerCase(java.util.Locale.ROOT)
            + "，portal-cost-factor=" + routingSettings.portalCostFactor()
            + "；计价 economy.route-pricing=" + routePricing.mode().name().toLowerCase(java.util.Locale.ROOT) + "。");

        TrackNodes nodes = new TrackNodes(stations, junctions, portals);
        tracks = new TrackGraph(getDataFolder(), getLogger(),
            new RailTracer(junctions, stations, portals, copper), this::allNodes);
        tracks.setPortalEdgesSupplier(() -> portals.buildPortalEdges(portalSettings.portalEdgeCostSeconds()));
        tracks.load();
        // Signs placed or removed: follow the track out of new stations, junctions, and portals,
        // and on past removed ones (checked a tick later, once edits settle).
        boolean[] syncQueued = {false};
        Runnable syncNodes = () -> {
            if (!syncQueued[0]) {
                syncQueued[0] = true;
                getServer().getScheduler().runTask(this, () -> {
                    syncQueued[0] = false;
                    tracks.syncNodes();
                });
            }
        };
        stations.addListener(syncNodes);
        junctions.addListener(syncNodes);
        portals.addListener(syncNodes);

        double tieTolerance = Router.readNonNegativeDouble(
            getConfig(), "routing.tie-tolerance-seconds", 0.5, getLogger());
        double wrongSidePenaltyPerBlock = Router.readNonNegativeDouble(
            getConfig(), "routing.wrong-side-penalty-per-block",
            Router.DEFAULT_WRONG_SIDE_PENALTY_PER_BLOCK, getLogger());
        double platformWrongSidePenalty = Router.readNonNegativeDouble(
            getConfig(), "routing.platform-wrong-side-penalty",
            Router.DEFAULT_PLATFORM_WRONG_SIDE_PENALTY, getLogger());
        Router router = new Router(tracks, stations, speedSettings, trafficSide,
            tieTolerance, wrongSidePenaltyPerBlock, platformWrongSidePenalty);
        router.setRoutingSettings(routingSettings);
        portals.addListener(router::invalidate);
        TripPlanner planner = new TripPlanner(router, tracks, stations, junctions, speedSettings);

        command("dest", new DestCommand(store, stations, planner, economy, boundItem, speedSettings));
        command("stations", new StationsCommand(stations));
        command("portal", new PortalCommand(this, portals, portalSettings));

        portalFillManager = new PortalFillManager(portals);
        SignIndexListener index = new SignIndexListener(this, junctions, stations, speedSigns, portals,
            portalFillManager, signSearchDepth, portalSettings.frameScanRadius());
        PluginManager pm = getServer().getPluginManager();
        pm.registerEvents(portalFillManager, this);
        pm.registerEvents(new SignListener(stations, portals, signSearchDepth, portalSettings.frameScanRadius(),
            destSignRadius, destSignPermissions, portalSettings.permissions()), this);
        pm.registerEvents(index, this);
        DestSignEditMenu destSignEditMenu = new DestSignEditMenu(stations, destSignPermissions);
        pm.registerEvents(destSignEditMenu, this);
        pm.registerEvents(new DestSignListener(stations, planner, economy, cartDestination, destSignRadius,
            destSignEditMenu, speedSettings.cruiseSpeedBps()), this);
        pm.registerEvents(new BoundCartListener(boundItem, cartDestination, stations, planner, economy, speedSettings), this);
        if (boundCartNoCollision) {
            pm.registerEvents(new BoundCartCollisionListener(cartDestination, true), this);
        }

        ArrivalDisposal arrivalDisposal = ArrivalDisposal.parse(getConfig().getString("arrival.disposal"), getLogger());
        ArrivalListener arrivalListener = new ArrivalListener(this, store, cartDestination, stations, planner, copper,
            trafficSide, arrivalDisposal,
            getConfig().getBoolean("arrival.clear-destination", true), speedSettings.autoBrake());
        pm.registerEvents(arrivalListener, this);

        portalTransfer = new PortalTransferManager(this, portals, portalSettings, cartDestination,
            stations, planner, speedSettings, trafficSide);
        pm.registerEvents(portalTransfer, this);
        portalWalk = new PortalWalkManager(this, portals, portalSettings, economy, trafficSide);
        pm.registerEvents(portalWalk, this);
        portalParticles = new PortalParticleManager(this, portals, portalSettings.particle());

        if (speedSettings.speedMode() == SpeedMode.PLUGIN) {
            constantSpeed = new ConstantSpeedController(this, copper, speedSettings, speedSigns, junctions, stations,
                cartDestination, store, planner, arrivalListener);
            constantSpeed.setPortalTransfer(portalTransfer);
            portalTransfer.setConstantSpeed(constantSpeed);
            arrivalListener.setOnBoundArrival(constantSpeed::clearCart);
            pm.registerEvents(constantSpeed, this);
        }

        BoardingListener boardingListener = new BoardingListener(this, store, cartDestination, stations, planner, tracks,
            speedSettings, constantSpeed);
        boardingListener.setPortalTransfer(portalTransfer);
        pm.registerEvents(boardingListener, this);
        pm.registerEvents(new JunctionSwitcher(junctions, store, cartDestination, planner), this);
        CopperSpeedListener copperSpeedListener = new CopperSpeedListener(this, copper, speedSettings, speedSigns,
            junctions, stations, cartDestination, store, planner, arrivalListener);
        copperSpeedListener.setPortalTransfer(portalTransfer);
        pm.registerEvents(copperSpeedListener, this);

        if (getConfig().getBoolean("bossbar.enabled", true)) {
            bossBarManager = new TripBossBarManager(this, cartDestination, stations, planner, speedSettings,
                constantSpeed);
            portalTransfer.setBossBarManager(bossBarManager);
            pm.registerEvents(bossBarManager, this);
            bossBarManager.start();
        }

        CopperCommand copperCommand = new CopperCommand(this, copper);
        command("copperrails", copperCommand);
        command("coppermultiplier", copperCommand);

        pm.registerEvents(new TrackWatcher(this, tracks), this);
        retracer = new TrackRetracer(this, tracks, () -> {
            junctions.saveIfDirty();
            stations.saveIfDirty();
            speedSigns.saveIfDirty();
            portals.saveIfDirty();
        });
        mapWallManager = new MapWallManager(this, getDataFolder(), stations, portals, tracks, mapWallSettings);
        webMapManager = new WebMapManager(this, stations, junctions, portals, tracks, nodes,
            speedSettings, webMapSettings, getConfig().getConfigurationSection("bluemap"));
        retracer.setOnComplete(() -> {
            mapWallManager.requestRefresh();
            webMapManager.requestRefresh();
        });
        command("railmap", new RailMapCommand(tracks, retracer, nodes, speedSettings, mapWallManager));

        index.scanLoadedChunks();
        tracks.syncNodes();
        tracks.resumeLoadedChunks();
        if (constantSpeed != null) {
            constantSpeed.start();
        }
        mapWallManager.start();
        webMapManager.start();
        portalParticles.start();

        getServer().getScheduler().runTaskTimer(this, this::autosave, SAVE_INTERVAL_TICKS, SAVE_INTERVAL_TICKS);
    }

    /** The track network can be large, so it's written off the server thread. */
    private void autosave() {
        junctions.saveIfDirty();
        stations.saveIfDirty();
        speedSigns.saveIfDirty();
        portals.saveIfDirty();
        if (mapWallManager != null) {
            mapWallManager.saveIfDirty();
        }
        Runnable writeTracks = tracks.saveTask();
        if (writeTracks != null) {
            getServer().getScheduler().runTaskAsynchronously(this, writeTracks);
        }
    }

    private void command(String name, TabExecutor executor) {
        PluginCommand command = getCommand(name);
        if (command != null) {
            command.setExecutor(executor);
            command.setTabCompleter(executor);
        }
    }

    private void save() {
        junctions.saveIfDirty();
        stations.saveIfDirty();
        speedSigns.saveIfDirty();
        if (portals != null) {
            portals.saveIfDirty();
        }
        if (mapWallManager != null) {
            mapWallManager.saveIfDirty();
        }
        tracks.saveIfDirty();
    }

    /** Every station, junction, and portal trigger rail across all worlds, as network nodes. */
    private List<String> allNodes() {
        List<String> all = new ArrayList<>();
        junctions.junctions().keySet().forEach(rail -> all.add(TrackNodes.junction(rail)));
        stations.all().forEach(s -> all.add(TrackNodes.station(s.rail())));
        if (portals != null) {
            portals.all().stream()
                .filter(PortalRegistry.PortalEndpoint::isRailPortal)
                .forEach(p -> all.add(TrackNodes.portal(p.rail())));
        }
        return all;
    }

    @Override
    public void onDisable() {
        if (portalWalk != null) {
            portalWalk.shutdown();
            portalWalk = null;
        }
        if (portalFillManager != null) {
            portalFillManager.shutdown();
            portalFillManager = null;
        }
        if (portalParticles != null) {
            portalParticles.shutdown();
            portalParticles = null;
        }
        if (portalTransfer != null) {
            portalTransfer.shutdown();
            portalTransfer = null;
        }
        if (constantSpeed != null) {
            constantSpeed.shutdown();
            constantSpeed = null;
        }
        if (bossBarManager != null) {
            bossBarManager.shutdown();
            bossBarManager = null;
        }
        if (retracer != null) {
            retracer.shutdown();
        }
        if (mapWallManager != null) {
            mapWallManager.shutdown();
            mapWallManager = null;
        }
        if (webMapManager != null) {
            webMapManager.shutdown();
            webMapManager = null;
        }
        if (junctions != null) {
            save();
        }
    }
}
