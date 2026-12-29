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
 * Line 1: [dest]            (case-insensitive)
 * Line 2: destination name  (station name)
 * Line 3: free              (optional, case-insensitive; makes this sign free of charge)
 * Line 4: optional note
 * </pre>
 */
public record DestSign(String destination, boolean free) {

    public static final String HEADER = "[dest]";
    public static final String FREE_TAG = "free";

    public String destinationKey() {
        return DestinationStore.normalize(destination);
    }

    public static boolean isHeader(String line) {
        return line != null && DestinationStore.normalize(line).equals(HEADER);
    }

    public static boolean isFreeTag(String line) {
        return line != null && DestinationStore.normalize(line).equals(FREE_TAG);
    }

    public static Optional<DestSign> parse(List<String> lines) {
        if (lines.size() < 2 || !isHeader(lines.getFirst())) {
            return Optional.empty();
        }
        String dest = lines.get(1).trim();
        if (dest.isEmpty() || StationSign.validate(dest) != null) {
            return Optional.empty();
        }
        boolean free = lines.size() > 2 && isFreeTag(lines.get(2));
        return Optional.of(new DestSign(dest, free));
    }

    public static Optional<DestSign> parseComponents(List<Component> lines) {
        PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
        return parse(lines.stream().map(plain::serialize).toList());
    }

    /** Reads a [dest] sign from a block, checking the front side first and then the back. */
    public static Optional<DestSign> read(Block block) {
        BlockState state = block.getState(false);
        if (!(state instanceof Sign sign)) {
            return Optional.empty();
        }
        Optional<DestSign> front = parseComponents(sign.getSide(Side.FRONT).lines());
        return front.isPresent() ? front : parseComponents(sign.getSide(Side.BACK).lines());
    }
}
