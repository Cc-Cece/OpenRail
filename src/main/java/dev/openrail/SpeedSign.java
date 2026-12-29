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
 * A {@code [speed]} speed-limit sign placed above a rail (directly or hanging 2-3 blocks above).
 *
 * <pre>
 * Line 1: [speed]      (case-insensitive)
 * Line 2: speed limit  (blocks per second, positive number up to 30)
 * </pre>
 */
public record SpeedSign(double speedBps) {

    public static final String HEADER = "[speed]";
    public static final double MIN_SPEED_BPS = 0.5;
    public static final double MAX_SPEED_BPS = 30.0;

    public static boolean isHeader(String line) {
        return DestinationStore.normalize(line).equals(HEADER);
    }

    /** Parses the speed value on line 2, or returns NaN if invalid. */
    public static double parseSpeed(String line) {
        if (line == null) {
            return Double.NaN;
        }
        String trimmed = line.trim();
        if (trimmed.isEmpty()) {
            return Double.NaN;
        }
        try {
            double v = Double.parseDouble(trimmed);
            if (!Double.isFinite(v) || v < MIN_SPEED_BPS || v > MAX_SPEED_BPS) {
                return Double.NaN;
            }
            return v;
        } catch (NumberFormatException e) {
            return Double.NaN;
        }
    }

    public static Optional<SpeedSign> parse(List<String> lines) {
        if (lines.size() < 2 || !isHeader(lines.getFirst())) {
            return Optional.empty();
        }
        double speed = parseSpeed(lines.get(1));
        return Double.isNaN(speed) ? Optional.empty() : Optional.of(new SpeedSign(speed));
    }

    public static Optional<SpeedSign> parseComponents(List<Component> lines) {
        PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
        return parse(lines.stream().map(plain::serialize).toList());
    }

    /** Reads a speed sign from a block, checking the front side first and then the back. */
    public static Optional<SpeedSign> read(Block block) {
        BlockState state = block.getState(false);
        if (!(state instanceof Sign sign)) {
            return Optional.empty();
        }
        Optional<SpeedSign> front = parseComponents(sign.getSide(Side.FRONT).lines());
        return front.isPresent() ? front : parseComponents(sign.getSide(Side.BACK).lines());
    }
}
