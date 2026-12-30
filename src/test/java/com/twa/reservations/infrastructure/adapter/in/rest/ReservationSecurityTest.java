package com.twa.reservations.infrastructure.adapter.in.rest;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.port.in.CancelReservationUseCase;
import com.twa.reservations.application.port.in.CreateReservationUseCase;
import com.twa.reservations.application.port.in.GetReservationUseCase;
import com.twa.reservations.application.port.in.ListReservationsUseCase;
import com.twa.reservations.application.port.in.ModifyReservationUseCase;
import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.domain.access.ActorRole;
import com.twa.reservations.domain.access.ReservationAccessDeniedException;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.infrastructure.adapter.in.rest.mapper.ReservationRestMapper;
import com.twa.reservations.infrastructure.security.SecurityConfiguration;
import com.twa.reservations.support.TestFixtures;
import com.twa.reservations.support.WebSliceConfiguration;
import com.twa.reservations.support.WithMockActor;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * What has to <b>fail</b>.
 *
 * <p>{@code ReservationControllerTest} tests the contract with the authorized
 * path; this one tests the other: without a token, with someone else's token,
 * and above the quota. It is the missing half, and it is the one that matters
 * after a security remediation: that the happy path keeps working says nothing
 * about whether improper access is closed.
 *
 * <p>The quota is configured ridiculously low so it can be exhausted in three
 * requests without waiting.
 */
// The quota is turned off here and tested in ReservationQuotaTest, with its
// own context: the counter lives in the filter, which is a bean of the
// context, so sharing it between the tests of this class would make the
// result depend on the execution order.
@WebMvcTest(value = ReservationController.class, properties = "reservations.security.rate-limit.enabled=false")
@Import({
    ReservationRestMapper.class,
    SecurityConfiguration.class,
    WebSliceConfiguration.class,
    TestVersionCacheConfiguration.class
})
@DisplayName("HTTP edge security")
class ReservationSecurityTest {

    private static final String BODY = """
            {
              "itinerary": {
                "price": "1250.50",
                "currency": "USD",
                "segments": [
                  {
                    "originAirportCode": "EZE",
                    "destinationAirportCode": "SCL",
                    "airline": "AEROLINEAS ARGENTINAS",
                    "departureAt": "2026-10-21T12:00:00Z"
                  }
                ]
              },
              "passengers": [
                {
                  "firstName": "Ana",
                  "lastName": "Pérez",
                  "birthDate": "1990-05-20",
                  "documentNumber": "30123456"
                }
              ]
            }
            """;

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private CreateReservationUseCase createReservation;

    @MockitoBean
    private GetReservationUseCase getReservation;

    @MockitoBean
    private ListReservationsUseCase listReservations;

    @MockitoBean
    private ModifyReservationUseCase modifyReservation;

    @MockitoBean
    private CancelReservationUseCase cancelReservation;

    // ------------------------------------------------------------------
    // Without credentials
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("Without a token")
    @WithAnonymousUser
    class Anonymous {

