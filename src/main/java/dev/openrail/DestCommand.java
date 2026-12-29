package dev.openrail;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.ToIntFunction;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * {@code /dest <station> [quantity] [speed] [route]}: charges {@code unitFare * quantity} and gives the player
 * stackable minecart items bound to that destination, optional straight-track speed (blocks/second), and
 * {@link RouteMode} tier ({@code normal} default / {@code p-direct} / {@code p-nether} / {@code p}
 * (alias {@code portal}) / {@code auto}; legacy {@code overworld}/{@code nether} still parse).
 * Route keywords do not conflict with numeric quantity/speed arguments, so optional forms such as
 * {@code /dest <station> p} and {@code /dest <station> 8 auto} are supported alongside the full form.
 * The requested tier is resolved under the global portal policy (prefer/force) before charging:
 * the ticket, lore and price always follow the tier actually sold.
 */
public final class DestCommand implements TabExecutor {

    static final long CONFIRM_THRESHOLD = 128L;
    static final long CONFIRM_TIMEOUT_MS = 30_000L;
    static final List<String> QUANTITY_SUGGESTIONS = List.of("1", "8", "16", "64", "128");
    static final List<String> SPEED_SUGGESTIONS = List.of("5", "8", "15", "20", "30");

    record QuantityParseResult(boolean valid, long value, String errorMessage) {
        static QuantityParseResult ok(long value) {
            return new QuantityParseResult(true, value, null);
        }

        static QuantityParseResult error(String message) {
            return new QuantityParseResult(false, 0L, message);
        }
    }

    record SpeedParseResult(boolean valid, Double value, String errorMessage) {
        static SpeedParseResult normal() {
            return new SpeedParseResult(true, null, null);
        }

        static SpeedParseResult ok(double value) {
            return new SpeedParseResult(true, value, null);
        }

        static SpeedParseResult error(String message) {
            return new SpeedParseResult(false, null, message);
        }
    }

    record RouteParseResult(boolean valid, RouteMode value, String errorMessage) {
        static RouteParseResult ok(RouteMode mode) {
            return new RouteParseResult(true, mode == null ? RouteMode.NORMAL : mode, null);
        }

        static RouteParseResult error(String message) {
            return new RouteParseResult(false, null, message);
        }
    }

    record TailParseResult(boolean valid, OutcomeType errorType, String errorMessage,
                           long quantity, Double boundSpeedBps, RouteMode routeMode) {
        static TailParseResult ok(long quantity, Double boundSpeedBps, RouteMode routeMode) {
            return new TailParseResult(true, null, null, quantity, boundSpeedBps,
                routeMode == null ? RouteMode.NORMAL : routeMode);
        }

        static TailParseResult error(OutcomeType errorType, String errorMessage) {
            return new TailParseResult(false, errorType, errorMessage, 0L, null, RouteMode.NORMAL);
        }
    }

    record PendingConfirmation(String stationKey, long quantity, Double boundSpeedBps,
                               RouteMode routeMode, long createdAtMs) {
    }

    enum OutcomeType {
        INVALID_QUANTITY,
        INVALID_SPEED,
        INVALID_ROUTE,
        UNREACHABLE_ROUTE,
        PRICE_OVERFLOW,
        CONFIRMATION_REQUIRED,
        INVENTORY_FULL,
        CHARGE_FAILED,
        SUCCESS
    }

    record PurchaseOutcome(OutcomeType type, String message, NamedTextColor color,
                           long requested, int delivered, long undelivered, double chargedAmount) {
    }

    interface PurchaseContext {
        UUID playerId();
        boolean isFree();
        double unitFare();

        default double unitFare(Double boundSpeedBps) {
            return unitFare();
        }

        String formatMoney(double amount);
        EconomyService.ChargeResult charge(long quantity);

        default EconomyService.ChargeResult charge(long quantity, Double boundSpeedBps) {
            return charge(quantity);
        }

        int availableSpace();

        default int availableSpace(Double boundSpeedBps) {
            return availableSpace();
        }

        default int availableSpace(Double boundSpeedBps, RouteMode routeMode) {
            return availableSpace(boundSpeedBps);
        }

        void giveCarts(int count);

        default void giveCarts(int count, Double boundSpeedBps) {
            giveCarts(count);
        }

        default void giveCarts(int count, Double boundSpeedBps, RouteMode routeMode) {
            giveCarts(count, boundSpeedBps);
        }

