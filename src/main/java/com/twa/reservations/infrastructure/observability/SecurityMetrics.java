package com.twa.reservations.infrastructure.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import java.util.Objects;
import java.util.Set;

/**
 * The edge counters: rejected credentials and exceeded quota.
 *
 * <p>The two events these counters measure were invisible. A 401 left neither
 * a log nor a metric (the entry point's javadoc promised that "the real reason
 * stays on the server side, in the log" and it wrote no line), so a
 * stolen-credential campaign against the API could not be seen anywhere. The
 * quota rejection left a {@code WARN} and no counter, so there was no possible
 * threshold nor a way to decide whether to raise or lower the quota, which is
 * the only decision that filter enables.
 *
 * <h2>The reason is an enum, and it never carries the token</h2>
 * {@code reason} takes three values and they come from {@link #REASONS}. The
 * token is not written, nor the {@code kid}, nor the first characters: a JWT
 * fragment in a metric tag is a credential replicated to a system that also
 * retains it for weeks.
 *
 * <h2>And it is not tagged by IP</h2>
 * It would be the obvious tag and it is unbounded by definition (the attacker
 * chooses it) besides being personal data. The IP is written in the log, where
 * it has bounded retention, and the metric only says "how many and of which
 * kind", which is what a threshold needs. The pivot from the alert to the
 * concrete {@code clientIp}s is through {@code event=auth.failed} in the log.
 */
public class SecurityMetrics {

    public static final String AUTH_FAILURES = "reservations.security.auth.failures";
    public static final String RATE_LIMITED = "reservations.security.rate_limited";
    public static final String QUOTA_REGISTRY_RESET = "reservations.security.quota_registry_reset";

    /** Closed vocabulary of {@code reason}. */
    public static final Set<String> REASONS = Set.of("no_token", "invalid_token", "forbidden");

    private final MeterRegistry registry;

    public SecurityMetrics(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "The meter registry is required");
    }

    public void authFailure(String reason) {
        Counter.builder(AUTH_FAILURES)
                .tags(Tags.of("reason", REASONS.contains(reason) ? reason : "invalid_token"))
                .description("Requests rejected for a missing, invalid or insufficient credential")
                .register(registry)
                .increment();
    }

    public void rateLimited(String method, String route) {
        Counter.builder(RATE_LIMITED)
                .tags(Tags.of("method", method, "route", route))
                .description("Requests rejected for exceeding the edge quota")
                .register(registry)
                .increment();
    }

    /**
     * The quota registry was emptied because it overflowed.
     *
     * <p>It has its own counter because it is not the same as a rejection:
     * when it happens, all legitimate clients get a free window. Without this
     * counter, the only signal is a lone {@code WARN} in the middle of an
     * attack, which is when nobody is going to read it.
     */
    public void quotaRegistryReset() {
        Counter.builder(QUOTA_REGISTRY_RESET)
                .description("Times the quota registry was emptied because it overflowed: "
                        + "each one gives a free window to all clients")
                .register(registry)
                .increment();
    }
}
