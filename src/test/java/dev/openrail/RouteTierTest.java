package dev.openrail;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import org.bukkit.World;
import org.bukkit.block.data.Rail;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Unit tests for the 1.4.2 route five-tier system and multi-track portal recognition:
 * tier parsing/legacy aliases, portal-edge kind tagging and tier filtering, prefer discount
 * routing, force fallback chain, strict rejection, multiplier/fixed pricing, and frame
 * cross-section multi-track selection (gap-1 dual, triple, quad, side-mounted sign) with
 * relative-order landing correspondence.
 */
public final class RouteTierTest {

    private static final UUID OW = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final UUID NE = UUID.fromString("20000000-0000-0000-0000-000000000002");

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("tierParsingAndLegacyAliases", RouteTierTest::testTierParsing);
        run("portalKindTaggingAndTierFilter", RouteTierTest::testKindTaggingAndFilter);
        run("preferDiscountRouting", RouteTierTest::testPreferDiscount);
        run("forceFallbackChain", RouteTierTest::testForceFallbackChain);
        run("strictRejectionListsBuyable", RouteTierTest::testStrict);
        run("multiplierAndFixedPricing", RouteTierTest::testPricing);
        run("routingAndPricingConfigParsing", RouteTierTest::testConfigParsing);
        run("multiTrackFrameSelection", RouteTierTest::testMultiTrackSelection);
        run("multiTrackPairingCorrespondence", RouteTierTest::testMultiTrackPairing);

        System.out.println("RouteTierTest summary: " + passed + " passed, " + failed + " failed");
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

    // --- 1. Tier parsing ---------------------------------------------------------------------

    private static void testTierParsing() {
        assertEquals(RouteMode.NORMAL, RouteMode.parse("normal"), "normal");
        assertEquals(RouteMode.P_DIRECT, RouteMode.parse("p-direct"), "p-direct");
        assertEquals(RouteMode.P_NETHER, RouteMode.parse("p-nether"), "p-nether");
        assertEquals(RouteMode.P, RouteMode.parse("p"), "p");
        assertEquals(RouteMode.P, RouteMode.parse("portal"), "portal alias");
        assertEquals(RouteMode.P, RouteMode.parse("  PORTAL "), "portal trimmed/case");
        assertEquals(RouteMode.AUTO, RouteMode.parse("Auto"), "auto");
        // Legacy values (old item/entity PDC) keep working.
        assertEquals(RouteMode.NORMAL, RouteMode.parse("overworld"), "legacy overworld -> normal");
        assertEquals(RouteMode.P_NETHER, RouteMode.parse("nether"), "legacy nether -> p-nether");
        assertEquals(RouteMode.NORMAL, RouteMode.parseOrDefault("overworld", RouteMode.AUTO),
            "legacy PDC value parses over default");
        assertEquals(null, RouteMode.parse("express"), "unknown null");
        assertEquals(null, RouteMode.parse(""), "blank null");
        assertEquals(List.of("normal", "p-direct", "p-nether", "p", "auto"), RouteMode.complete(""),
            "tab completion lists five tiers");
        assertEquals("普通路线", RouteMode.NORMAL.displayName(), "normal lore name");
        assertEquals("直达门优先", RouteMode.P_DIRECT.displayName(), "p-direct lore name");
        assertEquals("地狱门优先", RouteMode.P_NETHER.displayName(), "p-nether lore name");
        assertEquals("传送门优先", RouteMode.P.displayName(), "p lore name");
        assertEquals("自动最快", RouteMode.AUTO.displayName(), "auto lore name");
        // Sign line 4 accepts the five tiers and aliases.
        assertEquals(RouteMode.P_DIRECT,
            DestSign.parse(List.of("[dest]", "Central", "", "p-direct")).orElseThrow().routeMode(),
            "sign line4 p-direct");
        assertEquals(RouteMode.P,
            DestSign.parse(List.of("[dest]", "Central", "free", "portal")).orElseThrow().routeMode(),
            "sign line4 portal");
        assertEquals(RouteMode.P_NETHER,
            DestSign.parse(List.of("[dest]", "Central", "", "nether")).orElseThrow().routeMode(),
            "sign line4 legacy nether");
    }