        /**
         * Resolves the requested tier into the tier actually sold (prefer fallback / force
         * fallback-chain / strict rejection). Default: sell as requested.
         */
        default RouteResolver.Resolution resolveRoute(RouteMode routeMode) {
            RouteMode mode = routeMode == null ? RouteMode.NORMAL : routeMode;
            return RouteResolver.Resolution.ok(mode, mode, mode.isPortalTier(), null);
        }

        /** Unit fare for the actually-sold tier (route pricing + speed stacking). */
        default double unitFare(Double boundSpeedBps, RouteMode actualMode, boolean usesPortal) {
            return unitFare(boundSpeedBps);
        }

        /** Charges for the actually-sold tier. */
        default EconomyService.ChargeResult charge(long quantity, Double boundSpeedBps,
                                                   RouteMode actualMode, boolean usesPortal) {
            return charge(quantity, boundSpeedBps);
        }
    }

    private final DestinationStore store;
    private final StationRegistry stations;
    private final TripPlanner planner;
    private final EconomyService economy;
    private final BoundMinecartItem itemFactory;
    private final SpeedSettings speedSettings;
    private final LongSupplier clock;
    private final Map<UUID, PendingConfirmation> pendingConfirmations = new HashMap<>();

    DestCommand(DestinationStore store, StationRegistry stations, TripPlanner planner,
                EconomyService economy, BoundMinecartItem itemFactory, SpeedSettings speedSettings) {
        this(store, stations, planner, economy, itemFactory, speedSettings, System::currentTimeMillis);
    }

    DestCommand(DestinationStore store, StationRegistry stations, TripPlanner planner,
                EconomyService economy, BoundMinecartItem itemFactory, LongSupplier clock) {
        this(store, stations, planner, economy, itemFactory, null, clock);
    }

