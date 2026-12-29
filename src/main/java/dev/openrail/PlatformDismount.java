package dev.openrail;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Rail;
import org.bukkit.block.data.Waterlogged;
import org.bukkit.block.data.type.WallSign;
import org.bukkit.entity.Item;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

/**
 * Computes a safe platform dismount location beside a destination station rail, respecting platform direction
 * (traffic side and travel heading, with double-track and sign orientation fallbacks) while avoiding rails,
 * solid walls, and hazards. Returns {@code null} when no safe spot exists so callers can fall back to vanilla
 * dismount behavior.
 */
final class PlatformDismount {

    private static final double PLATFORM_CLUSTER_RADIUS = 64.0;
    private static final double PLAYER_HEADROOM = 1.85;

    private PlatformDismount() {
    }

    /**
     * Finds a safe platform location beside {@code rail}, or {@code null} if none can be found.
     * Supports flush platforms, raised (+1) platforms, slabs/carpets, and 1-block step-down platforms.
     */
    static Location findSafeLocation(Block rail, Station station, StationRegistry stations,
                                     Side travelSide, TrafficSide trafficSide) {
        if (rail == null) {
            return null;
        }
        World world = rail.getWorld();
        if (!world.isChunkLoaded(rail.getX() >> 4, rail.getZ() >> 4)) {
            return null;
        }

        Rail.Shape shape = RailUtil.shapeOf(rail);
        List<Side> perpSides = new ArrayList<>(4);
        List<Side> alongSides = new ArrayList<>(2);
        if (shape == null) {
            perpSides.addAll(List.of(Side.NORTH, Side.EAST, Side.SOUTH, Side.WEST));
        } else {
            Side[] connected = RailShapes.sides(shape);
            for (Side s : Side.values()) {
                if (s == connected[0] || s == connected[1]) {
                    alongSides.add(s);
                } else {
                    perpSides.add(s);
                }
            }
        }

        Side preferred = preferredPlatformSide(rail, station, stations, travelSide, trafficSide, perpSides);
        if (preferred != null && perpSides.remove(preferred)) {
            perpSides.addFirst(preferred);
        }
        if (travelSide != null && alongSides.remove(travelSide)) {
            alongSides.addFirst(travelSide);
        }

        int rx = rail.getX();
        int ry = rail.getY();
        int rz = rail.getZ();

        // 1. Directly beside the rail on the platform side (flush or raised platform).
        for (Side side : perpSides) {
            Location loc = findLevelOrRaised(world, rx + side.dx, ry, rz + side.dz);
            if (loc != null) {
                return loc;
            }
        }

        // 2. Diagonally beside the rail (1 block ahead/behind along track), e.g. if a lamp/pillar stands right beside the sign.
        for (Side side : perpSides) {
            for (Side along : alongSides) {
                if (!canStepAlongTrack(world, rx + along.dx, ry, rz + along.dz)) {
                    continue;
                }
                Location loc = findLevelOrRaised(world, rx + side.dx + along.dx, ry, rz + side.dz + along.dz);
                if (loc != null) {
                    return loc;
                }
            }
        }

        // 3. Two blocks out across a 1-block non-rail open gap (never jumping over walls, fences, or adjacent rails).
        for (Side side : perpSides) {
            if (isClearSpace(world.getBlockAt(rx + side.dx, ry, rz + side.dz))
                && isClearSpace(world.getBlockAt(rx + side.dx, ry + 1, rz + side.dz))) {
                Location loc = findLevelOrRaised(world, rx + side.dx * 2, ry, rz + side.dz * 2);
                if (loc != null) {
                    return loc;
                }
            }
        }

        // 4. Directly beside the rail on a 1-block step-down platform.
        for (Side side : perpSides) {
            Location loc = checkLandingOnFloor(world, rx + side.dx, ry - 2, rz + side.dz);
            if (loc != null) {
                return loc;
            }
        }

        // 5. Terminus concourse directly ahead/behind the rail (non-rail only).
        for (Side along : alongSides) {
            Location loc = findLevelOrRaised(world, rx + along.dx, ry, rz + along.dz);
            if (loc != null) {
                return loc;
            }
        }

        return null;
    }

    /** Drops an item cleanly onto the platform location (or rail center fallback) without random horizontal scatter. */
    static void dropOnPlatform(Location safeLoc, Block rail, ItemStack item) {
        if (item == null || item.getAmount() <= 0) {
            return;
        }
        Location dropLoc = safeLoc != null
            ? safeLoc.clone().add(0.0, 0.25, 0.0)
            : new Location(rail.getWorld(), rail.getX() + 0.5, rail.getY() + 0.5, rail.getZ() + 0.5);
        Item entity = dropLoc.getWorld().dropItem(dropLoc, item);
        entity.setVelocity(new Vector(0.0, 0.08, 0.0));
    }

