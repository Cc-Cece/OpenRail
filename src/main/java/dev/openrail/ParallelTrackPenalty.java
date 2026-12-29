package dev.openrail;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * Pure geometric matcher that identifies parallel double-track segments and computes per-arc wrong-side
 * routing penalties (in equivalent travel seconds) according to {@link TrafficSide}.
 *
 * <p>Two tracks are paired when they lie in the same world, belong to different physical edges, run nearly
 * parallel (same or opposite direction), overlap longitudinally, stay within reasonable lateral and vertical
 * bounds at their overlap midpoint, and respect real/inferred isolation (real arcs only compare against real
 * physical tracks so inferred reverse fallbacks never distort real-trace weights).
 */
final class ParallelTrackPenalty {

    /** Minimum |cos(angle)| between two tracks to treat them as parallel (~20 degrees). */
    static final double MIN_PARALLEL_COS = 0.94;
    /** Minimum perpendicular separation (blocks) between two distinct parallel tracks. */
    static final double MIN_LATERAL_DISTANCE = 0.5;
    /** Maximum perpendicular separation (blocks) between paired parallel tracks. */
    static final double MAX_LATERAL_DISTANCE = 8.0;
    /** Maximum vertical separation (blocks) between paired tracks at their overlap midpoint. */
    static final double MAX_VERTICAL_DISTANCE = 8.0;
    /** Minimum longitudinal overlap as a fraction of the shorter track's chord length. */
    static final double MIN_OVERLAP_RATIO = 0.25;
    /** Minimum absolute longitudinal overlap (blocks), capped at half of the shorter track's chord length. */
    static final double MIN_OVERLAP_BLOCKS = 2.0;
    /** Lateral distance band around the nearest partner when combining tied-nearest parallel partners. */
    static final double NEAREST_LATERAL_TOLERANCE = 0.5;
    /** Negative sideScore magnitude threshold above which an arc is treated as on the wrong traffic side. */
    static final double WRONG_SIDE_SCORE_THRESHOLD = 0.1;

    private ParallelTrackPenalty() {
    }

    /**
     * Oriented geometric view of one directed arc along a track edge.
     *
     * @param edgeId       identifier of the underlying physical edge (two opposite arcs of one edge share this)
     * @param world        world UUID (may be null in synthetic tests; must match between paired tracks)
     * @param points       simplified polyline ordered from the arc's start node to its end node
     * @param lengthBlocks effective segment length in blocks used to scale the wrong-side penalty
     * @param inferred     whether this arc is an inferred reverse fallback rather than a direct trace
     */
    record OrientedTrack(String edgeId, UUID world, List<PathMath.P> points, double lengthBlocks, boolean inferred) {
    }

    private record Point3(double x, double y, double z) {
    }

    private record Match(double lateralDistance, double overlap, double sideScore) {
    }

    private static final class TrackGeom {
        final String edgeId;
        final UUID world;
        final List<PathMath.P> points;
        final double startX;
        final double startZ;
        final double endX;
        final double endZ;
        final double hx;
        final double hz;
        final double chordLen;
        final double ux;
        final double uz;
        final double minX;
        final double maxX;
        final double minY;
        final double maxY;
        final double minZ;
        final double maxZ;
        final Point3 midpoint;
        final boolean valid;

        TrackGeom(OrientedTrack track) {
            this.edgeId = track.edgeId();
            this.world = track.world();
            this.points = track.points() == null ? List.of() : track.points();
            if (this.points.size() < 2) {
                this.startX = this.startZ = this.endX = this.endZ = 0;
                this.hx = this.hz = this.chordLen = this.ux = this.uz = 0;
                this.minX = this.maxX = this.minY = this.maxY = this.minZ = this.maxZ = 0;
                this.midpoint = new Point3(0, 0, 0);
                this.valid = false;
                return;
            }
            PathMath.P first = this.points.getFirst();
            PathMath.P last = this.points.getLast();
            this.startX = first.x();
            this.startZ = first.z();
            this.endX = last.x();
            this.endZ = last.z();
            this.hx = this.endX - this.startX;
            this.hz = this.endZ - this.startZ;
            this.chordLen = Math.hypot(this.hx, this.hz);
            if (this.chordLen < 1e-6) {
                this.ux = this.uz = 0;
                this.minX = this.maxX = first.x();
                this.minY = this.maxY = first.y();
                this.minZ = this.maxZ = first.z();
                this.midpoint = new Point3(first.x(), first.y(), first.z());
                this.valid = false;
                return;
            }
            this.ux = this.hx / this.chordLen;
            this.uz = this.hz / this.chordLen;
            double loX = Double.POSITIVE_INFINITY;
            double hiX = Double.NEGATIVE_INFINITY;
            double loY = Double.POSITIVE_INFINITY;
            double hiY = Double.NEGATIVE_INFINITY;
            double loZ = Double.POSITIVE_INFINITY;
            double hiZ = Double.NEGATIVE_INFINITY;
            for (PathMath.P p : this.points) {
                if (p.x() < loX) loX = p.x();
                if (p.x() > hiX) hiX = p.x();
                if (p.y() < loY) loY = p.y();
                if (p.y() > hiY) hiY = p.y();
                if (p.z() < loZ) loZ = p.z();
                if (p.z() > hiZ) hiZ = p.z();
            }
            this.minX = loX;
            this.maxX = hiX;
            this.minY = loY;
            this.maxY = hiY;
            this.minZ = loZ;
            this.maxZ = hiZ;
            this.midpoint = arcLengthMidpoint(this.points);
            this.valid = true;
        }
    }

