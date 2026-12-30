package com.twa.reservations.infrastructure.config;

import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.RequestLogFilter;
import com.twa.reservations.infrastructure.observability.BusinessMetrics;
import com.twa.reservations.infrastructure.observability.SecurityMetrics;
import com.twa.reservations.infrastructure.security.SecurityProperties;
import com.twa.reservations.infrastructure.security.crypto.PiiCipherProperties;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.config.MeterFilter;
import jakarta.servlet.DispatcherType;
import java.util.EnumSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.actuate.autoconfigure.metrics.MeterRegistryCustomizer;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The observability wiring: common tags, the access filter and the two meters
 * for dangerous configuration.
 *
 * <p>All observability is infrastructure and this file is where you see it:
 * the {@code domain} does not log, the {@code application} writes key/value
 * pairs with {@code org.slf4j} without knowing where they go, and the format,
 * the registry and the tags are decided here and in
 * {@code logback-spring.xml}. {@code HexagonalArchitectureTest} enforces it
 * with two rules.
 */
@Configuration
public class ObservabilityConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ObservabilityConfiguration.class);

    /**
     * {@code reservations.security.pii.dev_key} and
     * {@code reservations.security.jwt.dev_tokens}: two 0/1 gauges that say
     * whether the process is running with development secrets.
     *
     * <p>They exist because of finding 19 of the audit. Today the warning is a
     * startup {@code WARN}, which is a record that shows up once in the life
     * of the process and that nobody is looking at when it shows up. A gauge
     * can be alerted on, and an environment with the key published in the
     * repository encrypting passenger documents is exactly what has to be
     * alerted on.
     */
    public static final String PII_DEV_KEY = "reservations.security.pii.dev_key";

    public static final String JWT_DEV_TOKENS = "reservations.security.jwt.dev_tokens";

    /**
     * 1 if the REAL publisher is wired; 0 if the one in place is the one that
     * only logs.
     *
     * <p>Section 4.1 of the design listed it as "exists" and it did not exist:
     * the audit took it for granted when writing finding 19 ("the gauge
     * exists, the startup WARN exists, the alert does not") and the gauge was
     * missing too. It is the signal of the most perfect silent loss in the
     * system: with the fake publisher the outbox <b>drains and marks
     * everything as dispatched</b>, so {@code reservations.outbox.lag} stays
     * at 0, the lag alert never fires, and no passenger receives anything.
     */
    public static final String MESSAGING_ENABLED = "reservations.messaging.enabled";

    /**
     * The three tags that go on <b>every</b> meter.
     *
     * <p>Without them, two environments writing to the same Prometheus get
     * mixed up and a panel cannot say "this instance is the broken one".
     *
     * <p>{@code instance} is the only one whose cardinality depends on the
     * deployment: it is bounded by the size of the fleet, but with aggressive
     * autoscaling and ephemeral pods it turns into series churn. It is noted:
     * past ~50 instances it is removed from here and left to the scraper to
     * add as {@code pod}, where Prometheus handles the retention of dead
     * series.
     */
    @Bean
    public MeterRegistryCustomizer<MeterRegistry> commonTags(
            @Value("${spring.application.name:flight-reservations}") String application,
            @Value("${reservations.environment:local}") String environment,
            @Value("${HOSTNAME:local}") String instance) {
        return registry -> registry.config()
                .commonTags(Tags.of(
                        "application", application,
                        "env", environment,
                        "instance", instance));
    }

    /**
     * Cardinality ceiling as a safety net.
     *
     * <p>The catalog in section 4 reasons about cardinality meter by meter,
     * and the rules are written on each one. This is what happens when one of
     * those rules gets broken anyway: from 1,000 series with the same name,
     * the meter stops accepting new combinations instead of bringing down the
     * collector. Losing resolution on one meter is preferred to losing the
     * whole monitoring right when the avalanche that caused it arrives.
     */
    @Bean
    public MeterRegistryCustomizer<MeterRegistry> cardinalityCeiling() {
        return registry -> registry.config()
                .meterFilter(MeterFilter.maximumAllowableTags(
                        "reservations", "tag", MAX_SERIES_PER_METER, MeterFilter.deny()));
    }

    private static final int MAX_SERIES_PER_METER = 1_000;

    @Bean
    public BusinessMetrics businessMetrics(MeterRegistry registry) {
        return new BusinessMetrics(registry);
    }

    @Bean
    public SecurityMetrics securityMetrics(MeterRegistry registry) {
        return new SecurityMetrics(registry);
    }

    /**
     * The access log.
     *
     * <p>Order {@code MIN_VALUE + 10}: after {@code CorrelationIdFilter}
     * ({@code MIN_VALUE}), so that the line carries the id, and before
     * {@code DegradationHeaderFilter} ({@code MIN_VALUE + 20}), so that
     * {@code Degradation.sources()} is already complete when this filter
     * writes.
     *
     * <p>{@code DispatcherType.ERROR} included: without it, a parsing 400 from
     * the container or a 404 with no handler goes through {@code /error} and
     * leaves no line.
     */
    @Bean
    public FilterRegistrationBean<RequestLogFilter> requestLogFilter(BusinessMetrics metrics) {
        FilterRegistrationBean<RequestLogFilter> registration =
                new FilterRegistrationBean<>(new RequestLogFilter(metrics));
        registration.setOrder(Integer.MIN_VALUE + 10);
        registration.setDispatcherTypes(EnumSet.of(DispatcherType.REQUEST, DispatcherType.ASYNC, DispatcherType.ERROR));
        return registration;
    }

    /**
     * The two development-secret gauges, and their startup line.
     *
     * <p>A gauge at 1 in any environment other than local is an alert (rule 7
     * of {@code docker/prometheus/rules/reservations.yml}). The alternative
     * (making startup fail with {@code APP_ENV != local}) is stronger and also
     * easier to bypass with a wrongly set environment variable; the gauge tells
     * the truth even if someone forces the startup.
     */
    @Bean
    public MeterRegistryCustomizer<MeterRegistry> developmentSecretGauges(
            PiiCipherProperties pii,
            SecurityProperties security,
            @Value("${reservations.messaging.enabled:true}") boolean messagingEnabled) {
        return registry -> {
            int devKey = pii.usesPublishedDevKey() ? 1 : 0;
            int devTokens = security.jwt().devTokensEnabled() ? 1 : 0;
            int messaging = messagingEnabled ? 1 : 0;
            Gauge.builder(MESSAGING_ENABLED, () -> messaging)
                    .description("1 if the real publisher is wired; 0 if events are "
                            + "marked as dispatched without being published anywhere")
                    .strongReference(true)
                    .register(registry);
            Gauge.builder(PII_DEV_KEY, () -> devKey)
                    .description("1 if documents are encrypted with the key published in the repository")
                    .strongReference(true)
                    .register(registry);
            Gauge.builder(JWT_DEV_TOKENS, () -> devTokens)
                    .description("1 if tokens signed with the symmetric development key are accepted")
                    .strongReference(true)
                    .register(registry);
            if (devKey == 1 || devTokens == 1) {
                log.atWarn()
                        .addKeyValue(LogFields.EVENT, LogFields.STARTUP_WIRING)
                        .addKeyValue("pii.key.source", devKey == 1 ? "dev" : "configured")
                        .addKeyValue("jwt.tokens.source", devTokens == 1 ? "dev" : "issuer")
                        .log("The process is running with development secrets");
            }
        };
    }
}
