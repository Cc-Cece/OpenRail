package dev.openrail;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.bukkit.World;
import org.bukkit.block.data.Rail;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Pure unit tests for OpenRail 1.3.0-neol cross-dimension Nether Express:
 * <ul>
 *   <li>{@link RouteMode} parsing, defaults, and tab completion</li>
 *   <li>{@link DestCommand} optional route argument parsing, confirmation, reachability rejection, and tab completion</li>
 *   <li>{@link DestSign} line-4 route parsing &amp; invalid route diagnostics</li>
 *   <li>{@link PortalSign} parsing &amp; {@link PortalRegistry} pairing, deduplication, chunk sync, and YAML persistence</li>
 *   <li>{@link PortalPermissions} &amp; {@link PortalSettings} fault-tolerant config parsing &amp; defaults</li>
 *   <li>{@link Router} cross-dimension routing for {@code overworld}, {@code nether}, and {@code auto} modes</li>
 *   <li>{@link TripPlanner#effectiveRouteMode} mid-trip state transition</li>
 *   <li>{@link PortalTransferManager} anti-bounce state machine, vanilla preemption, and exit direction fallback</li>
 *   <li>{@link TripBossBarManager} cross-dimension ETA calculation &amp; portal session continuity</li>
 * </ul>
 */
public final class NetherExpressTest {

    private static final UUID OVERWORLD = UUID.fromString("10000000-0000-0000-0000-000000000001");
    private static final UUID NETHER = UUID.fromString("20000000-0000-0000-0000-000000000002");
    private static final UUID PLAYER_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final double EPS = 1e-6;

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("routeModeParsingAndCompletion", NetherExpressTest::testRouteModeParsingAndCompletion);
        run("destCommandRouteArgParsingAndTabComplete", NetherExpressTest::testDestCommandRouteArgParsingAndTabComplete);
        run("destCommandRouteConfirmationAndReachabilityReject", NetherExpressTest::testDestCommandRouteConfirmationAndReachabilityReject);
        run("destSignLine4RouteParsing", NetherExpressTest::testDestSignLine4RouteParsing);
        run("portalSignAndRegistryPairing", NetherExpressTest::testPortalSignAndRegistryPairing);
        run("portalRegistryPersistenceAndChunkSync", NetherExpressTest::testPortalRegistryPersistenceAndChunkSync);
        run("portalPermissionsAndSettingsConfig", NetherExpressTest::testPortalPermissionsAndSettingsConfig);
        run("routerOverworldNetherAutoModes", NetherExpressTest::testRouterOverworldNetherAutoModes);
        run("routerNetherForbidsSamePortalBounceAndFindsSecondBestEntry", NetherExpressTest::testRouterNetherForbidsSamePortalBounceAndFindsSecondBestEntry);
        run("routerOverworldToNetherDirectAndExcludedPortal", NetherExpressTest::testRouterOverworldToNetherDirectAndExcludedPortal);
        run("effectiveRouteModeMidTrip", NetherExpressTest::testEffectiveRouteModeMidTrip);
        run("portalAntiBounceAndVanillaPreemption", NetherExpressTest::testPortalAntiBounceAndVanillaPreemption);
        run("portalFallbackExitAndResumeSpeed", NetherExpressTest::testPortalFallbackExitAndResumeSpeed);
        run("bossBarCrossDimensionEtaAndContinuity", NetherExpressTest::testBossBarCrossDimensionEtaAndContinuity);

        System.out.println("NetherExpressTest summary: " + passed + " passed, " + failed + " failed");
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

    // --- 1. RouteMode ------------------------------------------------------------------------

    private static void testRouteModeParsingAndCompletion() {
        assertEquals(RouteMode.NORMAL, RouteMode.parse("overworld"), "overworld");
        assertEquals(RouteMode.P_NETHER, RouteMode.parse("  NETHER  "), "NETHER trimmed");
        assertEquals(RouteMode.AUTO, RouteMode.parse("Auto"), "Auto case-insensitive");
        assertEquals(null, RouteMode.parse("end"), "unknown returns null");
        assertEquals(null, RouteMode.parse(""), "empty returns null");
        assertEquals(null, RouteMode.parse(null), "null returns null");

        assertEquals(RouteMode.NORMAL, RouteMode.parseOrDefault(null, RouteMode.NORMAL), "default overworld");
        assertEquals(RouteMode.P_NETHER, RouteMode.parseOrDefault("nether", RouteMode.NORMAL), "valid beats default");
        assertEquals(RouteMode.AUTO, RouteMode.parseOrDefault("bad", RouteMode.AUTO), "invalid uses default");

        assertEquals("普通路线", RouteMode.NORMAL.displayName(), "normal label");
        assertEquals("地狱门优先", RouteMode.P_NETHER.displayName(), "p-nether label");
        assertEquals("自动最快", RouteMode.AUTO.displayName(), "auto label");

        assertEquals(List.of("normal", "p-direct", "p-nether", "p", "auto"), RouteMode.complete(""),
            "complete empty lists five tiers");
        assertEquals(List.of(), RouteMode.complete("ne"), "legacy nether not completed");
        assertEquals(List.of("auto"), RouteMode.complete("A"), "complete A");
        assertEquals(List.of("p-direct", "p-nether", "p"), RouteMode.complete("p"), "complete p");
        assertEquals(List.of("p-direct", "p-nether"), RouteMode.complete("p-"), "complete p- prefix subset");
    }

    // --- 2. DestCommand route argument parsing & tab completion ------------------------------

    private static void testDestCommandRouteArgParsingAndTabComplete() {
        // [] -> qty=1, speed=null, route=OVERWORLD
        DestCommand.TailParseResult r0 = DestCommand.parseTailArgs();
        assertTrue(r0.valid(), "empty tail valid");
        assertEquals(1L, r0.quantity(), "default qty 1");
        assertEquals(null, r0.boundSpeedBps(), "default speed null");
        assertEquals(RouteMode.NORMAL, r0.routeMode(), "default route overworld");

        // [nether] -> qty=1, speed=null, route=NETHER
        DestCommand.TailParseResult r1 = DestCommand.parseTailArgs("nether");
        assertTrue(r1.valid(), "[nether] valid");
        assertEquals(1L, r1.quantity(), "[nether] qty=1");
        assertEquals(null, r1.boundSpeedBps(), "[nether] speed=null");
        assertEquals(RouteMode.P_NETHER, r1.routeMode(), "[nether] route=NETHER");

        // [8] -> qty=8, speed=null, route=OVERWORLD
        DestCommand.TailParseResult r2 = DestCommand.parseTailArgs("8");
        assertTrue(r2.valid(), "[8] valid");
        assertEquals(8L, r2.quantity(), "[8] qty=8");
        assertEquals(RouteMode.NORMAL, r2.routeMode(), "[8] route=OVERWORLD");

        // [8, auto] -> qty=8, speed=null, route=AUTO
        DestCommand.TailParseResult r3 = DestCommand.parseTailArgs("8", "AUTO");
        assertTrue(r3.valid(), "[8, AUTO] valid");
        assertEquals(8L, r3.quantity(), "[8, AUTO] qty=8");
        assertEquals(null, r3.boundSpeedBps(), "[8, AUTO] speed=null");
        assertEquals(RouteMode.AUTO, r3.routeMode(), "[8, AUTO] route=AUTO");

        // [8, 20] -> qty=8, speed=20, route=OVERWORLD
        DestCommand.TailParseResult r4 = DestCommand.parseTailArgs("8", "20");
        assertTrue(r4.valid(), "[8, 20] valid");
        assertEquals(8L, r4.quantity(), "[8, 20] qty=8");
        assertClose(20.0, r4.boundSpeedBps(), "[8, 20] speed=20");
        assertEquals(RouteMode.NORMAL, r4.routeMode(), "[8, 20] route=OVERWORLD");

        // [8, 20, nether] -> qty=8, speed=20, route=NETHER
        DestCommand.TailParseResult r5 = DestCommand.parseTailArgs("8", "20", "nether");
        assertTrue(r5.valid(), "[8, 20, nether] valid");
        assertEquals(8L, r5.quantity(), "[8, 20, nether] qty=8");
        assertClose(20.0, r5.boundSpeedBps(), "[8, 20, nether] speed=20");
        assertEquals(RouteMode.P_NETHER, r5.routeMode(), "[8, 20, nether] route=NETHER");

        // Invalid forms
        DestCommand.TailParseResult badRoute = DestCommand.parseTailArgs("8", "20", "end");
        assertTrue(!badRoute.valid() && badRoute.errorType() == DestCommand.OutcomeType.INVALID_ROUTE,
            "[8, 20, end] -> INVALID_ROUTE");

        DestCommand.TailParseResult routeBeforeQty = DestCommand.parseTailArgs("nether", "8");
        assertTrue(!routeBeforeQty.valid() && routeBeforeQty.errorType() == DestCommand.OutcomeType.INVALID_ROUTE,
            "[nether, 8] -> INVALID_ROUTE");

        DestCommand.TailParseResult badQty = DestCommand.parseTailArgs("abc");
        assertTrue(!badQty.valid() && badQty.errorType() == DestCommand.OutcomeType.INVALID_QUANTITY,
            "[abc] -> INVALID_QUANTITY");

        DestCommand.TailParseResult badSpeed = DestCommand.parseTailArgs("8", "xyz");
        assertTrue(!badSpeed.valid() && badSpeed.errorType() == DestCommand.OutcomeType.INVALID_SPEED,
            "[8, xyz] -> INVALID_SPEED");

        // Tab completion
        assertTrue(DestCommand.completeArg2("").containsAll(
                List.of("1", "64", "normal", "p-direct", "p-nether", "p", "auto")),
            "arg2 completes quantities and five route tiers");
        assertEquals(List.of("p-nether"), DestCommand.completeArg2("p-n"), "arg2 prefix 'p-n'");
        assertEquals(List.of(), DestCommand.completeArg3("nether", ""), "arg3 empty after route");
        assertTrue(DestCommand.completeArg3("8", "").containsAll(List.of("20", "p-nether", "auto")),
            "arg3 completes speeds and routes after qty");
        assertEquals(List.of("normal", "p-direct", "p-nether", "p", "auto"), DestCommand.completeArg4("8", "20", ""),
            "arg4 completes routes after qty+speed");
        assertEquals(List.of(), DestCommand.completeArg4("8", "auto", ""), "arg4 empty after route in arg3");
    }

    private static void testDestCommandRouteConfirmationAndReachabilityReject() {
        long[] now = {10_000L};
        DestCommand cmd = new DestCommand(null, null, null, null, null, () -> now[0]);

        // Unreachable route validation rejects BEFORE charging or delivering carts.
        RouteRecordingContext blockedCtx = new RouteRecordingContext(PLAYER_A, 5.0, 500.0,
            mode -> mode == RouteMode.P_NETHER
                ? RouteResolver.Resolution.error(mode, "无法经地狱门到达")
                : RouteResolver.Resolution.ok(mode, mode, mode.isPortalTier(), null));
        DestCommand.PurchaseOutcome blocked = cmd.processPurchaseArgs(blockedCtx, "north", "North", "4", "nether");
        assertEquals(DestCommand.OutcomeType.UNREACHABLE_ROUTE, blocked.type(), "unreachable nether rejected");
        assertEquals(0, blocked.delivered(), "no carts delivered when unreachable");
        assertClose(500.0, blockedCtx.balance, "balance untouched when unreachable");
        assertEquals(0, blockedCtx.chargeCalls, "charge never called when unreachable");

        // Succeeds with route mode recorded & fare unchanged by route mode.
        RouteRecordingContext okCtx = new RouteRecordingContext(PLAYER_A, 5.0, 5_000.0,
            mode -> RouteResolver.Resolution.ok(mode, mode, mode.isPortalTier(), null));
        DestCommand.PurchaseOutcome ok = cmd.processPurchaseArgs(okCtx, "north", "North", "4", "nether");
        assertEquals(DestCommand.OutcomeType.SUCCESS, ok.type(), "valid nether purchase succeeds");
        assertEquals(RouteMode.P_NETHER, okCtx.lastRoute, "cart received NETHER route");
        assertClose(20.0, ok.chargedAmount(), "route mode does not alter fare (4 * 5 = 20)");
        assertTrue(ok.message().contains("地狱门优先"), "success message includes route name");

        // >128 confirmation invalidates when route changes from nether to auto.
        DestCommand.PurchaseOutcome askNether = cmd.processPurchaseArgs(okCtx, "north", "North", "200", "20", "nether");
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED, askNether.type(), "200 nether needs confirm");
        assertTrue(askNether.message().contains("p-nether"), "prompt repeat command includes p-nether");

        now[0] += 2_000L;
        DestCommand.PurchaseOutcome switchToAuto = cmd.processPurchaseArgs(okCtx, "north", "North", "200", "20", "auto");
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED, switchToAuto.type(),
            "changing route invalidates pending confirmation");

        now[0] += 2_000L;
        DestCommand.PurchaseOutcome confirmAuto = cmd.processPurchaseArgs(okCtx, "north", "North", "200", "20", "auto");
        assertEquals(DestCommand.OutcomeType.SUCCESS, confirmAuto.type(), "confirming same route succeeds");
        assertEquals(RouteMode.AUTO, okCtx.lastRoute, "confirmed cart has AUTO route");
    }

    // --- 3. DestSign line 4 ------------------------------------------------------------------

    private static void testDestSignLine4RouteParsing() {
        // Default overworld when line 4 omitted or blank
        DestSign s1 = DestSign.parse(List.of("[dest]", "Central")).orElseThrow();
        assertEquals(RouteMode.NORMAL, s1.routeMode(), "2-line sign defaults to overworld");
        assertTrue(!s1.free(), "not free");

        DestSign s2 = DestSign.parse(List.of("[dest]", "Central", "free", "   ")).orElseThrow();
        assertEquals(RouteMode.NORMAL, s2.routeMode(), "blank line 4 defaults to overworld");
        assertTrue(s2.free(), "line 3 free preserved");

        // Line 4 independent of line 3 free
        DestSign s3 = DestSign.parse(List.of("[dest]", "Central", "", "nether")).orElseThrow();
        assertEquals(RouteMode.P_NETHER, s3.routeMode(), "paid nether sign");
        assertTrue(!s3.free(), "not free");

        DestSign s4 = DestSign.parse(List.of("[dest]", "Central", "FREE", "AUTO")).orElseThrow();
        assertEquals(RouteMode.AUTO, s4.routeMode(), "free auto sign");
        assertTrue(s4.free(), "free preserved with auto");

        DestSign s5 = DestSign.parse(List.of("[dest]", "Central", "", "Overworld")).orElseThrow();
        assertEquals(RouteMode.NORMAL, s5.routeMode(), "explicit overworld");
        assertTrue(!s5.free(), "blank line 3 is not free");
        assertTrue(DestSign.parse(List.of("[dest]", "Central", "note", "Overworld")).isEmpty(),
            "unknown line 3 token invalid since free+speed options");

        // Invalid line 4 returns diagnostic error and empty Optional
        DestSign.ReadResult bad = DestSign.parseResult(List.of("[dest]", "Central", "", "endline"));
        assertTrue(bad.isDestSign(), "still recognized as [dest] sign");
        assertEquals(null, bad.sign(), "invalid route yields null sign");
        assertEquals("endline", bad.invalidRouteRaw(), "captures raw invalid route");
        assertTrue(DestSign.parse(List.of("[dest]", "Central", "", "endline")).isEmpty(), "parse empty on invalid route");
    }

    // --- 4. PortalSign & PortalRegistry pairing ----------------------------------------------

    private static void testPortalSignAndRegistryPairing() {
        assertTrue(PortalSign.isHeader("[portal]"), "[portal] header");
        assertTrue(PortalSign.isHeader("  [PORTAL]  "), "[PORTAL] trimmed header");
        assertTrue(PortalSign.validateId("   ") != null, "blank id invalid");
        assertEquals(null, PortalSign.validateId("Hub-01"), "valid id");

        PortalSign parsed = PortalSign.parse(List.of("[portal]", "  Hub-01  ")).orElseThrow();
        assertEquals("Hub-01", parsed.id(), "trimmed display id");
        assertEquals("hub-01", parsed.normalizedId(), "case-insensitive normalized id");

        PortalRegistry reg = new PortalRegistry(null, null);
        BlockKey owRail1 = new BlockKey(OVERWORLD, 10, 64, 10);
        BlockKey owSign1 = new BlockKey(OVERWORLD, 10, 66, 10);
        BlockKey owRail2 = new BlockKey(OVERWORLD, 50, 64, 50);
        BlockKey owSign2 = new BlockKey(OVERWORLD, 50, 66, 50);
        BlockKey neRail1 = new BlockKey(NETHER, 1, 120, 1);
        BlockKey neSign1 = new BlockKey(NETHER, 1, 122, 1);
        BlockKey neRail2 = new BlockKey(NETHER, 9, 120, 9);
        BlockKey neSign2 = new BlockKey(NETHER, 9, 122, 9);

        // Two portals with same ID in the SAME world now auto-pair (dimension-agnostic direct pairing)!
        reg.put(owRail1, owSign1, new PortalSign("Alpha"), World.Environment.NORMAL, 1000L);
        reg.put(owRail2, owSign2, new PortalSign("ALPHA"), World.Environment.NORMAL, 2000L);
        assertEquals(1, reg.activePairs().size(), "same-world portals auto-pair directly");
        PortalRegistry.PortalPair sameWorldPair = reg.activePairById("ALPHA");
        assertTrue(sameWorldPair != null, "same-world pair lookup case-insensitive");
        assertEquals(owRail2, sameWorldPair.partnerOf(owRail1).rail(), "partnerOf owRail1 -> owRail2");
        assertEquals(owRail1, sameWorldPair.partnerOf(owRail2).rail(), "partnerOf owRail2 -> owRail1");
        PortalRegistry.PortalEndpoint dup = reg.findDuplicateInDimension("alpha", World.Environment.NORMAL, owRail2, owSign2);
        assertTrue(dup != null && dup.rail().equals(owRail1), "duplicate check reports earliest owRail1");

        // Adding a 3rd portal (in Nether) keeps the earliest two active (owRail1 <-> owRail2)
        reg.put(neRail1, neSign1, new PortalSign("alpha"), World.Environment.NETHER, 3000L);
        assertEquals(1, reg.activePairs().size(), "earliest 2 sides remain paired");
        assertEquals(null, reg.activePairForRail(neRail1), "3rd side is inactive while earliest 2 exist");

        // Removing owRail2 promotes neRail1 cleanly into Overworld <-> Nether pair (owRail1 <-> neRail1)
        reg.remove(owRail2);
        PortalRegistry.PortalPair pair = reg.activePairById("ALPHA");
        assertTrue(pair != null, "pair still active after removing 2nd side");
        assertEquals(owRail1, pair.overworld().rail(), "earliest Overworld endpoint stays active");
        assertEquals(neRail1, pair.nether().rail(), "Nether endpoint promoted into pair");
        assertEquals(neRail1, pair.partnerOf(owRail1).rail(), "partnerOf Overworld -> Nether");
        assertEquals(owRail1, pair.partnerOf(neRail1).rail(), "partnerOf Nether -> Overworld");

        // Adding second Nether portal later keeps earliest neRail1
        reg.put(neRail2, neSign2, new PortalSign("Alpha"), World.Environment.NETHER, 4000L);
        assertEquals(neRail1, reg.activePairById("alpha").nether().rail(), "earliest Nether endpoint stays active");

        // Removing by sign promotes neRail2 cleanly
        reg.removeBySign(neSign1, null);
        assertEquals(neRail2, reg.activePairById("alpha").nether().rail(), "removeBySign promotes neRail2");

        // THE_END environment is also supported (dimension-agnostic pairing)
        BlockKey endRail = new BlockKey(UUID.randomUUID(), 0, 64, 0);
        reg.put(endRail, new BlockKey(endRail.world(), 0, 66, 0), new PortalSign("endp"), World.Environment.THE_END, 5000L);
        assertTrue(reg.at(endRail) != null, "THE_END portal is supported");
    }

    private static void testPortalRegistryPersistenceAndChunkSync() {
        try {
            File tmpDir = Files.createTempDirectory("openrail-portal-test").toFile();
            tmpDir.deleteOnExit();

            PortalRegistry reg1 = new PortalRegistry(null, tmpDir);
            BlockKey owRail = new BlockKey(OVERWORLD, 16, 64, 32);
            BlockKey owSign = new BlockKey(OVERWORLD, 16, 66, 32);
            BlockKey neRail = new BlockKey(NETHER, 2, 120, 4);
            BlockKey neSign = new BlockKey(NETHER, 2, 122, 4);
            reg1.put(owRail, owSign, new PortalSign("Line-1"), World.Environment.NORMAL, 12345L);
            reg1.put(neRail, neSign, new PortalSign("line-1"), World.Environment.NETHER, 23456L);
            reg1.saveIfDirty();

            // Reload into fresh registry -> pair & timestamps restored!
            PortalRegistry reg2 = new PortalRegistry(null, tmpDir);
            reg2.load();
            PortalRegistry.PortalPair restored = reg2.activePairById("LINE-1");
            assertTrue(restored != null, "pair restored from portals.yml");
            assertEquals(owRail, restored.overworld().rail(), "overworld rail restored");
            assertEquals(neRail, restored.nether().rail(), "nether rail restored");
            assertEquals(12345L, restored.overworld().registeredAtMs(), "original timestamp restored");

            // Chunk rescan preserves original registeredAtMs
            PortalRegistry.PortalEndpoint rescanned = new PortalRegistry.PortalEndpoint(
                owRail, owSign, "Line-1", "line-1", World.Environment.NORMAL, 999999L);
            reg2.syncChunk(owRail.chunk(), Map.of(owRail, rescanned));
            assertEquals(12345L, reg2.at(owRail).registeredAtMs(), "syncChunk preserves earliest timestamp");

            // Chunk rescan with empty map unregisters removed sign
            reg2.syncChunk(owRail.chunk(), Map.of());
            assertEquals(null, reg2.at(owRail), "syncChunk removes vanished sign");
            assertEquals(0, reg2.activePairs().size(), "pair disappears when one side removed");

            new File(tmpDir, "portals.yml").delete();
        } catch (Exception e) {
            throw new AssertionError("Persistence test failed", e);
        }
    }

    // --- 5. PortalPermissions & PortalSettings -----------------------------------------------

    private static void testPortalPermissionsAndSettingsConfig() {
        // Missing config -> silent defaults (OP, 1.0, 1.0, 2.0)
        CapturingLogger silentLog = new CapturingLogger();
        PortalSettings defaults = PortalSettings.load(new YamlConfiguration(), silentLog.logger);
        assertEquals(0, silentLog.warnings.size(), "missing keys produce no warnings");
        assertTrue(defaults.permissions().canCreate(true, false, false, "Admin"), "default op allowed");
        assertTrue(!defaults.permissions().canCreate(false, true, false, "Builder1"), "default builder denied");
        assertTrue(!defaults.permissions().canCreate(false, false, false, "Steve"), "default player denied");
        assertTrue(defaults.permissions().canCreate(false, false, true, "PermUser"), "direct openrail.portal.create allowed");
        assertClose(1.0, defaults.transferDelaySeconds(), "default transfer-delay 1.0");
        assertClose(1.0, defaults.transferOverheadSeconds(), "default overhead 1.0");
        assertClose(2.0, defaults.portalEdgeCostSeconds(), "default portal edge cost 2.0");
        assertClose(2.0, defaults.retriggerCooldownSeconds(), "default cooldown 2.0");
        assertEquals(20L, defaults.transferDelayTicks(), "1.0s = 20 ticks");

        // Mixed list [builder, shili] + custom timings
        YamlConfiguration customCfg = new YamlConfiguration();
        customCfg.set("portal.create", List.of("builder", "shili"));
        customCfg.set("portal.transfer-delay", 1.5);
        customCfg.set("portal.transfer-overhead-seconds", 0.5);
        customCfg.set("portal.retrigger-cooldown-seconds", 3.0);
        CapturingLogger cleanLog = new CapturingLogger();
        PortalSettings custom = PortalSettings.load(customCfg, cleanLog.logger);
        assertEquals(0, cleanLog.warnings.size(), "valid config emits no warnings");
        assertTrue(custom.permissions().canCreate(false, true, false, "Bob"), "builder allowed");
        assertTrue(custom.permissions().canCreate(false, false, false, "SHILI"), "whitelisted player allowed case-insensitively");
        assertTrue(!custom.permissions().canCreate(true, false, false, "OtherOp"), "non-builder op denied when op not listed");
        assertClose(2.0, custom.portalEdgeCostSeconds(), "1.5 + 0.5 = 2.0");
        assertEquals(30L, custom.transferDelayTicks(), "1.5s = 30 ticks");

        // Invalid values warn & fall back to OP / defaults
        YamlConfiguration badCfg = new YamlConfiguration();
        badCfg.set("portal.create", "invalid_keyword");
        badCfg.set("portal.transfer-delay", -2.0);
        badCfg.set("portal.transfer-overhead-seconds", "oops");
        badCfg.set("portal.retrigger-cooldown-seconds", -1.0);
        CapturingLogger warnLog = new CapturingLogger();
        PortalSettings fallback = PortalSettings.load(badCfg, warnLog.logger);
        assertEquals(4, warnLog.warnings.size(), "4 invalid keys log 4 warnings");
        assertTrue(fallback.permissions().canCreate(true, false, false, "Admin"), "invalid portal.create falls back to op");
        assertTrue(!fallback.permissions().canCreate(false, false, false, "Steve"), "fallback op denies regular player");
        assertClose(1.0, fallback.transferDelaySeconds(), "negative delay falls back to 1.0");
        assertClose(1.0, fallback.transferOverheadSeconds(), "invalid overhead falls back to 1.0");
        assertClose(2.0, fallback.retriggerCooldownSeconds(), "negative cooldown falls back to 2.0");
    }

    /** Router under force portal policy (portal tiers must cross an allowed portal). */
    private static Router forceRouter(Router router) {
        router.setRoutingSettings(new RoutingSettings(
            RoutingSettings.PortalMode.FORCE, RoutingSettings.PortalFallback.FALLBACK, 0.5));
        return router;
    }

    // --- 6. Router cross-dimension tests -----------------------------------------------------

    private static void testRouterOverworldNetherAutoModes() {
        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);

        // Overworld: Station A (0,0) -- 800 blocks (100s) --> Station B (800,0)
        // Portals:
        //   P1: A (0,0) -- 8 blocks (1s) --> P1_OW (0,8) ==[2s]==> P1_NE (0,1)
        //   Nether: P1_NE (0,1) -- 100 actual blocks (12.5s) --> P2_NE (100,1)
        //   P2: P2_NE (100,1) ==[2s]==> P2_OW (800,8) -- 8 blocks (1s) --> B (800,0)
        // Total Overworld = 100.0s (800 blocks)
        // Total Nether Express = 1 + 2 + 12.5 + 2 + 1 = 18.5s (116 actual rail blocks, 2 portals, 4.0s portal cost)
        String sA = TrackNodes.station(new BlockKey(OVERWORLD, 0, 64, 0));
        String sB = TrackNodes.station(new BlockKey(OVERWORLD, 800, 64, 0));
        String p1Ow = TrackNodes.portal(new BlockKey(OVERWORLD, 0, 64, 8));
        String p2Ow = TrackNodes.portal(new BlockKey(OVERWORLD, 800, 64, 8));
        String p1Ne = TrackNodes.portal(new BlockKey(NETHER, 0, 120, 1));
        String p2Ne = TrackNodes.portal(new BlockKey(NETHER, 100, 120, 1));

        List<TrackEdge> edges = List.of(
            railEdge("ow_direct", OVERWORLD, sA, sB, 0, 64, 0, 800, 64, 0, 800),
            railEdge("a_to_p1", OVERWORLD, sA, p1Ow, 0, 64, 0, 0, 64, 8, 8),
            railEdge("p2_to_b", OVERWORLD, p2Ow, sB, 800, 64, 8, 800, 64, 0, 8),
            railEdge("nether_main", NETHER, p1Ne, p2Ne, 0, 120, 1, 100, 120, 1, 100),
            TrackEdge.portal("portal:p1", p1Ow, p1Ne, 2.0),
            TrackEdge.portal("portal:p2", p2Ow, p2Ne, 2.0)
        );
        Router router = forceRouter(new Router(() -> edges, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0));

        // OVERWORLD disables portal edges -> takes 800-block direct Overworld route
        Router.Route ow = router.find(sA, null, List.of(sB), RouteMode.NORMAL);
        assertTrue(ow != null, "OVERWORLD route exists");
        assertEquals(0, ow.portalCount(), "OVERWORLD uses 0 portals");
        assertClose(800.0, ow.travelBlocks(), "OVERWORLD distance 800 blocks");
        assertClose(100.0, ow.seconds(), "OVERWORLD time 100s");

        // NETHER forces portal route -> 116 actual rail blocks (NO 8x scaling), 2 portals, 18.5s
        Router.Route ne = router.find(sA, null, List.of(sB), RouteMode.P_NETHER);
        assertTrue(ne != null, "NETHER route exists");
        assertEquals(2, ne.portalCount(), "NETHER crosses 2 portals");
        assertClose(4.0, ne.portalSeconds(), "NETHER portal time 4.0s");
        assertClose(116.0, ne.travelBlocks(), "NETHER distance = 8 + 100 + 8 = 116 actual blocks");
        assertClose(18.5, ne.seconds(), "NETHER total time = 1 + 2 + 12.5 + 2 + 1 = 18.5s");

        // AUTO chooses faster Nether Express (18.5s < 100s)
        Router.Route autoFastNether = router.find(sA, null, List.of(sB), RouteMode.AUTO);
        assertTrue(autoFastNether != null && autoFastNether.usesPortal(), "AUTO picks faster Nether route");
        assertClose(18.5, autoFastNether.seconds(), "AUTO time 18.5s");

        // Now test short Overworld distance (40 blocks = 5s) vs Nether (18.5s):
        // AUTO chooses Overworld; NETHER still forces Nether!
        List<TrackEdge> shortOwEdges = List.of(
            railEdge("ow_short", OVERWORLD, sA, sB, 0, 64, 0, 40, 64, 0, 40),
            railEdge("a_to_p1", OVERWORLD, sA, p1Ow, 0, 64, 0, 0, 64, 8, 8),
            railEdge("p2_to_b", OVERWORLD, p2Ow, sB, 800, 64, 8, 800, 64, 0, 8),
            railEdge("nether_main", NETHER, p1Ne, p2Ne, 0, 120, 1, 100, 120, 1, 100),
            TrackEdge.portal("portal:p1", p1Ow, p1Ne, 2.0),
            TrackEdge.portal("portal:p2", p2Ow, p2Ne, 2.0)
        );
        Router shortRouter = forceRouter(new Router(() -> shortOwEdges, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0));

        Router.Route autoPrefersOw = shortRouter.find(sA, null, List.of(sB), RouteMode.AUTO);
        assertTrue(autoPrefersOw != null && !autoPrefersOw.usesPortal(), "AUTO picks faster Overworld (5s < 18.5s)");
        assertClose(5.0, autoPrefersOw.seconds(), "AUTO chooses 5s Overworld");

        Router.Route forcedNether = shortRouter.find(sA, null, List.of(sB), RouteMode.P_NETHER);
        assertTrue(forcedNether != null && forcedNether.usesPortal(), "NETHER still forces portal path even when slower");
        assertClose(18.5, forcedNether.seconds(), "NETHER forced time 18.5s");
    }

    private static void testRouterNetherForbidsSamePortalBounceAndFindsSecondBestEntry() {
        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);

        String sA = TrackNodes.station(new BlockKey(OVERWORLD, 0, 64, 0));
        String sB = TrackNodes.station(new BlockKey(OVERWORLD, 80, 64, 0));
        String p1Ow = TrackNodes.portal(new BlockKey(OVERWORLD, 10, 64, 0));
        String p1Ne = TrackNodes.portal(new BlockKey(NETHER, 1, 120, 0));

        // Case 1: Only ONE portal pair P1 exists between Overworld and Nether.
        // NETHER mode from Overworld A -> Overworld B MUST return null (must NOT bounce A -> P1_OW -> P1_NE -> P1_OW -> B!).
        List<TrackEdge> singlePortal = List.of(
            railEdge("a_p1", OVERWORLD, sA, p1Ow, 0, 64, 0, 10, 64, 0, 10),
            railEdge("p1_b", OVERWORLD, p1Ow, sB, 10, 64, 0, 80, 64, 0, 70),
            TrackEdge.portal("portal:p1", p1Ow, p1Ne, 2.0)
        );
        Router singleRouter = forceRouter(new Router(() -> singlePortal, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0));
        assertEquals(null, singleRouter.find(sA, null, List.of(sB), RouteMode.P_NETHER),
            "single portal must NOT allow degenerate bounce P1_OW -> P1_NE -> P1_OW");
        assertTrue(singleRouter.find(sA, null, List.of(sB), RouteMode.NORMAL) != null,
            "OVERWORLD still works normally");

        // Case 2: Two portals P1 & P2 exist, both paired, but NOT connected in the Nether -> NETHER returns null!
        String p2Ow = TrackNodes.portal(new BlockKey(OVERWORLD, 70, 64, 0));
        String p2Ne = TrackNodes.portal(new BlockKey(NETHER, 9, 120, 0));
        List<TrackEdge> disconnectedNether = List.of(
            railEdge("a_p1", OVERWORLD, sA, p1Ow, 0, 64, 0, 10, 64, 0, 10),
            railEdge("p1_p2", OVERWORLD, p1Ow, p2Ow, 10, 64, 0, 70, 64, 0, 60),
            railEdge("p2_b", OVERWORLD, p2Ow, sB, 70, 64, 0, 80, 64, 0, 10),
            TrackEdge.portal("portal:p1", p1Ow, p1Ne, 2.0),
            TrackEdge.portal("portal:p2", p2Ow, p2Ne, 2.0)
        );
        Router discRouter = forceRouter(new Router(() -> disconnectedNether, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0));
        assertEquals(null, discRouter.find(sA, null, List.of(sB), RouteMode.P_NETHER),
            "disconnected Nether portals must return null in NETHER mode");

        // Case 3: Second-best entryPortal test:
        // In Overworld: A connects to BOTH P1_OW (dist 8) and P2_OW (dist 16).
        // ONLY P1_OW connects to B (dist 8)! P2_OW does NOT reach B in Overworld.
        // In Nether: P2_NE connects to P1_NE (dist 16).
        // The ONLY valid Nether path from A -> B is: A -> P2_OW -> P2_NE -> P1_NE -> P1_OW -> B!
        // Notice P1_NE is reached FASTER via P1_OW (dist 8 + 2s = 3s) than via P2_OW -> P2_NE -> P1_NE (dist 16 + 2s + 16 = 6s),
        // so the 2-slot distinct-entryPortal state MUST still settle P1_NE with entry=P2 and exit through P1_OW to B!
        List<TrackEdge> reverseEntryGraph = List.of(
            railEdge("a_p1", OVERWORLD, sA, p1Ow, 0, 64, 0, 8, 64, 0, 8),
            railEdge("a_p2", OVERWORLD, sA, p2Ow, 0, 64, 0, 16, 64, 0, 16),
            railEdge("p1_b", OVERWORLD, p1Ow, sB, 8, 64, 0, 16, 64, 0, 8),
            railEdge("nether_p2_p1", NETHER, p2Ne, p1Ne, 9, 120, 0, 1, 120, 0, 16),
            TrackEdge.portal("portal:p1", p1Ow, p1Ne, 2.0),
            TrackEdge.portal("portal:p2", p2Ow, p2Ne, 2.0)
        );
        Router revRouter = forceRouter(new Router(() -> reverseEntryGraph, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0));
        Router.Route revRoute = revRouter.find(sA, null, List.of(sB), RouteMode.P_NETHER);
        assertTrue(revRoute != null, "2-slot Dijkstra finds A -> P2 -> Nether -> P1 -> B");
        assertEquals(2, revRoute.portalCount(), "crosses 2 distinct portals");
        assertEquals(p2Ow, revRoute.arcs().get(1).from(), "enters Nether via P2");
        assertEquals(p1Ne, revRoute.arcs().get(3).from(), "exits Nether via P1");
    }

    private static void testRouterOverworldToNetherDirectAndExcludedPortal() {
        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);

        String sOw = TrackNodes.station(new BlockKey(OVERWORLD, 0, 64, 0));
        String p1Ow = TrackNodes.portal(new BlockKey(OVERWORLD, 16, 64, 0));
        String p1Ne = TrackNodes.portal(new BlockKey(NETHER, 2, 120, 0));
        String sNe = TrackNodes.station(new BlockKey(NETHER, 42, 120, 0));

        List<TrackEdge> edges = List.of(
            railEdge("ow_leg", OVERWORLD, sOw, p1Ow, 0, 64, 0, 16, 64, 0, 16),
            TrackEdge.portal("portal:p1", p1Ow, p1Ne, 2.0),
            railEdge("ne_leg", NETHER, p1Ne, sNe, 2, 120, 0, 42, 120, 0, 40)
        );
        Router router = forceRouter(new Router(() -> edges, null, speed, TrafficSide.RIGHT, 0.5, 0.0, 0.0));

        // Overworld mode cannot cross into Nether station
        assertEquals(null, router.find(sOw, null, List.of(sNe), RouteMode.NORMAL),
            "OVERWORLD cannot reach Nether station");

        // NETHER and AUTO both reach Nether station across 1 portal
        Router.Route ne = router.find(sOw, null, List.of(sNe), RouteMode.P_NETHER);
        assertTrue(ne != null, "NETHER reaches Nether station");
        assertEquals(1, ne.portalCount(), "1 portal crossed");
        assertClose(56.0, ne.travelBlocks(), "16 + 40 = 56 rail blocks");
        assertClose(9.0, ne.seconds(), "2s + 2s portal + 5s = 9s");

        Router.Route auto = router.find(sOw, null, List.of(sNe), RouteMode.AUTO);
        assertTrue(auto != null && auto.portalCount() == 1, "AUTO reaches Nether station");

        // Excluding portal:p1 prevents bouncing back from p1Ne -> p1Ow
        assertEquals(null, router.find(p1Ne, null, List.of(sOw), RouteMode.AUTO, "portal:p1"),
            "excludedEdgeId prevents reversing back through arrival portal");
    }

    // --- 7. Mid-trip effectiveRouteMode ------------------------------------------------------

    private static void testEffectiveRouteModeMidTrip() {
        assertEquals(RouteMode.P_NETHER, TripPlanner.effectiveRouteMode(RouteMode.P_NETHER, false, true),
            "NETHER before portal -> NETHER");
        assertEquals(RouteMode.P_NETHER, TripPlanner.effectiveRouteMode(RouteMode.P_NETHER, false, false),
            "NETHER before portal to other dim -> NETHER");
        assertEquals(RouteMode.AUTO, TripPlanner.effectiveRouteMode(RouteMode.P_NETHER, true, false),
            "NETHER after portal in Nether heading to Overworld -> AUTO");
        assertEquals(RouteMode.NORMAL, TripPlanner.effectiveRouteMode(RouteMode.P_NETHER, true, true),
            "NETHER after returning to destination's world -> OVERWORLD");
        assertEquals(RouteMode.NORMAL, TripPlanner.effectiveRouteMode(RouteMode.NORMAL, false, true),
            "OVERWORLD stays OVERWORLD");
        assertEquals(RouteMode.AUTO, TripPlanner.effectiveRouteMode(RouteMode.AUTO, true, true),
            "AUTO stays AUTO");
    }

    // --- 8. Anti-bounce, vanilla preemption, fallback exit & resume speed --------------------

    private static void testPortalAntiBounceAndVanillaPreemption() {
        BlockKey p1 = new BlockKey(NETHER, 10, 120, 10);
        BlockKey adjacent = new BlockKey(NETHER, 11, 120, 10);
        BlockKey p2 = new BlockKey(NETHER, 50, 120, 10);
        long arrivedAt = 10_000L;
        long cooldownMs = 2_000L;

        // Still on arrival rail -> NEVER triggers even long after cooldown!
        assertTrue(!PortalTransferManager.canTriggerPortal(p1, p1, false, arrivedAt, arrivedAt + 60_000L, cooldownMs),
            "blocked while still on arrival rail regardless of elapsed time");

        // Moving to adjacent rail transitions leftArrivedRail -> true
        assertTrue(PortalTransferManager.shouldMarkLeftArrivalRail(adjacent, p1, false),
            "moving to adjacent rail marks leftArrivedRail");
        assertTrue(!PortalTransferManager.shouldMarkLeftArrivalRail(p1, p1, false),
            "staying on arrival rail does not mark left");
        assertTrue(!PortalTransferManager.shouldMarkLeftArrivalRail(adjacent, p1, true),
            "already left -> false");

        // Re-entering p1 BEFORE cooldown expires -> still blocked
        assertTrue(!PortalTransferManager.canTriggerPortal(p1, p1, true, arrivedAt, arrivedAt + 1_500L, cooldownMs),
            "blocked during cooldown even after leaving");

        // Re-entering p1 AFTER leaving and cooldown elapsed -> triggers!
        assertTrue(PortalTransferManager.canTriggerPortal(p1, p1, true, arrivedAt, arrivedAt + 2_000L, cooldownMs),
            "triggers once left and cooldown elapsed");

        // Entering a DIFFERENT portal p2 immediately -> triggers!
        assertTrue(PortalTransferManager.canTriggerPortal(p2, p1, true, arrivedAt, arrivedAt + 500L, cooldownMs),
            "different portal p2 triggers immediately");

        // Vanilla portal preemption matrix
        assertTrue(PortalTransferManager.shouldCancelVanillaPortal(true, false, false), "bound cart cancelled");
        assertTrue(PortalTransferManager.shouldCancelVanillaPortal(false, true, false), "passenger in bound cart cancelled");
        assertTrue(PortalTransferManager.shouldCancelVanillaPortal(false, false, true), "transferring player cancelled");
        assertTrue(!PortalTransferManager.shouldCancelVanillaPortal(false, false, false), "normal cart / walking player untouched");
    }

    private static void testPortalFallbackExitAndResumeSpeed() {
        // NORTH_SOUTH rail: only SOUTH continues -> picks SOUTH
        assertEquals(Side.SOUTH,
            PortalTransferManager.resolveFallbackExitSide(Rail.Shape.NORTH_SOUTH, false, true, Side.NORTH),
            "only continuing rail side wins");
        // Both sides continue -> preserves preferred heading
        assertEquals(Side.EAST,
            PortalTransferManager.resolveFallbackExitSide(Rail.Shape.EAST_WEST, true, true, Side.EAST),
            "both sides continuing preserves preferred heading");
        assertEquals(Side.WEST,
            PortalTransferManager.resolveFallbackExitSide(Rail.Shape.EAST_WEST, true, true, Side.WEST),
            "both sides continuing preserves WEST");

        SpeedSettings speed = new SpeedSettings(new CopperSpeedSettings(), 8.0, 0.0, 8.0, true);
        assertClose(20.0, PortalTransferManager.resolveResumeSpeedBps(20.0, speed, null, 20.0), "preserves 20 b/s");
        assertClose(30.0, PortalTransferManager.resolveResumeSpeedBps(50.0, speed, null, 30.0), "clamps to 30 b/s max");
        assertClose(15.0, PortalTransferManager.resolveResumeSpeedBps(0.0, speed, null, 15.0), "falls back to bound speed");
        assertClose(8.0, PortalTransferManager.resolveResumeSpeedBps(0.0, speed, null, null), "falls back to cruise speed");
    }

    // --- 9. BossBar cross-dimension ETA & session continuity ---------------------------------

    private static void testBossBarCrossDimensionEtaAndContinuity() {
        // 160 remaining rail blocks at 8 b/s = 20s + 4s portal cost = 24s total
        assertClose(24.0, TripBossBarManager.estimateTotalSeconds(160.0, 4.0, 8.0, 8.0),
            "ETA includes remaining portal seconds");
        assertClose(20.0, TripBossBarManager.estimateTotalSeconds(160.0, -2.0, 8.0, 8.0),
            "negative portal seconds clamped to 0");
        assertClose(2.0, TripBossBarManager.estimateTotalSeconds(0.0, 2.0, 8.0, 8.0),
            "0 rail blocks still accounts for portal seconds");

        // Session.continueAcrossPortal keeps totalBlocks & destination while swapping cartId and resetting speed sample
        UUID oldCart = UUID.randomUUID();
        UUID newCart = UUID.randomUUID();
        TripBossBarManager.Session session = new TripBossBarManager.Session(null, oldCart, "central");
        session.totalBlocks = 200.0;
        session.lastRemainingBlocks = 150.0;
        session.hasEstimate = true;
        session.lastWorldId = OVERWORLD;
        session.hasLastPos = true;
        session.sampleSpeedBps(OVERWORLD, 0.0, 0.0, 1_000_000_000L);
        session.sampleSpeedBps(OVERWORLD, 16.0, 0.0, 2_000_000_000L);
        assertClose(16.0, session.lastDisplayedSpeedBps, "pre-portal speed 16 b/s");

        session.continueAcrossPortal(newCart);
        assertEquals(newCart, session.cartId, "cartId updated to post-portal cart");
        assertClose(200.0, session.totalBlocks, "totalBlocks preserved across portal!");
        assertTrue(!session.hasLastPos, "lastPos cleared so world coordinate change has no jump");
        assertClose(0.0, session.sampleSpeedBps(NETHER, 5.0, 5.0, 3_000_000_000L),
            "first post-portal sample anchors cleanly without coordinate spike");
    }

    // --- Helpers -----------------------------------------------------------------------------

    private static TrackEdge railEdge(String id, UUID world, String a, String b,
                                      int x0, int y0, int z0, int x1, int y1, int z1, double travelBlocks) {
        TrackEdge e = new TrackEdge(id, a, b, world);
        double[] byCopper = new double[TrackEdge.TIERS];
        byCopper[0] = travelBlocks;
        e.setGeometry(List.of(new PathMath.P(x0, y0, z0), new PathMath.P(x1, y1, z1)),
            (int) Math.round(travelBlocks) + 1, byCopper);
        e.aToB = true;
        e.bToA = true;
        return e;
    }

    private static final class RouteRecordingContext implements DestCommand.PurchaseContext {
        private final UUID playerId;
        private final double fare;
        private final java.util.function.Function<RouteMode, RouteResolver.Resolution> validator;
        double balance;
        int chargeCalls;
        RouteMode lastRoute;

        RouteRecordingContext(UUID playerId, double fare, double initialBalance,
                              java.util.function.Function<RouteMode, RouteResolver.Resolution> validator) {
            this.playerId = playerId;
            this.fare = fare;
            this.balance = initialBalance;
            this.validator = validator;
        }

        @Override
        public UUID playerId() {
            return playerId;
        }

        @Override
        public boolean isFree() {
            return false;
        }

        @Override
        public double unitFare() {
            return fare;
        }

        @Override
        public String formatMoney(double amount) {
            return EconomyService.formatPlainAmount(amount);
        }

        @Override
        public EconomyService.ChargeResult charge(long quantity) {
            return charge(quantity, null);
        }

        @Override
        public EconomyService.ChargeResult charge(long quantity, Double boundSpeedBps) {
            chargeCalls++;
            double total = fare * quantity;
            if (balance + EPS < total) {
                return EconomyService.ChargeResult.failed("余额不足");
            }
            balance -= total;
            return EconomyService.ChargeResult.paid(total, formatMoney(total));
        }

        @Override
        public int availableSpace() {
            return 36 * 64;
        }

        @Override
        public void giveCarts(int count) {
        }

        @Override
        public void giveCarts(int count, Double boundSpeedBps, RouteMode routeMode) {
            this.lastRoute = routeMode;
        }

        @Override
        public RouteResolver.Resolution resolveRoute(RouteMode routeMode) {
            return validator.apply(routeMode);
        }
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

    private static void assertClose(double expected, double actual, String msg) {
        if (Math.abs(expected - actual) > EPS) {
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