    private static final class PhysicalTrack {
        final TrackGeom geom;
        boolean hasRealArc;

        PhysicalTrack(TrackGeom geom, boolean hasRealArc) {
            this.geom = geom;
            this.hasRealArc = hasRealArc;
        }
    }

    /**
     * Computes the parallel wrong-side penalty (in equivalent travel seconds) for each oriented arc in
     * {@code arcs}. Returned array length matches {@code arcs.size()}.
     */
    static double[] computePenalties(List<OrientedTrack> arcs, TrafficSide trafficSide, double penaltyPerBlock) {
        if (arcs == null || arcs.isEmpty()) {
            return new double[0];
        }
        int m = arcs.size();
        double[] penalties = new double[m];
        if (!Double.isFinite(penaltyPerBlock) || penaltyPerBlock <= 0.0) {
            return penalties;
        }
        TrafficSide side = trafficSide == null ? TrafficSide.RIGHT : trafficSide;

        TrackGeom[] geoms = new TrackGeom[m];
        // Deduplicate physical edges so bidirectional tracks don't double-count against one-way tracks.
        Map<String, PhysicalTrack> byEdge = new LinkedHashMap<>(m);
        for (int i = 0; i < m; i++) {
            OrientedTrack arc = arcs.get(i);
            TrackGeom geom = new TrackGeom(arc);
            geoms[i] = geom;
            if (!geom.valid || arc.edgeId() == null) {
                continue;
            }
            PhysicalTrack existing = byEdge.get(arc.edgeId());
            if (existing == null) {
                byEdge.put(arc.edgeId(), new PhysicalTrack(geom, !arc.inferred()));
            } else if (!arc.inferred()) {
                existing.hasRealArc = true;
            }
        }
        List<PhysicalTrack> physicalTracks = new ArrayList<>(byEdge.values());
        if (physicalTracks.size() < 2) {
            return penalties;
        }

        List<Match> matches = new ArrayList<>(4);
        for (int i = 0; i < m; i++) {
            OrientedTrack arc = arcs.get(i);
            TrackGeom g = geoms[i];
            if (!g.valid || arc.edgeId() == null || !Double.isFinite(arc.lengthBlocks()) || arc.lengthBlocks() <= 0.0) {
                continue;
            }
            matches.clear();
            double minLatDist = Double.POSITIVE_INFINITY;
            for (PhysicalTrack peer : physicalTracks) {
                // Real arcs only compare against physical tracks that have at least one real trace.
                if (!arc.inferred() && !peer.hasRealArc) {
                    continue;
                }
                TrackGeom o = peer.geom;
                if (arc.edgeId().equals(o.edgeId)) {
                    continue;
                }
                Match match = matchParallel(g, o, side);
                if (match != null) {
                    matches.add(match);
                    if (match.lateralDistance() < minLatDist) {
                        minLatDist = match.lateralDistance();
                    }
                }
            }
            if (matches.isEmpty()) {
                continue;
            }
            double weightedScore = 0.0;
            double totalOverlap = 0.0;
            double cutoff = minLatDist + NEAREST_LATERAL_TOLERANCE;
            for (Match match : matches) {
                if (match.lateralDistance() <= cutoff) {
                    weightedScore += match.sideScore() * match.overlap();
                    totalOverlap += match.overlap();
                }
            }
            double avgScore = totalOverlap > 0.0 ? weightedScore / totalOverlap : 0.0;
            if (avgScore < -WRONG_SIDE_SCORE_THRESHOLD) {
                penalties[i] = penaltyPerBlock * arc.lengthBlocks();
            }
        }
        return penalties;
    }

