package com.twa.reservations.support;

import java.util.Set;

/**
 * The series names this system publishes, exactly as they come out of
 * {@code /actuator/prometheus}.
 *
 * <h2>Why there is a list and they are not derived from the constants</h2>
 * Between the meter name in the code and the series name in Prometheus there
 * are two translations that depend on the <b>type</b> of the meter, and the
 * type is not in the constant: dots and hyphens become underscores, counters
 * get {@code _total}, and timers and gauges with {@code baseUnit} get the unit
 * suffix.
 *
 * <p>That last translation already caused a real bug: the outbox lag alert was
 * written against {@code reservations_outbox_lag} and the series is called
 * {@code reservations_outbox_lag_seconds}. The rule was syntactically valid, it
 * passed {@code promtool}, and <b>it would never have fired</b>.
 *
 * <h2>What it guarantees and what it does not</h2>
 * It guarantees that no alert and no panel names a series that is not in this
 * list, which is the bug nobody sees until the day it is needed. It does not
 * guarantee the reverse (that the list follows the code if someone renames a
 * meter); {@code MetricsCatalogTest} takes care of that for the new meters,
 * and for the inherited ones, the fact that renaming one breaks its panel.
 *
 * <p>Verified against the real output of {@code /actuator/prometheus} with the
 * application running and both the healthy and the degraded paths exercised.
 */
public final class PublishedMetrics {

    private PublishedMetrics() {}

    /** Series of the application, plus the Actuator ones the panels use. */
    public static final Set<String> NAMES = Set.of(
            // --- request path ---
            "reservations_operations_total",
            "reservations_requests_degraded_total",
            // --- city catalog ---
            "reservations_catalog_call_seconds_bucket",
            "reservations_catalog_call_seconds_count",
            "reservations_catalog_call_seconds_sum",
            "reservations_catalog_fanout_seconds_bucket",
            "reservations_catalog_fanout_seconds_count",
            "reservations_catalog_fanout_seconds_sum",
            "reservations_catalog_errors_total",
            "reservations_catalog_retries_total",
            "reservations_catalog_budget_exhausted_total",
            // --- degradation ---
            "reservations_degraded_responses_total",
            "reservations_degraded_exhausted_total",
            "reservations_degraded_stale_age_seconds_count",
            "reservations_degraded_stale_age_seconds_sum",
            // --- outbox ---
            "reservations_outbox_lag_seconds",
            "reservations_outbox_pending",
            "reservations_outbox_dead",
            "reservations_outbox_dispatched_retained",
            "reservations_outbox_enqueued_total",
            "reservations_outbox_claimed_total",
            "reservations_outbox_dispatched_total",
            "reservations_outbox_failed_total",
            "reservations_outbox_deferred_total",
            "reservations_outbox_dispatch_skipped_total",
            "reservations_outbox_dispatch_probes_total",
            "reservations_outbox_dispatch_duration_seconds_count",
            "reservations_outbox_dispatch_duration_seconds_sum",
            "reservations_outbox_dispatch_duration_seconds_max",
            "reservations_outbox_metrics_errors_total",
            // --- messaging ---
            "reservations_messaging_enabled",
            "reservations_messaging_dlq_depth",
            "reservations_messaging_consumed_total",
            "reservations_messaging_out_of_order_total",
            "reservations_messaging_dead_lettered_total",
            // --- security ---
            "reservations_security_auth_failures_total",
            "reservations_security_rate_limited_total",
            "reservations_security_quota_registry_reset_total",
            "reservations_security_pii_dev_key",
            "reservations_security_jwt_dev_tokens",
            // --- cache ---
            "reservations_cache_gets_total",
            "reservations_cache_puts_total",
            "reservations_cache_evictions_total",
            "reservations_cache_errors_total",
            "reservations_cache_size",
            // --- from Actuator, used by the panels and the alerts ---
            "http_server_requests_seconds_bucket",
            "http_server_requests_seconds_count",
            "hikaricp_connections_pending",
            // --- recording rules ---
            "reservations:auth_failures:rate10m");

    /**
     * Every reference shaped like one of our series inside an expression.
     *
     * <p>It includes {@code http_server_requests*} and {@code hikaricp_*}
     * because they are the two from Actuator that have panels and alerts
     * written on them.
     */
    public static final java.util.regex.Pattern REFERENCE = java.util.regex.Pattern.compile(
            "\\b(reservations[_:][A-Za-z0-9_:]+|http_server_requests[A-Za-z0-9_]*|hikaricp_[A-Za-z0-9_]+)\\b");
}
