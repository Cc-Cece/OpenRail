package dev.openrail;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Unit tests for {@link DestCommand} quantity parsing, {@link EconomyService} long-safe pricing,
 * insufficient balance rejection, >128 confirmation workflow (including TTL, parameter mismatch,
 * per-player isolation, and free players), inventory capacity truncation with stack merging,
 * and tab completion suggestions.
 */
public final class DestCommandTest {

    private static final double EPS = 1e-6;
    private static final UUID PLAYER_A = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private static final UUID PLAYER_B = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("defaultQuantityIsOne", DestCommandTest::testDefaultQuantityIsOne);
        run("quantityPricingAndLongOverflowProtection", DestCommandTest::testQuantityPricingAndLongOverflowProtection);
        run("insufficientBalanceRejectsWholeOrder", DestCommandTest::testInsufficientBalanceRejectsWholeOrder);
        run("invalidQuantitiesRejected", DestCommandTest::testInvalidQuantitiesRejected);
        run("confirmationFlowAbove128", DestCommandTest::testConfirmationFlowAbove128);
        run("confirmationParamChangeExpiryAndPlayerIsolation", DestCommandTest::testConfirmationParamChangeExpiryAndPlayerIsolation);
        run("freePlayerSupportsQuantityAndStillConfirmsAbove128", DestCommandTest::testFreePlayerSupportsQuantityAndStillConfirmsAbove128);
        run("inventoryCapacityTruncationAndStackMerging", DestCommandTest::testInventoryCapacityTruncationAndStackMerging);
        run("inventoryFullRejectsWithoutCharging", DestCommandTest::testInventoryFullRejectsWithoutCharging);
        run("confirmationCombinedWithInventoryTruncation", DestCommandTest::testConfirmationCombinedWithInventoryTruncation);
        run("tabCompletionQuantitySuggestions", DestCommandTest::testTabCompletionQuantitySuggestions);
        run("speedParsingAndRangeValidation", DestCommandTest::testSpeedParsingAndRangeValidation);
        run("boundSpeedPricingFastSlowNormal", DestCommandTest::testBoundSpeedPricingFastSlowNormal);
        run("boundSpeedConfirmationAndInventoryTruncation", DestCommandTest::testBoundSpeedConfirmationAndInventoryTruncation);
        run("tabCompletionSpeedSuggestions", DestCommandTest::testTabCompletionSpeedSuggestions);

        System.out.println("DestCommandTest summary: " + passed + " passed, " + failed + " failed");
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

    // --- Tests -------------------------------------------------------------------------------

