package dev.openrail;

import java.util.List;
import java.util.Optional;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;

/**
 * A fixed-destination ticket sign ({@code [dest]}), which can be placed on walls or stands near a station.
 *
 * <pre>
 * Line 1: [dest]                    (case-insensitive)
 * Line 2: destination name          (station name)
 * Line 3: [free] [speed]            (optional; blank, "free", bound speed 2-30 b/s, or both e.g. "free 30")
 * Line 4: normal | p-direct | p-nether | p | auto (optional, case-insensitive; blank defaults to
 *         normal; legacy overworld/nether and the portal alias also parse)
 * </pre>
 */
public record DestSign(String destination, boolean free, Double boundSpeedBps, RouteMode routeMode) {

    public static final String HEADER = "[dest]";
    public static final String FREE_TAG = "free";

    public DestSign {
        routeMode = routeMode == null ? RouteMode.NORMAL : routeMode;
        boundSpeedBps = SpeedSettings.isValidBoundSpeed(boundSpeedBps) ? boundSpeedBps : null;
    }

    public DestSign(String destination, boolean free) {
        this(destination, free, null, RouteMode.NORMAL);
    }

    public DestSign(String destination, boolean free, RouteMode routeMode) {
        this(destination, free, null, routeMode);
    }

    public record OptionsLineResult(boolean valid, boolean free, Double boundSpeedBps,
                                    String raw, String errorMessage) {
        static OptionsLineResult ok(boolean free, Double boundSpeedBps, String raw) {
            return new OptionsLineResult(true, free, boundSpeedBps, raw, null);
        }

        static OptionsLineResult invalid(boolean free, String raw, String errorMessage) {
            return new OptionsLineResult(false, free, null, raw, errorMessage);
        }
    }

    public record RouteLineResult(boolean valid, RouteMode mode, String raw) {
        static RouteLineResult ok(RouteMode mode, String raw) {
            return new RouteLineResult(true, mode, raw);
        }

        static RouteLineResult invalid(String raw) {
            return new RouteLineResult(false, null, raw);
        }
    }

    public record ReadResult(
        boolean isDestSign,
        DestSign sign,
        boolean invalidDestination,
        String invalidOptionsRaw,
        String optionsErrorMessage,
        String invalidRouteRaw,
        String rawDestination,
        boolean rawFree,
        Double rawBoundSpeedBps,
        RouteMode rawRouteMode,
        Side signSide
    ) {
        static ReadResult notDestSign() {
            return new ReadResult(false, null, false, null, null, null, "", false, null, RouteMode.NORMAL, null);
        }

        ReadResult withSide(Side side) {
            return new ReadResult(isDestSign, sign, invalidDestination, invalidOptionsRaw, optionsErrorMessage,
                invalidRouteRaw, rawDestination, rawFree, rawBoundSpeedBps, rawRouteMode, side);
        }
    }

    public String destinationKey() {
        return DestinationStore.normalize(destination);
    }

    public static boolean isHeader(String line) {
        return line != null && DestinationStore.normalize(line).equals(HEADER);
    }

    public static boolean isFreeTag(String line) {
        return line != null && DestinationStore.normalize(line).equals(FREE_TAG);
    }

