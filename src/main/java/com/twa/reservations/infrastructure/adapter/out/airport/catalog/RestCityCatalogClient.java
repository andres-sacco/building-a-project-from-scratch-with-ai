package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import com.twa.reservations.application.exception.AirportCatalogException;
import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogThrottledException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.infrastructure.adapter.out.airport.CachingAirportCatalog;
import com.twa.reservations.infrastructure.logging.LogFields;
import com.twa.reservations.infrastructure.logging.LogSanitizer;
import com.twa.reservations.infrastructure.logging.Throwables;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.time.Duration;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.spi.LoggingEventBuilder;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * HTTP client of the catalog API, on top of {@link RestClient}.
 *
 * <p>It receives the {@code RestClient} already built instead of building it
 * here: the base URL, the credential and the transport configuration are
 * decided in {@code AdapterConfiguration}, so this class can be tested against
 * a simulated server without starting the Spring context.
 *
 * <h2>Why {@code exchange} and not {@code retrieve}</h2>
 * {@code retrieve()} turns any error response into a generic Spring exception
 * and treats 404 as a failure. Here 404 is a perfectly normal business answer
 * ("that city is not in the catalog") and the difference between 4xx and 5xx
 * changes what we do. With {@code exchange()} no response throws on its own and
 * the classification is written down, not implicit.
 *
 * <h2>Response classification</h2>
 * <table>
 *   <caption>API response to result</caption>
 *   <tr><th>Response</th><th>Result</th><th>Why</th></tr>
 *   <tr><td>200 with body</td><td>{@code Optional} with the city</td><td>—</td></tr>
 *   <tr><td>200 with empty body</td><td>{@code Optional.empty()}</td>
 *       <td>it is how this catalog says "I don't know it" today (see below)</td></tr>
 *   <tr><td>200 with unreadable body or without {@code code}</td><td>{@code AirportCatalogIntegrationException}</td>
 *       <td>there was a response but it does not meet the contract: treating it as "exists" would accept garbage</td></tr>
 *   <tr><td>404</td><td>{@code Optional.empty()}</td><td>the catalog answered: it does not know it</td></tr>
 *   <tr><td>429</td><td>{@code AirportCatalogUnavailableException}</td>
 *       <td>it is 4xx but transient: we are being throttled, we did not make a mistake</td></tr>
 *   <tr><td>Other 4xx (400, 401, 403, 422…)</td><td>{@code AirportCatalogIntegrationException}</td>
 *       <td>credential, permissions or malformed request: repeating it does not fix it</td></tr>
 *   <tr><td>5xx</td><td>{@code AirportCatalogUnavailableException}</td><td>the problem is on the provider side</td></tr>
 *   <tr><td>Connection error</td><td>{@code AirportCatalogUnavailableException}</td><td>there was not even a response</td></tr>
 * </table>
 *
 * <h2>The 404 that never comes</h2>
 * The published contract says an unknown code returns 404, but the service
 * today returns <strong>200 with {@code Content-Length: 0}</strong> (verified
 * against the {@code api-catalog} in {@code compose.yaml}: a nonexistent route
 * does give a 404 with a body, so the empty 200 is specifically how this
 * handler answers a code it does not know).
 *
 * <p>Both forms are accepted as "does not exist". It is a deliberate decision:
 * the alternative (failing on empty) is stricter, but against this provider it
 * would make any unknown code, including a client typo, end in a 5xx, and the
 * API could never answer "that city does not exist", which is exactly what
 * the person booking needs to read.
 *
 * <p>The accepted risk: if one day that empty body starts to mean a real
 * provider defect, we will report it as a nonexistent city. That is why each
 * empty body leaves a WARN (empty is not normal, it is a breach of contract)
 * and there is a test against the real service
 * ({@code RestCityCatalogClientLiveTest}) that fails the day they start
 * returning 404, so we go back to the strict reading.
 *
 * <p>What is <strong>not</strong> tolerated is a body that is present but does
 * not meet the contract (unreadable or without {@code code}): there was an
 * intent to answer and it went wrong, so it is an integration defect and not a
 * "does not exist".
 *
 * <h2>What this client does NOT do</h2>
 * It does not retry or define timeouts, and that is on purpose: this class
 * translates an HTTP response into a result, and nothing else. The three
 * resilience decisions live outside, and each one relies on the classification
 * above without looking at a status code again:
 *
 * <ul>
 *   <li><b>Timeouts</b> → in the {@code ClientHttpRequestFactory} that
 *       {@code AdapterConfiguration} builds (500 ms connect, 2 s read). An
 *       expiry arrives here as a {@code ResourceAccessException}, that is, as a
 *       transient failure, which is what it is.</li>
 *   <li><b>Retries</b> → {@link RetryingCityCatalogClient}, which wraps this
 *       class and repeats only what is transient, with exponential wait and
 *       jitter.</li>
 *   <li><b>Last known value during an outage</b> →
 *       {@code CachingAirportCatalog}, further up still.</li>
 * </ul>
 *
 * <p>Keeping them separate is what lets you test the HTTP translation against
 * a simulated server without waiting for backoffs, and change the retry policy
 * without touching a single line of classification.
 */
