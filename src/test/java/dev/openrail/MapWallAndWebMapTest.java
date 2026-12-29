package dev.openrail;

import java.awt.Font;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Pure unit tests for OpenRail 1.4.0-neol map wall &amp; web-map integration:
 * <ul>
 *   <li>{@link RailTopology} main-axis detection, station merging, straightened trunk, perpendicular branch placement,
 *       transfer detection, portal/Nether contraction, and isolated components</li>
 *   <li>Long-segment break detection &amp; {@code 约 N 格} label generation</li>
 *   <li>Canvas size recommendation (&ge; 2x2) and small-size warning evaluation</li>
 *   <li>{@link RailMapWallRenderer} embedded Noto Sans CJK SC font loading, glyph coverage, rendering, and 128x128 slicing</li>
 *   <li>{@link MapWallPermissions} &amp; {@link MapWallSettings} fault-tolerant config parsing</li>
 *   <li>{@link WebMapSettings} global/per-adapter switches, legacy {@code bluemap.enabled} compatibility, and color parsing</li>
 *   <li>{@link WebMapData} unified per-world station &amp; polyline snapshot export and station icon generation</li>
 * </ul>
 */
public final class MapWallAndWebMapTest {

    private static final UUID OVERWORLD = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final UUID NETHER = UUID.fromString("20000000-0000-0000-0000-000000000002");

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        System.setProperty("java.awt.headless", "true");

        run("topologyMainAxisAndTrunkStraightening", MapWallAndWebMapTest::testTopologyMainAxisAndTrunk);
        run("topologyBranchOffsetAndTransferDetection", MapWallAndWebMapTest::testBranchOffsetAndTransfer);
        run("topologyStationMergingAndPortalContraction", MapWallAndWebMapTest::testMergingAndPortalContraction);
        run("topologyIsolatedStationsNoOverlap", MapWallAndWebMapTest::testIsolatedStationsNoOverlap);
        run("breakThresholdClassificationAndLabel", MapWallAndWebMapTest::testBreakThresholdAndLabel);
        run("sizeRecommendationAndTooSmallWarning", MapWallAndWebMapTest::testSizeRecommendationAndWarning);
        run("embeddedFontAndWallRendererSlicing", MapWallAndWebMapTest::testEmbeddedFontAndRenderer);
        run("mapWallPermissionsAndSettingsParsing", MapWallAndWebMapTest::testMapWallPermissionsAndSettings);
        run("webMapSettingsAdapterTogglesAndFallback", MapWallAndWebMapTest::testWebMapSettingsToggles);
        run("webMapDataUnifiedExportAndIcon", MapWallAndWebMapTest::testWebMapDataExport);