    private static void testDefaultQuantityIsOne() {
        MutableClock clock = new MutableClock(1_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = FakePurchaseContext.withEmptySlots(PLAYER_A, 5.0, 100.0, false, 36);

        DestCommand.PurchaseOutcome outcome = cmd.processPurchase(ctx, "central", "Central", null);
        assertEquals(DestCommand.OutcomeType.SUCCESS, outcome.type(), "Default quantity succeeds");
        assertEquals(1L, outcome.requested(), "Requested defaults to 1");
        assertEquals(1, outcome.delivered(), "Delivered 1 cart");
        assertEquals(0L, outcome.undelivered(), "No undelivered carts");
        assertClose(5.0, outcome.chargedAmount(), "Charged 1 * 5.0");
        assertClose(95.0, ctx.balance, "Balance deducted by 5.0");
        assertEquals(1, ctx.givenTotal, "Inventory received 1 cart");
        assertEquals(List.of(1), ctx.givenStacks, "Single stack of 1");
    }

    private static void testQuantityPricingAndLongOverflowProtection() {
        // Pure price calculation tests: integer fares, fractional fares, >int range, and long overflow.
        EconomyService.PriceQuote q1 = EconomyService.calculateTotalPrice(5.0, 16L);
        assertTrue(q1.valid() && !q1.free(), "5 * 16 valid");
        assertEquals(80L, q1.exactLongAmount(), "Exact long 80");
        assertClose(80.0, q1.totalAmount(), "Total 80.0");

        // Exceeds Integer.MAX_VALUE (would overflow 32-bit int: 5 * 1_000_000_000 = 5_000_000_000L)
        EconomyService.PriceQuote bigInt = EconomyService.calculateTotalPrice(5.0, 1_000_000_000L);
        assertTrue(bigInt.valid(), "5 * 1e9 valid in long");
        assertEquals(5_000_000_000L, bigInt.exactLongAmount(), "Exact long 5_000_000_000L");
        assertClose(5_000_000_000.0, bigInt.totalAmount(), "Total 5e9");

        // Fractional fare
        EconomyService.PriceQuote frac = EconomyService.calculateTotalPrice(2.5, 3L);
        assertTrue(frac.valid(), "2.5 * 3 valid");
        assertClose(7.5, frac.totalAmount(), "Total 7.5");

        EconomyService.PriceQuote dec = EconomyService.calculateTotalPrice(0.1, 3L);
        assertTrue(dec.valid(), "0.1 * 3 valid");
        assertClose(0.3, dec.totalAmount(), "Exact 0.3 without float drift");

        // Long overflow caught cleanly
        EconomyService.PriceQuote overflowInt = EconomyService.calculateTotalPrice(5.0, Long.MAX_VALUE);
        assertTrue(!overflowInt.valid(), "5 * Long.MAX_VALUE overflows long");

        EconomyService.PriceQuote overflowFrac = EconomyService.calculateTotalPrice(2.5, Long.MAX_VALUE);
        assertTrue(!overflowFrac.valid(), "2.5 * Long.MAX_VALUE overflows long");

        // End-to-end command pricing for 16 carts
        MutableClock clock = new MutableClock(1_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = FakePurchaseContext.withEmptySlots(PLAYER_A, 5.0, 200.0, false, 36);

        DestCommand.PurchaseOutcome outcome = cmd.processPurchase(ctx, "north", "North", "16");
        assertEquals(DestCommand.OutcomeType.SUCCESS, outcome.type(), "16 carts succeed");
        assertEquals(16, outcome.delivered(), "Delivered 16");
        assertClose(80.0, outcome.chargedAmount(), "Charged 80.0");
        assertClose(120.0, ctx.balance, "Balance left 120.0");
        assertEquals(16, ctx.givenTotal, "Inventory received 16");

        // End-to-end overflow on Long.MAX_VALUE with paid fare rejects without charging
        DestCommand.PurchaseOutcome overflowOutcome = cmd.processPurchase(
            ctx, "north", "North", Long.toString(Long.MAX_VALUE));
        assertEquals(DestCommand.OutcomeType.PRICE_OVERFLOW, overflowOutcome.type(), "Price overflow rejected");
        assertClose(120.0, ctx.balance, "Balance untouched on overflow");
        assertEquals(16, ctx.givenTotal, "No extra carts given on overflow");
    }

    private static void testInsufficientBalanceRejectsWholeOrder() {
        MutableClock clock = new MutableClock(1_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        // Balance 45.0 is enough for 9 carts at 5.0 each, but NOT for 10 carts (50.0).
        FakePurchaseContext ctx = FakePurchaseContext.withEmptySlots(PLAYER_A, 5.0, 45.0, false, 36);

        DestCommand.PurchaseOutcome outcome = cmd.processPurchase(ctx, "central", "Central", "10");
        assertEquals(DestCommand.OutcomeType.CHARGE_FAILED, outcome.type(), "Insufficient balance fails");
        assertEquals(0, outcome.delivered(), "Zero carts delivered");
        assertClose(0.0, outcome.chargedAmount(), "Zero charged");
        assertClose(45.0, ctx.balance, "Balance completely untouched (whole order rejected)");
        assertEquals(0, ctx.givenTotal, "No carts given");
        assertTrue(outcome.message().contains("余额不足"), "Error message mentions insufficient balance");
    }

    private static void testInvalidQuantitiesRejected() {
        MutableClock clock = new MutableClock(1_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = FakePurchaseContext.withEmptySlots(PLAYER_A, 5.0, 1000.0, false, 36);

        String[] badInputs = {
            "0",
            "-1",
            "-100",
            "-99999999999999999999999999",
            "abc",
            "1.5",
            "+5",
            "1e3",
            "",
            "   ",
            "99999999999999999999999999999"
        };
        for (String bad : badInputs) {
            DestCommand.PurchaseOutcome out = cmd.processPurchase(ctx, "central", "Central", bad);
            assertEquals(DestCommand.OutcomeType.INVALID_QUANTITY, out.type(),
                "Input '" + bad + "' should be rejected as INVALID_QUANTITY");
            assertEquals(0, out.delivered(), "No carts delivered for '" + bad + "'");
        }
        assertClose(1000.0, ctx.balance, "Balance untouched after all invalid inputs");
        assertEquals(0, ctx.givenTotal, "No carts given after all invalid inputs");
        assertEquals(0, ctx.chargeCalls, "Economy never invoked for invalid inputs");
    }

    private static void testConfirmationFlowAbove128() {
        MutableClock clock = new MutableClock(10_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = FakePurchaseContext.withEmptySlots(PLAYER_A, 5.0, 5_000.0, false, 36);

        // Exactly 128 does NOT require confirmation
        DestCommand.PurchaseOutcome at128 = cmd.processPurchase(ctx, "central", "Central", "128");
        assertEquals(DestCommand.OutcomeType.SUCCESS, at128.type(), "128 executes immediately without confirmation");
        assertEquals(128, at128.delivered(), "128 delivered");
        assertClose(640.0, at128.chargedAmount(), "Charged 128 * 5 = 640");
        assertEquals(List.of(64, 64), ctx.givenStacks, "128 split into two stacks of 64");

        // 129 requires confirmation
        DestCommand.PurchaseOutcome first129 = cmd.processPurchase(ctx, "central", "Central", "129");
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED, first129.type(), "129 requires confirmation");
        assertEquals(0, first129.delivered(), "First call delivers nothing");
        assertClose(4_360.0, ctx.balance, "First call charges nothing");
        assertTrue(first129.message().contains("129") && first129.message().contains("645"),
            "Prompt includes quantity and total price: " + first129.message());
        assertTrue(first129.message().contains("30 秒"), "Prompt mentions 30s timeout in Chinese");

        // Repeat same command within 30s -> succeeds
        clock.advance(5_000L);
        DestCommand.PurchaseOutcome confirm129 = cmd.processPurchase(ctx, "central", "Central", "129");
        assertEquals(DestCommand.OutcomeType.SUCCESS, confirm129.type(), "Second call confirms and succeeds");
        assertEquals(129, confirm129.delivered(), "129 delivered after confirm");
        assertClose(645.0, confirm129.chargedAmount(), "Charged 645");
        assertClose(3_715.0, ctx.balance, "Balance updated after confirm");

        // Confirmation was consumed: a third call requires confirmation again
        clock.advance(1_000L);
        DestCommand.PurchaseOutcome third129 = cmd.processPurchase(ctx, "central", "Central", "129");
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED, third129.type(),
            "Third call requires fresh confirmation");
        assertClose(3_715.0, ctx.balance, "Third call does not charge");
    }

    private static void testConfirmationParamChangeExpiryAndPlayerIsolation() {
        MutableClock clock = new MutableClock(100_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctxA = FakePurchaseContext.withEmptySlots(PLAYER_A, 5.0, 10_000.0, false, 36);
        FakePurchaseContext ctxB = FakePurchaseContext.withEmptySlots(PLAYER_B, 5.0, 10_000.0, false, 36);

        // Player A initiates /dest central 200
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED,
            cmd.processPurchase(ctxA, "central", "Central", "200").type(), "A asks for central 200");

        // Player B initiating the same command does not confirm A or self
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED,
            cmd.processPurchase(ctxB, "central", "Central", "200").type(), "B has independent confirmation state");

        // Player A changes station -> re-confirmation required
        clock.advance(2_000L);
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED,
            cmd.processPurchase(ctxA, "south", "South", "200").type(), "Different station requires re-confirmation");

        // Player A changes quantity -> re-confirmation required
        clock.advance(2_000L);
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED,
            cmd.processPurchase(ctxA, "south", "South", "250").type(), "Different quantity requires re-confirmation");

        // Advance 30,001 ms -> expired, requires re-confirmation
        clock.advance(30_001L);
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED,
            cmd.processPurchase(ctxA, "south", "South", "250").type(), "Expired (>30s) requires re-confirmation");
        assertClose(10_000.0, ctxA.balance, "Still nothing charged for A");

