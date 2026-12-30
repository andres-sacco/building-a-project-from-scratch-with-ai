package com.twa.reservations.infrastructure.config;

import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.infrastructure.adapter.out.airport.BudgetedCityCatalogFanout;
import com.twa.reservations.infrastructure.adapter.out.airport.CachingAirportCatalog;
import com.twa.reservations.infrastructure.adapter.out.airport.CityResolver;
import com.twa.reservations.infrastructure.adapter.out.airport.StaticAirportCatalog;
import com.twa.reservations.infrastructure.adapter.out.airport.catalog.BulkheadCityCatalogClient;
import com.twa.reservations.infrastructure.adapter.out.airport.catalog.CatalogCityResolver;
import com.twa.reservations.infrastructure.adapter.out.airport.catalog.CircuitBreakingCityCatalogClient;
import com.twa.reservations.infrastructure.adapter.out.airport.catalog.CityCatalogClient;
import com.twa.reservations.infrastructure.adapter.out.airport.catalog.RestCityCatalogClient;
import com.twa.reservations.infrastructure.adapter.out.airport.catalog.RetryingCityCatalogClient;
import com.twa.reservations.infrastructure.adapter.out.messaging.DomainEventPayloadMapper;
import com.twa.reservations.infrastructure.adapter.out.outbox.JdbcEventOutbox;
import com.twa.reservations.infrastructure.adapter.out.outbox.MeteredEventOutbox;
import com.twa.reservations.infrastructure.cache.CacheStore;
import com.twa.reservations.infrastructure.logging.CorrelationIdPropagation;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.LogSanitizer;
import com.twa.reservations.infrastructure.resilience.Circuit;
import com.twa.reservations.infrastructure.resilience.DegradationRecorder;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder;
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;

/**
 * Wiring of the outbound adapters.
 *
 * <p>The <strong>order of the decorators</strong> of the catalog is written
 * here, explicitly. It is not the order in which Spring finds the beans nor the
 * library's default: each boundary is chosen and justified in the javadoc of
 * the class that occupies it.
 */