        System.out.println("MapWallAndWebMapTest summary: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            throw new AssertionError(failed + " test(s) failed");
        }
    }

    private static void run(String name, Runnable body) {
        try {
            body.run();
            passed++;
            System.out.println("[PASS] " + name);
        } catch (Throwable t) {
            failed++;
            System.err.println("[FAIL] " + name + ": " + t);
            t.printStackTrace(System.err);
        }
    }

    // --- 1. Main Axis & Straightened Trunk ---------------------------------------------------

    private static void testTopologyMainAxisAndTrunk() {
        // North-South span (Z: -500..600 = 1100) > East-West span (X: -80..120 = 200) -> NORTH_SOUTH
        List<RailTopology.LogicalStation> nsStations = List.of(
            new RailTopology.LogicalStation("north", "北站", 10, -500, false, 1),
            new RailTopology.LogicalStation("mid", "中央站", 80, 50, false, 2),
            new RailTopology.LogicalStation("south", "南站", -40, 600, false, 1)
        );
        List<RailTopology.RawLink> nsLinks = List.of(
            new RailTopology.RawLink("north", "mid", 600, false),
            new RailTopology.RawLink("mid", "south", 650, false)
        );
        RailTopology.Layout nsLayout = RailTopology.layout(nsStations, nsLinks, 1000);
        assertEquals(RailTopology.MainAxis.NORTH_SOUTH, nsLayout.mainAxis(), "Z span > X span selects NORTH_SOUTH");

        Map<String, RailTopology.LayoutNode> nsNodes = nsLayout.nodeByKey();
        assertEquals(nsNodes.get("north").gridX(), nsNodes.get("mid").gridX(), "NS trunk aligned vertically (X equal)");
        assertEquals(nsNodes.get("mid").gridX(), nsNodes.get("south").gridX(), "NS trunk aligned vertically (X equal)");
        assertEquals(0, nsNodes.get("north").gridY(), "North station at top Y=0");
        assertEquals(1, nsNodes.get("mid").gridY(), "Mid station evenly spaced Y=1");
        assertEquals(2, nsNodes.get("south").gridY(), "South station evenly spaced Y=2");
        assertTrue(nsNodes.get("north").onTrunk() && nsNodes.get("mid").onTrunk() && nsNodes.get("south").onTrunk(),
            "All 3 stations on trunk");
        assertTrue(!nsNodes.get("mid").transfer(), "Simple 2-degree trunk station is not a transfer hub");

        // East-West span (X: -1000..1000 = 2000) > North-South span (Z: -50..50 = 100) -> EAST_WEST
        List<RailTopology.LogicalStation> ewStations = List.of(
            new RailTopology.LogicalStation("west", "西站", -1000, 10, false, 1),
            new RailTopology.LogicalStation("center", "中站", 0, -40, false, 1),
            new RailTopology.LogicalStation("east", "东站", 1000, 30, false, 1)
        );
        List<RailTopology.RawLink> ewLinks = List.of(
            new RailTopology.RawLink("west", "center", 900, false),
            new RailTopology.RawLink("center", "east", 950, false)
        );
        RailTopology.Layout ewLayout = RailTopology.layout(ewStations, ewLinks, 1000);
        assertEquals(RailTopology.MainAxis.EAST_WEST, ewLayout.mainAxis(), "X span > Z span selects EAST_WEST");

        Map<String, RailTopology.LayoutNode> ewNodes = ewLayout.nodeByKey();
        assertEquals(ewNodes.get("west").gridY(), ewNodes.get("center").gridY(), "EW trunk aligned horizontally");
        assertEquals(ewNodes.get("center").gridY(), ewNodes.get("east").gridY(), "EW trunk aligned horizontally");
        assertEquals(0, ewNodes.get("west").gridX(), "West station at X=0");
        assertEquals(1, ewNodes.get("center").gridX(), "Center station evenly spaced X=1");
        assertEquals(2, ewNodes.get("east").gridX(), "East station evenly spaced X=2");
    }

    // --- 2. Branch Left/Right Offset & Transfer Detection ------------------------------------

    private static void testBranchOffsetAndTransfer() {
        // NORTH_SOUTH trunk: A(0,-600) - B(0,0) - C(0,600)
        // West branch off B: W1(-300, 20) -> left of trunk (gridX < B.gridX)
        // East branch off B: E1(400, -10) - E2(700, 0) -> right of trunk (gridX > B.gridX)
        List<RailTopology.LogicalStation> stations = List.of(
            new RailTopology.LogicalStation("a", "北门站", 0, -600, false, 1),
            new RailTopology.LogicalStation("b", "中央枢纽", 0, 0, false, 2),
            new RailTopology.LogicalStation("c", "南门站", 0, 600, false, 1),
            new RailTopology.LogicalStation("w1", "西郊站", -300, 20, false, 1),
            new RailTopology.LogicalStation("e1", "东苑站", 400, -10, false, 1),
            new RailTopology.LogicalStation("e2", "东港站", 700, 0, false, 1)
        );
        List<RailTopology.RawLink> links = List.of(
            new RailTopology.RawLink("a", "b", 600, false),
            new RailTopology.RawLink("b", "c", 600, false),
            new RailTopology.RawLink("b", "w1", 320, false),
            new RailTopology.RawLink("b", "e1", 410, false),
            new RailTopology.RawLink("e1", "e2", 310, false)
        );

        RailTopology.Layout layout = RailTopology.layout(stations, links, 1000);
        // SpanX = 1000 (-300..700), SpanZ = 1200 (-600..600) -> NORTH_SOUTH
        assertEquals(RailTopology.MainAxis.NORTH_SOUTH, layout.mainAxis(), "Main axis is NORTH_SOUTH");

        Map<String, RailTopology.LayoutNode> nodes = layout.nodeByKey();
        RailTopology.LayoutNode b = nodes.get("b");
        RailTopology.LayoutNode w1 = nodes.get("w1");
        RailTopology.LayoutNode e1 = nodes.get("e1");
        RailTopology.LayoutNode e2 = nodes.get("e2");

        assertTrue(b.transfer(), "Hub B (degree 4) marked as transfer station");
        assertTrue(!nodes.get("a").transfer(), "Terminal A not a transfer station");
        assertTrue(!w1.transfer(), "Branch terminal W1 not a transfer station");
        assertTrue(w1.gridX() < b.gridX(), "West branch W1 placed to the LEFT of trunk");
        assertEquals(b.gridY(), w1.gridY(), "West branch W1 extends horizontally at B's Y");
        assertTrue(e1.gridX() > b.gridX(), "East branch E1 placed to the RIGHT of trunk");
        assertTrue(e2.gridX() > e1.gridX(), "East branch E2 continues further right");
        assertEquals(b.gridY(), e1.gridY(), "East branch E1 extends horizontally at B's Y");
    }

    // --- 3. Same-Name Station Merging & Portal/Nether Contraction ----------------------------

    private static void testMergingAndPortalContraction() {
        // Station "主城" has 2 platforms; Station "雪原" has 1 platform.
        BlockKey mainP1 = new BlockKey(OVERWORLD, 0, 64, 0);
        BlockKey mainP2 = new BlockKey(OVERWORLD, 4, 64, 0);
        BlockKey snowP1 = new BlockKey(OVERWORLD, 0, 64, 1600);

        Station s1 = new Station(mainP1, new BlockKey(OVERWORLD, 0, 66, 0), "主城", "中心");
        Station s2 = new Station(mainP2, new BlockKey(OVERWORLD, 4, 66, 0), "主城", "");
        Station s3 = new Station(snowP1, new BlockKey(OVERWORLD, 0, 66, 1600), "雪原", "");

        // Intermediate junction on Overworld + paired portals for Nether Express!
        BlockKey junc = new BlockKey(OVERWORLD, 0, 64, 800);
        BlockKey owPortal1 = new BlockKey(OVERWORLD, 10, 64, 0);
        BlockKey nePortal1 = new BlockKey(NETHER, 1, 120, 0);
        BlockKey nePortal2 = new BlockKey(NETHER, 1, 120, 200);
        BlockKey owPortal2 = new BlockKey(OVERWORLD, 10, 64, 1600);

        TrackEdge ow1 = simpleEdge("e1", TrackNodes.station(mainP1), TrackNodes.junction(junc), OVERWORLD, 800);
        TrackEdge ow2 = simpleEdge("e2", TrackNodes.junction(junc), TrackNodes.station(snowP1), OVERWORLD, 850);
        TrackEdge toP1 = simpleEdge("e3", TrackNodes.station(mainP2), TrackNodes.portal(owPortal1), OVERWORLD, 10);
        TrackEdge neTrack = simpleEdge("e4", TrackNodes.portal(nePortal1), TrackNodes.portal(nePortal2), NETHER, 200);
        TrackEdge fromP2 = simpleEdge("e5", TrackNodes.portal(owPortal2), TrackNodes.station(snowP1), OVERWORLD, 10);

        TrackEdge pEdge1 = TrackEdge.portal("p1", TrackNodes.portal(owPortal1), TrackNodes.portal(nePortal1), 2.0);
        TrackEdge pEdge2 = TrackEdge.portal("p2", TrackNodes.portal(owPortal2), TrackNodes.portal(nePortal2), 2.0);

        RailTopology.Layout layout = RailTopology.buildFromRawRegistries(
            List.of(s1, s2, s3),
            List.of(ow1, ow2, toP1, neTrack, fromP2),
            List.of(pEdge1, pEdge2),
            uuid -> uuid.equals(NETHER) ? World.Environment.NETHER : World.Environment.NORMAL,
            1000);

        assertEquals(2, layout.nodes().size(), "Duplicate platforms of 主城 merged into 1 logical station (total 2)");
        assertEquals(2, layout.edges().size(), "Both Overworld direct edge and Nether Express edge preserved");

        RailTopology.LayoutEdge surfaceEdge = layout.edges().stream()
            .filter(e -> !e.netherSegment()).findFirst().orElse(null);
        RailTopology.LayoutEdge netherEdge = layout.edges().stream()
            .filter(RailTopology.LayoutEdge::netherSegment).findFirst().orElse(null);

        assertTrue(surfaceEdge != null, "Surface edge present");
        assertTrue(netherEdge != null, "Nether portal edge present");
        assertEquals(1650, surfaceEdge.actualDistanceBlocks(), "Contracted surface distance = 800 + 850");
        assertTrue(surfaceEdge.broken(), "1650 > 1000 marked broken");
        assertEquals("约 1650 格", surfaceEdge.breakLabel(), "Break label formatted as 约 N 格");
        assertEquals(220, netherEdge.actualDistanceBlocks(), "Contracted Nether distance = 10 + 200 + 10");
        assertTrue(!netherEdge.broken(), "220 <= 1000 not marked broken");

        // Both stations touch the Nether Express segment -> both marked as transfer stations!
        for (RailTopology.LayoutNode node : layout.nodes()) {
            assertTrue(node.transfer(), "Station connected to Nether Express is marked transfer: " + node.name());
        }
    }

    // --- 4. Isolated Stations & Disconnected Components --------------------------------------

    private static void testIsolatedStationsNoOverlap() {
        List<RailTopology.LogicalStation> stations = List.of(
            new RailTopology.LogicalStation("a", "甲站", 0, 0, false, 1),
            new RailTopology.LogicalStation("b", "乙站", 0, 500, false, 1),
            new RailTopology.LogicalStation("c", "孤岛一", 400, 100, false, 1),
            new RailTopology.LogicalStation("d", "孤岛二", -400, 200, false, 1)
        );
        RailTopology.Layout layout = RailTopology.layout(stations,
            List.of(new RailTopology.RawLink("a", "b", 500, false)), 1000);

        assertEquals(4, layout.nodes().size(), "All 4 stations placed");
        Set<String> coords = new HashSet<>();
        for (RailTopology.LayoutNode n : layout.nodes()) {
            assertTrue(coords.add(n.gridX() + "," + n.gridY()),
                "No two stations share the same grid cell: " + n);
        }
    }

    // --- 5. Break Threshold Classification ---------------------------------------------------

    private static void testBreakThresholdAndLabel() {
        List<RailTopology.LogicalStation> stations = List.of(
            new RailTopology.LogicalStation("s1", "一站", 0, 0, false, 1),
            new RailTopology.LogicalStation("s2", "二站", 1000, 0, false, 1),
            new RailTopology.LogicalStation("s3", "三站", 2001, 0, false, 1)
        );
        List<RailTopology.RawLink> links = List.of(
            new RailTopology.RawLink("s1", "s2", 1000, false),
            new RailTopology.RawLink("s2", "s3", 1001, false)
        );

        RailTopology.Layout defaultThresh = RailTopology.layout(stations, links, 1000);
        RailTopology.LayoutEdge e1000 = findEdge(defaultThresh, "s1", "s2");
        RailTopology.LayoutEdge e1001 = findEdge(defaultThresh, "s2", "s3");
        assertTrue(!e1000.broken(), "Exactly 1000 blocks is NOT over threshold 1000");
        assertTrue(e1001.broken(), "1001 blocks IS over threshold 1000");
        assertEquals("约 1001 格", e1001.breakLabel(), "Break label exact");

        RailTopology.Layout lowerThresh = RailTopology.layout(stations, links, 500);
        assertTrue(findEdge(lowerThresh, "s1", "s2").broken(), "1000 blocks IS over threshold 500");
    }

    // --- 6. Size Recommendation & Too-Small Warning ------------------------------------------

    private static void testSizeRecommendationAndWarning() {
        // Empty layout -> at least 2x2
        RailTopology.Layout empty = RailTopology.layout(List.of(), List.of(), 1000);
        RailTopology.SizeAdvice emptyAdvice = RailTopology.recommendSize(empty);
        assertEquals(2, emptyAdvice.recommendedCols(), "Empty layout recommends >= 2 cols");
        assertEquals(2, emptyAdvice.recommendedRows(), "Empty layout recommends >= 2 rows");

        // 12-station East-West line -> wide recommendation, 2x2 flagged too small
        List<RailTopology.LogicalStation> manyEW = new ArrayList<>();
        List<RailTopology.RawLink> manyLinks = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            manyEW.add(new RailTopology.LogicalStation("st" + String.format("%02d", i),
                "站点" + i, i * 200.0, 0.0, false, 1));
            if (i > 0) {
                manyLinks.add(new RailTopology.RawLink(
                    "st" + String.format("%02d", i - 1), "st" + String.format("%02d", i), 200, false));
            }
        }
        RailTopology.Layout ewLong = RailTopology.layout(manyEW, manyLinks, 1000);
        RailTopology.SizeAdvice rec = RailTopology.recommendSize(ewLong);
        assertTrue(rec.recommendedCols() >= 5, "12-station EW trunk recommends >= 5 cols (got " + rec.recommendedCols() + ")");
        assertEquals(2, rec.recommendedRows(), "Single EW trunk recommends minimum 2 rows");

        RailTopology.SizeAdvice tinyEval = RailTopology.evaluateSize(ewLong, 2, 2);
        assertTrue(tinyEval.requestedTooSmall(), "2x2 flagged too small for 12-station trunk");
        assertEquals(rec.recommendedCols(), tinyEval.recommendedCols(), "Advice suggests recommended cols");

        RailTopology.SizeAdvice okEval = RailTopology.evaluateSize(ewLong, rec.recommendedCols(), rec.recommendedRows());
        assertTrue(!okEval.requestedTooSmall(), "Recommended size is NOT flagged too small");
    }

    // --- 7. Embedded Font & Rendering / Slicing ----------------------------------------------

    private static void testEmbeddedFontAndRenderer() {
        CapturingLogger log = new CapturingLogger();
        Font font = RailMapWallRenderer.baseFont(log.logger);
        assertTrue(font != null, "Embedded font loaded");
        assertEquals(0, log.warnings.size(), "No warnings loading embedded font");

        String chineseSample = "铁路线路图 主世界 地狱段 换乘 长段省略 约 1500 格 中央枢纽站 东港西苑北门南站";
        assertEquals(-1, font.canDisplayUpTo(chineseSample), "Embedded Noto Sans SC subset renders all Chinese labels");

        List<RailTopology.LogicalStation> stations = List.of(
            new RailTopology.LogicalStation("a", "北门总站", 0, -1500, false, 1),
            new RailTopology.LogicalStation("b", "中央枢纽", 0, 0, false, 2),
            new RailTopology.LogicalStation("c", "南港站", 0, 600, false, 1),
            new RailTopology.LogicalStation("d", "东郊站", 400, 0, false, 1)
        );
        List<RailTopology.RawLink> links = List.of(
            new RailTopology.RawLink("a", "b", 1500, false),
            new RailTopology.RawLink("b", "c", 600, false),
            new RailTopology.RawLink("b", "d", 400, false),
            new RailTopology.RawLink("a", "c", 300, true)
        );
        RailTopology.Layout layout = RailTopology.layout(stations, links, 1000);
        BufferedImage full = RailMapWallRenderer.render(layout, 3, 2, log.logger);

        assertEquals(3 * 128, full.getWidth(), "Rendered width = cols * 128");
        assertEquals(2 * 128, full.getHeight(), "Rendered height = rows * 128");

        // Verify multiple distinct colors were drawn (not a blank image).
        Set<Integer> colors = new HashSet<>();
        for (int y = 0; y < full.getHeight(); y += 2) {
            for (int x = 0; x < full.getWidth(); x += 2) {
                colors.add(full.getRGB(x, y));
            }
        }
        assertTrue(colors.size() > 10, "Rendered map has rich colors (found " + colors.size() + ")");

        BufferedImage tile = RailMapWallRenderer.sliceTile(full, 2, 1);
        assertEquals(128, tile.getWidth(), "Tile slice width = 128");
        assertEquals(128, tile.getHeight(), "Tile slice height = 128");
        assertEquals(full.getRGB(2 * 128 + 10, 1 * 128 + 10), tile.getRGB(10, 10), "Tile slice pixel matches source");
    }

    // --- 8. MapWall Permissions & Settings ---------------------------------------------------

    private static void testMapWallPermissionsAndSettings() {
        CapturingLogger log = new CapturingLogger();

        // Defaults
        MapWallSettings defs = MapWallSettings.load(new YamlConfiguration(), log.logger);
        assertEquals(1000, defs.breakThreshold(), "Default break threshold = 1000");
        assertTrue(defs.autoUpdate(), "Default auto-update = true");
        assertTrue(defs.permissions().canCreate(true, false, false, "Admin"), "Default allows OP");
        assertTrue(!defs.permissions().canCreate(false, false, false, "Steve"), "Default denies regular player");
        assertTrue(defs.permissions().canCreate(false, false, true, "PermUser"), "Explicit direct permission allows");
        assertEquals(0, log.warnings.size(), "Default config emits 0 warnings");

        // Custom valid settings
        YamlConfiguration custom = new YamlConfiguration();
        custom.set("map-wall.break-threshold", 750);
        custom.set("map-wall.auto-update", false);
        custom.set("map-wall.create", List.of("builder", "Shili"));
        MapWallSettings loaded = MapWallSettings.load(custom, log.logger);
        assertEquals(750, loaded.breakThreshold(), "Custom break threshold = 750");
        assertTrue(!loaded.autoUpdate(), "Custom auto-update = false");
        assertTrue(loaded.permissions().canCreate(false, true, false, "Bob"), "Builder allowed");
        assertTrue(loaded.permissions().canCreate(false, false, false, "shili"), "Whitelisted player allowed (case-insensitive)");
        assertTrue(!loaded.permissions().canCreate(true, false, false, "OtherOp"), "Non-builder OP denied when create=[builder, Shili]");
        assertEquals(0, log.warnings.size(), "Valid custom config emits 0 warnings");

        // Fault-tolerant fallback on invalid values
        CapturingLogger warnLog = new CapturingLogger();
        YamlConfiguration bad = new YamlConfiguration();
        bad.set("map-wall.break-threshold", -50);
        bad.set("map-wall.auto-update", "maybe");
        bad.set("map-wall.create", "invalid_keyword");
        MapWallSettings fallback = MapWallSettings.load(bad, warnLog.logger);
        assertEquals(1000, fallback.breakThreshold(), "Invalid threshold falls back to 1000");
        assertTrue(fallback.autoUpdate(), "Invalid auto-update falls back to true");
        assertTrue(fallback.permissions().canCreate(true, false, false, "Admin"), "Invalid create falls back to OP");
        assertTrue(!fallback.permissions().canCreate(false, false, false, "Steve"), "Fallback OP denies regular player");
        assertEquals(3, warnLog.warnings.size(), "3 invalid fields emit 3 warnings");
    }

    // --- 9. WebMapSettings Toggles & Fault Tolerance -----------------------------------------

    private static void testWebMapSettingsToggles() {
        CapturingLogger log = new CapturingLogger();

        // Defaults: all enabled
        WebMapSettings defs = WebMapSettings.load(new YamlConfiguration(), log.logger);
        assertTrue(defs.enabled(), "Default web-map.enabled = true");
        assertTrue(defs.isBlueMapActive(), "Default BlueMap active");
        assertTrue(defs.isPl3xMapActive(), "Default Pl3xMap active");
        assertTrue(defs.isSquaremapActive(), "Default squaremap active");
        assertTrue(defs.isDynmapActive(), "Default Dynmap active");
        assertEquals(0xC96F35, defs.lineColorRgb(), "Default line color RGB");
        assertEquals(0xFFC96F35, defs.lineColorArgb(), "Default line color ARGB");
        assertEquals(0, log.warnings.size(), "Default web-map emits 0 warnings");

        // Global disable overrides individual true switches
        YamlConfiguration globalOff = new YamlConfiguration();
        globalOff.set("web-map.enabled", false);
        globalOff.set("web-map.bluemap", true);
        globalOff.set("web-map.pl3xmap", true);
        globalOff.set("web-map.squaremap", true);
        globalOff.set("web-map.dynmap", true);
        WebMapSettings off = WebMapSettings.load(globalOff, log.logger);
        assertTrue(!off.isBlueMapActive() && !off.isPl3xMapActive()
            && !off.isSquaremapActive() && !off.isDynmapActive(),
            "web-map.enabled=false disables all 4 adapters");

        // Selective per-adapter toggles
        YamlConfiguration selective = new YamlConfiguration();
        selective.set("web-map.enabled", true);
        selective.set("web-map.bluemap", true);
        selective.set("web-map.pl3xmap", false);
        selective.set("web-map.squaremap", true);
        selective.set("web-map.dynmap", false);
        selective.set("web-map.line-color", "#1e6fd9");
        selective.set("web-map.line-width", 6);
        WebMapSettings sel = WebMapSettings.load(selective, log.logger);
        assertTrue(sel.isBlueMapActive(), "BlueMap enabled");
        assertTrue(!sel.isPl3xMapActive(), "Pl3xMap disabled");
        assertTrue(sel.isSquaremapActive(), "squaremap enabled");
        assertTrue(!sel.isDynmapActive(), "Dynmap disabled");
        assertEquals(0x1E6FD9, sel.lineColorRgb(), "Custom line color parsed");
        assertEquals(6, sel.lineWidth(), "Custom line width parsed");

        // Legacy bluemap.enabled=false still disables BlueMap
        YamlConfiguration legacyOff = new YamlConfiguration();
        legacyOff.set("web-map.enabled", true);
        legacyOff.set("web-map.bluemap", true);
        legacyOff.set("bluemap.enabled", false);
        WebMapSettings leg = WebMapSettings.load(legacyOff, log.logger);
        assertTrue(!leg.isBlueMapActive(), "Legacy bluemap.enabled=false honored");
        assertTrue(leg.isPl3xMapActive(), "Other adapters unaffected by legacy bluemap.enabled");

        // Invalid values warn and fall back
        CapturingLogger warnLog = new CapturingLogger();
        YamlConfiguration bad = new YamlConfiguration();
        bad.set("web-map.enabled", "nope");
        bad.set("web-map.dynmap", 123);
        bad.set("web-map.line-color", "not-a-color");
        bad.set("web-map.line-width", 0);
        WebMapSettings badLoaded = WebMapSettings.load(bad, warnLog.logger);
        assertTrue(badLoaded.enabled(), "Invalid enabled falls back to true");
        assertTrue(badLoaded.isDynmapActive(), "Invalid dynmap falls back to true");
        assertEquals("#c96f35", badLoaded.lineColorHex(), "Invalid color falls back to default");
        assertEquals(4, badLoaded.lineWidth(), "Invalid width falls back to 4");
        assertEquals(4, warnLog.warnings.size(), "4 invalid web-map fields emit 4 warnings");
    }

    // --- 10. Unified WebMapData Export & Icon ------------------------------------------------

    private static void testWebMapDataExport() {
        StationRegistry stations = new StationRegistry(null, null);
        BlockKey p1 = new BlockKey(OVERWORLD, 10, 64, 20);
        BlockKey p2 = new BlockKey(OVERWORLD, 14, 64, 20);
        BlockKey neSt = new BlockKey(NETHER, 0, 120, 0);
        stations.put(new Station(p1, new BlockKey(OVERWORLD, 10, 66, 20), "主城站", "北广场"));
        stations.put(new Station(p2, new BlockKey(OVERWORLD, 14, 66, 20), "主城站", ""));
        stations.put(new Station(neSt, new BlockKey(NETHER, 0, 122, 0), "地狱枢纽", ""));

        JunctionRegistry junctions = new JunctionRegistry(null, null);
        TrackNodes nodes = new TrackNodes(stations, junctions);
        SpeedSettings speed = SpeedSettings.load(
            CopperSpeedSettings.load(null, null), null, null, SpeedMode.PLUGIN, null);

        WebMapData.Snapshot snap = WebMapData.capture(stations, junctions, null, nodes, speed);
        assertEquals(1, snap.stations(OVERWORLD).size(), "Overworld same-name platforms merged into 1 marker");
        WebMapData.StationMarker owMarker = snap.stations(OVERWORLD).getFirst();
        assertEquals("主城站", owMarker.name(), "Merged station display name");
        assertEquals(2, owMarker.platformCount(), "2 platforms recorded");
        assertTrue(Math.abs(owMarker.x() - 12.5) < 1e-6, "Averaged X coordinate = (10.5 + 14.5)/2 = 12.5");
        assertEquals(1, snap.stations(NETHER).size(), "Nether world has its own station list");

        BufferedImage icon = WebMapData.createStationIcon();
        assertEquals(16, icon.getWidth(), "Station icon width = 16");
        assertEquals(16, icon.getHeight(), "Station icon height = 16");
        assertTrue(WebMapData.createStationIconPngStream() != null, "PNG stream generated");
    }

    // --- Helpers -----------------------------------------------------------------------------

    private static TrackEdge simpleEdge(String id, String a, String b, UUID world, int railBlocks) {
        TrackEdge e = new TrackEdge(id, a, b, world);
        e.setGeometry(List.of(new PathMath.P(0, 64, 0), new PathMath.P(railBlocks, 64, 0)),
            railBlocks, new double[] {railBlocks, 0, 0, 0, 0});
        e.aToB = true;
        e.bToA = true;
        return e;
    }

    private static RailTopology.LayoutEdge findEdge(RailTopology.Layout layout, String a, String b) {
        for (RailTopology.LayoutEdge e : layout.edges()) {
            if ((e.keyA().equals(a) && e.keyB().equals(b)) || (e.keyA().equals(b) && e.keyB().equals(a))) {
                return e;
            }
        }
        throw new AssertionError("Edge not found between " + a + " and " + b);
    }

    private static final class CapturingLogger {
        final Logger logger;
        final List<String> warnings = new ArrayList<>();

        CapturingLogger() {
            this.logger = Logger.getAnonymousLogger();
            this.logger.setUseParentHandlers(false);
            this.logger.setLevel(Level.ALL);
            this.logger.addHandler(new Handler() {
                @Override
                public void publish(LogRecord record) {
                    if (record.getLevel().intValue() >= Level.WARNING.intValue()) {
                        warnings.add(record.getMessage());
                    }
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                }
            });
        }
    }

    private static void assertEquals(Object expected, Object actual, String msg) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
        }
    }

    private static void assertTrue(boolean condition, String msg) {
        if (!condition) {
            throw new AssertionError(msg);
        }
    }
}