        // Advance exactly 30,000 ms -> boundary still valid!
        clock.advance(30_000L);
        DestCommand.PurchaseOutcome confirmedA = cmd.processPurchase(ctxA, "south", "South", "250");
        assertEquals(DestCommand.OutcomeType.SUCCESS, confirmedA.type(), "Exactly 30,000 ms still valid");
        assertEquals(250, confirmedA.delivered(), "A receives 250 carts");
        assertClose(8_750.0, ctxA.balance, "A charged 250 * 5 = 1250");

        // Player B's earlier confirmation expired by now (>30s), so B must confirm again
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED,
            cmd.processPurchase(ctxB, "central", "Central", "200").type(), "B's old confirmation expired");
        assertClose(10_000.0, ctxB.balance, "B untouched");
    }

    private static void testFreePlayerSupportsQuantityAndStillConfirmsAbove128() {
        MutableClock clock = new MutableClock(50_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext freeCtx = FakePurchaseContext.withEmptySlots(PLAYER_A, 5.0, 0.0, true, 36);

        // <= 128 immediate, charges 0
        DestCommand.PurchaseOutcome small = cmd.processPurchase(freeCtx, "central", "Central", "16");
        assertEquals(DestCommand.OutcomeType.SUCCESS, small.type(), "Free player gets 16 immediately");
        assertEquals(16, small.delivered(), "16 delivered");
        assertClose(0.0, small.chargedAmount(), "Charged 0");
        assertTrue(small.message().contains("免费"), "Message indicates free");

        // > 128 STILL requires confirmation even for free player
        DestCommand.PurchaseOutcome first = cmd.processPurchase(freeCtx, "central", "Central", "200");
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED, first.type(),
            "Free player still requires confirmation for >128");
        assertTrue(first.message().contains("200") && first.message().contains("免费"),
            "Free confirmation prompt mentions quantity and 免费: " + first.message());
        assertEquals(16, freeCtx.givenTotal, "No carts given before confirm");

        // Confirm within 30s -> succeeds, charges 0
        clock.advance(3_000L);
        DestCommand.PurchaseOutcome confirmed = cmd.processPurchase(freeCtx, "central", "Central", "200");
        assertEquals(DestCommand.OutcomeType.SUCCESS, confirmed.type(), "Free player confirmed");
        assertEquals(200, confirmed.delivered(), "200 delivered");
        assertClose(0.0, confirmed.chargedAmount(), "Charged 0");
        assertEquals(216, freeCtx.givenTotal, "Total 216 carts given");
    }

    private static void testInventoryCapacityTruncationAndStackMerging() {
        // Build a 36-slot inventory:
        // - 33 slots occupied by unrelated items (0 space)
        // - 1 slot with 64 matching bound carts (0 space, already full)
        // - 1 slot with 44 matching bound carts (20 merge space)
        // - 1 empty slot (64 space)
        // Total space = 20 + 64 = 84
        FakeSlot[] slots = new FakeSlot[36];
        for (int i = 0; i < 33; i++) {
            slots[i] = FakeSlot.other();
        }
        slots[33] = FakeSlot.matching(64);
        slots[34] = FakeSlot.matching(44);
        slots[35] = null; // empty slot

        int computedSpace = DestCommand.calculateAvailableSpace(
            slots, 64, FakeSlot::isEmpty, FakeSlot::isMatching, FakeSlot::amount);
        assertEquals(84, computedSpace, "Space = 20 merge + 64 empty = 84");

        MutableClock clock = new MutableClock(1_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = new FakePurchaseContext(PLAYER_A, 5.0, 500.0, false, slots);

        // Request 100 carts -> only 84 fit -> charge 84 * 5 = 420 (NOT 500), deliver 84, undelivered 16
        DestCommand.PurchaseOutcome outcome = cmd.processPurchase(ctx, "central", "Central", "100");
        assertEquals(DestCommand.OutcomeType.SUCCESS, outcome.type(), "Truncated delivery succeeds");
        assertEquals(100L, outcome.requested(), "Requested 100");
        assertEquals(84, outcome.delivered(), "Delivered 84");
        assertEquals(16L, outcome.undelivered(), "Undelivered 16");
        assertClose(420.0, outcome.chargedAmount(), "Charged only for 84 carts (420)");
        assertClose(80.0, ctx.balance, "Balance left 80.0");
        assertEquals(84, ctx.givenTotal, "84 carts added to inventory");
        assertEquals(List.of(64, 20), ctx.givenStacks, "Split into stacks of 64 and 20");
        assertTrue(outcome.message().contains("84") && outcome.message().contains("16"),
            "Message reports delivered and undelivered counts: " + outcome.message());
    }

    private static void testInventoryFullRejectsWithoutCharging() {
        FakeSlot[] fullSlots = new FakeSlot[36];
        for (int i = 0; i < 35; i++) {
            fullSlots[i] = FakeSlot.other();
        }
        fullSlots[35] = FakeSlot.matching(64); // full matching stack -> 0 space

        MutableClock clock = new MutableClock(1_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = new FakePurchaseContext(PLAYER_A, 5.0, 1000.0, false, fullSlots);

        DestCommand.PurchaseOutcome outcome = cmd.processPurchase(ctx, "central", "Central", "10");
        assertEquals(DestCommand.OutcomeType.INVENTORY_FULL, outcome.type(), "Full inventory rejected");
        assertEquals(0, outcome.delivered(), "0 delivered");
        assertClose(0.0, outcome.chargedAmount(), "0 charged");
        assertClose(1000.0, ctx.balance, "Balance untouched");
        assertEquals(0, ctx.chargeCalls, "Economy never charged when inventory full");
        assertEquals(0, ctx.givenTotal, "No carts given");
    }

    private static void testConfirmationCombinedWithInventoryTruncation() {
        // Player has space for 80 carts (1 empty slot + 1 slot with 48 matching carts) and balance 500 (enough for 100 carts)
        FakeSlot[] slots = new FakeSlot[36];
        for (int i = 0; i < 34; i++) {
            slots[i] = FakeSlot.other();
        }
        slots[34] = FakeSlot.matching(48); // +16 space
        slots[35] = FakeSlot.empty();      // +64 space -> total 80

        MutableClock clock = new MutableClock(1_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = new FakePurchaseContext(PLAYER_A, 5.0, 500.0, false, slots);

        // Request 200 (>128): 1st call prompts confirmation with 200 and total 1000
        DestCommand.PurchaseOutcome first = cmd.processPurchase(ctx, "central", "Central", "200");
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED, first.type(), "First call prompts confirmation");
        assertClose(500.0, ctx.balance, "Not charged on confirmation prompt");

        // 2nd call confirms -> truncated to 80 -> charges 80 * 5 = 400 -> succeeds even though balance < 1000!
        clock.advance(2_000L);
        DestCommand.PurchaseOutcome confirmed = cmd.processPurchase(ctx, "central", "Central", "200");
        assertEquals(DestCommand.OutcomeType.SUCCESS, confirmed.type(), "Confirmed & truncated succeeds");
        assertEquals(80, confirmed.delivered(), "Delivered 80");
        assertEquals(120L, confirmed.undelivered(), "Undelivered 120");
        assertClose(400.0, confirmed.chargedAmount(), "Charged only for 80 carts");
        assertClose(100.0, ctx.balance, "Balance is 100.0");

        // Now try again with insufficient balance for the truncated amount (need 80 * 5 = 400, balance = 100)
        FakeSlot[] slots2 = new FakeSlot[36];
        for (int i = 0; i < 34; i++) {
            slots2[i] = FakeSlot.other();
        }
        slots2[34] = FakeSlot.matching(48);
        slots2[35] = FakeSlot.empty();
        FakePurchaseContext poorCtx = new FakePurchaseContext(PLAYER_B, 5.0, 100.0, false, slots2);

        DestCommand.PurchaseOutcome fail = cmd.processPurchase(poorCtx, "central", "Central", "100");
        assertEquals(DestCommand.OutcomeType.CHARGE_FAILED, fail.type(),
            "Insufficient balance for truncated 80 carts rejects whole order");
        assertClose(100.0, poorCtx.balance, "Balance untouched");
        assertEquals(0, poorCtx.givenTotal, "No carts given");
    }

    private static void testTabCompletionQuantitySuggestions() {
        assertEquals(List.of("1", "8", "16", "64", "128"), DestCommand.completeQuantity(""), "Empty prefix returns all");
        assertEquals(List.of("1", "16", "128"), DestCommand.completeQuantity("1"), "Prefix '1'");
        assertEquals(List.of("64"), DestCommand.completeQuantity("6"), "Prefix '6'");
        assertEquals(List.of("128"), DestCommand.completeQuantity("12"), "Prefix '12'");
        assertEquals(List.of(), DestCommand.completeQuantity("9"), "Prefix '9' returns empty");
    }

    private static void testSpeedParsingAndRangeValidation() {
        // Null -> normal cart (no bound speed)
        DestCommand.SpeedParseResult normal = DestCommand.parseSpeed(null);
        assertTrue(normal.valid() && normal.value() == null, "null speed -> normal cart");

        // Valid boundaries & decimals
        assertClose(2.0, DestCommand.parseSpeed("2").value(), "Lower bound 2");
        assertClose(2.0, DestCommand.parseSpeed("2.0").value(), "Lower bound 2.0");
        assertClose(8.0, DestCommand.parseSpeed("8").value(), "Cruise 8");
        assertClose(15.5, DestCommand.parseSpeed("15.5").value(), "Decimal 15.5");
        assertClose(30.0, DestCommand.parseSpeed("30").value(), "Upper bound 30");
        assertClose(30.0, DestCommand.parseSpeed("30.0").value(), "Upper bound 30.0");

        // Invalid speeds rejected without charging or delivering carts
        MutableClock clock = new MutableClock(1_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = FakePurchaseContext.withEmptySlots(PLAYER_A, 5.0, 1000.0, false, 36);

        String[] badSpeeds = {
            "0",
            "-5",
            "-0.5",
            "1",
            "1.99",
            "30.01",
            "31",
            "100",
            "abc",
            "",
            "   ",
            "NaN",
            "Infinity",
            "+10",
            "10d",
            "10f",
            "1e1",
            "10.",
            ".5"
        };
        for (String bad : badSpeeds) {
            DestCommand.PurchaseOutcome out = cmd.processPurchase(ctx, "central", "Central", "1", bad);
            assertEquals(DestCommand.OutcomeType.INVALID_SPEED, out.type(),
                "Speed '" + bad + "' should be rejected as INVALID_SPEED");
            assertEquals(0, out.delivered(), "No carts delivered for speed '" + bad + "'");
        }
        assertClose(1000.0, ctx.balance, "Balance untouched after invalid speeds");
        assertEquals(0, ctx.givenTotal, "No carts given after invalid speeds");
        assertEquals(0, ctx.chargeCalls, "Economy never invoked for invalid speeds");
    }

    private static void testBoundSpeedPricingFastSlowNormal() {
        // Pure unit fare calculations with default cruise=8.0, fare=5.0, fast=2.0, slow=0.5
        assertClose(5.0, EconomyService.calculateUnitFare(5.0, null, 8.0, 2.0, 0.5), "Normal cart = base fare 5");
        assertClose(10.0, EconomyService.calculateUnitFare(5.0, 8.1, 8.0, 2.0, 0.5), "Fast (8.1 > 8) = 10");
        assertClose(10.0, EconomyService.calculateUnitFare(5.0, 20.0, 8.0, 2.0, 0.5), "Fast (20 > 8) = 10");
        assertClose(10.0, EconomyService.calculateUnitFare(5.0, 30.0, 8.0, 2.0, 0.5), "Fast (30 > 8) = 10");
        assertClose(3.0, EconomyService.calculateUnitFare(5.0, 8.0, 8.0, 2.0, 0.5), "Slow (8 <= 8) = ceil(2.5) = 3");
        assertClose(3.0, EconomyService.calculateUnitFare(5.0, 5.0, 8.0, 2.0, 0.5), "Slow (5 <= 8) = ceil(2.5) = 3");
        assertClose(3.0, EconomyService.calculateUnitFare(5.0, 2.0, 8.0, 2.0, 0.5), "Slow (2 <= 8) = ceil(2.5) = 3");

        // Exact ceiling & BigDecimal precision cases
        assertClose(2.0, EconomyService.calculateUnitFare(4.0, 5.0, 8.0, 2.0, 0.5), "Even fare ceil(2.0) = 2");
        assertClose(1.0, EconomyService.calculateUnitFare(1.0, 5.0, 8.0, 2.0, 0.5), "Small fare ceil(0.5) = 1");
        assertClose(3.0, EconomyService.calculateUnitFare(30.0, 5.0, 8.0, 2.0, 0.1), "Exact 30*0.1=3 without float overshoot");
        assertClose(7.5, EconomyService.calculateUnitFare(5.0, 15.0, 8.0, 1.5, 0.5), "Fractional fast multiplier 5*1.5=7.5");
        assertClose(0.0, EconomyService.calculateUnitFare(0.0, 20.0, 8.0, 2.0, 0.5), "Zero base fare = 0");
        assertClose(0.0, EconomyService.calculateUnitFare(5.0, 20.0, 8.0, 0.0, 0.5), "Zero fast multiplier = 0");
        assertClose(0.0, EconomyService.calculateUnitFare(5.0, 5.0, 8.0, 2.0, 0.0), "Zero slow multiplier = 0");

        // Custom cruise speed (12 b/s)
        assertClose(3.0, EconomyService.calculateUnitFare(5.0, 10.0, 12.0, 2.0, 0.5), "10 <= custom cruise 12 -> slow");
        assertClose(3.0, EconomyService.calculateUnitFare(5.0, 12.0, 12.0, 2.0, 0.5), "12 <= custom cruise 12 -> slow");
        assertClose(10.0, EconomyService.calculateUnitFare(5.0, 12.5, 12.0, 2.0, 0.5), "12.5 > custom cruise 12 -> fast");

        // End-to-end DestCommand purchases for normal, fast, and slow carts
        MutableClock clock = new MutableClock(1_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = FakePurchaseContext.withEmptySlots(PLAYER_A, 5.0, 500.0, false, 36);

        // 10 fast carts (speed 20 > 8): 10 * 10 = 100
        DestCommand.PurchaseOutcome fast = cmd.processPurchase(ctx, "central", "Central", "10", "20");
        assertEquals(DestCommand.OutcomeType.SUCCESS, fast.type(), "Fast cart purchase succeeds");
        assertEquals(10, fast.delivered(), "Delivered 10 fast carts");
        assertClose(100.0, fast.chargedAmount(), "Fast carts charged 10 * 10 = 100");
        assertClose(400.0, ctx.balance, "Balance after fast carts = 400");
        assertClose(20.0, ctx.lastGivenSpeed, "Carts bound to speed 20");
        assertTrue(fast.message().contains("20 格/秒"), "Message mentions bound speed: " + fast.message());

        // 10 slow carts (speed 8 <= 8): 10 * ceil(2.5) = 30
        DestCommand.PurchaseOutcome slow = cmd.processPurchase(ctx, "central", "Central", "10", "8");
        assertEquals(DestCommand.OutcomeType.SUCCESS, slow.type(), "Slow cart purchase succeeds");
        assertEquals(10, slow.delivered(), "Delivered 10 slow carts");
        assertClose(30.0, slow.chargedAmount(), "Slow carts charged 10 * 3 = 30");
        assertClose(370.0, ctx.balance, "Balance after slow carts = 370");
        assertClose(8.0, ctx.lastGivenSpeed, "Carts bound to speed 8");

        // Free player with fast speed still pays 0
        FakePurchaseContext freeCtx = FakePurchaseContext.withEmptySlots(PLAYER_B, 5.0, 0.0, true, 36);
        DestCommand.PurchaseOutcome freeFast = cmd.processPurchase(freeCtx, "central", "Central", "5", "30");
        assertEquals(DestCommand.OutcomeType.SUCCESS, freeFast.type(), "Free player gets fast carts");
        assertClose(0.0, freeFast.chargedAmount(), "Free player charged 0");
        assertClose(30.0, freeCtx.lastGivenSpeed, "Free player cart still bound to speed 30");
    }

    private static void testBoundSpeedConfirmationAndInventoryTruncation() {
        // 1 empty slot (64) + 1 matching stack of 48 (+16) = 80 available space
        FakeSlot[] slots = new FakeSlot[36];
        for (int i = 0; i < 34; i++) {
            slots[i] = FakeSlot.other();
        }
        slots[34] = FakeSlot.matching(48);
        slots[35] = FakeSlot.empty();

        MutableClock clock = new MutableClock(10_000L);
        DestCommand cmd = new DestCommand(null, null, null, null, null, clock::now);
        FakePurchaseContext ctx = new FakePurchaseContext(PLAYER_A, 5.0, 1_000.0, false, slots);

        // Request 200 fast carts (speed 20): unit=10, requested total=2000 -> confirmation required
        DestCommand.PurchaseOutcome first = cmd.processPurchase(ctx, "central", "Central", "200", "20");
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED, first.type(), "200 fast carts require confirmation");
        assertTrue(first.message().contains("2000") && first.message().contains("20"),
            "Confirmation prompt includes fast total price (2000) and speed (20): " + first.message());
        assertClose(1_000.0, ctx.balance, "Not charged before confirmation");

        // Changing speed from 20 to 5 requires fresh confirmation with slow total (200 * 3 = 600)
        clock.advance(2_000L);
        DestCommand.PurchaseOutcome changedSpeed = cmd.processPurchase(ctx, "central", "Central", "200", "5");
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED, changedSpeed.type(),
            "Changing speed invalidates pending confirmation");
        assertTrue(changedSpeed.message().contains("600") && changedSpeed.message().contains("5"),
            "New prompt includes slow total price (600) and speed (5): " + changedSpeed.message());

        // Switching to normal cart (null speed) also invalidates confirmation
        clock.advance(2_000L);
        DestCommand.PurchaseOutcome changedToNormal = cmd.processPurchase(ctx, "central", "Central", "200", null);
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED, changedToNormal.type(),
            "Switching from bound speed to normal cart invalidates confirmation");
        assertTrue(changedToNormal.message().contains("1000"),
            "Normal prompt includes normal total (1000): " + changedToNormal.message());

        // Re-initiate and confirm 200 fast carts -> truncated to 80 -> charged 80 * 10 = 800
        clock.advance(2_000L);
        assertEquals(DestCommand.OutcomeType.CONFIRMATION_REQUIRED,
            cmd.processPurchase(ctx, "central", "Central", "200", "20").type(), "Initiate 200 fast carts");
        clock.advance(2_000L);
        DestCommand.PurchaseOutcome confirmed = cmd.processPurchase(ctx, "central", "Central", "200", "20");
        assertEquals(DestCommand.OutcomeType.SUCCESS, confirmed.type(), "Confirmed & truncated fast order succeeds");
        assertEquals(80, confirmed.delivered(), "Delivered 80");
        assertEquals(120L, confirmed.undelivered(), "Undelivered 120");
        assertClose(800.0, confirmed.chargedAmount(), "Charged only for 80 fast carts (80 * 10 = 800)");
        assertClose(200.0, ctx.balance, "Balance left 200.0");
        assertClose(20.0, ctx.lastGivenSpeed, "Delivered carts have bound speed 20");
    }

    private static void testTabCompletionSpeedSuggestions() {
        assertEquals(List.of("5", "8", "15", "20", "30"), DestCommand.completeSpeed(""), "Empty prefix returns all speeds");
        assertEquals(List.of("15"), DestCommand.completeSpeed("1"), "Prefix '1'");
        assertEquals(List.of("20"), DestCommand.completeSpeed("2"), "Prefix '2'");
        assertEquals(List.of("30"), DestCommand.completeSpeed("3"), "Prefix '3'");
        assertEquals(List.of("5"), DestCommand.completeSpeed("5"), "Prefix '5'");
        assertEquals(List.of("8"), DestCommand.completeSpeed("8"), "Prefix '8'");
        assertEquals(List.of(), DestCommand.completeSpeed("9"), "Prefix '9' returns empty");
    }

    // --- Test doubles ------------------------------------------------------------------------

    private static final class MutableClock {
        private long now;

        MutableClock(long initialMs) {
            this.now = initialMs;
        }

        long now() {
            return now;
        }

        void advance(long deltaMs) {
            now += deltaMs;
        }
    }

    private record FakeSlot(boolean isEmpty, boolean isMatching, int amount) {
        static FakeSlot empty() {
            return new FakeSlot(true, false, 0);
        }

        static FakeSlot other() {
            return new FakeSlot(false, false, 1);
        }

        static FakeSlot matching(int amount) {
            return new FakeSlot(false, true, amount);
        }
    }

    private static final class FakePurchaseContext implements DestCommand.PurchaseContext {
        private final UUID playerId;
        private final double baseFare;
        private final double cruiseSpeedBps;
        private final double fastMultiplier;
        private final double slowMultiplier;
        private final boolean free;
        private final FakeSlot[] slots;

        double balance;
        int chargeCalls;
        int givenTotal;
        Double lastGivenSpeed;
        final List<Integer> givenStacks = new ArrayList<>();

        FakePurchaseContext(UUID playerId, double baseFare, double initialBalance, boolean free, FakeSlot[] slots) {
            this(playerId, baseFare, SpeedSettings.DEFAULT_CRUISE_SPEED_BPS,
                EconomyService.DEFAULT_FAST_MULTIPLIER, EconomyService.DEFAULT_SLOW_MULTIPLIER,
                initialBalance, free, slots);
        }

        FakePurchaseContext(UUID playerId, double baseFare, double cruiseSpeedBps,
                            double fastMultiplier, double slowMultiplier,
                            double initialBalance, boolean free, FakeSlot[] slots) {
            this.playerId = playerId;
            this.baseFare = baseFare;
            this.cruiseSpeedBps = cruiseSpeedBps;
            this.fastMultiplier = fastMultiplier;
            this.slowMultiplier = slowMultiplier;
            this.balance = initialBalance;
            this.free = free;
            this.slots = slots;
        }

        static FakePurchaseContext withEmptySlots(UUID playerId, double baseFare, double initialBalance,
                                                  boolean free, int emptyCount) {
            FakeSlot[] slots = new FakeSlot[36];
            for (int i = 0; i < 36; i++) {
                slots[i] = i < emptyCount ? null : FakeSlot.other();
            }
            return new FakePurchaseContext(playerId, baseFare, initialBalance, free, slots);
        }

        @Override
        public UUID playerId() {
            return playerId;
        }

        @Override
        public boolean isFree() {
            return free || baseFare <= 0.0;
        }

        @Override
        public double unitFare() {
            return baseFare;
        }

        @Override
        public double unitFare(Double boundSpeedBps) {
            return EconomyService.calculateUnitFare(
                baseFare, boundSpeedBps, cruiseSpeedBps, fastMultiplier, slowMultiplier);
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
            if (quantity <= 0L) {
                return EconomyService.ChargeResult.failed("数量必须大于 0。");
            }
            double effectiveUnit = unitFare(boundSpeedBps);
            if (isFree() || effectiveUnit <= 0.0) {
                return EconomyService.ChargeResult.free();
            }
            EconomyService.PriceQuote quote = EconomyService.calculateTotalPrice(effectiveUnit, quantity);
            if (!quote.valid()) {
                return EconomyService.ChargeResult.failed("数量过大，总价超出可计算范围。");
            }
            double total = quote.totalAmount();
            if (balance + EPS < total) {
                return EconomyService.ChargeResult.failed("余额不足！购买 " + quantity + " 辆需要 "
                    + formatMoney(total) + "，当前余额 " + formatMoney(balance) + "。");
            }
            balance -= total;
            return EconomyService.ChargeResult.paid(total, formatMoney(total));
        }

        @Override
        public int availableSpace() {
            return DestCommand.calculateAvailableSpace(
                slots, 64, FakeSlot::isEmpty, FakeSlot::isMatching, FakeSlot::amount);
        }

        @Override
        public void giveCarts(int count) {
            giveCarts(count, null);
        }

        @Override
        public void giveCarts(int count, Double boundSpeedBps) {
            givenTotal += count;
            lastGivenSpeed = boundSpeedBps;
            givenStacks.addAll(DestCommand.splitIntoStacks(count, 64));
        }
    }

    // --- Assertions --------------------------------------------------------------------------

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
