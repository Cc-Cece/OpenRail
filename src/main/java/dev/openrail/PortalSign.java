package dev.openrail;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;

/**
 * A parsed {@code [portal]} sign marking a cross-dimension Nether Express portal trigger rail.
 *
 * <pre>
 * Line 1: [portal]       (case-insensitive)
 * Line 2: pair ID        (any non-empty string after trim; matched case-insensitively)
 * Line 3-4: optional notes
 * </pre>
 */
public record PortalSign(String id) {

    public static final String HEADER = "[portal]";

    /** Case-insensitive normalized pairing key. */
    public String normalizedId() {
        return normalizeId(id);
    }

    public static String normalizeId(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    public static boolean isHeader(String line) {
        return line != null && DestinationStore.normalize(line).equals(HEADER);
    }

    /** Returns an error message in Chinese if {@code idLine} is invalid, or {@code null} if valid. */
    public static String validateId(String idLine) {
        if (idLine == null || idLine.trim().isEmpty()) {
            return "[portal] 牌第二行必须填写非空的配对编号。";
        }
        return null;
    }

    public static Optional<PortalSign> parse(List<String> lines) {
        if (lines == null || lines.size() < 2 || !isHeader(lines.getFirst())) {
            return Optional.empty();
        }
        String trimmed = lines.get(1) == null ? "" : lines.get(1).trim();
        if (trimmed.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new PortalSign(trimmed));
    }

    public static Optional<PortalSign> parseComponents(List<Component> lines) {
        PlainTextComponentSerializer plain = PlainTextComponentSerializer.plainText();
        return parse(lines.stream().map(plain::serialize).toList());
    }

    /** Reads a [portal] sign from a block (wall, standing, or hanging sign), checking front then back. */
    public static Optional<PortalSign> read(Block block) {
        BlockState state = block.getState(false);
        if (!(state instanceof Sign sign)) {
            return Optional.empty();
        }
        Optional<PortalSign> front = parseComponents(sign.getSide(Side.FRONT).lines());
        return front.isPresent() ? front : parseComponents(sign.getSide(Side.BACK).lines());
    }
}