    // --- 2. Portal kind tagging + tier filtering ---------------------------------------------

    private static void testKindTaggingAndFilter() {
        String owA = TrackNodes.portal(new BlockKey(OW, 0, 64, 0));
        String owB = TrackNodes.portal(new BlockKey(OW, 100, 64, 0));
        String neA = TrackNodes.portal(new BlockKey(NE, 0, 120, 0));
        assertEquals(PortalKind.DIRECT, TrackEdge.portal("d", owA, owB, 2.0).portalKind,
            "same dimension -> direct");
        assertEquals(PortalKind.NETHER, TrackEdge.portal("n", owA, neA, 2.0).portalKind,
            "cross dimension -> nether");
        assertEquals(null, new TrackEdge("r", owA, owB, OW).portalKind, "rail edge has no kind");

        assertTrue(!RouteMode.NORMAL.allowsPortalKind(PortalKind.DIRECT), "normal no direct");
        assertTrue(!RouteMode.NORMAL.allowsPortalKind(PortalKind.NETHER), "normal no nether");
        assertTrue(RouteMode.P_DIRECT.allowsPortalKind(PortalKind.DIRECT), "p-direct direct ok");
        assertTrue(!RouteMode.P_DIRECT.allowsPortalKind(PortalKind.NETHER), "p-direct no nether");
        assertTrue(!RouteMode.P_NETHER.allowsPortalKind(PortalKind.DIRECT), "p-nether no direct");
        assertTrue(RouteMode.P_NETHER.allowsPortalKind(PortalKind.NETHER), "p-nether nether ok");
        assertTrue(RouteMode.P.allowsPortalKind(PortalKind.DIRECT)
            && RouteMode.P.allowsPortalKind(PortalKind.NETHER), "p both");
        assertTrue(RouteMode.AUTO.allowsPortalKind(PortalKind.DIRECT)
            && RouteMode.AUTO.allowsPortalKind(PortalKind.NETHER), "auto both");

        // Router-level filter: only a direct portal exists; p-nether (force) finds nothing,
        // p-direct (force) crosses it, normal never does.
        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);
        String sA = TrackNodes.station(new BlockKey(OW, 0, 64, 0));
        String sB = TrackNodes.station(new BlockKey(OW, 800, 64, 0));
        String pA = TrackNodes.portal(new BlockKey(OW, 0, 64, 8));
        String pB = TrackNodes.portal(new BlockKey(OW, 800, 64, 8));
        List<TrackEdge> edges = List.of(
            railEdge("direct", OW, sA, sB, 0, 64, 0, 800, 64, 0, 800),
            railEdge("a_pa", OW, sA, pA, 0, 64, 0, 0, 64, 8, 8),
            railEdge("pb_b", OW, pB, sB, 800, 64, 8, 800, 64, 0, 8),
            TrackEdge.portal("portal:d", pA, pB, 2.0));
        Router router = new Router(() -> edges, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);
        router.setRoutingSettings(forceSettings());
        assertEquals(null, router.find(sA, null, List.of(sB), RouteMode.P_NETHER),
            "force p-nether cannot use direct portal");
        Router.Route pd = router.find(sA, null, List.of(sB), RouteMode.P_DIRECT);
        assertTrue(pd != null && pd.usesPortal(), "force p-direct crosses direct portal");
        Router.Route normal = router.find(sA, null, List.of(sB), RouteMode.NORMAL);
        assertTrue(normal != null && !normal.usesPortal(), "normal stays on rail");
    }

    // --- 3. Prefer discount ------------------------------------------------------------------

    private static void testPreferDiscount() {
        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);
        String sA = TrackNodes.station(new BlockKey(OW, 0, 64, 0));
        String sB = TrackNodes.station(new BlockKey(OW, 80, 64, 0));
        String pA = TrackNodes.portal(new BlockKey(OW, 0, 64, 8));
        String pB = TrackNodes.portal(new BlockKey(OW, 80, 64, 8));
        // Rail: 80 blocks = 10s. Portal route: 1s + 2s portal + 1s = 4s face value;
        // make portal cost 16s so face value (18s) loses to rail but discounted x0.5 (10s) ties/wins
        // only via discount: 1 + 16*0.5 + 1 = 10s. Use 12s portal: face 14s > 10s rail,
        // discounted 1 + 6 + 1 = 8s < 10s -> prefer picks portal, auto picks rail.
        List<TrackEdge> edges = List.of(
            railEdge("direct", OW, sA, sB, 0, 64, 0, 80, 64, 0, 80),
            railEdge("a_pa", OW, sA, pA, 0, 64, 0, 0, 64, 8, 8),
            railEdge("pb_b", OW, pB, sB, 80, 64, 8, 80, 64, 0, 8),
            TrackEdge.portal("portal:d", pA, pB, 12.0));
        Router router = new Router(() -> edges, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);
        // default settings = prefer, factor 0.5
        Router.Route prefer = router.find(sA, null, List.of(sB), RouteMode.P_DIRECT);
        assertTrue(prefer != null && prefer.usesPortal(),
            "prefer discount makes portal route win (8s discounted < 10s rail)");
        Router.Route auto = router.find(sA, null, List.of(sB), RouteMode.AUTO);
        assertTrue(auto != null && !auto.usesPortal(),
            "auto by face-value time picks rail (10s < 14s)");

        // Huge portal cost: even discounted it loses -> prefer route comes back portal-free,
        // and purchase resolution sells it as normal with a notice.
        List<TrackEdge> pricey = List.of(
            railEdge("direct", OW, sA, sB, 0, 64, 0, 80, 64, 0, 80),
            railEdge("a_pa", OW, sA, pA, 0, 64, 0, 0, 64, 8, 8),
            railEdge("pb_b", OW, pB, sB, 80, 64, 8, 80, 64, 0, 8),
            TrackEdge.portal("portal:d", pA, pB, 100.0));
        Router priceyRouter = new Router(() -> pricey, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0);
        Router.Route detour = priceyRouter.find(sA, null, List.of(sB), RouteMode.P);
        assertTrue(detour != null && !detour.usesPortal(),
            "prefer with huge detour stays on rail");
        RouteResolver.Resolution res = RouteResolver.resolve(RouteMode.P, RoutingSettings.DEFAULTS,
            tier -> RouteResolver.Probe.reachable(detour.usesPortal()), "B");
        assertTrue(res.ok() && res.actualMode() == RouteMode.NORMAL && res.notice() != null,
            "prefer no-portal sale downgrades ticket to normal with notice");

        // No portal at all in prefer: rail route, sold as normal.
        RouteResolver.Resolution noPortal = RouteResolver.resolve(
            RouteMode.P_NETHER, RoutingSettings.DEFAULTS,
            tier -> RouteResolver.Probe.reachable(false), "B");
        assertTrue(noPortal.ok() && noPortal.actualMode() == RouteMode.NORMAL,
            "prefer without portal sells normal");
    }

    // --- 4. Force fallback chain -------------------------------------------------------------

    private static void testForceFallbackChain() {
        RoutingSettings force = forceSettings();
        // Only nether portal usable: p-direct -> p (crosses nether portal).
        Function<RouteMode, RouteResolver.Probe> onlyNether = tier -> switch (tier) {
            case P_DIRECT -> RouteResolver.Probe.unreachable();
            case P_NETHER, P -> RouteResolver.Probe.reachable(true);
            case AUTO -> RouteResolver.Probe.reachable(true);
            case NORMAL -> RouteResolver.Probe.reachable(false);
        };
        RouteResolver.Resolution r1 = RouteResolver.resolve(RouteMode.P_DIRECT, force, onlyNether, "B");
        assertTrue(r1.ok() && r1.actualMode() == RouteMode.P && r1.usesPortal() && r1.notice() != null,
            "p-direct falls back to p");

        // No portal usable but rail exists: p-nether -> p -> auto (rail) .
        Function<RouteMode, RouteResolver.Probe> railOnly = tier -> switch (tier) {
            case P_DIRECT, P_NETHER, P -> RouteResolver.Probe.unreachable();
            case AUTO, NORMAL -> RouteResolver.Probe.reachable(false);
        };
        RouteResolver.Resolution r2 = RouteResolver.resolve(RouteMode.P_NETHER, force, railOnly, "B");
        assertTrue(r2.ok() && r2.actualMode() == RouteMode.AUTO && !r2.usesPortal(),
            "p-nether falls back through p to auto");
        RouteResolver.Resolution r3 = RouteResolver.resolve(RouteMode.P, force, railOnly, "B");
        assertTrue(r3.ok() && r3.actualMode() == RouteMode.AUTO, "p falls back to auto");

        // Auto unreachable too (shouldn't normally happen) -> normal.
        Function<RouteMode, RouteResolver.Probe> normalOnly = tier ->
            tier == RouteMode.NORMAL
                ? RouteResolver.Probe.reachable(false) : RouteResolver.Probe.unreachable();
        RouteResolver.Resolution r4 = RouteResolver.resolve(RouteMode.P_DIRECT, force, normalOnly, "B");
        assertTrue(r4.ok() && r4.actualMode() == RouteMode.NORMAL, "chain ends at normal");

        // Nothing reachable -> error, no sale.
        RouteResolver.Resolution r5 = RouteResolver.resolve(RouteMode.P, force,
            tier -> RouteResolver.Probe.unreachable(), "B");
        assertTrue(!r5.ok(), "unreachable everywhere errors");

        // Requested tier sellable -> no downgrade, no notice.
        RouteResolver.Resolution r6 = RouteResolver.resolve(RouteMode.P_NETHER, force, onlyNether, "B");
        assertTrue(r6.ok() && r6.actualMode() == RouteMode.P_NETHER && r6.notice() == null,
            "sellable tier sold as requested");
    }

    // --- 5. Strict ---------------------------------------------------------------------------

    private static void testStrict() {
        RoutingSettings strict = new RoutingSettings(
            RoutingSettings.PortalMode.FORCE, RoutingSettings.PortalFallback.STRICT, 0.5);
        Function<RouteMode, RouteResolver.Probe> onlyDirect = tier -> switch (tier) {
            case P_DIRECT, P -> RouteResolver.Probe.reachable(true);
            case P_NETHER -> RouteResolver.Probe.unreachable();
            case AUTO -> RouteResolver.Probe.reachable(true);
            case NORMAL -> RouteResolver.Probe.reachable(false);
        };
        RouteResolver.Resolution res = RouteResolver.resolve(RouteMode.P_NETHER, strict, onlyDirect, "B");
        assertTrue(!res.ok(), "strict p-nether without nether portal rejected");
        assertTrue(res.errorMessage().contains("normal") && res.errorMessage().contains("p-direct")
                && res.errorMessage().contains("auto") && res.errorMessage().contains("未扣费"),
            "strict error lists buyable tiers and no-charge: " + res.errorMessage());
        RouteResolver.Resolution ok = RouteResolver.resolve(RouteMode.P_DIRECT, strict, onlyDirect, "B");
        assertTrue(ok.ok() && ok.actualMode() == RouteMode.P_DIRECT, "strict sellable tier ok");
    }

    // --- 6. Pricing --------------------------------------------------------------------------

    private static void testPricing() {
        RoutePricing mult = RoutePricing.DEFAULTS;
        // multiplier: base 5; portal tiers x2, normal/auto-no-portal x1, auto-portal as p.
        assertClose(5.0, mult.unitFare(5.0, RouteMode.NORMAL, false, null, 8.0, 2.0, 0.5), "normal 5");
        assertClose(10.0, mult.unitFare(5.0, RouteMode.P_DIRECT, true, null, 8.0, 2.0, 0.5), "p-direct 10");
        assertClose(10.0, mult.unitFare(5.0, RouteMode.P_NETHER, true, null, 8.0, 2.0, 0.5), "p-nether 10");
        assertClose(10.0, mult.unitFare(5.0, RouteMode.P, true, null, 8.0, 2.0, 0.5), "p 10");
        assertClose(5.0, mult.unitFare(5.0, RouteMode.AUTO, false, null, 8.0, 2.0, 0.5), "auto rail 5");
        assertClose(10.0, mult.unitFare(5.0, RouteMode.AUTO, true, null, 8.0, 2.0, 0.5), "auto portal 10");
        // speed stacking: fast (20 > cruise 8) x2, slow (5 <= 8) ceil(x0.5)
        assertClose(20.0, mult.unitFare(5.0, RouteMode.P, true, 20.0, 8.0, 2.0, 0.5), "p fast 20");
        assertClose(5.0, mult.unitFare(5.0, RouteMode.P, true, 5.0, 8.0, 2.0, 0.5), "p slow ceil(10*0.5)=5");
        assertClose(3.0, mult.unitFare(5.0, RouteMode.NORMAL, false, 5.0, 8.0, 2.0, 0.5),
            "normal slow ceil(5*0.5)=3");

        RoutePricing fixed = new RoutePricing(RoutePricing.PricingMode.FIXED,
            Map.of(), Map.of(), true);
        assertClose(5.0, fixed.unitFare(99.0, RouteMode.NORMAL, false, null, 8.0, 2.0, 0.5), "fixed normal 5");
        assertClose(12.0, fixed.unitFare(99.0, RouteMode.P_DIRECT, true, null, 8.0, 2.0, 0.5), "fixed p-direct 12");
        assertClose(8.0, fixed.unitFare(99.0, RouteMode.P_NETHER, true, null, 8.0, 2.0, 0.5), "fixed p-nether 8");
        assertClose(10.0, fixed.unitFare(99.0, RouteMode.P, true, null, 8.0, 2.0, 0.5), "fixed p 10");
        assertClose(5.0, fixed.unitFare(99.0, RouteMode.AUTO, false, null, 8.0, 2.0, 0.5), "fixed auto rail 5");
        assertClose(10.0, fixed.unitFare(99.0, RouteMode.AUTO, true, null, 8.0, 2.0, 0.5),
            "fixed auto portal pays p price 10");
        assertClose(24.0, fixed.unitFare(99.0, RouteMode.P_DIRECT, true, 20.0, 8.0, 2.0, 0.5),
            "fixed fast stacks x2 when switch on");
        RoutePricing fixedNoStack = new RoutePricing(RoutePricing.PricingMode.FIXED,
            Map.of(), Map.of(), false);
        assertClose(12.0, fixedNoStack.unitFare(99.0, RouteMode.P_DIRECT, true, 20.0, 8.0, 2.0, 0.5),
            "fixed fast no stack when switch off");
        assertClose(12.0, fixedNoStack.unitFare(99.0, RouteMode.P_DIRECT, true, 5.0, 8.0, 2.0, 0.5),
            "fixed slow no stack when switch off");

        // Custom multipliers/prices honoured.
        RoutePricing custom = new RoutePricing(RoutePricing.PricingMode.MULTIPLIER,
            Map.of(RouteMode.P, 3.0), Map.of(), true);
        assertClose(15.0, custom.unitFare(5.0, RouteMode.P, true, null, 8.0, 2.0, 0.5), "custom p x3");
    }

    // --- 7. Config parsing -------------------------------------------------------------------

    private static void testConfigParsing() {
        YamlConfiguration cfg = new YamlConfiguration();
        cfg.set("routing.portal-mode", "force");
        cfg.set("routing.portal-fallback", "strict");
        cfg.set("routing.portal-cost-factor", 0.25);
        cfg.set("economy.route-pricing", "fixed");
        cfg.set("economy.route-fixed-prices.p-direct", 20);
        cfg.set("economy.fixed-speed-multiplier", false);
        RoutingSettings rs = RoutingSettings.load(cfg, null);
        assertTrue(rs.isForce() && rs.isStrict(), "force+strict parsed");
        assertClose(0.25, rs.portalCostFactor(), "cost factor parsed");
        RoutePricing rp = RoutePricing.load(cfg, null);
        assertEquals(RoutePricing.PricingMode.FIXED, rp.mode(), "fixed parsed");
        assertClose(20.0, rp.unitFare(5.0, RouteMode.P_DIRECT, true, 20.0, 8.0, 2.0, 0.5),
            "custom fixed price, no speed stack");

        YamlConfiguration bad = new YamlConfiguration();
        bad.set("routing.portal-mode", "sometimes");
        bad.set("routing.portal-fallback", "maybe");
        bad.set("routing.portal-cost-factor", -1);
        bad.set("economy.route-pricing", "barter");
        RoutingSettings fallback = RoutingSettings.load(bad, null);
        assertTrue(!fallback.isForce() && !fallback.isStrict(), "invalid routing falls back prefer/fallback");
        assertClose(0.5, fallback.portalCostFactor(), "invalid factor falls back 0.5");
        assertEquals(RoutePricing.PricingMode.MULTIPLIER, RoutePricing.load(bad, null).mode(),
            "invalid pricing falls back multiplier");
        assertEquals(RoutingSettings.DEFAULTS, RoutingSettings.load(new YamlConfiguration(), null),
            "empty config defaults");
    }

    // --- 8. Multi-track frame selection ------------------------------------------------------

    private static PortalValidation.TrackCandidate candidate(int x, int y, int z) {
        return new PortalValidation.TrackCandidate(
            new BlockKey(OW, x, y, z), Rail.Shape.NORTH_SOUTH, 3, false);
    }

    private static void testMultiTrackSelection() {
        // User case: frame at x=360, tracks at x=359 and x=361 (1-block gap), sign centred x=360.
        // Curtain interior spans x 359..361 at z=3740.
        PortalCurtain curtain = new PortalCurtain(
            PortalCurtain.PlaneAxis.X, 359, 361, 30, 34, 3740, 3740, true);
        BlockKey primary = new BlockKey(OW, 359, 30, 3740);
        List<BlockKey> gapDual = PortalValidation.selectTriggerRails(curtain, primary,
            Rail.Shape.NORTH_SOUTH,
            List.of(candidate(359, 30, 3740), candidate(361, 30, 3740)));
        assertEquals(List.of(new BlockKey(OW, 359, 30, 3740), new BlockKey(OW, 361, 30, 3740)),
            gapDual, "gap-1 dual tracks both registered");

        // Triple track, uneven spacing.
        PortalCurtain tripleCurtain = new PortalCurtain(
            PortalCurtain.PlaneAxis.X, 100, 106, 64, 68, 0, 0, true);
        List<BlockKey> triple = PortalValidation.selectTriggerRails(tripleCurtain,
            new BlockKey(OW, 100, 64, 0), Rail.Shape.NORTH_SOUTH,
            List.of(candidate(100, 64, 0), candidate(103, 64, 0), candidate(106, 64, 0)));
        assertEquals(3, triple.size(), "triple tracks all registered");

        // Quad track.
        PortalCurtain quadCurtain = new PortalCurtain(
            PortalCurtain.PlaneAxis.X, 200, 207, 64, 68, 0, 0, true);
        List<BlockKey> quad = PortalValidation.selectTriggerRails(quadCurtain,
            new BlockKey(OW, 207, 64, 0), Rail.Shape.NORTH_SOUTH,
            List.of(candidate(200, 64, 0), candidate(202, 64, 0),
                candidate(205, 64, 0), candidate(207, 64, 0)));
        assertEquals(4, quad.size(), "quad tracks all registered");
        assertEquals(new BlockKey(OW, 200, 64, 0), quad.getFirst(), "sorted laterally");

        // Side-mounted sign: selection is by curtain cross-section, so the same curtain yields
        // the same rails regardless of where on the frame the sign hangs (primary = nearest rail).
        List<BlockKey> sideSign = PortalValidation.selectTriggerRails(curtain,
            new BlockKey(OW, 361, 30, 3740), Rail.Shape.NORTH_SOUTH,
            List.of(candidate(359, 30, 3740), candidate(361, 30, 3740)));
        assertEquals(gapDual, sideSign, "side-mounted sign registers same tracks");

        // Exclusions: outside curtain, wrong shape, short runout, owned by other sign, wrong plane.
        List<BlockKey> filtered = PortalValidation.selectTriggerRails(curtain, primary,
            Rail.Shape.NORTH_SOUTH,
            List.of(candidate(359, 30, 3740), candidate(361, 30, 3740),
                candidate(363, 30, 3740),
                new PortalValidation.TrackCandidate(new BlockKey(OW, 360, 30, 3740),
                    Rail.Shape.EAST_WEST, 3, false),
                new PortalValidation.TrackCandidate(new BlockKey(OW, 360, 30, 3741),
                    Rail.Shape.NORTH_SOUTH, 3, false)));
        assertEquals(gapDual, filtered, "outside/non-parallel/off-plane candidates excluded");

        // No frame scanned -> primary only (adjacent-twin fallback handled elsewhere).
        PortalCurtain noFrame = new PortalCurtain(
            PortalCurtain.PlaneAxis.X, 359, 359, 30, 32, 3740, 3740, false);
        assertEquals(List.of(primary), PortalValidation.selectTriggerRails(noFrame, primary,
            Rail.Shape.NORTH_SOUTH, List.of(candidate(359, 30, 3740), candidate(361, 30, 3740))),
            "no frame -> primary only");
    }

    // --- 9. Multi-track pairing correspondence ------------------------------------------------

    private static void testMultiTrackPairing() {
        // partnerIndex: traveller-relative order preserved.
        assertEquals(1, PortalRegistry.partnerIndex(0, 2, 2), "dual LEFT -> RIGHT");
        assertEquals(0, PortalRegistry.partnerIndex(1, 2, 2), "dual RIGHT -> LEFT");
        assertEquals(2, PortalRegistry.partnerIndex(0, 3, 3), "triple leftmost -> rightmost exit-frame");
        assertEquals(1, PortalRegistry.partnerIndex(1, 3, 3), "triple middle -> middle");
        assertEquals(0, PortalRegistry.partnerIndex(2, 3, 3), "triple rightmost -> leftmost");
        // Count mismatch: nearest relative position.
        assertEquals(3, PortalRegistry.partnerIndex(0, 2, 4), "2->4 left entry lands rightmost");
        assertEquals(0, PortalRegistry.partnerIndex(1, 2, 4), "2->4 right entry lands leftmost");
        assertEquals(1, PortalRegistry.partnerIndex(1, 4, 2), "4->2 second-from-left nearest");
        assertEquals(0, PortalRegistry.partnerIndex(0, 1, 1), "single -> single");
        assertEquals(1, PortalRegistry.partnerIndex(0, 1, 3), "single -> middle of triple");

        // Registry: gap-1 dual on both sides, left-to-left / right-to-right from traveller view.
        PortalRegistry reg = new PortalRegistry(null, null);
        BlockKey owSign = new BlockKey(OW, 360, 33, 3741);
        BlockKey owLeft = new BlockKey(OW, 359, 30, 3740);
        BlockKey owRight = new BlockKey(OW, 361, 30, 3740);
        BlockKey neSign = new BlockKey(NE, 45, 120, 467);
        BlockKey neLeft = new BlockKey(NE, 44, 117, 467);
        BlockKey neRight = new BlockKey(NE, 46, 117, 467);
        // OW exit SOUTH: facing south, left is east (x=361), right is west (x=359) in exit frame.
        reg.putGroup(owSign, new PortalSign("Gap"), World.Environment.NORMAL, Side.SOUTH,
            List.of(owLeft, owRight), null, 1000L);
        // NE exit NORTH: facing north, left is west (x=44), right is east (x=46).
        reg.putGroup(neSign, new PortalSign("gap"), World.Environment.NETHER, Side.NORTH,
            List.of(neLeft, neRight), null, 2000L);
        PortalRegistry.PortalPair pair = reg.activePairById("gap");
        assertTrue(pair != null && pair.isDualTrack(), "gap dual pair active");
        assertEquals(2, pair.links().size(), "two lane links");
        // Traveller entering OW heading north (entry dir): their left track is x=359 (west);
        // landing NE heading north, left track is x=44. Left-to-left: 359 -> 44.
        assertEquals(neLeft, pair.partnerOf(owLeft).rail(), "left entry lands left");
        assertEquals(neRight, pair.partnerOf(owRight).rail(), "right entry lands right");
        assertEquals(owLeft, pair.partnerOf(neLeft).rail(), "return left-to-left");
        assertEquals(owRight, pair.partnerOf(neRight).rail(), "return right-to-right");
        // Portal edges carry nether kind (cross-dimension).
        for (TrackEdge e : reg.buildPortalEdges(2.0)) {
            assertEquals(PortalKind.NETHER, e.portalKind, "cross-dimension edge tagged nether");
        }

        // Triple vs triple.
        PortalRegistry reg3 = new PortalRegistry(null, null);
        List<BlockKey> aRails = List.of(
            new BlockKey(OW, 100, 64, 0), new BlockKey(OW, 103, 64, 0), new BlockKey(OW, 106, 64, 0));
        List<BlockKey> bRails = List.of(
            new BlockKey(OW, 500, 64, 0), new BlockKey(OW, 502, 64, 0), new BlockKey(OW, 504, 64, 0));
        reg3.putGroup(new BlockKey(OW, 103, 68, 1), new PortalSign("Tri"),
            World.Environment.NORMAL, Side.SOUTH, aRails, null, 1000L);
        reg3.putGroup(new BlockKey(OW, 502, 68, 1), new PortalSign("tri"),
            World.Environment.NORMAL, Side.NORTH, bRails, null, 2000L);
        PortalRegistry.PortalPair tri = reg3.activePairById("tri");
        assertTrue(tri != null, "triple pair active");
        assertEquals(3, tri.links().size(), "three links");
        // A exits SOUTH, B exits NORTH: traveller enters A northbound (left = westmost x) and
        // lands at B northbound (left = westmost x), so left-to-left maps 100->500, 103->502, 106->504.
        assertEquals(bRails.get(0), tri.partnerOf(aRails.get(0)).rail(), "triple left-to-left");
        assertEquals(bRails.get(1), tri.partnerOf(aRails.get(1)).rail(), "triple middle-to-middle");
        assertEquals(bRails.get(2), tri.partnerOf(aRails.get(2)).rail(), "triple right-to-right");
        for (TrackEdge e : reg3.buildPortalEdges(2.0)) {
            assertEquals(PortalKind.DIRECT, e.portalKind, "same-dimension edge tagged direct");
        }

        // Mismatched counts: dual vs quad still pairs every entry rail.
        PortalRegistry regMix = new PortalRegistry(null, null);
        List<BlockKey> quadRails = List.of(
            new BlockKey(OW, 200, 64, 0), new BlockKey(OW, 202, 64, 0),
            new BlockKey(OW, 205, 64, 0), new BlockKey(OW, 207, 64, 0));
        regMix.putGroup(new BlockKey(OW, 360, 33, 3741), new PortalSign("Mix"),
            World.Environment.NORMAL, Side.SOUTH, List.of(owLeft, owRight), null, 1000L);
        regMix.putGroup(new BlockKey(OW, 203, 68, 1), new PortalSign("mix"),
            World.Environment.NORMAL, Side.NORTH, quadRails, null, 2000L);
        PortalRegistry.PortalPair mix = regMix.activePairById("mix");
        assertTrue(mix != null, "mixed-count pair active");
        assertTrue(mix.partnerOf(owLeft) != null && mix.partnerOf(owRight) != null,
            "every dual entry rail has a landing");
        for (BlockKey q : quadRails) {
            assertTrue(mix.partnerOf(q) != null, "every quad entry rail has a landing " + q);
        }
    }

    // --- helpers -----------------------------------------------------------------------------

    private static RoutingSettings forceSettings() {
        return new RoutingSettings(
            RoutingSettings.PortalMode.FORCE, RoutingSettings.PortalFallback.FALLBACK, 0.5);
    }

    private static TrackEdge railEdge(String id, UUID world, String a, String b,
                                      int x0, int y0, int z0, int x1, int y1, int z1,
                                      double travelBlocks) {
        TrackEdge e = new TrackEdge(id, a, b, world);
        double[] byCopper = new double[TrackEdge.TIERS];
        byCopper[0] = travelBlocks;
        e.setGeometry(List.of(new PathMath.P(x0, y0, z0), new PathMath.P(x1, y1, z1)),
            (int) Math.round(travelBlocks) + 1, byCopper);
        e.aToB = true;
        e.bToA = true;
        return e;
    }

    private static void assertClose(double expected, double actual, String msg) {
        if (!(Math.abs(expected - actual) < 1e-6)) {
            throw new AssertionError(msg + " (expected=" + expected + ", actual=" + actual + ")");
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