    /**
     * Parses line 3 as optional {@code free} flag and/or bound speed (2–30 b/s), in any order
     * (e.g. blank, {@code "free"}, {@code "30"}, {@code "free 30"}, {@code "30 free"}).
     * Invalid tokens, duplicates, or out-of-range speeds return {@code valid = false} with a Chinese error message,
     * while still reporting {@code free = true} if a {@code free} token was present (for permission checks).
     */
    public static OptionsLineResult parseOptionsLine(String line) {
        if (line == null || line.trim().isEmpty()) {
            return OptionsLineResult.ok(false, null, "");
        }
        String trimmed = line.trim();
        String[] tokens = trimmed.split("\\s+");
        boolean sawFree = false;
        Double speed = null;
        String firstError = null;
        for (String token : tokens) {
            if (DestinationStore.normalize(token).equals(FREE_TAG)) {
                if (sawFree && firstError == null) {
                    firstError = "重复填写了 free，第三行仅支持留空、free、绑定速度（2–30 格/秒）或组合写法（如 \"free 30\"）。";
                }
                sawFree = true;
                continue;
            }
            DestCommand.SpeedParseResult parsedSpeed = DestCommand.parseSpeed(token);
            if (parsedSpeed.valid() && parsedSpeed.value() != null) {
                if (speed != null && firstError == null) {
                    firstError = "重复填写了速度值，第三行仅支持一个绑定速度（2–30 格/秒）。";
                } else if (speed == null) {
                    speed = parsedSpeed.value();
                }
                continue;
            }
            if (firstError == null) {
                if (isDecimalOutOfRange(token)) {
                    firstError = "绑定速度「" + token + "」超出范围，请输入 "
                        + BoundMinecartItem.formatSpeed(SpeedSettings.MIN_BOUND_SPEED_BPS) + "–"
                        + BoundMinecartItem.formatSpeed(SpeedSettings.MAX_BOUND_SPEED_BPS) + " 格/秒之间的速度。";
                } else {
                    firstError = "无法识别「" + token + "」，第三行仅支持留空、free、绑定速度（2–30 格/秒）或组合写法（如 \"free 30\"）。";
                }
            }
        }
        if (firstError != null) {
            return OptionsLineResult.invalid(sawFree, trimmed, firstError);
        }
        return OptionsLineResult.ok(sawFree, speed, trimmed);
    }

