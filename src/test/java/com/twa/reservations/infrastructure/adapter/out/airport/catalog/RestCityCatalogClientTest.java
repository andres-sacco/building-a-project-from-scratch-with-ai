package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withException;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.twa.reservations.application.exception.AirportCatalogIntegrationException;
import com.twa.reservations.application.exception.AirportCatalogUnavailableException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

/**
 * The value of these tests is in the classification table: each case pins
 * down which API response means "does not exist", which one is transient and
 * which one is a defect. That is what prevents a refactor from turning a 500
 * from the provider into a rejected reservation.
 */
@DisplayName("RestCityCatalogClient")
class RestCityCatalogClientTest {

    private static final String BASE_URL = "http://catalog.test/api/flights/catalog";
    private static final String CITY_URL = BASE_URL + "/city/BUE";

    private MockRestServiceServer server;
    private RestCityCatalogClient client;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL).defaultHeader("X-API-Key", "secret");
        server = MockRestServiceServer.bindTo(builder).build();
        client = new RestCityCatalogClient(builder.build());
    }

    @Test
    @DisplayName("200: returns the city and sends the credential")
    void returnsCityOn200() {
        server.expect(requestTo(CITY_URL))
                .andExpect(method(org.springframework.http.HttpMethod.GET))
                .andExpect(header("X-API-Key", "secret"))
                .andRespond(withSuccess("""
                        {"name":"Buenos Aires","code":"BUE"}""", MediaType.APPLICATION_JSON));

        assertThat(client.findByCode("BUE")).contains(new CatalogCity("BUE", "Buenos Aires"));
        server.verify();
    }

    @Test
    @DisplayName("200 with extra fields: ignores them instead of failing")
    void ignoresUnknownFields() {
        server.expect(requestTo(CITY_URL)).andRespond(withSuccess("""
                {"name":"Buenos Aires","code":"BUE","timeZone":"America/Argentina/Buenos_Aires",
                 "country":{"name":"Argentina","code":"AR"}}""", MediaType.APPLICATION_JSON));

        assertThat(client.findByCode("BUE")).contains(new CatalogCity("BUE", "Buenos Aires"));
    }

    /**
     * This is how the real service answers today for an unknown code, even
     * though the published contract promises a 404. It is read as "does not
     * exist"; a body that arrives but does not meet the contract is something
     * else and still fails (see the next two tests).
     */
    @Test
    @DisplayName("200 with an empty body: the catalog does not know it")
    void returnsEmptyOnEmpty200() {
        server.expect(requestTo(CITY_URL)).andRespond(withSuccess());

        assertThat(client.findByCode("BUE")).isEmpty();
    }

    @Test
    @DisplayName("404: it is not an error, it is 'I don't know it'")
    void returnsEmptyOn404() {
        server.expect(requestTo(CITY_URL)).andRespond(withStatus(HttpStatus.NOT_FOUND));

        assertThat(client.findByCode("BUE")).isEmpty();
    }

    @Test
    @DisplayName("500: transient failure")
    void failsAsUnavailableOn5xx() {
        server.expect(requestTo(CITY_URL))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR).body("boom"));

        assertThatThrownBy(() -> client.findByCode("BUE"))
                .isInstanceOf(AirportCatalogUnavailableException.class)
                .hasMessageContaining("500");
    }

    @Test
    @DisplayName("429: it is a 4xx but it is treated as transient")
    void failsAsUnavailableOn429() {
        server.expect(requestTo(CITY_URL)).andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));

        assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(AirportCatalogUnavailableException.class);
    }

    @Test
    @DisplayName("401: wrong credential, it is our defect")
    void failsAsIntegrationOn401() {
        server.expect(requestTo(CITY_URL)).andRespond(withStatus(HttpStatus.UNAUTHORIZED));

        assertThatThrownBy(() -> client.findByCode("BUE"))
                .isInstanceOf(AirportCatalogIntegrationException.class)
                .hasMessageContaining("401");
    }

    @Test
    @DisplayName("400: malformed request, it is our defect")
    void failsAsIntegrationOn400() {
        server.expect(requestTo(CITY_URL)).andRespond(withStatus(HttpStatus.BAD_REQUEST));

        assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(AirportCatalogIntegrationException.class);
    }

    @Test
    @DisplayName("200 with an unreadable body: it is not taken as a valid city")
    void failsAsIntegrationOnUnreadableBody() {
        server.expect(requestTo(CITY_URL)).andRespond(withSuccess("no-json", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(AirportCatalogIntegrationException.class);
    }

    @Test
    @DisplayName("200 without 'code': breaks the published contract")
    void failsAsIntegrationOnBodyWithoutCode() {
        server.expect(requestTo(CITY_URL))
                .andRespond(withSuccess("{\"name\":\"Buenos Aires\"}", MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> client.findByCode("BUE"))
                .isInstanceOf(AirportCatalogIntegrationException.class)
                .hasMessageContaining("code");
    }

    @Test
    @DisplayName("connection refused: transient failure")
    void failsAsUnavailableOnConnectionError() {
        server.expect(requestTo(CITY_URL)).andRespond(withException(new ConnectException("connection refused")));

        assertThatThrownBy(() -> client.findByCode("BUE"))
                .isInstanceOf(AirportCatalogUnavailableException.class)
                .hasMessageContaining("Could not reach the catalog");
    }

    /**
     * Today there is no timeout configured, so this case can only happen when
     * the operating system cuts the connection. It is covered anyway: if one
     * is defined tomorrow, it has to keep being classified as transient and
     * not as a defect.
     */
    @Test
    @DisplayName("socket cut: transient failure")
    void failsAsUnavailableOnSocketTimeout() {
        server.expect(requestTo(CITY_URL)).andRespond(withException(new SocketTimeoutException("read timed out")));

        assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(AirportCatalogUnavailableException.class);
    }

    @Test
    @DisplayName("blank code: it does not even go out to the network")
    void rejectsBlankCode() {
        assertThatThrownBy(() -> client.findByCode("  ")).isInstanceOf(IllegalArgumentException.class);

        server.verify();
    }
}