    DestCommand(DestinationStore store, StationRegistry stations, TripPlanner planner,
                EconomyService economy, BoundMinecartItem itemFactory, SpeedSettings speedSettings,
                LongSupplier clock) {
        this.store = store;
        this.stations = stations;
        this.planner = planner;
        this.economy = economy;
        this.itemFactory = itemFactory;
        this.speedSettings = speedSettings;
        this.clock = clock;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(Component.text("只有玩家才能使用 /dest 命令。", NamedTextColor.RED));
            return true;
        }
        if (args.length == 0) {
            store.clear(player);
            planner.clear(player);
            pendingConfirmations.remove(player.getUniqueId());
            player.sendMessage(Component.text(
                "已清除当前目的地。用法：/dest <站名> [数量] [速度] [路线(normal/p-direct/p-nether/p/auto)] 购票获取前往该站点的绑定矿车。",
                NamedTextColor.YELLOW));
            return true;
        }
        if (args.length > 4) {
            return false;
        }
        List<Station> matches = stations.named(args[0]);
        if (matches.isEmpty()) {
            player.sendMessage(Component.text("未找到名为「" + args[0] + "」的站点，请使用 /stations 查看站点列表。",
                NamedTextColor.RED));
            return true;
        }
        Station station = matches.getFirst();
        String[] tail = Arrays.copyOfRange(args, 1, args.length);
        PurchaseOutcome outcome = processPurchaseArgs(
            bukkitContext(player, station), station.key(), station.name(), tail);
        player.sendMessage(Component.text(outcome.message(), outcome.color()));
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1) {
            String prefix = DestinationStore.normalize(args[0]);
            return stations.names().stream().filter(n -> n.startsWith(prefix)).toList();
        }
        if (args.length == 2) {
            return completeArg2(args[1]);
        }
        if (args.length == 3) {
            return completeArg3(args[1], args[2]);
        }
        if (args.length == 4) {
            return completeArg4(args[1], args[2], args[3]);
        }
        return List.of();
    }

    static List<String> completeQuantity(String rawPrefix) {
        String prefix = rawPrefix == null ? "" : rawPrefix.trim();
        return QUANTITY_SUGGESTIONS.stream().filter(q -> q.startsWith(prefix)).toList();
    }

    static List<String> completeSpeed(String rawPrefix) {
        String prefix = rawPrefix == null ? "" : rawPrefix.trim();
        return SPEED_SUGGESTIONS.stream().filter(s -> s.startsWith(prefix)).toList();
    }

    static List<String> completeRoute(String rawPrefix) {
        return RouteMode.complete(rawPrefix);
    }

    static List<String> completeArg2(String rawPrefix) {
        List<String> out = new ArrayList<>();
        out.addAll(completeQuantity(rawPrefix));
        out.addAll(completeRoute(rawPrefix));
        return out;
    }

    static List<String> completeArg3(String arg2, String rawPrefix) {
        if (RouteMode.parse(arg2) != null) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        out.addAll(completeSpeed(rawPrefix));
        out.addAll(completeRoute(rawPrefix));
        return out;
    }

    static List<String> completeArg4(String arg2, String arg3, String rawPrefix) {
        if (RouteMode.parse(arg2) != null || RouteMode.parse(arg3) != null) {
            return List.of();
        }
        return completeRoute(rawPrefix);
    }

    static RouteParseResult parseRoute(String raw) {
        if (raw == null) {
            return RouteParseResult.ok(RouteMode.NORMAL);
        }
        RouteMode parsed = RouteMode.parse(raw);
        if (parsed == null) {
            return RouteParseResult.error("路线「" + raw + "」无效，仅支持 " + RouteMode.IDS_TEXT + "。");
        }
        return RouteParseResult.ok(parsed);
    }

    /**
     * Parses optional tail arguments after station name: {@code [quantity] [speed] [route]}.
     * Route keywords (the five tiers and their aliases) never conflict with numeric
     * quantities or speeds, so {@code [route]}, {@code [quantity, route]}, and {@code [quantity, speed, route]}
     * are all accepted cleanly.
     */
    static TailParseResult parseTailArgs(String... tailArgs) {
        if (tailArgs == null || tailArgs.length == 0) {
            return TailParseResult.ok(1L, null, RouteMode.NORMAL);
        }
        if (tailArgs.length == 1) {
            String a = tailArgs[0];
            if (a == null) {
                return TailParseResult.ok(1L, null, RouteMode.NORMAL);
            }
            RouteMode asRoute = RouteMode.parse(a);
            if (asRoute != null) {
                return TailParseResult.ok(1L, null, asRoute);
            }
            QuantityParseResult q = parseQuantity(a);
            if (!q.valid()) {
                return TailParseResult.error(OutcomeType.INVALID_QUANTITY, q.errorMessage());
            }
            return TailParseResult.ok(q.value(), null, RouteMode.NORMAL);
        }
        if (tailArgs.length == 2) {
            String a = tailArgs[0];
            String b = tailArgs[1];
            if (RouteMode.parse(a) != null) {
                return TailParseResult.error(OutcomeType.INVALID_ROUTE,
                    "路线参数必须放在最后，用法：/dest <站名> [数量] [速度] [路线(normal/p-direct/p-nether/p/auto)]。");
            }
            QuantityParseResult q = parseQuantity(a);
            if (!q.valid()) {
                return TailParseResult.error(OutcomeType.INVALID_QUANTITY, q.errorMessage());
            }
            if (b == null) {
                return TailParseResult.ok(q.value(), null, RouteMode.NORMAL);
            }
            RouteMode asRoute = RouteMode.parse(b);
            if (asRoute != null) {
                return TailParseResult.ok(q.value(), null, asRoute);
            }
            SpeedParseResult sp = parseSpeed(b);
            if (!sp.valid()) {
                return TailParseResult.error(OutcomeType.INVALID_SPEED, sp.errorMessage());
            }
            return TailParseResult.ok(q.value(), sp.value(), RouteMode.NORMAL);
        }
        if (tailArgs.length == 3) {
            String a = tailArgs[0];
            String b = tailArgs[1];
            String c = tailArgs[2];
            if (RouteMode.parse(a) != null || RouteMode.parse(b) != null) {
                return TailParseResult.error(OutcomeType.INVALID_ROUTE,
                    "路线参数必须放在最后，用法：/dest <站名> [数量] [速度] [路线(normal/p-direct/p-nether/p/auto)]。");
            }
            QuantityParseResult q = parseQuantity(a);
            if (!q.valid()) {
                return TailParseResult.error(OutcomeType.INVALID_QUANTITY, q.errorMessage());
            }
            SpeedParseResult sp = parseSpeed(b);
            if (!sp.valid()) {
                return TailParseResult.error(OutcomeType.INVALID_SPEED, sp.errorMessage());
            }
            RouteParseResult r = parseRoute(c);
            if (!r.valid()) {
                return TailParseResult.error(OutcomeType.INVALID_ROUTE, r.errorMessage());
            }
            return TailParseResult.ok(q.value(), sp.value(), r.value());
        }
        return TailParseResult.error(OutcomeType.INVALID_ROUTE,
            "参数过多，用法：/dest <站名> [数量] [速度] [路线(normal/p-direct/p-nether/p/auto)]。");
    }

    static SpeedParseResult parseSpeed(String raw) {
        if (raw == null) {
            return SpeedParseResult.normal();
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return SpeedParseResult.error("速度无效，请输入 2–30 之间的速度（格/秒）。");
        }
        if (!isValidDecimalLiteral(s)) {
            return SpeedParseResult.error("速度「" + raw + "」不是有效数字，请输入 2–30 之间的速度（格/秒）。");
        }
        double value;
        try {
            value = Double.parseDouble(s);
        } catch (NumberFormatException e) {
            return SpeedParseResult.error("速度「" + raw + "」不是有效数字，请输入 2–30 之间的速度（格/秒）。");
        }
        if (!Double.isFinite(value)
            || value < SpeedSettings.MIN_BOUND_SPEED_BPS
            || value > SpeedSettings.MAX_BOUND_SPEED_BPS) {
            return SpeedParseResult.error("速度超出范围，请输入 "
                + BoundMinecartItem.formatSpeed(SpeedSettings.MIN_BOUND_SPEED_BPS) + "–"
                + BoundMinecartItem.formatSpeed(SpeedSettings.MAX_BOUND_SPEED_BPS) + " 格/秒之间的速度。");
        }
        return SpeedParseResult.ok(value);
    }

    private static boolean isValidDecimalLiteral(String s) {
        int i = 0;
        int len = s.length();
        if (len == 0) {
            return false;
        }
        if (s.charAt(0) == '-') {
            i = 1;
            if (i >= len) {
                return false;
            }
        }
        int intDigits = 0;
        while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            intDigits++;
            i++;
        }
        if (intDigits == 0) {
            return false;
        }
        if (i == len) {
            return true;
        }
        if (s.charAt(i) != '.') {
            return false;
        }
        i++;
        int fracDigits = 0;
        while (i < len && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
            fracDigits++;
            i++;
        }
        return fracDigits > 0 && i == len;
    }

    static QuantityParseResult parseQuantity(String raw) {
        if (raw == null) {
            return QuantityParseResult.ok(1L);
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return QuantityParseResult.error("数量无效，请输入大于 0 的整数。");
        }
        if (s.startsWith("-")) {
            if (s.length() > 1 && isAllAsciiDigits(s, 1)) {
                return QuantityParseResult.error("数量必须大于 0。");
            }
            return QuantityParseResult.error("数量「" + raw + "」不是有效的正整数。");
        }
        if (!isAllAsciiDigits(s, 0)) {
            return QuantityParseResult.error("数量「" + raw + "」不是有效的正整数。");
        }
        long value;
        try {
            value = Long.parseLong(s);
        } catch (NumberFormatException e) {
            return QuantityParseResult.error("数量「" + raw + "」过大，超出支持范围。");
        }
        if (value <= 0L) {
            return QuantityParseResult.error("数量必须大于 0。");
        }
        return QuantityParseResult.ok(value);
    }

    private static boolean isAllAsciiDigits(String s, int startIndex) {
        if (startIndex >= s.length()) {
            return false;
        }
        for (int i = startIndex; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    PurchaseOutcome processPurchase(PurchaseContext ctx, String stationKey, String stationName, String quantityArg) {
        return processPurchase(ctx, stationKey, stationName, quantityArg, null, null);
    }

    PurchaseOutcome processPurchase(PurchaseContext ctx, String stationKey, String stationName,
                                    String quantityArg, String speedArg) {
        return processPurchase(ctx, stationKey, stationName, quantityArg, speedArg, null);
    }

    PurchaseOutcome processPurchase(PurchaseContext ctx, String stationKey, String stationName,
                                    String quantityArg, String speedArg, String routeArg) {
        QuantityParseResult parsed = parseQuantity(quantityArg);
        if (!parsed.valid()) {
            return new PurchaseOutcome(
                OutcomeType.INVALID_QUANTITY, parsed.errorMessage(), NamedTextColor.RED, 0L, 0, 0L, 0.0);
        }
        SpeedParseResult parsedSpeed = parseSpeed(speedArg);
        if (!parsedSpeed.valid()) {
            return new PurchaseOutcome(
                OutcomeType.INVALID_SPEED, parsedSpeed.errorMessage(), NamedTextColor.RED, 0L, 0, 0L, 0.0);
        }
        RouteParseResult parsedRoute = parseRoute(routeArg);
        if (!parsedRoute.valid()) {
            return new PurchaseOutcome(
                OutcomeType.INVALID_ROUTE, parsedRoute.errorMessage(), NamedTextColor.RED, 0L, 0, 0L, 0.0);
        }
        return executePurchase(ctx, stationKey, stationName, parsed.value(), parsedSpeed.value(), parsedRoute.value());
    }

    PurchaseOutcome processPurchaseArgs(PurchaseContext ctx, String stationKey, String stationName, String... tailArgs) {
        TailParseResult parsed = parseTailArgs(tailArgs);
        if (!parsed.valid()) {
            return new PurchaseOutcome(
                parsed.errorType(), parsed.errorMessage(), NamedTextColor.RED, 0L, 0, 0L, 0.0);
        }
        return executePurchase(ctx, stationKey, stationName, parsed.quantity(), parsed.boundSpeedBps(), parsed.routeMode());
    }

    private PurchaseOutcome executePurchase(PurchaseContext ctx, String stationKey, String stationName,
                                            long quantity, Double boundSpeed, RouteMode routeMode) {
        RouteMode requestedMode = routeMode == null ? RouteMode.NORMAL : routeMode;
        RouteResolver.Resolution resolution = ctx.resolveRoute(requestedMode);
        if (resolution == null || !resolution.ok()) {
            return new PurchaseOutcome(
                OutcomeType.UNREACHABLE_ROUTE,
                resolution == null ? "无法通过轨道到达目的地「" + stationName + "」，未扣费。"
                    : resolution.errorMessage(),
                NamedTextColor.RED, quantity, 0, quantity, 0.0);
        }
        RouteMode mode = resolution.actualMode();
        String routeNotice = resolution.notice();

        String normalizedKey = DestinationStore.normalize(stationKey);
        double unitFare = ctx.unitFare(boundSpeed, mode, resolution.usesPortal());
        boolean free = ctx.isFree() || !Double.isFinite(unitFare) || unitFare <= 0.0;

        EconomyService.PriceQuote requestedQuote = free
            ? EconomyService.PriceQuote.freeQuote()
            : EconomyService.calculateTotalPrice(unitFare, quantity);
        if (!requestedQuote.valid()) {
            return new PurchaseOutcome(
                OutcomeType.PRICE_OVERFLOW, "数量过大，总价超出可计算范围。", NamedTextColor.RED,
                quantity, 0, quantity, 0.0);
        }

        String speedStr = boundSpeed == null ? null : BoundMinecartItem.formatSpeed(boundSpeed);
        String routeSuffix = requestedMode == RouteMode.NORMAL ? "" : " " + requestedMode.id();
        String routeInfo = mode == RouteMode.NORMAL && !resolution.downgraded()
            ? "" : "路线：" + mode.displayName() + "（" + mode.id() + "）";

        if (quantity > CONFIRM_THRESHOLD) {
            long now = clock.getAsLong();
            PendingConfirmation pending = pendingConfirmations.get(ctx.playerId());
            boolean confirmed = pending != null
                && pending.stationKey().equals(normalizedKey)
                && pending.quantity() == quantity
                && Objects.equals(pending.boundSpeedBps(), boundSpeed)
                && pending.routeMode() == requestedMode
                && (now - pending.createdAtMs()) >= 0L
                && (now - pending.createdAtMs()) <= CONFIRM_TIMEOUT_MS;
            if (!confirmed) {
                pendingConfirmations.put(ctx.playerId(),
                    new PendingConfirmation(normalizedKey, quantity, boundSpeed, requestedMode, now));
                String repeatCmd = (speedStr == null
                    ? "/dest " + stationName + " " + quantity
                    : "/dest " + stationName + " " + quantity + " " + speedStr) + routeSuffix;
                StringBuilder details = new StringBuilder();
                if (speedStr != null) {
                    details.append("速度 ").append(speedStr).append(" 格/秒");
                }
                if (!routeInfo.isEmpty()) {
                    if (!details.isEmpty()) {
                        details.append("，");
                    }
                    details.append(routeInfo);
                }
                String detailTag = details.isEmpty() ? "" : "（" + details + "）";
                String prompt;
                if (free) {
                    String freeDetails = details.isEmpty() ? "（免费）" : "（" + details + "，免费）";
                    prompt = "即将领取 " + quantity + " 辆前往「" + stationName + "」的绑定矿车" + freeDetails
                        + "。请在 30 秒内再次输入 " + repeatCmd + " 确认。";
                } else {
                    prompt = "即将购买 " + quantity + " 辆前往「" + stationName + "」的绑定矿车" + detailTag
                        + "，总价 " + ctx.formatMoney(requestedQuote.totalAmount())
                        + "。请在 30 秒内再次输入 " + repeatCmd + " 确认。";
                }
                if (routeNotice != null) {
                    prompt = routeNotice + prompt;
                }
                return new PurchaseOutcome(
                    OutcomeType.CONFIRMATION_REQUIRED, prompt, NamedTextColor.YELLOW,
                    quantity, 0, quantity, 0.0);
            }
            pendingConfirmations.remove(ctx.playerId());
        } else {
            pendingConfirmations.remove(ctx.playerId());
        }

        int space = Math.max(0, ctx.availableSpace(boundSpeed, mode));
        if (space == 0) {
            return new PurchaseOutcome(
                OutcomeType.INVENTORY_FULL,
                "背包已满，无法装下前往「" + stationName + "」的矿车，未扣费。",
                NamedTextColor.RED, quantity, 0, quantity, 0.0);
        }

        int deliverable = (int) Math.min(quantity, (long) space);
        long undelivered = quantity - deliverable;

        EconomyService.ChargeResult charge = ctx.charge(deliverable, boundSpeed, mode, resolution.usesPortal());
        if (!charge.success()) {
            return new PurchaseOutcome(
                OutcomeType.CHARGE_FAILED, charge.failureMessage(), NamedTextColor.RED,
                quantity, 0, quantity, 0.0);
        }

        ctx.giveCarts(deliverable, boundSpeed, mode);

        String speedTag = speedStr == null ? "" : "（速度 " + speedStr + " 格/秒）";
        String routeTag = mode == RouteMode.NORMAL && !resolution.downgraded()
            ? "" : "（路线：" + mode.displayName() + "（" + mode.id() + "））";
        String priceText = charge.amount() > 0.0 ? "（已扣票价 " + charge.formattedAmount() + "）" : "（免费）";
        String message;
        if (undelivered > 0L) {
            message = "已获得 " + deliverable + " 辆「矿车 → " + stationName + "」" + speedTag + routeTag + priceText
                + "。背包空间不足，未发放 " + undelivered + " 辆（未扣费）。";
        } else if (deliverable == 1) {
            message = "已获得「矿车 → " + stationName + "」" + speedTag + routeTag + priceText + "。";
        } else {
            message = "已获得 " + deliverable + " 辆「矿车 → " + stationName + "」" + speedTag + routeTag + priceText + "。";
        }
        if (routeNotice != null) {
            message = routeNotice + message;
        }
        return new PurchaseOutcome(
            OutcomeType.SUCCESS, message, NamedTextColor.GREEN,
            quantity, deliverable, undelivered, charge.amount());
    }

    static <T> int calculateAvailableSpace(T[] slots, int maxStackSize,
                                           Predicate<T> isEmpty,
                                           Predicate<T> isMatching,
                                           ToIntFunction<T> amountOf) {
        if (slots == null) {
            return 0;
        }
        int maxStack = Math.max(1, maxStackSize);
        int space = 0;
        for (T slot : slots) {
            if (slot == null || isEmpty.test(slot)) {
                space += maxStack;
            } else if (isMatching.test(slot)) {
                space += Math.max(0, maxStack - amountOf.applyAsInt(slot));
            }
        }
        return space;
    }

    static int calculateAvailableSpace(ItemStack[] storageContents, ItemStack template) {
        if (storageContents == null || template == null) {
            return 0;
        }
        int maxStack = Math.max(1, template.getMaxStackSize());
        return calculateAvailableSpace(
            storageContents,
            maxStack,
            slot -> slot.getType().isAir() || slot.getAmount() <= 0,
            slot -> slot.isSimilar(template),
            ItemStack::getAmount
        );
    }

    static List<Integer> splitIntoStacks(int total, int maxStackSize) {
        int maxStack = Math.max(1, maxStackSize);
        List<Integer> stacks = new ArrayList<>();
        int remaining = total;
        while (remaining > 0) {
            int chunk = Math.min(remaining, maxStack);
            stacks.add(chunk);
            remaining -= chunk;
        }
        return stacks;
    }

    private double cruiseSpeedBps() {
        return speedSettings == null ? SpeedSettings.DEFAULT_CRUISE_SPEED_BPS : speedSettings.cruiseSpeedBps();
    }

    private PurchaseContext bukkitContext(Player player, Station station) {
        return new PurchaseContext() {
            private ItemStack template;
            private Double templateSpeed;
            private RouteMode templateRoute;
            private boolean hasTemplate;

            private ItemStack template(Double boundSpeedBps, RouteMode routeMode) {
                RouteMode mode = routeMode == null ? RouteMode.NORMAL : routeMode;
                if (!hasTemplate || !Objects.equals(templateSpeed, boundSpeedBps) || templateRoute != mode) {
                    template = itemFactory.create(station.key(), station.name(), player.getUniqueId(), boundSpeedBps, mode);
                    templateSpeed = boundSpeedBps;
                    templateRoute = mode;
                    hasTemplate = true;
                }
                return template;
            }

            @Override
            public UUID playerId() {
                return player.getUniqueId();
            }

            @Override
            public boolean isFree() {
                return economy.isFree(player, false);
            }

            @Override
            public double unitFare() {
                return economy.fare();
            }

            @Override
            public double unitFare(Double boundSpeedBps) {
                return economy.unitFare(boundSpeedBps, cruiseSpeedBps());
            }

            @Override
            public double unitFare(Double boundSpeedBps, RouteMode actualMode, boolean usesPortal) {
                return economy.unitFare(boundSpeedBps, cruiseSpeedBps(), actualMode, usesPortal);
            }

            @Override
            public String formatMoney(double amount) {
                return economy.format(amount);
            }

            @Override
            public EconomyService.ChargeResult charge(long quantity) {
                return charge(quantity, null);
            }

            @Override
            public EconomyService.ChargeResult charge(long quantity, Double boundSpeedBps) {
                return economy.charge(player, false, quantity, unitFare(boundSpeedBps));
            }

            @Override
            public EconomyService.ChargeResult charge(long quantity, Double boundSpeedBps,
                                                      RouteMode actualMode, boolean usesPortal) {
                return economy.charge(player, false, quantity,
                    unitFare(boundSpeedBps, actualMode, usesPortal));
            }

            @Override
            public int availableSpace() {
                return availableSpace(null, RouteMode.NORMAL);
            }

            @Override
            public int availableSpace(Double boundSpeedBps) {
                return availableSpace(boundSpeedBps, RouteMode.NORMAL);
            }

            @Override
            public int availableSpace(Double boundSpeedBps, RouteMode routeMode) {
                return calculateAvailableSpace(
                    player.getInventory().getStorageContents(), template(boundSpeedBps, routeMode));
            }

            @Override
            public void giveCarts(int count) {
                giveCarts(count, null, RouteMode.NORMAL);
            }

            @Override
            public void giveCarts(int count, Double boundSpeedBps) {
                giveCarts(count, boundSpeedBps, RouteMode.NORMAL);
            }

            @Override
            public void giveCarts(int count, Double boundSpeedBps, RouteMode routeMode) {
                if (count <= 0) {
                    return;
                }
                ItemStack proto = template(boundSpeedBps, routeMode);
                int maxStack = Math.max(1, proto.getMaxStackSize());
                for (int stackSize : splitIntoStacks(count, maxStack)) {
                    ItemStack stack = proto.clone();
                    stack.setAmount(stackSize);
                    player.getInventory().addItem(stack);
                }
            }

            @Override
            public RouteResolver.Resolution resolveRoute(RouteMode routeMode) {
                RouteMode mode = routeMode == null ? RouteMode.NORMAL : routeMode;
                if (planner == null) {
                    return RouteResolver.Resolution.ok(mode, mode, mode.isPortalTier(), null);
                }
                return RouteResolver.resolve(mode, planner.routingSettings(),
                    tier -> planner.probeRouteForPurchase(player.getLocation(), station.key(), tier),
                    station.name());
            }
        };
    }
}