@Configuration
public class AdapterConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AdapterConfiguration.class);

    /**
     * The system clock. A bean and not {@code Instant.now()} scattered around:
     * it is what makes testable everything that depends on time, which in
     * resilience is almost everything.
     */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    // -----------------------------------------------------------------
    // Airport master data
    // -----------------------------------------------------------------

    /**
     * The full chain, from the outside in:
     *
     * <pre>
     * AirportExistenceValidator          (application: only knows the port)
     * └── CachingAirportCatalog          hit → 0 calls; stale-while-error; marks the degradation
     *     └── BudgetedCityCatalogFanout  itinerary budget + fan-out on virtual threads
     *         └── CatalogCityResolver    translates the library's rejection into a per-city result
     *             └── CircuitBreaking…   circuit
     *                 └── Bulkhead…      ≤ N calls in flight, no waiting queue
     *                     └── Retrying…  2 attempts, budget-aware
     *                         └── Rest…  connect + read; classifies the response
     * </pre>
     *
     * <p>The three boundaries that matter and why they are where they are:
     *
     * <ul>
     *   <li><strong>The cache goes outside everything.</strong> A hit does not
     *       consume a circuit call nor a bulkhead permit because it does not
     *       touch the network. With the circuit on top, an open circuit would
     *       stop serving stored, fresh data. And the
     *       <em>stale-while-error</em> needs to be above the circuit to be
     *       able to react to its rejection.</li>
     *   <li><strong>The circuit goes outside the retry</strong>, so that the
     *       unit that counts is "resolve one city" and so that an open circuit
     *       short-circuits the retry loop instead of making it spin on its own
     *       rejection.</li>
     *   <li><strong>The bulkhead goes between the two</strong>, so that a
     *       rejection caused by our own saturation is not retried.</li>
     * </ul>
     *
     * <p>Without {@code base-url} the chain is only the cache over the
     * in-memory stub: there is no network to protect, and mounting circuits
     * over a {@code Set} would be ceremony.
     */
    @Bean
    public AirportCatalogPort airportCatalogPort(
            AirportCatalogProperties properties,
            @Qualifier("cityCatalogCacheStore") CacheStore cityCatalogCacheStore,
            RestClient.Builder restClientBuilder,
            Circuit catalogCircuit,
            Bulkhead catalogBulkhead,
            DegradationRecorder degradation,
            MeterRegistry registry,
            Clock clock) {
        if (!properties.hasRemoteCatalog()) {
            log.info("Airport master data: in-memory stub (no 'reservations.airport-catalog.base-url')");
            return new CachingAirportCatalog(
                    StaticAirportCatalog.withDefaults(),
                    cityCatalogCacheStore,
                    properties.cacheTtlPolicy(),
                    clock,
                    degradation,
                    () -> true);
        }

        requireSecureTransport(properties);

        CityCatalogClient http = new RestCityCatalogClient(catalogRestClient(restClientBuilder, properties), registry);
        CityCatalogClient retrying = new RetryingCityCatalogClient(
                http,
                properties.retryPolicy(),
                RetryingCityCatalogClient.Sleeper.real(),
                properties.attemptCost(),
                clock,
                registry);
        CityCatalogClient bulkheaded = new BulkheadCityCatalogClient(retrying, catalogBulkhead);
        CityCatalogClient guarded = new CircuitBreakingCityCatalogClient(bulkheaded, catalogCircuit);

        CityResolver resolver = new CatalogCityResolver(guarded, registry);
        CityResolver fanout = new BudgetedCityCatalogFanout(resolver, properties.itineraryBudget(), clock, registry);

        // The base-url goes SANITIZED and truncated: it is deployment
        // configuration and may carry credentials in the userinfo
        // (`https://user:password@host`), which in a log is a credential
        // replicated to an indexed system.
        log.atInfo()
                .addKeyValue(LogFields.EVENT, LogFields.STARTUP_WIRING)
                .addKeyValue("component", "airport-catalog")
                .addKeyValue("catalog.baseUrl", safeBaseUrl(properties.baseUrl()))
                .addKeyValue(
                        "catalog.connectTimeoutMs", properties.connectTimeout().toMillis())
                .addKeyValue("catalog.readTimeoutMs", properties.readTimeout().toMillis())
                .addKeyValue("catalog.maxAttempts", properties.retry().maxAttempts())
                .addKeyValue(
                        "catalog.itineraryBudgetMs",
                        properties.itineraryBudget().toMillis())
                .addKeyValue(
                        "catalog.worstCasePerCityMs",
                        properties.worstCasePerCity().toMillis())
                .log("Airport master data wired against the catalog API");

        // The source probe: with the circuit open, the cache does not even go
        // down the chain. It is the memory of "the source is down" that the
        // fallback did not have, and the one that keeps each city from paying
        // the round trip again.
        return new CachingAirportCatalog(
                fanout,
                cityCatalogCacheStore,
                properties.cacheTtlPolicy(),
                clock,
                degradation,
                () -> !catalogCircuit.isOpen());
    }

    private static void requireSecureTransport(AirportCatalogProperties properties) {
        if (!properties.usesSecureTransport()) {
            throw new IllegalStateException(("The city catalog is configured at '%s': the API key travels in a "
                            + "header and without TLS it can be read on the way. Use https:// (or empty "
                            + "'base-url' to go back to the in-memory stub).")
                    .formatted(properties.baseUrl()));
        }
    }

    /**
     * The catalog's {@code RestClient}, with the timeouts of <em>this</em>
     * provider. It comes from the autoconfigured {@code Builder}, so it
     * inherits the observability interceptors and publishes
     * {@code http.client.requests}.
     */
    private static RestClient catalogRestClient(RestClient.Builder builder, AirportCatalogProperties properties) {
        ClientHttpRequestFactorySettings timeouts = ClientHttpRequestFactorySettings.defaults()
                .withConnectTimeout(properties.connectTimeout())
                .withReadTimeout(properties.readTimeout());

        RestClient.Builder configured = builder.clone()
                .baseUrl(properties.baseUrl())
                .requestFactory(ClientHttpRequestFactoryBuilder.detect().build(timeouts))
                .defaultHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE)
                // The correlation id leaves the process. It was finding 14:
                // the trace was cut at the edge because no interceptor
                // injected the header. The W3C `traceparent` is added by the
                // Micrometer instrumentation on this same builder on its own,
                // which is why the client is built from the autoconfigured
                // Builder and not from scratch.
                //
                // Today the api-catalog is a third-party container that
                // ignores both headers, so the cost is future and not current.
                // The day the catalog is ours, the trace continues on its own
                // without touching a line here.
                .requestInterceptor(CorrelationIdPropagation.interceptor());
        if (properties.hasApiKey()) {
            configured = configured.defaultHeader(properties.apiKeyHeader(), properties.apiKey());
        }
        return configured.build();
    }

    /**
     * The URL without the {@code userinfo}, so it can be written to a log.
     *
     * <p>{@code https://user:password@catalog/} is a perfectly valid URL and a
     * perfectly leaked credential. If it does not parse, the log says it does
     * not parse instead of writing it anyway.
     */
    private static String safeBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return "<in-memory stub>";
        }
        try {
            java.net.URI uri = java.net.URI.create(baseUrl);
            String rendered = uri.getUserInfo() == null ? baseUrl : baseUrl.replace(uri.getUserInfo() + "@", "***@");
            return LogSanitizer.sanitize(rendered, 200);
        } catch (IllegalArgumentException e) {
            return "<invalid url>";
        }
    }

    // -----------------------------------------------------------------
    // Outbox
    // -----------------------------------------------------------------

    /**
     * The durable relay.
     *
     * <p>The claim lease is derived from the worst case of a tick
     * ({@code batch-size × confirm-timeout}) instead of being a standalone
     * constant: with batches of 50 and 5 s confirms, a tick against a broker
     * that accepts and does not confirm lasts more than four minutes, and a
     * two-minute lease let another instance re-claim messages still in
     * flight.
     */
    @Bean
    public JdbcEventOutbox jdbcEventOutbox(
            JdbcTemplate jdbcTemplate,
            DomainEventPayloadMapper payloadMapper,
            OutboxProperties properties,
            MessagingProperties messaging,
            Clock clock) {
        Duration worstCaseTick =
                messaging.confirmTimeout().multipliedBy(properties.batchSize()).plusSeconds(30);
        OutboxProperties effective = properties.withClaimLeaseAtLeast(worstCaseTick);
        if (!effective.claimLease().equals(properties.claimLease())) {
            log.info(
                    "Outbox claim lease raised from {} s to {} s: it is the worst case of a tick "
                            + "({} messages × {} s of confirm)",
                    properties.claimLease().toSeconds(),
                    effective.claimLease().toSeconds(),
                    properties.batchSize(),
                    messaging.confirmTimeout().toSeconds());
        }
        if (properties.worstCaseRetryWindow().compareTo(properties.retryCeiling()) < 0) {
            log.warn(
                    "The two outbox cutoffs disagree: {} attempts cover {} min of wall clock, "
                            + "less than the ceiling of {} min. The ceiling will never kick in.",
                    properties.maxAttempts(),
                    properties.worstCaseRetryWindow().toMinutes(),
                    properties.retryCeiling().toMinutes());
        }
        return new JdbcEventOutbox(jdbcTemplate, payloadMapper, effective, clock);
    }

    @Bean
    @Primary
    public EventOutboxPort eventOutboxPort(JdbcEventOutbox outbox, MeterRegistry registry) {
        return new MeteredEventOutbox(outbox, registry);
    }
}
