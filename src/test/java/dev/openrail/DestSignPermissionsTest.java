package dev.openrail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

/**
 * Unit tests for {@link DestSignPermissions}: scalar roles (everyone/builder/op), player whitelists,
 * mixed lists, case-insensitive matching, normal vs free sign evaluation, legacy {@code openrail.dest.create}
 * compatibility, and fault-tolerant config parsing with warning logs.
 */
public final class DestSignPermissionsTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("scalarRolesEveryoneBuilderOp", DestSignPermissionsTest::testScalarRoles);
        run("playerWhitelistAndCaseInsensitive", DestSignPermissionsTest::testPlayerWhitelistAndCaseInsensitive);
        run("mixedKeywordAndPlayerLists", DestSignPermissionsTest::testMixedLists);
        run("normalAndFreeCombinedEvaluation", DestSignPermissionsTest::testNormalAndFreeEvaluation);
        run("legacyPermissionCompatibility", DestSignPermissionsTest::testLegacyPermissionCompatibility);
        run("faultTolerantParsingAndWarnings", DestSignPermissionsTest::testFaultTolerantParsingAndWarnings);
        run("destSignFreeTagHelper", DestSignPermissionsTest::testDestSignFreeTagHelper);

        System.out.println("DestSignPermissionsTest summary: " + passed + " passed, " + failed + " failed");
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

    private static void testScalarRoles() {
        CapturingLogger log = new CapturingLogger();

        DestSignPermissions.Rule everyone = DestSignPermissions.parseRule("everyone", DestSignPermissions.Rule.OP, "dest-sign.create", log.logger);
        assertTrue(everyone.matches(false, false, "Steve"), "everyone allows regular player");
        assertTrue(everyone.matches(false, true, "Builder1"), "everyone allows builder");
        assertTrue(everyone.matches(true, false, "Admin"), "everyone allows op");
        assertTrue(everyone.matches(false, false, null), "everyone allows null name");

        DestSignPermissions.Rule everyoneUpper = DestSignPermissions.parseRule("  EVERYONE  ", DestSignPermissions.Rule.OP, "dest-sign.create", log.logger);
        assertTrue(everyoneUpper.everyone(), "case-insensitive everyone keyword");

        DestSignPermissions.Rule builder = DestSignPermissions.parseRule("Builder", DestSignPermissions.Rule.OP, "dest-sign.create", log.logger);
        assertTrue(!builder.matches(false, false, "Steve"), "builder rejects regular player");
        assertTrue(!builder.matches(true, false, "Admin"), "builder rejects non-builder op");
        assertTrue(builder.matches(false, true, "Bob"), "builder allows builder");
        assertTrue(builder.matches(true, true, "AdminBuilder"), "builder allows op who is also builder");

        DestSignPermissions.Rule op = DestSignPermissions.parseRule("OP", DestSignPermissions.Rule.EVERYONE, "dest-sign.free-create", log.logger);
        assertTrue(!op.matches(false, false, "Steve"), "op rejects regular player");
        assertTrue(!op.matches(false, true, "Bob"), "op rejects non-op builder");
        assertTrue(op.matches(true, false, "Admin"), "op allows op");

        assertEquals(0, log.warnings.size(), "valid scalar rules should emit no warnings");
    }

    private static void testPlayerWhitelistAndCaseInsensitive() {
        CapturingLogger log = new CapturingLogger();

        DestSignPermissions.Rule listRule = DestSignPermissions.parseRule(
            List.of("Ceceport", "shili", ".Bedrock_1"), DestSignPermissions.Rule.OP, "dest-sign.create", log.logger);
        assertTrue(listRule.matches(false, false, "Ceceport"), "exact match Ceceport");
        assertTrue(listRule.matches(false, false, "ceceport"), "lowercase match ceceport");
        assertTrue(listRule.matches(false, false, "CECEPORT"), "uppercase match CECEPORT");
        assertTrue(listRule.matches(false, false, "ShIlI"), "mixed-case match shili");
        assertTrue(listRule.matches(false, false, ".bedrock_1"), "case-insensitive Floodgate name");
        assertTrue(!listRule.matches(false, false, "OtherPlayer"), "non-listed regular player denied");
        assertTrue(!listRule.matches(true, false, "OtherOp"), "non-listed op denied when op not in list");
        assertTrue(!listRule.matches(false, true, "OtherBuilder"), "non-listed builder denied when builder not in list");
        assertTrue(!listRule.matches(false, false, null), "null name denied");
        assertTrue(!listRule.matches(false, false, "   "), "blank name denied");

        DestSignPermissions.Rule singlePlayer = DestSignPermissions.parseRule(
            List.of("Ceceport"), DestSignPermissions.Rule.OP, "dest-sign.free-create", log.logger);
        assertTrue(singlePlayer.matches(false, false, "ceceport"), "single-element player list matches");
        assertTrue(!singlePlayer.matches(false, false, "shili"), "single-element player list rejects others");

        assertEquals(0, log.warnings.size(), "valid player lists should emit no warnings");
    }

    private static void testMixedLists() {
        CapturingLogger log = new CapturingLogger();

        DestSignPermissions.Rule opAndPlayer = DestSignPermissions.parseRule(
            List.of("op", "shili"), DestSignPermissions.Rule.EVERYONE, "dest-sign.free-create", log.logger);
        assertTrue(opAndPlayer.matches(true, false, "SomeOp"), "[op, shili] allows op");
        assertTrue(opAndPlayer.matches(false, false, "shili"), "[op, shili] allows shili");
        assertTrue(opAndPlayer.matches(false, false, "SHILI"), "[op, shili] allows SHILI");
        assertTrue(!opAndPlayer.matches(false, true, "Ceceport"), "[op, shili] rejects non-op builder Ceceport");
        assertTrue(!opAndPlayer.matches(false, false, "Steve"), "[op, shili] rejects Steve");

        DestSignPermissions.Rule builderAndPlayer = DestSignPermissions.parseRule(
            List.of("Builder", "Ceceport"), DestSignPermissions.Rule.OP, "dest-sign.create", log.logger);
        assertTrue(builderAndPlayer.matches(false, true, "AnyBuilder"), "[Builder, Ceceport] allows builder");
        assertTrue(builderAndPlayer.matches(false, false, "ceceport"), "[Builder, Ceceport] allows ceceport");
        assertTrue(!builderAndPlayer.matches(true, false, "Admin"), "[Builder, Ceceport] rejects non-builder op");

        DestSignPermissions.Rule everyoneMixed = DestSignPermissions.parseRule(
            List.of("everyone", "shili"), DestSignPermissions.Rule.OP, "dest-sign.create", log.logger);
        assertTrue(everyoneMixed.matches(false, false, "RandomPlayer"), "[everyone, shili] allows everyone");

        assertEquals(0, log.warnings.size(), "valid mixed lists should emit no warnings");
    }

    private static void testNormalAndFreeEvaluation() {
        // Default policy: create = everyone, free-create = op
        DestSignPermissions defaults = DestSignPermissions.defaults();
        assertTrue(defaults.canCreate(false, false, false, false, "Steve"), "default: regular player creates normal sign");
        assertTrue(!defaults.canCreate(true, false, false, false, "Steve"), "default: regular player denied free sign");
        assertTrue(!defaults.canCreate(true, false, true, false, "Bob"), "default: builder denied free sign");
        assertTrue(defaults.canCreate(false, true, false, false, "Admin"), "default: op creates normal sign");
        assertTrue(defaults.canCreate(true, true, false, false, "Admin"), "default: op creates free sign");

        // create = [op, shili], free-create = op
        DestSignPermissions mixed = new DestSignPermissions(
            DestSignPermissions.parseRule(List.of("op", "shili"), DestSignPermissions.Rule.EVERYONE, "dest-sign.create", null),
            DestSignPermissions.Rule.OP);
        assertTrue(mixed.canCreate(false, false, false, false, "SHILI"), "shili creates normal sign");
        assertTrue(!mixed.canCreate(true, false, false, false, "SHILI"), "shili denied free sign");
        assertTrue(mixed.canCreate(false, true, false, false, "Admin"), "op creates normal sign");
        assertTrue(mixed.canCreate(true, true, false, false, "Admin"), "op creates free sign");
        assertTrue(!mixed.canCreate(false, false, false, false, "Ceceport"), "Ceceport denied normal sign");
        assertTrue(!mixed.canCreate(true, false, false, false, "Ceceport"), "Ceceport denied free sign");

        // create = [shili], free-create = everyone -> free sign STILL requires create rule too
        DestSignPermissions restrictedCreate = new DestSignPermissions(
            DestSignPermissions.parseRule(List.of("shili"), DestSignPermissions.Rule.EVERYONE, "dest-sign.create", null),
            DestSignPermissions.Rule.EVERYONE);
        assertTrue(restrictedCreate.canCreate(true, false, false, false, "shili"), "shili meets both create and free-create");
        assertTrue(!restrictedCreate.canCreate(true, true, true, false, "Admin"), "Admin fails create so cannot create free sign");
    }

    private static void testLegacyPermissionCompatibility() {
        DestSignPermissions strict = new DestSignPermissions(
            DestSignPermissions.parseRule(List.of("Ceceport"), DestSignPermissions.Rule.EVERYONE, "dest-sign.create", null),
            DestSignPermissions.parseRule(List.of("Ceceport"), DestSignPermissions.Rule.OP, "dest-sign.free-create", null));

        // Without legacy openrail.dest.create -> denied
        assertTrue(!strict.canCreate(false, false, false, false, "LegacyUser"), "no legacy perm -> denied normal");
        assertTrue(!strict.canCreate(true, false, false, false, "LegacyUser"), "no legacy perm -> denied free");

        // With legacy openrail.dest.create -> allowed for both normal and free (preserving old behavior)
        assertTrue(strict.canCreate(false, false, false, true, "LegacyUser"), "legacy perm -> allowed normal");
        assertTrue(strict.canCreate(true, false, false, true, "LegacyUser"), "legacy perm -> allowed free");
    }

    private static void testFaultTolerantParsingAndWarnings() {
        // Null falls back silently without warning
        CapturingLogger silentLog = new CapturingLogger();
        DestSignPermissions.Rule fromNull = DestSignPermissions.parseRule(null, DestSignPermissions.Rule.EVERYONE, "dest-sign.create", silentLog.logger);
        assertEquals(DestSignPermissions.Rule.EVERYONE, fromNull, "null falls back to default");
        assertEquals(0, silentLog.warnings.size(), "null should not warn");

        // Unrecognized scalar string -> fallback + warning
        CapturingLogger scalarLog = new CapturingLogger();
        DestSignPermissions.Rule badScalar = DestSignPermissions.parseRule("evryone", DestSignPermissions.Rule.EVERYONE, "dest-sign.create", scalarLog.logger);
        assertEquals(DestSignPermissions.Rule.EVERYONE, badScalar, "unrecognized scalar falls back to default");
        assertTrue(!scalarLog.warnings.isEmpty(), "unrecognized scalar logs warning");

        CapturingLogger blankScalarLog = new CapturingLogger();
        DestSignPermissions.Rule blankScalar = DestSignPermissions.parseRule("   ", DestSignPermissions.Rule.OP, "dest-sign.free-create", blankScalarLog.logger);
        assertEquals(DestSignPermissions.Rule.OP, blankScalar, "blank scalar falls back to OP");
        assertTrue(!blankScalarLog.warnings.isEmpty(), "blank scalar logs warning");

        // Unsupported types -> fallback + warning
        CapturingLogger typeLog = new CapturingLogger();
        assertEquals(DestSignPermissions.Rule.OP,
            DestSignPermissions.parseRule(123, DestSignPermissions.Rule.OP, "dest-sign.free-create", typeLog.logger),
            "number falls back to default");
        assertEquals(DestSignPermissions.Rule.EVERYONE,
            DestSignPermissions.parseRule(Boolean.TRUE, DestSignPermissions.Rule.EVERYONE, "dest-sign.create", typeLog.logger),
            "boolean falls back to default");
        assertEquals(DestSignPermissions.Rule.OP,
            DestSignPermissions.parseRule(Map.of("a", "b"), DestSignPermissions.Rule.OP, "dest-sign.free-create", typeLog.logger),
            "map falls back to default");
        assertEquals(3, typeLog.warnings.size(), "3 invalid types should log 3 warnings");

        // Empty list -> fallback + warning
        CapturingLogger emptyListLog = new CapturingLogger();
        assertEquals(DestSignPermissions.Rule.OP,
            DestSignPermissions.parseRule(List.of(), DestSignPermissions.Rule.OP, "dest-sign.free-create", emptyListLog.logger),
            "empty list falls back to default");
        assertTrue(!emptyListLog.warnings.isEmpty(), "empty list logs warning");

        // All-invalid list -> fallback + warnings
        CapturingLogger allBadLog = new CapturingLogger();
        DestSignPermissions.Rule allBad = DestSignPermissions.parseRule(
            Arrays.asList("bad name!", "@@@", "", null, 42, "12345678901234567"),
            DestSignPermissions.Rule.OP, "dest-sign.free-create", allBadLog.logger);
        assertEquals(DestSignPermissions.Rule.OP, allBad, "all-invalid list falls back to default");
        assertTrue(allBadLog.warnings.size() >= 2, "all-invalid list logs warnings");

        // Partially invalid list -> keeps valid entries and logs warnings for invalid items
        CapturingLogger partialLog = new CapturingLogger();
        DestSignPermissions.Rule partial = DestSignPermissions.parseRule(
            Arrays.asList("op", "bad name!", 99, "Ceceport"),
            DestSignPermissions.Rule.EVERYONE, "dest-sign.create", partialLog.logger);
        assertTrue(!partial.everyone(), "partial invalid list does not loosen to everyone");
        assertTrue(partial.matches(true, false, "Admin"), "partial list keeps op");
        assertTrue(partial.matches(false, false, "ceceport"), "partial list keeps Ceceport");
        assertTrue(!partial.matches(false, false, "Steve"), "partial list still blocks Steve");
        assertEquals(2, partialLog.warnings.size(), "partial list logs 2 warnings for 2 bad entries");
    }

    private static void testDestSignFreeTagHelper() {
        assertTrue(DestSign.isFreeTag("free"), "free -> true");
        assertTrue(DestSign.isFreeTag("FREE"), "FREE -> true");
        assertTrue(DestSign.isFreeTag("  Free  "), "trimmed Free -> true");
        assertTrue(!DestSign.isFreeTag(""), "empty -> false");
        assertTrue(!DestSign.isFreeTag(null), "null -> false");
        assertTrue(!DestSign.isFreeTag("paid"), "paid -> false");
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
