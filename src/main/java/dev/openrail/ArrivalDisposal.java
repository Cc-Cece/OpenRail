package dev.openrail;

import java.util.Locale;
import java.util.logging.Logger;

/**
 * Global policy for disposing of destination-bound minecarts once they stop at their destination station.
 */
public enum ArrivalDisposal {
    REMOVE,
    RETURN_ITEM;

    public static ArrivalDisposal parse(String raw, Logger log) {
        if (raw == null) {
            return REMOVE;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "remove" -> REMOVE;
            case "return-item" -> RETURN_ITEM;
            default -> {
                if (log != null) {
                    log.warning("arrival.disposal 配置值无效：\"" + raw
                        + "\"，仅支持 remove 或 return-item，已回退为默认值 remove。");
                }
                yield REMOVE;
            }
        };
    }
}