    /**
     * Checks whether {@code other} is a valid parallel peer of directed track {@code self}, returning the
     * lateral distance, longitudinal overlap, and signed {@link TrafficSide#sideScore} of {@code self}
     * relative to {@code other} at their longitudinal overlap midpoint; or {@code null} if not paired.
     */
    private static Match matchParallel(TrackGeom self, TrackGeom other, TrafficSide side) {
        if (!Objects.equals(self.world, other.world)) {
            return null;
        }
        // Quick AABB rejection before trigonometry/interpolation.
        if (self.maxX + MAX_LATERAL_DISTANCE < other.minX || other.maxX + MAX_LATERAL_DISTANCE < self.minX
            || self.maxZ + MAX_LATERAL_DISTANCE < other.minZ || other.maxZ + MAX_LATERAL_DISTANCE < self.minZ
            || self.maxY + MAX_VERTICAL_DISTANCE < other.minY || other.maxY + MAX_VERTICAL_DISTANCE < self.minY) {
            return null;
        }
        // Nearly parallel in either same or opposite direction.
        double absDot = Math.abs(self.ux * other.ux + self.uz * other.uz);
        if (absDot < MIN_PARALLEL_COS) {
            return null;
        }
        // Project both tracks onto self's unit travel axis to check longitudinal overlap.
        double aStart = self.startX * self.ux + self.startZ * self.uz;
        double aEnd = self.endX * self.ux + self.endZ * self.uz;
        double bP0 = other.startX * self.ux + other.startZ * self.uz;
        double bP1 = other.endX * self.ux + other.endZ * self.uz;
        double bMin = Math.min(bP0, bP1);
        double bMax = Math.max(bP0, bP1);
        double ovStart = Math.max(aStart, bMin);
        double ovEnd = Math.min(aEnd, bMax);
        double overlap = ovEnd - ovStart;
        double minLen = Math.min(self.chordLen, other.chordLen);
        double requiredOverlap = Math.min(MIN_OVERLAP_BLOCKS, minLen * 0.5);
        if (overlap <= 0.0 || overlap < requiredOverlap || overlap / minLen < MIN_OVERLAP_RATIO) {
            return null;
        }
        // Compare track positions at the midpoint of their longitudinal overlap so unequally segmented
        // parallel lines (e.g. trunk split by a branch junction) aren't distorted by longitudinal offset.
        double ovMid = 0.5 * (ovStart + ovEnd);
        Point3 posSelf = pointAtProjection(self, self.ux, self.uz, ovMid);
        Point3 posOther = pointAtProjection(other, self.ux, self.uz, ovMid);
        if (Math.abs(posSelf.y() - posOther.y()) > MAX_VERTICAL_DISTANCE) {
            return null;
        }
        double score = side.sideScore(self.hx, self.hz, posSelf.x() - posOther.x(), posSelf.z() - posOther.z());
        double latDist = Math.abs(score);
        if (latDist < MIN_LATERAL_DISTANCE || latDist > MAX_LATERAL_DISTANCE + 1e-6) {
            return null;
        }
        return new Match(latDist, overlap, score);
    }

    /** Interpolates the point on {@code geom}'s polyline whose projection onto {@code (ux, uz)} equals {@code targetS}. */
    private static Point3 pointAtProjection(TrackGeom geom, double ux, double uz, double targetS) {
        List<PathMath.P> pts = geom.points;
        for (int i = 0; i < pts.size() - 1; i++) {
            PathMath.P p0 = pts.get(i);
            PathMath.P p1 = pts.get(i + 1);
            double s0 = p0.x() * ux + p0.z() * uz;
            double s1 = p1.x() * ux + p1.z() * uz;
            double lo = Math.min(s0, s1);
            double hi = Math.max(s0, s1);
            if (targetS >= lo - 1e-9 && targetS <= hi + 1e-9) {
                double denom = s1 - s0;
                double t = Math.abs(denom) < 1e-9 ? 0.5 : Math.max(0.0, Math.min(1.0, (targetS - s0) / denom));
                return new Point3(
                    p0.x() + t * (p1.x() - p0.x()),
                    p0.y() + t * (p1.y() - p0.y()),
                    p0.z() + t * (p1.z() - p0.z()));
            }
        }
        return geom.midpoint;
    }

    /** Arc-length midpoint along a polyline. */
    private static Point3 arcLengthMidpoint(List<PathMath.P> pts) {
        double total = 0.0;
        for (int i = 0; i < pts.size() - 1; i++) {
            PathMath.P a = pts.get(i);
            PathMath.P b = pts.get(i + 1);
            total += Math.hypot(b.x() - a.x(), b.z() - a.z());
        }
        if (total < 1e-9) {
            PathMath.P p = pts.getFirst();
            return new Point3(p.x(), p.y(), p.z());
        }
        double half = total * 0.5;
        double acc = 0.0;
        for (int i = 0; i < pts.size() - 1; i++) {
            PathMath.P a = pts.get(i);
            PathMath.P b = pts.get(i + 1);
            double seg = Math.hypot(b.x() - a.x(), b.z() - a.z());
            if (acc + seg >= half && seg > 1e-9) {
                double t = (half - acc) / seg;
                return new Point3(
                    a.x() + t * (b.x() - a.x()),
                    a.y() + t * (b.y() - a.y()),
                    a.z() + t * (b.z() - a.z()));
            }
            acc += seg;
        }
        PathMath.P last = pts.getLast();
        return new Point3(last.x(), last.y(), last.z());
    }
}