        @Test
        @DisplayName("the five operations respond 401 and none reaches the use case")
        void everyOperationRequiresAToken() throws Exception {
            mockMvc.perform(get("/v1/reservations/10")).andExpect(status().isUnauthorized());
            mockMvc.perform(get("/v1/reservations")).andExpect(status().isUnauthorized());
            mockMvc.perform(post("/v1/reservations")
                            .header(
                                    ReservationController.IDEMPOTENCY_KEY_HEADER,
                                    UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(BODY))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(put("/v1/reservations/10")
                            .header(HttpHeaders.IF_MATCH, "\"0\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(BODY))
                    .andExpect(status().isUnauthorized());
            mockMvc.perform(delete("/v1/reservations/10").header(HttpHeaders.IF_MATCH, "\"0\""))
                    .andExpect(status().isUnauthorized());

            verifyNoInteractions(
                    createReservation, getReservation, listReservations, modifyReservation, cancelReservation);
        }

        @Test
        @DisplayName("the 401 uses the same error body as the rest of the API")
        void unauthorizedUsesProblemJson() throws Exception {
            mockMvc.perform(get("/v1/reservations/10"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"))
                    .andExpect(jsonPath("$.instance").value("/v1/reservations/10"))
                    .andExpect(header().string(
                                    HttpHeaders.WWW_AUTHENTICATE, org.hamcrest.Matchers.containsString("Bearer")));
        }

        @Test
        @DisplayName("the detail does not say why it failed: it would be a guide for whoever is trying tokens")
        void doesNotExplainWhy() throws Exception {
            mockMvc.perform(get("/v1/reservations/10").header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.detail").value("The request requires a valid Bearer token."));
        }

        @Test
        @DisplayName("a route that does not exist cannot be explored without a token either")
        void unknownRoutesAreClosedToo() throws Exception {
            mockMvc.perform(get("/v1/internal/whatever")).andExpect(status().isUnauthorized());
            mockMvc.perform(get("/actuator/metrics")).andExpect(status().isUnauthorized());
        }

        @Test
        @DisplayName("the contract and the UI do not require a token: requiring it would make them unusable")
        void theContractStaysReachable() throws Exception {
            // A 401 here would arrive before the screen where you press
            // "Authorize" exists, and the UI fetches the document through XHR
            // without credentials. The T-08 control is the switch that turns
            // them off in production, not a rule that also breaks them.
            //
            // springdoc is not in this slice, so the mapping does not exist:
            // what is verified is that the chain allows the route (404 and not
            // 401), just like with the probes.
            mockMvc.perform(get("/swagger-ui/index.html")).andExpect(status().isNotFound());
            mockMvc.perform(get("/v3/api-docs")).andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("the health probe does respond: the orchestrator queries it and it reveals nothing")
        void healthProbesStayOpen() throws Exception {
            // Without actuator in the slice the mapping does not exist, but the
            // chain does not reject it: the response is 404 and not 401, which
            // is what is verified (that the rule allows the route).
            mockMvc.perform(get("/actuator/health")).andExpect(status().isNotFound());
        }
    }

    // ------------------------------------------------------------------
    // With someone else's token
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("With another user's token")
    @WithMockActor(email = TestFixtures.OTHER_USER_EMAIL, firstName = "Bruno", lastName = "Díaz")
    class Stranger {

        @Test
        @DisplayName("someone else's reservation responds 404, indistinguishable from a nonexistent one")
        void aForeignReservationLooksMissing() throws Exception {
            // The use case already decided: it returns the same error as if it
            // did not exist. What is verified here is that the adapter does not
            // turn it into something else (a 403 here would reopen enumeration).
            when(getReservation.get(any())).thenThrow(new ReservationNotFoundException(ReservationId.of(10L)));

            mockMvc.perform(get("/v1/reservations/10"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("RESERVATION_NOT_FOUND"));
        }

        @Test
        @DisplayName("the use case receives the real identity, not that of the reservation owner")
        void theUseCaseSeesTheRealCaller() throws Exception {
            when(getReservation.get(any())).thenReturn(TestFixtures.storedReservation(0L));

            mockMvc.perform(get("/v1/reservations/10")).andExpect(status().isOk());

            var query =
                    org.mockito.ArgumentCaptor.<com.twa.reservations.application.port.in.GetReservationQuery>captor();
            verify(getReservation).get(query.capture());
            org.assertj.core.api.Assertions.assertThat(
                            query.getValue().actor().email().value())
                    .isEqualTo(TestFixtures.OTHER_USER_EMAIL);
        }

        @Test
        @DisplayName("asking for another user's listing responds 403 and does not leak its content")
        void listingSomeoneElseIsForbidden() throws Exception {
            when(listReservations.list(any())).thenThrow(new ReservationAccessDeniedException("not allowed"));

            mockMvc.perform(get("/v1/reservations").param("userId", TestFixtures.USER_EMAIL))
                    .andExpect(status().isForbidden())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                    // The detail is fixed: it reflects neither the requester's
                    // email nor the request.
                    .andExpect(jsonPath("$.detail").value("The requester cannot query reservations of another user."));
        }
    }

    // ------------------------------------------------------------------
    // Backoffice
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("With the backoffice role")
    @WithMockActor(
            email = "support@twa.example",
            firstName = "Support",
            lastName = "Reservations",
            roles = ActorRole.BACKOFFICE)
    class Backoffice {

        @Test
        @DisplayName("the role reaches the use case: the domain makes the decision, not the filter")
        void theRoleReachesTheUseCase() throws Exception {
            when(listReservations.list(any())).thenReturn(ResultPage.empty(0, 20));

            mockMvc.perform(get("/v1/reservations").param("userId", TestFixtures.USER_EMAIL))
                    .andExpect(status().isOk());

            var query =
                    org.mockito.ArgumentCaptor.<com.twa.reservations.application.port.in.ListReservationsQuery>captor();
            verify(listReservations).list(query.capture());
            org.assertj.core.api.Assertions.assertThat(query.getValue().actor().actsOnBehalfOfOthers())
                    .isTrue();
        }
    }

    // ------------------------------------------------------------------
    // Security headers
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("Response headers")
    @WithMockActor
    class SecurityHeaders {

        @Test
        @DisplayName("declares HSTS, nosniff and framing deny")
        void emitsSecurityHeaders() throws Exception {
            when(getReservation.get(any())).thenReturn(TestFixtures.storedReservation(0L));

            mockMvc.perform(get("/v1/reservations/10").secure(true))
                    .andExpect(status().isOk())
                    .andExpect(header().string(
                                    "Strict-Transport-Security",
                                    org.hamcrest.Matchers.containsString("max-age=31536000")))
                    .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                    .andExpect(header().string("X-Frame-Options", "DENY"))
                    .andExpect(header().string("Referrer-Policy", "no-referrer"));
        }

        @Test
        @DisplayName("the authenticated response is still no-store")
        void authenticatedResponsesAreNotStored() throws Exception {
            when(getReservation.get(any())).thenReturn(TestFixtures.storedReservation(0L));

            mockMvc.perform(get("/v1/reservations/10"))
                    .andExpect(header().string(
                                    HttpHeaders.CACHE_CONTROL, org.hamcrest.Matchers.containsString("no-store")));
        }

        @Test
        @DisplayName("returns a correlation id to be able to trace the request")
        void emitsACorrelationId() throws Exception {
            when(getReservation.get(any())).thenReturn(TestFixtures.storedReservation(0L));

            mockMvc.perform(get("/v1/reservations/10")).andExpect(header().exists("X-Correlation-Id"));
        }
    }
}
