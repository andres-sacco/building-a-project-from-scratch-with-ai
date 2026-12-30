package com.twa.reservations.infrastructure.config;

import com.twa.reservations.infrastructure.adapter.in.rest.DegradationHeaderFilter;
import com.twa.reservations.infrastructure.observability.BusinessMetrics;
import com.twa.reservations.infrastructure.resilience.Circuit;
import com.twa.reservations.infrastructure.resilience.DegradationRecorder;
import com.twa.reservations.infrastructure.resilience.Failures;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.micrometer.tagged.TaggedBulkheadMetrics;
import io.github.resilience4j.micrometer.tagged.TaggedCircuitBreakerMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.time.Clock;
import java.time.Duration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * The resilience wiring, in a single place.
 *
 * <p>The circuits and the bulkhead are built by hand and not with the
 * annotations of {@code resilience4j-spring-boot3}, which is not even in the
 * {@code pom.xml}. The reason is the same one for which the cache is a
 * decorator and not a {@code @Cacheable}: with annotations, the resilience
 * policy is applied wherever someone writes the annotation, and the most
 * convenient place to write it is an application service, which is exactly
 * where it cannot be. Wired by hand, the order of the decorators is explicit,
 * it reads top to bottom and an ArchUnit rule can keep the library from
 * leaking inward.
 *
 * <h2>Names of the circuits</h2>
 * {@code catalog}, {@code redis} and {@code broker}. They are the tags the
 * Micrometer series come out with, so changing them breaks the panels and the
 * alerts: they are part of the observability contract.
 */
@Configuration
@EnableConfigurationProperties({AirportCatalogProperties.class, CacheProperties.class, MessagingProperties.class})
public class ResilienceConfiguration {

    public static final String CATALOG_CIRCUIT = "catalog";
    public static final String REDIS_CIRCUIT = "redis";
    public static final String BROKER_CIRCUIT = "broker";
    public static final String CATALOG_BULKHEAD = "catalog";

    /**
     * A single registry for the three circuits: it is what lets the
     * Micrometer binder publish all of them with a single line and lets a new
     * one appear without touching the observability.
     */
    @Bean
    public CircuitBreakerRegistry circuitBreakerRegistry() {
        return CircuitBreakerRegistry.ofDefaults();
    }

    @Bean
    public BulkheadRegistry bulkheadRegistry() {
        return BulkheadRegistry.ofDefaults();
    }

    @Bean
    public Circuit catalogCircuit(AirportCatalogProperties properties, CircuitBreakerRegistry registry, Clock clock) {
        return circuit(CATALOG_CIRCUIT, properties.circuitBreaker(), Failures::catalog, registry, clock);
    }

    @Bean
    public Circuit redisCircuit(CacheProperties properties, CircuitBreakerRegistry registry, Clock clock) {
        return circuit(REDIS_CIRCUIT, properties.circuitBreaker(), Failures::cache, registry, clock);
    }

    @Bean
    public Circuit brokerCircuit(MessagingProperties properties, CircuitBreakerRegistry registry, Clock clock) {
        return circuit(BROKER_CIRCUIT, properties.circuitBreaker(), Failures::broker, registry, clock);
    }

    private static Circuit circuit(
            String name,
            CircuitBreakerProperties properties,
            java.util.function.Function<Throwable, com.twa.reservations.infrastructure.resilience.FailureClassification>
                    classifier,
            CircuitBreakerRegistry registry,
            Clock clock) {
        return Boolean.TRUE.equals(properties.enabled())
                ? Circuit.of(name, properties, classifier, registry, clock)
                : Circuit.disabled(name, registry, clock);
    }

    /**
     * The catalog bulkhead. Zero wait: if there is no permit, it is rejected
     * on the spot. A waiting queue here would be the same queue the bulkhead
     * wants to avoid, only on our side and with no visible bound.
     */
    @Bean
    public Bulkhead catalogBulkhead(AirportCatalogProperties properties, BulkheadRegistry registry) {
        return registry.bulkhead(
                CATALOG_BULKHEAD,
                BulkheadConfig.custom()
                        .maxConcurrentCalls(properties.bulkhead().maxConcurrentCalls())
                        .maxWaitDuration(Duration.ZERO)
                        .build());
    }

    /**
     * Publishes the state of each circuit, its transitions and the calls by
     * outcome (including the {@code not_permitted} ones, which are the ones
     * the circuit saved) plus the occupancy of the bulkhead.
     *
     * <p>Without this there is no way to find out that the system is degraded
     * without logging into the server to read logs, which is the same as not
     * finding out.
     */
    @Bean
    public MeterBinder resilienceMetrics(CircuitBreakerRegistry circuitBreakers, BulkheadRegistry bulkheads) {
        return registry -> {
            TaggedCircuitBreakerMetrics.ofCircuitBreakerRegistry(circuitBreakers)
                    .bindTo(registry);
            TaggedBulkheadMetrics.ofBulkheadRegistry(bulkheads).bindTo(registry);
        };
    }

    @Bean
    public DegradationRecorder degradationRecorder(MeterRegistry registry) {
        return new DegradationRecorder(registry);
    }

    /**
     * The degradation header filter, outside the security chain and before
     * it, like the correlation id one: a {@code 503} caused by the catalog
     * being down also has to carry the mark.
     *
     * <p>The order goes up from {@code MIN_VALUE + 1} to
     * {@code MIN_VALUE + 20} to make room for {@code RequestLogFilter}
     * ({@code MIN_VALUE + 10}), which has to <b>wrap</b> this one: when the
     * access log writes its line, {@code Degradation.sources()} has to be
     * complete already, or the {@code degraded} field always comes out empty.
     * It is still before the security chain, which is what this order
     * protects.
     */
    @Bean
    public FilterRegistrationBean<DegradationHeaderFilter> degradationHeaderFilter(BusinessMetrics metrics) {
        FilterRegistrationBean<DegradationHeaderFilter> registration =
                new FilterRegistrationBean<>(new DegradationHeaderFilter(metrics));
        registration.setOrder(Integer.MIN_VALUE + 20);
        return registration;
    }
}