public class RestCityCatalogClient implements CityCatalogClient {

    private static final Logger log = LoggerFactory.getLogger(RestCityCatalogClient.class);

    /** Cap on the error body that goes to the log: enough to diagnose without flooding. */
    private static final int MAX_ERROR_BODY = 512;

    /**
     * Latency and result of <b>each</b> call to the catalog.
     *
     * <p>Until now only the whole itinerary was measured
     * ({@code reservations.catalog.fanout}), which with 8 cities in parallel
     * does not tell "one took 6 s" apart from "all eight took 700 ms". They are
     * two different problems: the first is the provider, the second is our
     * budget. That is the decision this metric enables and the other one does
     * not.
     *
     * <p>The tag is {@code outcome} and nothing else. The IATA code is
     * <b>not</b> a tag: there are ~9,000 possible values and the client picks
     * them in the request body, that is, cardinality controlled by a third
     * party. Which city failed is answered by the log, which does carry it as a
     * field.
     */
    public static final String CALL_DURATION = "reservations.catalog.call";

    /**
     * The value of {@code dependency} in the log.
     *
     * <p>It is taken from {@code CachingAirportCatalog} and not written by hand:
     * it is the same name that shows up in the {@code X-Degraded} header and in
     * the tags of {@code reservations.degraded.*} and
     * {@code reservations.requests.degraded}. Two names for the same dependency
     * break the link between the panel and the log, which is exactly what the
     * schema is meant to enable. And that is what happened: the design example
     * said {@code api-catalog} and the code was already publishing
     * {@code airport-catalog}.
     */
    private static final String DEPENDENCY = CachingAirportCatalog.DEPENDENCY;

    /** Template, not the concrete URI: the same criterion as the inbound HTTP route. */
    private static final String OPERATION = "GET /city/{code}";

    private final RestClient restClient;
    private final MeterRegistry registry;

    public RestCityCatalogClient(RestClient restClient, MeterRegistry registry) {
        this.restClient = Objects.requireNonNull(restClient, "RestClient is required");
        this.registry = Objects.requireNonNull(registry, "Meter registry is required");
    }

    /** Without metrics: it is the one the HTTP translation tests use. */
    public RestCityCatalogClient(RestClient restClient) {
        this(restClient, new SimpleMeterRegistry());
    }

    @Override
    public Optional<CatalogCity> findByCode(String code) {
        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("The code to look up is required");
        }

