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
 * A parsed {@code [portal]} sign marking a paired portal (rail/vehicle portal when tracks are nearby,
 * or pedestrian walk-in portal when no tracks are nearby).
 *
 * <pre>
 * Line 1: [portal]       (case-insensitive)
 * Line 2: pair ID        (any non-empty string after trim; matched case-insensitively)
 * Line 3: optional fill material for walk portals (water/lava/cobweb/end/particle or 水/岩浆/蛛网/末地/粒子)
 * Line 4: optional notes
 * </pre>
 */
public record PortalSign(String id, String fillLine) {

    public static final String HEADER = "[portal]";

    /** Backward-compatible 1-arg constructor without an explicit line-3 fill material. */
    public PortalSign(String id) {
        this(id, "");
    }

    public PortalSign {
        fillLine = fillLine == null ? "" : fillLine.trim();
    }

    /** Case-insensitive normalized pairing key. */
    public String normalizedId() {
        return normalizeId(id);
    }

    /** Whether line 3 contains non-blank text. */
    public boolean hasFillLine() {
        return !fillLine.isEmpty();
    }

    /** Parsed line-3 fill material, or {@code null} if line 3 is blank or not a recognized fill keyword. */
    public PortalFill parsedFill() {
        return PortalFill.parse(fillLine);
    }

    /** Effective fill material for a walk portal (defaults to {@link PortalFill#PARTICLE} when blank/invalid). */
    public PortalFill effectiveWalkFill() {
        return PortalFill.parseOrDefault(fillLine, PortalFill.PARTICLE);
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
        String line3 = lines.size() > 2 && lines.get(2) != null ? lines.get(2).trim() : "";
        return Optional.of(new PortalSign(trimmed, line3));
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
