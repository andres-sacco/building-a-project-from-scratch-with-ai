package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import com.twa.reservations.application.exception.UnknownAirportException;
import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.application.service.AirportExistenceValidator;
import com.twa.reservations.domain.model.AirportCode;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.infrastructure.adapter.out.airport.CachingAirportCatalog;
import com.twa.reservations.infrastructure.cache.InMemoryCacheStore;
import com.twa.reservations.support.TestFixtures;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/**
 * The validation that runs on every POST and PUT, with the real chain wired:
 * validator → cache → port adapter → retries → HTTP client.
 *
 * <p>The {@code RestCityCatalogClient} tests check how each HTTP response is
 * translated. What is tested here is the consequence for the request, which
 * is what matters to whoever books: what is rejected, what is propagated and
 * how many times we go out to the network. Without this, the difference
 * between "that city does not exist" and "the catalog is down" could be lost
 * at any point of the chain without anything failing.
 */
@DisplayName("Itinerary city validation")
class CityCatalogValidationTest {

    private static final String BASE_URL = "http://catalog.test/api/flights/catalog";

    private static final AirportCode BUE = AirportCode.of("BUE");
    private static final AirportCode SCL = AirportCode.of("SCL");
    private static final AirportCode MIA = AirportCode.of("MIA");

    private static final RetryingCityCatalogClient.Retry RETRY =
            new RetryingCityCatalogClient.Retry(3, Duration.ofMillis(10), Duration.ofMillis(40));

    private MockRestServiceServer server;
    private AirportExistenceValidator validator;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        // No fixed order: the validator walks the cities of the itinerary and
        // the order of those queries is not part of the contract.
        server = MockRestServiceServer.bindTo(builder).ignoreExpectOrder(true).build();

        // The sleeper does not sleep: what is tested here is the chain, not the clock.
        // The backoff policy has its own tests.
        CityCatalogClient client =
                new RetryingCityCatalogClient(new RestCityCatalogClient(builder.build()), RETRY, duration -> true);

