package dev.openrail;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Purchase-time resolution of a requested route tier into the tier actually sold, under the global
 * {@link RoutingSettings} policy. Pure logic: the caller supplies a probe that reports, per tier,
 * whether a route exists and whether it crosses a portal.
 *
 * <ul>
 *   <li>{@code normal}/{@code auto} never require a portal and sell as requested when reachable.</li>
 *   <li>prefer: a portal tier whose best (discounted) route crosses no portal is sold as
 *       {@code normal} with a notice; the ticket/lore/price follow the actual tier.</li>
 *   <li>force+fallback: a portal tier with no usable portal downgrades along its fallback chain
 *       (see {@link RouteMode#fallbackChain()}) with a notice naming the actual tier.</li>
 *   <li>force+strict: a portal tier with no usable portal fails the purchase (no charge) with an
 *       error listing the tiers this line can actually buy.</li>
 *   <li>{@link Reachability#UNKNOWN} (route may exist through unloaded chunks) sells the requested
 *       tier as-is, matching the pre-existing purchase behaviour.</li>
 * </ul>
 */
final class RouteResolver {

    /** Probe outcome for one tier: reachability plus whether the found route crosses a portal. */
    record Probe(Reachability reachability, boolean usesPortal) {
        static Probe reachable(boolean usesPortal) {
            return new Probe(Reachability.REACHABLE, usesPortal);
        }

        static Probe unknown() {
            return new Probe(Reachability.UNKNOWN, false);
        }

        static Probe unreachable() {
            return new Probe(Reachability.UNREACHABLE, false);
        }

        boolean sellableAs(RouteMode tier) {
            if (reachability == Reachability.UNKNOWN) {
                return true;
            }
            if (reachability != Reachability.REACHABLE) {
                return false;
            }
            return !tier.isPortalTier() || usesPortal;
        }
    }

    /**
     * Resolution outcome. On success {@code actualMode} is the tier to write on the ticket,
     * {@code usesPortal} drives pricing, and {@code notice} (nullable) is a chat notice about a
     * downgrade/prefer fallback. On failure {@code errorMessage} explains why; nothing is charged.
     */
    record Resolution(boolean ok, RouteMode requestedMode, RouteMode actualMode,
                      boolean usesPortal, String notice, String errorMessage) {
        static Resolution ok(RouteMode requested, RouteMode actual, boolean usesPortal, String notice) {
            return new Resolution(true, requested, actual, usesPortal, notice, null);
        }

        static Resolution error(RouteMode requested, String message) {
            return new Resolution(false, requested, null, false, null, message);
        }

        boolean downgraded() {
            return ok && actualMode != requestedMode;
        }
    }

    private RouteResolver() {
    }

    /**
     * Resolves {@code requested} for a trip to {@code destinationName} (display name used in
     * messages). {@code probe} is queried lazily and may be called for several tiers.
     */
    static Resolution resolve(RouteMode requested, RoutingSettings settings,
                              Function<RouteMode, Probe> probe, String destinationName) {
        RouteMode tier = requested == null ? RouteMode.NORMAL : requested;
        RoutingSettings policy = settings == null ? RoutingSettings.DEFAULTS : settings;
        String dest = destinationName == null ? "" : destinationName;

        Probe own = probe.apply(tier);
        if (own.reachability() == Reachability.UNKNOWN) {
            // Cannot prove portal use either way; sell as requested (portal tiers price as portal).
            return Resolution.ok(tier, tier, tier.isPortalTier(), null);
        }

        if (!tier.isPortalTier()) {
            if (own.reachability() == Reachability.REACHABLE) {
                return Resolution.ok(tier, tier, own.usesPortal(), null);
            }
            // normal unreachable but a portal route exists: point at the portal tiers.
            if (tier == RouteMode.NORMAL) {
                Probe portal = probe.apply(RouteMode.P);
                if (portal.reachability() != Reachability.UNREACHABLE && portal.usesPortal()) {
                    return Resolution.error(tier, "通过普通路线（normal）无法到达目的地「" + dest
                        + "」，但传送门路线可达，请尝试使用 p / p-direct / p-nether / auto 路线（如 /dest "
                        + dest + " p），未扣费。");
                }
            }
            return Resolution.error(tier, "无法通过轨道到达目的地「" + dest + "」，未扣费。");
        }

        // Portal tiers.
        if (own.reachability() == Reachability.REACHABLE && own.usesPortal()) {
            return Resolution.ok(tier, tier, true, null);
        }
        if (!policy.isForce()) {
            // prefer: discounted search found no worthwhile portal (or none at all).
            if (own.reachability() == Reachability.REACHABLE) {
                return Resolution.ok(tier, RouteMode.NORMAL, false,
                    "提示：前往「" + dest + "」没有可用的" + portalKindText(tier)
                        + "（或绕行不划算），已按普通路线（normal）出票。");
            }
            return Resolution.error(tier, "无法通过轨道到达目的地「" + dest + "」，未扣费。");
        }
        if (policy.isStrict()) {
            List<RouteMode> buyable = buyableTiers(probe);
            String list = buyable.isEmpty()
                ? "无（本站无法到达该目的地）"
                : String.join(" / ", buyable.stream().map(RouteMode::id).toList());
            return Resolution.error(tier, "无法经" + tier.displayName() + "（" + tier.id()
                + "）到达目的地「" + dest + "」（没有可用的" + portalKindText(tier)
                + "），未扣费。这条线路可买的档位：" + list + "。");
        }
        // force + fallback: walk the chain, first sellable tier wins.
        for (RouteMode candidate : tier.fallbackChain()) {
            Probe p = probe.apply(candidate);
            if (p.reachability() == Reachability.UNKNOWN) {
                return Resolution.ok(tier, candidate, candidate.isPortalTier(),
                    downgradeNotice(tier, candidate, dest));
            }
            if (p.sellableAs(candidate)) {
                return Resolution.ok(tier, candidate, p.usesPortal(),
                    downgradeNotice(tier, candidate, dest));
            }
        }
        return Resolution.error(tier, "无法通过轨道到达目的地「" + dest + "」，未扣费。");
    }

    /** Tiers that could actually be sold for this line right now, in five-tier display order. */
    static List<RouteMode> buyableTiers(Function<RouteMode, Probe> probe) {
        List<RouteMode> out = new ArrayList<>();
        for (RouteMode tier : RouteMode.values()) {
            if (probe.apply(tier).sellableAs(tier)) {
                out.add(tier);
            }
        }
        return out;
    }

    private static String downgradeNotice(RouteMode requested, RouteMode actual, String dest) {
        return "提示：前往「" + dest + "」没有可用的" + portalKindText(requested)
            + "，已自动改按" + actual.displayName() + "（" + actual.id() + "）出票。";
    }

    private static String portalKindText(RouteMode tier) {
        return switch (tier) {
            case P_DIRECT -> "直达门";
            case P_NETHER -> "地狱门";
            default -> "传送门";
        };
    }
}
