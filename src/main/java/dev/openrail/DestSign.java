package dev.openrail;

import java.util.List;
import java.util.Optional;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;

/**
 * A fixed-destination ticket sign ({@code [dest]}), which can be placed on walls or stands near a station.
 *
 * <pre>
 * Line 1: [dest]                    (case-insensitive)
 * Line 2: destination name          (station name)
 * Line 3: free                      (optional, case-insensitive; makes this sign free of charge)
 * Line 4: normal | p-direct | p-nether | p | auto (optional, case-insensitive; blank defaults to
 *         normal; legacy overworld/nether and the portal alias also parse)
 * </pre>
 */
public record DestSign(String destination, boolean free, RouteMode routeMode) {

    public static final String HEADER = "[dest]";
    public static final String FREE_TAG = "free";

    public DestSign {
        routeMode = routeMode == null ? RouteMode.NORMAL : routeMode;
    }

    public DestSign(String destination, boolean free) {
        this(destination, free, RouteMode.NORMAL);
    }

    public record RouteLineResult(boolean valid, RouteMode mode, String raw) {
        static RouteLineResult ok(RouteMode mode, String raw) {
            return new RouteLineResult(true, mode, raw);
        }

        static RouteLineResult invalid(String raw) {
            return new RouteLineResult(false, null, raw);
        }
    }

    public record ReadResult(boolean isDestSign, DestSign sign, String invalidRouteRaw) {
        static ReadResult notDestSign() {
            return new ReadResult(false, null, null);
        }

        static ReadResult valid(DestSign sign) {
            return new ReadResult(true, sign, null);
        }

        static ReadResult invalidRoute(String raw) {
            return new ReadResult(true, null, raw);
        }

        static ReadResult invalidDestination() {
            return new ReadResult(true, null, null);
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

    /** Parses line 4 as a route mode: blank defaults to {@link RouteMode#OVERWORLD}; invalid text fails. */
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
        if (lines.size() < 2) {
            return ReadResult.invalidDestination();
        }
        String dest = lines.get(1) == null ? "" : lines.get(1).trim();
        if (dest.isEmpty() || StationSign.validate(dest) != null) {
            return ReadResult.invalidDestination();
        }
        boolean free = lines.size() > 2 && isFreeTag(lines.get(2));
        RouteLineResult route = parseRouteLine(lines.size() > 3 ? lines.get(3) : "");
        if (!route.valid()) {
            return ReadResult.invalidRoute(route.raw());
        }
        return ReadResult.valid(new DestSign(dest, free, route.mode()));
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

    /** Reads a [dest] sign from a block while preserving line-4 invalid route diagnostics. */
    public static ReadResult readResult(Block block) {
        BlockState state = block.getState(false);
        if (!(state instanceof Sign sign)) {
            return ReadResult.notDestSign();
        }
        ReadResult front = parseComponentsResult(sign.getSide(Side.FRONT).lines());
        if (front.isDestSign()) {
            return front;
        }
        return parseComponentsResult(sign.getSide(Side.BACK).lines());
    }
}