        AirportCatalogPort catalog = new CachingAirportCatalog(
                new CatalogCityResolver(client, new SimpleMeterRegistry()),
                new InMemoryCacheStore(TestFixtures.fixedClock(), 100),
                new CachingAirportCatalog.Ttl(Duration.ofMinutes(30), Duration.ofMinutes(5), Duration.ofHours(2)),
                TestFixtures.fixedClock());
        validator = new AirportExistenceValidator(catalog);
    }

    @Test
    @DisplayName("all the cities exist: the request goes on")
    void acceptsItineraryWithKnownCities() {
        expectCity("BUE", "Buenos Aires");
        expectCity("SCL", "Santiago");
        expectCity("MIA", "Miami");

        assertThatCode(() -> validator.validate(connectingItinerary())).doesNotThrowAnyException();

        server.verify();
    }

    @Test
    @DisplayName("the catalog does not know a city: the request is rejected and the city is named")
    void rejectsItineraryWithUnknownCity() {
        expectCity("BUE", "Buenos Aires");
        expectCity("SCL", "Santiago");
        server.expect(requestTo(BASE_URL + "/city/MIA")).andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThatThrownBy(() -> validator.validate(connectingItinerary()))
                .isInstanceOf(UnknownAirportException.class)
                .hasMessageContaining("MIA");
    }

    /**
     * The case that justifies the whole failure classification: a catalog that
     * is down cannot be translated into "unknown city". If this failed, the
     * system would reject perfectly valid reservations with a 400 every time
     * the provider goes down, and the client would rush to fix data that is
     * correct.
     */
    @Test
    @DisplayName("the catalog is down: the request is not rejected, the failure is propagated")
    void propagatesCatalogOutageInsteadOfRejecting() {
        // Both cities are declared because the resolver asks for the WHOLE
        // itinerary and no longer stops at the first one that fails. This is
        // deliberate: in production the cities are resolved in parallel, and
        // a failure in one cannot invalidate the ones that were resolved —the
        // fallback depends on that to have something to hold on to—.
        server.expect(ExpectedCount.manyTimes(), requestTo(BASE_URL + "/city/BUE"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        server.expect(ExpectedCount.manyTimes(), requestTo(BASE_URL + "/city/SCL"))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));

        assertThatThrownBy(() -> validator.validate(directItinerary()))
                .isInstanceOf(AirportCatalogUnavailableException.class);
    }

    /**
     * This is how the real catalog answers today for a code it does not know:
     * 200 with no body instead of the 404 the contract promises. The request
     * has to end just like with a 404 —rejected and naming the code— and not
     * in an internal error: for whoever books, a typo has to be a 400 that
     * tells them what to fix.
     */
    @Test
    @DisplayName("the catalog answers an empty 200: the request is rejected as a nonexistent city")
    void treatsEmptyResponseAsUnknownCity() {
        expectCity("BUE", "Buenos Aires");
        server.expect(ExpectedCount.manyTimes(), requestTo(BASE_URL + "/city/SCL"))
                .andRespond(withSuccess());

        assertThatThrownBy(() -> validator.validate(directItinerary()))
                .isInstanceOf(UnknownAirportException.class)
                .hasMessageContaining("SCL");
    }

    /**
     * The limit of the previous tolerance: if the body arrives but does not
     * meet the contract, there was an intent to answer and it went wrong. That
     * is a broken integration, not a missing city, and it cannot end in a 400
     * that blames the client.
     */
    @Test
    @DisplayName("the catalog answers with a body without 'code': it fails, it is not a nonexistent city")
    void doesNotTreatMalformedBodyAsUnknownCity() {
        expectCity("BUE", "Buenos Aires");
        server.expect(ExpectedCount.manyTimes(), requestTo(BASE_URL + "/city/SCL"))
                .andRespond(withSuccess("{\"name\":\"Santiago\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> validator.validate(directItinerary()))
                .isInstanceOf(AirportCatalogIntegrationException.class);
    }

    @Test
    @DisplayName("two requests with the same city: the catalog is queried only once")
    void cachesAcrossRequests() {
        expectCity("BUE", "Buenos Aires");
        expectCity("SCL", "Santiago");

        validator.validate(directItinerary());
        validator.validate(directItinerary());

        // With expectations of a single call, a second trip to the network would fail the test.
        server.verify();
    }

    @Test
    @DisplayName("a transient 503 is retried and the request goes on: the user does not see the outage")
    void retriesTransientFailures() {
        // First attempt 503, second 200. This is the case that justifies the
        // retries: without them, a hiccup in the provider rejects a perfectly
        // valid reservation.
        server.expect(requestTo(BASE_URL + "/city/BUE")).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        expectCity("BUE", "Buenos Aires");
        expectCity("SCL", "Santiago");

        assertThatCode(() -> validator.validate(directItinerary())).doesNotThrowAnyException();

        server.verify();
    }

    /**
     * This test used to verify the opposite, and the change is deliberate.
     *
     * <p>Retrying a {@code 429} means disobeying the provider that has just
     * explicitly asked us to slow down, and it makes its saturation worse just
     * when it is asking for room to breathe. The right thing is not to insist,
     * to <strong>count it for the circuit</strong>, which is what really stops
     * the traffic, and to fall back to the stored value. Both halves of that
     * decision live in the failure classifier: the dedicated type
     * {@code AirportCatalogThrottledException} is what lets "counts" and
     * "is retried" stop being the same boolean.
     */
    @Test
    @DisplayName("a 429 is NOT retried: insisting means disobeying the provider that asked for room")
    void doesNotRetryRateLimiting() {
        server.expect(ExpectedCount.once(), requestTo(BASE_URL + "/city/BUE"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
        server.expect(ExpectedCount.once(), requestTo(BASE_URL + "/city/SCL"))
                .andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThatThrownBy(() -> validator.validate(directItinerary()))
                .isInstanceOf(AirportCatalogUnavailableException.class);

        server.verify();
    }

    @Test
    @DisplayName("a 401 is not retried: insisting does not fix the credential")
    void doesNotRetryABrokenIntegration() {
        // Exactly one call: with ExpectedCount.once(), a retry would fail
        // the test.

        server.expect(ExpectedCount.once(), requestTo(BASE_URL + "/city/BUE"))
                .andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        assertThatThrownBy(() -> validator.validate(directItinerary()))
                .isInstanceOf(AirportCatalogIntegrationException.class);

        server.verify();
    }

    private void expectCity(String code, String name) {
        server.expect(requestTo(BASE_URL + "/city/" + code))
                .andRespond(withSuccess(
                        "{\"name\":\"%s\",\"code\":\"%s\"}".formatted(name, code), MediaType.APPLICATION_JSON));
    }

    private static Itinerary directItinerary() {
        return Itinerary.newItinerary(
                TestFixtures.price(), List.of(TestFixtures.newSegment(BUE, SCL, TestFixtures.DEPARTURE)));
    }

    private static Itinerary connectingItinerary() {
        return Itinerary.newItinerary(
                TestFixtures.price(),
                List.of(
                        TestFixtures.newSegment(BUE, SCL, TestFixtures.DEPARTURE),
                        TestFixtures.newSegment(SCL, MIA, TestFixtures.CONNECTION_DEPARTURE)));
    }
}