    private static boolean isDecimalOutOfRange(String token) {
        if (token == null || token.isEmpty()) {
            return false;
        }
        int i = 0;
        int len = token.length();
        if (token.charAt(0) == '-') {
            i = 1;
            if (i >= len) {
                return false;
            }
        }
        int intDigits = 0;
        while (i < len && token.charAt(i) >= '0' && token.charAt(i) <= '9') {
            intDigits++;
            i++;
        }
        if (intDigits == 0) {
            return false;
        }
        if (i < len) {
            if (token.charAt(i) != '.') {
                return false;
            }
            i++;
            int fracDigits = 0;
            while (i < len && token.charAt(i) >= '0' && token.charAt(i) <= '9') {
                fracDigits++;
                i++;
            }
            if (fracDigits == 0 || i != len) {
                return false;
            }
        }
        try {
            double v = Double.parseDouble(token);
            return Double.isFinite(v)
                && (v < SpeedSettings.MIN_BOUND_SPEED_BPS || v > SpeedSettings.MAX_BOUND_SPEED_BPS);
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** Formats canonical line 3 text for {@code free} and optional {@code boundSpeedBps}. */
    public static String formatOptionsLine(boolean free, Double boundSpeedBps) {
        boolean hasSpeed = SpeedSettings.isValidBoundSpeed(boundSpeedBps);
        if (free && hasSpeed) {
            return FREE_TAG + " " + BoundMinecartItem.formatSpeed(boundSpeedBps);
        }
        if (free) {
            return FREE_TAG;
        }
        if (hasSpeed) {
            return BoundMinecartItem.formatSpeed(boundSpeedBps);
        }
        return "";
    }

    /** Formats all four canonical sign lines for writing back to a {@code [dest]} sign face. */
    public static List<String> formatLines(String destination, boolean free, Double boundSpeedBps,
                                           RouteMode routeMode) {
        String dest = destination == null ? "" : destination.trim();
        String options = formatOptionsLine(free, boundSpeedBps);
        String route = (routeMode == null ? RouteMode.NORMAL : routeMode).id();
        return List.of(HEADER, dest, options, route);
    }

    /** Writes all four canonical lines to the specified face of a sign block state and updates the block. */
    public static boolean writeToSign(Sign sign, Side targetSide, String destination,
                                      boolean free, Double boundSpeedBps, RouteMode routeMode) {
        if (sign == null) {
            return false;
        }
        Side side = targetSide == Side.BACK ? Side.BACK : Side.FRONT;
        List<String> lines = formatLines(destination, free, boundSpeedBps, routeMode);
        SignSide signSide = sign.getSide(side);
        for (int i = 0; i < 4; i++) {
            signSide.line(i, Component.text(lines.get(i)));
        }
        return sign.update(true, false);
    }

    /** Parses line 4 as a route mode: blank defaults to {@link RouteMode#NORMAL}; invalid text fails. */
    public static RouteLineResult parseRouteLine(String line) {
        if (line == null || line.trim().isEmpty()) {
            return RouteLineResult.ok(RouteMode.NORMAL, "");
        }
        String trimmed = line.trim();
        RouteMode parsed = RouteMode.parse(trimmed);
        return parsed != null ? RouteLineResult.ok(parsed, trimmed) : RouteLineResult.invalid(trimmed);
    }

    public static ReadResult parseResult(List<String> lines) {
        if (lines == null || lines.isEmpty() || !isHeader(lines.getFirst())) {
            return ReadResult.notDestSign();
        }
        String dest = lines.size() > 1 && lines.get(1) != null ? lines.get(1).trim() : "";
        boolean destInvalid = dest.isEmpty() || StationSign.validate(dest) != null;

        String optionsRaw = lines.size() > 2 ? lines.get(2) : "";
        OptionsLineResult options = parseOptionsLine(optionsRaw);

        String routeRaw = lines.size() > 3 ? lines.get(3) : "";
        RouteLineResult route = parseRouteLine(routeRaw);

        String rawDest = destInvalid ? "" : dest;
        RouteMode rawRoute = route.valid() ? route.mode() : RouteMode.NORMAL;

        if (destInvalid) {
            return new ReadResult(true, null, true,
                options.valid() ? null : options.raw(),
                options.valid() ? null : options.errorMessage(),
                route.valid() ? null : route.raw(),
                rawDest, options.free(), options.boundSpeedBps(), rawRoute, null);
        }
        if (!options.valid()) {
            return new ReadResult(true, null, false,
                options.raw(), options.errorMessage(),
                route.valid() ? null : route.raw(),
                rawDest, options.free(), null, rawRoute, null);
        }
        if (!route.valid()) {
            return new ReadResult(true, null, false,
                null, null,
                route.raw(),
                rawDest, options.free(), options.boundSpeedBps(), rawRoute, null);
        }
        DestSign parsed = new DestSign(dest, options.free(), options.boundSpeedBps(), route.mode());
        return new ReadResult(true, parsed, false, null, null, null,
            parsed.destination(), parsed.free(), parsed.boundSpeedBps(), parsed.routeMode(), null);
    }

    public static Optional<DestSign> parse(List<String> lines) {
        ReadResult res = parseResult(lines);
        return res.sign() == null ? Optional.empty() : Optional.of(res.sign());
    }

    public static ReadResult parseComponentsResult(List<Component> lines) {
        PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
        return parseResult(lines.stream().map(plain::serialize).toList());
    }

    public static Optional<DestSign> parseComponents(List<Component> lines) {
        ReadResult res = parseComponentsResult(lines);
        return res.sign() == null ? Optional.empty() : Optional.of(res.sign());
    }

    /** Reads a [dest] sign from a block, checking the front side first and then the back. */
    public static Optional<DestSign> read(Block block) {
        ReadResult res = readResult(block);
        return res.sign() == null ? Optional.empty() : Optional.of(res.sign());
    }

    /** Reads a [dest] sign from a block while preserving line diagnostics and matched face side. */
    public static ReadResult readResult(Block block) {
        return readResult(block, Side.FRONT);
    }

    /**
     * Reads a [dest] sign from a block, checking {@code preferredSide} first and falling back to the opposite face.
     */
    public static ReadResult readResult(Block block, Side preferredSide) {
        BlockState state = block.getState(false);
        if (!(state instanceof Sign sign)) {
            return ReadResult.notDestSign();
        }
        Side first = preferredSide == Side.BACK ? Side.BACK : Side.FRONT;
        Side second = first == Side.FRONT ? Side.BACK : Side.FRONT;
        ReadResult primary = parseComponentsResult(sign.getSide(first).lines());
        if (primary.isDestSign()) {
            return primary.withSide(first);
        }
        ReadResult secondary = parseComponentsResult(sign.getSide(second).lines());
        if (secondary.isDestSign()) {
            return secondary.withSide(second);
        }
        return ReadResult.notDestSign();
    }
}