    private static Side preferredPlatformSide(Block rail, Station station, StationRegistry stations,
                                              Side travelSide, TrafficSide trafficSide, List<Side> perpSides) {
        if (perpSides.isEmpty()) {
            return null;
        }
        // Primary: traffic-side platform relative to the cart's arrival direction (right-hand for RIGHT, left-hand for LEFT).
        if (travelSide != null) {
            Side byTraffic = trafficSide == TrafficSide.LEFT ? travelSide.left() : travelSide.right();
            if (perpSides.contains(byTraffic)) {
                return byTraffic;
            }
        }
        // Fallback 1: for double-track stations with unknown heading, prefer outward side away from sibling track(s).
        if (station != null && stations != null) {
            List<Station> cluster = stations.clusterPlatforms(station, PLATFORM_CLUSTER_RADIUS);
            if (cluster.size() >= 2) {
                double cx = 0.0;
                double cz = 0.0;
                for (Station s : cluster) {
                    cx += s.rail().x();
                    cz += s.rail().z();
                }
                cx /= cluster.size();
                cz /= cluster.size();
                double ox = station.rail().x() - cx;
                double oz = station.rail().z() - cz;
                Side best = null;
                double bestDot = 0.1;
                for (Side side : perpSides) {
                    double dot = side.dx * ox + side.dz * oz;
                    if (dot > bestDot) {
                        bestDot = dot;
                        best = side;
                    }
                }
                if (best != null) {
                    return best;
                }
            }
        }
        // Fallback 2: wall-mounted [station] sign facing direction, if perpendicular to the rail.
        if (station != null) {
            BlockKey signKey = station.sign();
            World world = rail.getWorld();
            if (signKey.isIn(world) && world.isChunkLoaded(signKey.x() >> 4, signKey.z() >> 4)) {
                Block signBlock = world.getBlockAt(signKey.x(), signKey.y(), signKey.z());
                if (signBlock.getBlockData() instanceof WallSign wallSign) {
                    Side facing = sideOf(wallSign.getFacing());
                    if (facing != null && perpSides.contains(facing)) {
                        return facing;
                    }
                }
            }
        }
        return null;
    }

    /** Checks flush platform (floor at ry-1) first, then raised/slab/carpet platform (floor at ry). */
    private static Location findLevelOrRaised(World world, int x, int railY, int z) {
        Location flush = checkLandingOnFloor(world, x, railY - 1, z);
        if (flush != null) {
            return flush;
        }
        return checkLandingOnFloor(world, x, railY, z);
    }

    private static Location checkLandingOnFloor(World world, int x, int floorY, int z) {
        if (!world.isChunkLoaded(x >> 4, z >> 4)) {
            return null;
        }
        if (floorY < world.getMinHeight() || floorY + 2 >= world.getMaxHeight()) {
            return null;
        }
        Block floor = world.getBlockAt(x, floorY, z);
        double topOffset = safeFloorTopOffset(floor);
        if (topOffset <= 0.0) {
            return null;
        }
        // Thin surface coverings (e.g. carpet) require a safe solid block directly underneath.
        if (topOffset < 0.25) {
            if (floorY - 1 < world.getMinHeight()) {
                return null;
            }
            Block below = world.getBlockAt(x, floorY - 1, z);
            if (below.isPassable() || below.isLiquid() || Tag.RAILS.isTagged(below.getType())
                || isHazardous(below.getType())) {
                return null;
            }
        }
        double landingY = floorY + topOffset;
        int maxHeadBlockY = (int) Math.floor(landingY + PLAYER_HEADROOM - 1e-6);
        if (maxHeadBlockY >= world.getMaxHeight()) {
            return null;
        }
        for (int by = floorY + 1; by <= maxHeadBlockY; by++) {
            if (!isClearSpace(world.getBlockAt(x, by, z))) {
                return null;
            }
        }
        return new Location(world, x + 0.5, landingY, z + 0.5);
    }

    private static boolean canStepAlongTrack(World world, int x, int railY, int z) {
        if (!world.isChunkLoaded(x >> 4, z >> 4) || railY + 1 >= world.getMaxHeight()) {
            return false;
        }
        Block atRail = world.getBlockAt(x, railY, z);
        boolean railLevelOpen = Tag.RAILS.isTagged(atRail.getType()) || isClearSpace(atRail);
        return railLevelOpen && isClearSpace(world.getBlockAt(x, railY + 1, z));
    }

    private static double safeFloorTopOffset(Block floor) {
        Material type = floor.getType();
        if (floor.isPassable() || floor.isLiquid() || Tag.RAILS.isTagged(type) || isHazardous(type)) {
            return -1.0;
        }
        if (floor.getBlockData() instanceof Waterlogged w && w.isWaterlogged()) {
            return -1.0;
        }
        Collection<BoundingBox> boxes = floor.getCollisionShape().getBoundingBoxes();
        if (boxes.isEmpty()) {
            return -1.0;
        }
        double maxY = -1.0;
        boolean wideSupport = false;
        for (BoundingBox box : boxes) {
            if (box.getMaxY() > 1.001) {
                return -1.0; // reject fences, walls, fence gates
            }
            if (box.getMaxY() > maxY) {
                maxY = box.getMaxY();
            }
            if (box.getWidthX() >= 0.75 && box.getWidthZ() >= 0.75
                && box.getMinX() <= 0.45 && box.getMaxX() >= 0.55
                && box.getMinZ() <= 0.45 && box.getMaxZ() >= 0.55) {
                wideSupport = true;
            }
        }
        return (wideSupport && maxY > 0.0) ? maxY : -1.0;
    }

    private static boolean isClearSpace(Block block) {
        Material type = block.getType();
        if (!block.isPassable() || block.isLiquid() || Tag.RAILS.isTagged(type) || isHazardous(type)) {
            return false;
        }
        return !(block.getBlockData() instanceof Waterlogged w && w.isWaterlogged());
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

    private static Side sideOf(BlockFace face) {
        return switch (face) {
            case NORTH -> Side.NORTH;
            case EAST -> Side.EAST;
            case SOUTH -> Side.SOUTH;
            case WEST -> Side.WEST;
            default -> null;
        };
    }
}
