package com.twa.reservations.infrastructure.resilience;

import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.LogSanitizer;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The only path through which a degraded response leaves the system.
 *
 * <p>The constraint is "the fallback does not lie silently": every response
 * that did not come from the happy path leaves a trace in <strong>three</strong>
 * places (a metric with its reason, a {@code WARN} and the mark that the edge
 * turns into {@code X-Degraded}) and the three are written here, together, so
 * that a new fallback cannot be added and one of them forgotten.
 *
 * <p>The reason text goes through {@link LogSanitizer}: it may come from a
 * third party's error body, and a line break in there splits a log entry in
 * two.
 */
public class DegradationRecorder {

    private static final Logger log = LoggerFactory.getLogger(DegradationRecorder.class);

    /** Responses served through a degraded path, by dependency and reason. */
    public static final String SERVED = "reservations.degraded.responses";

    /** Age of the data served from <em>stale</em>. It says how far behind the truth was. */
    public static final String STALE_AGE = "reservations.degraded.stale.age";

    /** Cases in which no fallback was possible and the request failed outright. */
    public static final String EXHAUSTED = "reservations.degraded.exhausted";

    private final MeterRegistry registry;

    public DegradationRecorder(MeterRegistry registry) {
        this.registry = Objects.requireNonNull(registry, "The meter registry is required");
    }

    /**
     * A response went out through the fallback.
     *
     * @param dependency the degraded dependency, exactly as it appears in {@code X-Degraded}
     * @param reason     why: {@code circuit_open}, {@code retries_exhausted},
     *                   {@code budget_exhausted}, {@code cache_down}…
     * @param detail     what was served, for the log
     * @param staleness  age of the data served, or {@code null} if it does not apply
     */
    public void served(String dependency, String reason, String detail, Duration staleness) {
        Counter.builder(SERVED)
                .tags(Tags.of("dependency", dependency, "reason", reason))
                .description("Responses served through a degraded path instead of the source")
                .register(registry)
                .increment();

        if (staleness != null) {
            Timer.builder(STALE_AGE)
                    .tags(Tags.of("dependency", dependency))
                    .description("Age of the data served from the grace window")
                    .register(registry)
                    .record(staleness);
        }

        Degradation.mark(dependency);

        var event = log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.DEGRADED_SERVED)
                .addKeyValue(LogFields.DEPENDENCY, dependency)
                .addKeyValue(LogFields.REASON, reason)
                .addKeyValue("detail", LogSanitizer.sanitize(detail, 256));
        if (staleness != null) {
            event = event.addKeyValue("staleness_s", staleness.toSeconds());
        }
        event.log("Response served by fallback");
    }

    /**
     * No fallback was possible: the request is going to fail explicitly.
     *
     * <p>It is counted separately on purpose. Mixing it with {@link #served}
     * would make the panel show "the fallback worked" in precisely the case
     * where it did not, which is the one to look at.
     */
    public void exhausted(String dependency, String reason, String detail) {
        Counter.builder(EXHAUSTED)
                .tags(Tags.of("dependency", dependency, "reason", reason))
                .description("Requests that had no fallback at all and failed explicitly")
                .register(registry)
                .increment();
        log.atWarn()
                .addKeyValue(LogFields.EVENT, LogFields.DEGRADED_EXHAUSTED)
                .addKeyValue(LogFields.DEPENDENCY, dependency)
                .addKeyValue(LogFields.REASON, reason)
                .addKeyValue("detail", LogSanitizer.sanitize(detail, 256))
                .log("No fallback possible: the request fails outright");
    }
}