        long startedAt = System.nanoTime();
        try {
            Optional<CatalogCity> city = restClient
                    .get()
                    .uri("/city/{code}", code)
                    .accept(MediaType.APPLICATION_JSON)
                    .exchange((request, response) -> classify(code, response));
            String outcome = city.isPresent() ? "found" : "absent";
            record(outcome, startedAt);
            // The happy path lives at DEBUG and not at INFO: with up to 8
            // cities per POST, one INFO per lookup is 40,000 lines per day to
            // say what the timer above says better and aggregated. When one
            // fails, the line is written.
            call(log.atDebug(), code, outcome).log("Catalog queried");
            return city;
        } catch (ResourceAccessException e) {
            // There was no response: connection refused, DNS, socket closed. It
            // is WARN because there is a fallback and the circuit counts it: the
            // user gets their reservation and nobody has to get out of bed.
            record("unavailable", startedAt);
            call(log.atWarn(), code, "unavailable")
                    .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                    .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                    .log("Could not reach the catalog");
            throw new AirportCatalogUnavailableException(
                    "Could not reach the catalog to look up '%s'".formatted(code), e);
        } catch (AirportCatalogException e) {
            // Already classified and already logged in classify(): it is let
            // through without writing a second line for the same fact. A single
            // line per call is also what keeps the severity ceiling per
            // scenario boundable.
            record(outcomeOf(e), startedAt);
            throw e;
        } catch (RestClientException e) {
            // Client failure that is not a network one: for example, there is
            // no converter for the response. The Jackson message embeds a
            // fragment of the provider body, so it goes through the redactor:
            // it is audit finding 5, which left open exactly the vector
            // LogSanitizer exists to close.
            record("integration", startedAt);
            call(log.atError(), code, "integration")
                    .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                    .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                    .log("HTTP client failure while querying the catalog");
            throw new AirportCatalogIntegrationException(
                    "Failure while querying the catalog for '%s'".formatted(code), e);
        }
    }

    /**
     * The common fields of {@code event=catalog.call}.
     *
     * <p>They are in a single place so the ten calls in this class cannot go
     * out with different sets of fields, which is exactly what the audit found:
     * {@code cityCode} traveled inside the text in the fourteen catalog lines,
     * with one message format per line.
     */
    private static LoggingEventBuilder call(LoggingEventBuilder event, String code, String outcome) {
        return event.addKeyValue(LogFields.EVENT, LogFields.CATALOG_CALL)
                .addKeyValue(LogFields.DEPENDENCY, DEPENDENCY)
                .addKeyValue(LogFields.OPERATION, OPERATION)
                .addKeyValue(LogFields.CITY_CODE, code)
                .addKeyValue(LogFields.OUTCOME, outcome);
    }

    private void record(String outcome, long startedAt) {
        Timer.builder(CALL_DURATION)
                .tags(Tags.of(LogFields.OUTCOME, outcome))
                .description("Latency and result of a catalog lookup, per call")
                .register(registry)
                .record(Duration.ofNanos(System.nanoTime() - startedAt));
    }

    private static String outcomeOf(AirportCatalogException e) {
        if (e instanceof AirportCatalogThrottledException) {
            return "throttled";
        }
        return e instanceof AirportCatalogIntegrationException ? "integration" : "unavailable";
    }

    /**
     * Translates the raw response into the client result.
     *
     * <p>It declares {@code IOException} because reading the status can already
     * fail; the {@code RestClient} wraps it in {@code ResourceAccessException},
     * which is where {@link #findByCode(String)} classifies it as a transient
     * failure.
     */
    private Optional<CatalogCity> classify(
            String code, RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) throws IOException {
        HttpStatusCode status = response.getStatusCode();

        if (status.is2xxSuccessful()) {
            return readCity(code, response);
        }

        if (status.value() == HttpStatus.NOT_FOUND.value()) {
            call(log.atDebug(), code, "absent")
                    .addKeyValue(LogFields.HTTP_STATUS, status.value())
                    .log("The catalog does not know the code");
            return Optional.empty();
        }

        String body = errorBody(response);

        // 429 is 4xx, but it is not our defect: it is the provider asking us
        // to slow down. A dedicated type is thrown so the classifier can decide
        // what the design table says and could not be expressed before: it DOES
        // count for the circuit (which is what really slows the traffic down)
        // and it is NOT retried, because insisting means disobeying the
        // provider and making its saturation worse.
        if (status.value() == HttpStatus.TOO_MANY_REQUESTS.value()) {
            call(log.atWarn(), code, "throttled")
                    .addKeyValue(LogFields.HTTP_STATUS, status.value())
                    .addKeyValue(LogFields.REASON, body)
                    .log("The catalog is throttling us");
            throw new AirportCatalogThrottledException(
                    "The catalog rejected the lookup of '%s' due to too many requests".formatted(code));
        }

        if (status.is5xxServerError()) {
            call(log.atWarn(), code, "unavailable")
                    .addKeyValue(LogFields.HTTP_STATUS, status.value())
                    .addKeyValue(LogFields.REASON, body)
                    .log("The catalog answered with a server error");
            throw new AirportCatalogUnavailableException(
                    "The catalog answered %d when looking up '%s'".formatted(status.value(), code));
        }

        if (status.is4xxClientError()) {
            // This separates what the audit found mixed together (finding 27).
            //
            // 401 and 403 are a credential: no retry fixes it, no POST or PUT
            // can complete and a person is needed now. That is ERROR, and alert
            // 1 sits behind it.
            //
            // 400, 409, 422 and the like are contract issues or a malformed
            // code: repeatable, with no immediate human owner, and watched by
            // RATE. That is WARN. With up to 8 cities per POST, a systematic
            // contract mismatch at ERROR meant 40,000 ERRORs per day in the
            // design's own volume scenario, and an ERROR that shows up a
            // hundred times per hour stops meaning anything.
            boolean credential =
                    status.value() == HttpStatus.UNAUTHORIZED.value() || status.value() == HttpStatus.FORBIDDEN.value();
            call(credential ? log.atError() : log.atWarn(), code, "integration")
                    .addKeyValue(LogFields.HTTP_STATUS, status.value())
                    .addKeyValue(LogFields.REASON, body)
                    .addKeyValue("integration.kind", credential ? "credential" : "contract")
                    .log(
                            credential
                                    ? "The catalog rejected the credential"
                                    : "The catalog rejected the lookup due to contract");
            throw new AirportCatalogIntegrationException(
                    "The catalog rejected the lookup of '%s' with status %d".formatted(code, status.value()));
        }

        // 1xx/3xx make no sense here: the client follows redirects on its own.
        call(log.atError(), code, "integration")
                .addKeyValue(LogFields.HTTP_STATUS, status.value())
                .addKeyValue(LogFields.REASON, body)
                .addKeyValue("integration.kind", "unexpected_status")
                .log("Unexpected response from the catalog");
        throw new AirportCatalogIntegrationException(
                "Unexpected response %d from the catalog when looking up '%s'".formatted(status.value(), code));
    }

    /**
     * Reads the body of a 2xx.
     *
     * <p>An empty body is "I don't know it": that is how the catalog answers an
     * unknown code today. A body that is present but does not meet the contract
     * (unreadable or without {@code code}) is something else, and that does
     * fail: it is the difference between missing data and a broken
     * integration.
     */
    private Optional<CatalogCity> readCity(
            String code, RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) {
        CatalogCity city;
        try {
            city = response.bodyTo(CatalogCity.class);
        } catch (RestClientException e) {
            // Without `e` as the log cause: the Jackson message embeds the
            // fragment of the body it could not parse, and the provider picks
            // that body. It goes redacted and sanitized, like the rest.
            call(log.atError(), code, "integration")
                    .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.OK.value())
                    .addKeyValue(LogFields.EXCEPTION_CLASS, Throwables.rootClassOf(e))
                    .addKeyValue(LogFields.REASON, Throwables.reasonOf(e))
                    .addKeyValue("integration.kind", "unreadable_body")
                    .log("The catalog returned 200 with an unreadable body");
            throw new AirportCatalogIntegrationException(
                    "The catalog returned an unreadable body for '%s'".formatted(code), e);
        }

        if (city == null) {
            // It is read as "I don't know it", which is what this catalog means.
            // It stays at WARN anyway: the contract requires a 404 and until
            // that is met we are reading a convention, not an explicit
            // answer.
            call(log.atWarn(), code, "absent")
                    .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.OK.value())
                    .addKeyValue(LogFields.REASON, "empty body; the contract requires 404")
                    .log("The catalog answered without a body: treated as nonexistent");
            return Optional.empty();
        }

        if (city.code() == null || city.code().isBlank()) {
            call(log.atWarn(), code, "integration")
                    .addKeyValue(LogFields.HTTP_STATUS, HttpStatus.OK.value())
                    .addKeyValue("integration.kind", "contract")
                    .log("The catalog returned a body without 'code'");
            throw new AirportCatalogIntegrationException(
                    "The catalog returned a response without 'code' for '%s'".formatted(code));
        }
        return Optional.of(city);
    }

    /**
     * Excerpt of the error body, only for the log.
     *
     * <p>It is not deserialized against a schema: the published contract types
     * the errors as {@code CityDTO}, which is evidently not what they return,
     * so any mapping would be a guess. It never goes out to the client of our
     * API: it can carry internal provider details.
     */
    /**
     * Provider error body, ready to log.
     *
     * <p>Truncating was not enough. In a text log the record separator is the
     * line break, so a body with {@code \n} does not add a line to our record:
     * it adds whole records. A compromised provider (or simply one that returns
     * an HTML error page) can forge entries that look like ours, right where
     * evidence is later searched for. {@link LogSanitizer} neutralizes control
     * characters in addition to capping the length.
     */
    private static String errorBody(RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) {
        try {
            // Redacted as well as sanitized: a third-party error body can carry
            // an email or a token echoed back exactly as we sent it, and
            // sanitizing only neutralizes control characters. Truncation is
            // still there, and it is still a defense for cost as much as for
            // readability.
            return Throwables.redact(LogSanitizer.sanitize(response.bodyTo(String.class), MAX_ERROR_BODY));
        } catch (RestClientException e) {
            return "<unreadable body>";
        }
    }
}
