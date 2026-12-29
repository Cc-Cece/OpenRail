package dev.openrail;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;

/**
 * Renders lightweight purple particle light curtains for every registered {@code [portal]} sign in
 * {@link PortalRegistry}.
 *
 * <p>Performance characteristics:
 * <ul>
 *   <li>Curtain list is cached and rebuilt only when {@link PortalRegistry} changes (sign added/removed).</li>
 *   <li>Zero world block reads on tick; checks only chunk loadedness and online player squared distance.</li>
 *   <li>Particles are emitted strictly to players within {@code portal.particle.radius} (default 48 blocks),
 *       honoring the configured radius while avoiding unnecessary packets to distant players.</li>
 *   <li>Breaking or unregistering a {@code [portal]} sign immediately removes its curtain from the cache.</li>
 * </ul>
 */
final class PortalParticleManager {

    private static final Particle.DustOptions PURPLE_CURTAIN_DUST =
        new Particle.DustOptions(Color.fromRGB(0x9B30FF), 1.25f);

    private record ActiveCurtain(UUID worldId, BlockKey anchor, PortalCurtain curtain) {
    }

    private final Plugin plugin;
    private final PortalRegistry portals;
    private final PortalSettings.ParticleSettings settings;

    private volatile List<ActiveCurtain> curtains = List.of();
    private BukkitTask task;

    PortalParticleManager(Plugin plugin, PortalRegistry portals, PortalSettings.ParticleSettings settings) {
        this.plugin = plugin;
        this.portals = portals;
        this.settings = settings == null ? PortalSettings.ParticleSettings.defaults() : settings;
        if (this.portals != null) {
            this.portals.addListener(this::refreshCurtains);
        }
    }

    void start() {
        refreshCurtains();
        if (!settings.enabled() || task != null) {
            return;
        }
        long interval = settings.intervalTicks();
        task = plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, interval, interval);
    }

    void shutdown() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        curtains = List.of();
    }

    void refreshCurtains() {
        if (portals == null) {
            curtains = List.of();
            return;
        }
        List<PortalRegistry.PortalSide> sides = portals.allSides();
        if (sides.isEmpty()) {
            curtains = List.of();
            return;
        }
        List<ActiveCurtain> next = new ArrayList<>(sides.size());
        for (PortalRegistry.PortalSide side : sides) {
            // Render particle light curtains for all RAIL portals and for WALK portals using PARTICLE fill.
            // Block-filled WALK portals (water/lava/cobweb/end) use their filled blocks as the visual curtain.
            if (side.isWalkPortal() && side.fill().fillsBlocks()) {
                continue;
            }
            PortalCurtain curtain = side.effectiveCurtain();
            if (curtain != null && side.primary() != null) {
                next.add(new ActiveCurtain(side.world(), side.anchor(), curtain));
            }
        }
        curtains = List.copyOf(next);
    }

    private void tick() {
        List<ActiveCurtain> snapshot = this.curtains;
        if (snapshot.isEmpty()) {
            return;
        }
        Collection<? extends Player> online = Bukkit.getOnlinePlayers();
        if (online.isEmpty()) {
            return;
        }

        Map<UUID, List<Player>> playersByWorld = new HashMap<>();
        for (Player player : online) {
            if (!player.isOnline()) {
                continue;
            }
            playersByWorld.computeIfAbsent(player.getWorld().getUID(), k -> new ArrayList<>(4)).add(player);
        }
        if (playersByWorld.isEmpty()) {
            return;
        }

        double radiusSq = settings.radius() * settings.radius();
        ThreadLocalRandom rng = ThreadLocalRandom.current();
        PortalSettings.ParticleType type = settings.type();
        double density = settings.density();

        for (ActiveCurtain ac : snapshot) {
            List<Player> worldPlayers = playersByWorld.get(ac.worldId());
            if (worldPlayers == null || worldPlayers.isEmpty()) {
                continue;
            }
            World world = worldPlayers.getFirst().getWorld();
            if (!world.isChunkLoaded(ac.anchor().x() >> 4, ac.anchor().z() >> 4)) {
                continue;
            }

            List<Player> nearby = null;
            for (Player player : worldPlayers) {
                Location loc = player.getLocation();
                if (ac.curtain().distanceSquaredTo(loc.getX(), loc.getY(), loc.getZ()) <= radiusSq) {
                    if (nearby == null) {
                        nearby = new ArrayList<>(2);
                    }
                    nearby.add(player);
                }
            }
            if (nearby == null) {
                continue;
            }

            List<PortalCurtain.Point3D> points = PortalCurtain.generatePlanePoints(
                ac.curtain(), density, PortalCurtain.DEFAULT_MAX_PARTICLES_PER_BURST, rng);
            if (points.isEmpty()) {
                continue;
            }
            emitPoints(nearby, points, type);
        }
    }

    private static void emitPoints(List<Player> recipients, List<PortalCurtain.Point3D> points,
                                   PortalSettings.ParticleType type) {
        for (int i = 0; i < points.size(); i++) {
            PortalCurtain.Point3D pt = points.get(i);
            boolean emitPortalSpark = switch (type) {
                case PORTAL -> true;
                case DUST -> false;
                case BOTH -> (i % 4 == 0);
            };
            for (Player player : recipients) {
                if (emitPortalSpark) {
                    player.spawnParticle(Particle.PORTAL, pt.x(), pt.y(), pt.z(), 1, 0.04, 0.04, 0.04, 0.04);
                } else {
                    player.spawnParticle(Particle.DUST, pt.x(), pt.y(), pt.z(), 1, 0.0, 0.0, 0.0, 0.0,
                        PURPLE_CURTAIN_DUST);
                }
            }
        }
    }
}
