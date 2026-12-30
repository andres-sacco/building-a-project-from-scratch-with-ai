package com.twa.reservations.infrastructure.adapter.in.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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

import com.twa.reservations.application.exception.ConcurrentUpdateException;
import com.twa.reservations.application.exception.DuplicateReservationException;
import com.twa.reservations.application.exception.ReservationNotFoundException;
import com.twa.reservations.application.exception.UnknownAirportException;
import com.twa.reservations.application.exception.UnknownUserException;
import com.twa.reservations.application.port.in.CancelReservationCommand;
import com.twa.reservations.application.port.in.CancelReservationUseCase;
import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.CreateReservationResult;
import com.twa.reservations.application.port.in.CreateReservationUseCase;
import com.twa.reservations.application.port.in.GetReservationQuery;
import com.twa.reservations.application.port.in.GetReservationUseCase;
import com.twa.reservations.application.port.in.ListReservationsQuery;
import com.twa.reservations.application.port.in.ListReservationsUseCase;
import com.twa.reservations.application.port.in.ModifyReservationCommand;
import com.twa.reservations.application.port.in.ModifyReservationUseCase;
import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.application.query.ReservationSortBy;
import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.application.query.SortDirection;
import com.twa.reservations.domain.exception.InvalidItineraryException;
import com.twa.reservations.domain.exception.ItineraryAlreadyDepartedException;
import com.twa.reservations.domain.exception.ReservationAlreadyCancelledException;
import com.twa.reservations.domain.exception.ReservationNotModifiableException;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.infrastructure.adapter.in.rest.mapper.ReservationRestMapper;
import com.twa.reservations.infrastructure.security.SecurityConfiguration;
import com.twa.reservations.support.TestFixtures;
import com.twa.reservations.support.WebSliceConfiguration;
import com.twa.reservations.support.WithMockActor;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Slice of the REST adapter: only the web layer, with the inbound ports
 * mocked.
 *
 * <p>It is the test that verifies the HTTP contract and nothing else: which
 * status code comes out, which headers, what shape the JSON has and which
 * command the use case receives. That the use case does the right thing is
 * already tested by its own tests, and that everything fits together against a
 * real database is tested by {@code ReservationApiIT}.
 */
@WebMvcTest(
        value = ReservationController.class,
        // The request quota is turned off in this slice: here the HTTP
        // contract is tested, and a counter shared among ~40 tests would make
        // the result depend on the execution order. It has its own test
        // (RateLimitFilterTest) and its own edge test (ReservationSecurityTest).
        properties = "reservations.security.rate-limit.enabled=false")
@Import({
    ReservationRestMapper.class,
    TestVersionCacheConfiguration.class,
    SecurityConfiguration.class,
    WebSliceConfiguration.class
})
// The real security chain is part of the slice: without it these tests would
// test a controller that does not exist in production: none of these requests
// would get through. The actor is the holder of the TestFixtures reservations;
// the tests that need another identity (or none) declare it on the method.
@WithMockActor
@DisplayName("Reservations API")
class ReservationControllerTest {

    private static final String IDEMPOTENCY_KEY = "3f1a9c7e-0f6e-4a39-9d2c-8b5f0c1e7a44";

    /** No {@code user} object: the buyer comes from the token. */
    private static final String CREATE_BODY = """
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

    private static final String UPDATE_BODY = """
            {
              "itinerary": {
                "price": "1980.00",
                "currency": "USD",
                "segments": [
                  {
                    "originAirportCode": "EZE",
                    "destinationAirportCode": "SCL",
                    "airline": "AEROLINEAS ARGENTINAS",
                    "departureAt": "2026-10-21T12:00:00Z"
                  },
                  {
                    "originAirportCode": "SCL",
                    "destinationAirportCode": "MAD",
                    "airline": "IBERIA",
                    "departureAt": "2026-10-21T18:00:00Z"
                  }
                ]
              }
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

    @Autowired
    private ReservationVersionCache versionCache;

    /** The read query the controller builds for the default actor. */
    private static GetReservationQuery queryFor(long reservationId) {
        return new GetReservationQuery(ReservationId.of(reservationId), TestFixtures.owner());
    }

    /** The context is shared between the tests of the class; the cache should not be. */
    @BeforeEach
    void resetVersionCache() {
        List.of(1L, 10L, 999L).forEach(id -> versionCache.forget(ReservationId.of(id)));
    }

    @Nested
    @DisplayName("POST /v1/reservations")
    class Create {

        @Test
        @DisplayName("responds 201 with Location and ETag, and translates the body into the command")
        void createsReservation() throws Exception {
            Reservation stored = TestFixtures.storedReservation(0L);
            when(createReservation.create(any())).thenReturn(CreateReservationResult.created(stored));

            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CREATE_BODY))
                    .andExpect(status().isCreated())
                    .andExpect(header().string("Location", "/v1/reservations/10"))
                    .andExpect(header().string("ETag", "\"0\""))
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.id").value("10"))
                    .andExpect(jsonPath("$.status").value("PENDING"))
                    .andExpect(jsonPath("$.userId").value("ana.perez@example.com"))
                    .andExpect(jsonPath("$.itinerary.origin").value("EZE"))
                    .andExpect(jsonPath("$.itinerary.destination").value("SCL"))
                    .andExpect(jsonPath("$.itinerary.price.amount").value("1250.50"))
                    .andExpect(jsonPath("$.itinerary.price.currency").value("USD"))
                    .andExpect(jsonPath("$.itinerary.segments[0].position").value(1))
                    .andExpect(jsonPath("$.passengers[0].firstName").value("Ana"))
                    .andExpect(jsonPath("$.cancelledAt").doesNotExist());

            ArgumentCaptor<CreateReservationCommand> command = ArgumentCaptor.captor();
            verify(createReservation).create(command.capture());
            // The buyer did not come from the body (the body no longer carries
            // it): it came from the authenticated actor.
            assertThat(command.getValue().actor().email().value()).isEqualTo(TestFixtures.USER_EMAIL);
            assertThat(command.getValue().actor().firstName()).isEqualTo("Ana");
            assertThat(command.getValue().idempotencyKey()).isEqualTo(IDEMPOTENCY_KEY);
            assertThat(command.getValue().itinerary().segments()).hasSize(1);
            assertThat(command.getValue().passengers()).hasSize(1);
        }

        @Test
        @DisplayName("a retry with the same key responds 200 and not 201")
        void repliesOkOnRetry() throws Exception {
            when(createReservation.create(any()))
                    .thenReturn(CreateReservationResult.alreadyExisted(TestFixtures.storedReservation(2L)));

            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CREATE_BODY))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("Location"))
                    .andExpect(header().string("ETag", "\"2\""))
                    .andExpect(jsonPath("$.id").value("10"));
        }

        @Test
        @DisplayName("if it loses the race on the key, it retries once and returns the winning reservation")
        void retriesOnceWhenLosingTheIdempotencyRace() throws Exception {
            when(createReservation.create(any()))
                    .thenThrow(new DuplicateReservationException(TestFixtures.IDEMPOTENCY_KEY, null))
                    .thenReturn(CreateReservationResult.alreadyExisted(TestFixtures.storedReservation(0L)));

            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CREATE_BODY))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value("10"));

            verify(createReservation, times(2)).create(any());
        }

        @Test
        @DisplayName("if the retry also loses, it responds 409 instead of insisting")
        void repliesConflictWhenTheRaceCannotBeResolved() throws Exception {
            when(createReservation.create(any()))
                    .thenThrow(new DuplicateReservationException(TestFixtures.IDEMPOTENCY_KEY, null));

            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CREATE_BODY))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

            verify(createReservation, times(2)).create(any());
        }

        @Test
        @DisplayName("without the idempotency header it responds 400 and does not reach the use case")
        void rejectsMissingIdempotencyKey() throws Exception {
            mockMvc.perform(post("/v1/reservations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CREATE_BODY))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").exists());

            verifyNoInteractions(createReservation);
        }

        @Test
        @DisplayName("with an idempotency key that is not a UUID it responds 400")
        void rejectsMalformedIdempotencyKey() throws Exception {
            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, "not-a-uuid")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CREATE_BODY))
                    .andExpect(status().isBadRequest());

            verifyNoInteractions(createReservation);
        }

        @Test
        @DisplayName("an invalid body responds 400 with the field-by-field detail")
        void rejectsInvalidBody() throws Exception {
            String invalid = """
                    {
                      "itinerary": {
                        "price": "-5",
                        "currency": "dollars",
                        "segments": []
                      },
                      "passengers": []
                    }
                    """;

            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(invalid))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.instance").value("/v1/reservations"))
                    .andExpect(jsonPath("$.errors[*].field")
                            .value(org.hamcrest.Matchers.hasItems(
                                    "itinerary.price", "itinerary.currency", "itinerary.segments", "passengers")));

            verifyNoInteractions(createReservation);
        }

        @Test
        @DisplayName("a nonexistent user is 400 and not 404: what is wrong is a field in the body")
        void mapsUnknownUserToBadRequest() throws Exception {
            when(createReservation.create(any())).thenThrow(new UnknownUserException(TestFixtures.USER_ID, null));

            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CREATE_BODY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("USER_NOT_FOUND"));
        }

        @Test
        @DisplayName("an airport outside the catalog responds 400")
        void mapsUnknownAirportToBadRequest() throws Exception {
            when(createReservation.create(any())).thenThrow(new UnknownAirportException(List.of(TestFixtures.EZE)));

            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CREATE_BODY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("UNKNOWN_AIRPORT"));
        }

        @Test
        @DisplayName("a domain rule responds 400 with its code")
        void mapsDomainRuleToBadRequest() throws Exception {
            when(createReservation.create(any()))
                    .thenThrow(new ItineraryAlreadyDepartedException("The first segment already departed"));

            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(CREATE_BODY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("ITINERARY_ALREADY_DEPARTED"));
        }
    }

    @Nested
    @DisplayName("GET /v1/reservations/{id}")
    class GetById {

        @Test
        @DisplayName("responds 200 with the reservation and its ETag")
        void returnsReservation() throws Exception {
            when(getReservation.get(queryFor(10L))).thenReturn(TestFixtures.storedReservation(3L));

            mockMvc.perform(get("/v1/reservations/10"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("ETag", "\"3\""))
                    .andExpect(jsonPath("$.id").value("10"))
                    .andExpect(jsonPath("$.passengers[0].documentNumber").value("30123456"))
                    .andExpect(jsonPath("$.createdAt").value("2026-10-01T12:00:00Z"));
        }

        @Test
        @DisplayName("a cancelled reservation reports the cancellation date")
        void exposesCancellationInstant() throws Exception {
            when(getReservation.get(any())).thenReturn(TestFixtures.storedReservation(4L, ReservationStatus.CANCELLED));

            mockMvc.perform(get("/v1/reservations/10"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("CANCELLED"))
                    .andExpect(jsonPath("$.cancelledAt").value("2026-10-01T12:00:00Z"));
        }

        @Test
        @DisplayName("if it does not exist it responds 404")
        void returnsNotFound() throws Exception {
            when(getReservation.get(any())).thenThrow(new ReservationNotFoundException(ReservationId.of(999L)));

            mockMvc.perform(get("/v1/reservations/999"))
                    .andExpect(status().isNotFound())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("RESERVATION_NOT_FOUND"))
                    .andExpect(jsonPath("$.instance").value("/v1/reservations/999"));
        }

        @Test
        @DisplayName("a non-numeric id responds 400")
        void rejectsNonNumericId() throws Exception {
            mockMvc.perform(get("/v1/reservations/abc")).andExpect(status().isBadRequest());

            verifyNoInteractions(getReservation);
        }

        @Test
        @DisplayName("the response is no-store: the body carries the ID document and date of birth")
        void forbidsIntermediateCaching() throws Exception {
            when(getReservation.get(any())).thenReturn(TestFixtures.storedReservation(3L));

            mockMvc.perform(get("/v1/reservations/10"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")))
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("private")));
        }

        @Test
        @DisplayName(
                "with the version already cached, a matching If-None-Match responds 304 without touching the source")
        void servesNotModifiedFromCache() throws Exception {
            versionCache.remember(ReservationId.of(10L), 3L);

            mockMvc.perform(get("/v1/reservations/10").header(HttpHeaders.IF_NONE_MATCH, "\"3\""))
                    .andExpect(status().isNotModified())
                    .andExpect(header().string("ETag", "\"3\""))
                    .andExpect(content().string(""));

            // This is the saving that justifies the cache: no query, no
            // hydration of five tables, no serialized passenger field.
            verifyNoInteractions(getReservation);
        }

        @Test
        @DisplayName(
                "with a cold cache it reads from the source and still responds 304: it saves the payload, not the query")
        void servesNotModifiedAfterReadingTheOrigin() throws Exception {
            when(getReservation.get(queryFor(10L))).thenReturn(TestFixtures.storedReservation(3L));

            mockMvc.perform(get("/v1/reservations/10").header(HttpHeaders.IF_NONE_MATCH, "\"3\""))
                    .andExpect(status().isNotModified())
                    .andExpect(header().string("ETag", "\"3\""))
                    .andExpect(content().string(""));

            verify(getReservation, times(1)).get(queryFor(10L));
        }

        @Test
        @DisplayName("the first read leaves the version cached for the next one")
        void populatesTheCacheOnRead() throws Exception {
            when(getReservation.get(queryFor(10L))).thenReturn(TestFixtures.storedReservation(3L));

            mockMvc.perform(get("/v1/reservations/10")).andExpect(status().isOk());

            assertThat(versionCache.find(ReservationId.of(10L))).hasValue(3L);
        }

        @Test
        @DisplayName("with an If-None-Match of another version it returns the full representation")
        void returnsFullBodyWhenTheVersionChanged() throws Exception {
            versionCache.remember(ReservationId.of(10L), 4L);
            when(getReservation.get(queryFor(10L))).thenReturn(TestFixtures.storedReservation(4L));

            mockMvc.perform(get("/v1/reservations/10").header(HttpHeaders.IF_NONE_MATCH, "\"3\""))
                    .andExpect(status().isOk())
                    .andExpect(header().string("ETag", "\"4\""))
                    .andExpect(jsonPath("$.id").value("10"));
        }

        @Test
        @DisplayName("a malformed If-None-Match is not a 400: it returns the full representation")
        void tolerantWithMalformedIfNoneMatch() throws Exception {
            when(getReservation.get(any())).thenReturn(TestFixtures.storedReservation(3L));

            mockMvc.perform(get("/v1/reservations/10").header(HttpHeaders.IF_NONE_MATCH, "basura"))
                    .andExpect(status().isOk())
                    .andExpect(header().string("ETag", "\"3\""));
        }

        @Test
        @DisplayName("without If-None-Match the cached version is not used: a 304 is never returned by mistake")
        void ignoresTheCacheWithoutTheHeader() throws Exception {
            versionCache.remember(ReservationId.of(10L), 3L);
            when(getReservation.get(queryFor(10L))).thenReturn(TestFixtures.storedReservation(3L));

            mockMvc.perform(get("/v1/reservations/10"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value("10"));

            verify(getReservation, times(1)).get(queryFor(10L));
        }
    }

    @Nested
    @DisplayName("GET /v1/reservations")
    class ListAll {

        @Test
        @DisplayName("without parameters it applies the first page and the default sort order")
        void appliesDefaults() throws Exception {
            when(listReservations.list(any()))
                    .thenReturn(new ResultPage<>(List.of(TestFixtures.storedReservation(0L)), 0, 20, 1L));

            mockMvc.perform(get("/v1/reservations"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(1)))
                    .andExpect(jsonPath("$.items[0].id").value("10"))
                    .andExpect(jsonPath("$.page.number").value(0))
                    .andExpect(jsonPath("$.page.size").value(20))
                    .andExpect(jsonPath("$.page.totalElements").value(1))
                    .andExpect(jsonPath("$.page.totalPages").value(1));

            ArgumentCaptor<ListReservationsQuery> query = ArgumentCaptor.captor();
            verify(listReservations).list(query.capture());
            ReservationSearchCriteria criteriaValue = query.getValue().criteria();
            assertThat(criteriaValue.page()).isZero();
            assertThat(criteriaValue.size()).isEqualTo(20);
            assertThat(criteriaValue.sortBy()).isEqualTo(ReservationSortBy.CREATED_AT);
            assertThat(criteriaValue.direction()).isEqualTo(SortDirection.DESC);
            assertThat(criteriaValue.userEmail()).isEmpty();
            assertThat(criteriaValue.statuses()).isEmpty();
        }

        @Test
        @DisplayName("the page cannot be stored either: it carries the passengers of up to 100 reservations")
        void forbidsIntermediateCaching() throws Exception {
            when(listReservations.list(any())).thenReturn(ResultPage.empty(0, 20));

            mockMvc.perform(get("/v1/reservations"))
                    .andExpect(status().isOk())
                    .andExpect(header().string(HttpHeaders.CACHE_CONTROL, containsString("no-store")));
        }

        @Test
        @DisplayName("translates filters, pagination and sort order into the search criteria")
        void translatesFilters() throws Exception {
            when(listReservations.list(any())).thenReturn(ResultPage.empty(2, 5));

            mockMvc.perform(get("/v1/reservations")
                            .param("userId", "ana.perez@example.com")
                            .param("status", "PENDING", "CONFIRMED")
                            .param("departureFrom", "2026-10-01T00:00:00Z")
                            .param("departureTo", "2026-10-31T23:59:59Z")
                            .param("page", "2")
                            .param("size", "5")
                            .param("sort", "firstDepartureAt,asc"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.items", org.hamcrest.Matchers.hasSize(0)))
                    .andExpect(jsonPath("$.page.totalElements").value(0));

            ArgumentCaptor<ListReservationsQuery> query = ArgumentCaptor.captor();
            verify(listReservations).list(query.capture());
            ReservationSearchCriteria value = query.getValue().criteria();
            assertThat(value.userEmail())
                    .map(com.twa.reservations.domain.model.Email::value)
                    .contains("ana.perez@example.com");
            assertThat(value.statuses())
                    .containsExactlyInAnyOrder(ReservationStatus.PENDING, ReservationStatus.CONFIRMED);
            assertThat(value.departureFrom()).isPresent();
            assertThat(value.departureTo()).isPresent();
            assertThat(value.page()).isEqualTo(2);
            assertThat(value.size()).isEqualTo(5);
            assertThat(value.sortBy()).isEqualTo(ReservationSortBy.FIRST_DEPARTURE_AT);
            assertThat(value.direction()).isEqualTo(SortDirection.ASC);
        }

        @Test
        @DisplayName("a page size out of range responds 400 without reaching the use case")
        void rejectsOversizedPage() throws Exception {
            mockMvc.perform(get("/v1/reservations").param("size", "500"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                    .andExpect(jsonPath("$.errors[0].field").value("size"));

            verifyNoInteractions(listReservations);
        }

        @Test
        @DisplayName("an inverted date range responds 400")
        void rejectsInvertedDateRange() throws Exception {
            mockMvc.perform(get("/v1/reservations")
                            .param("departureFrom", "2026-12-01T00:00:00Z")
                            .param("departureTo", "2026-10-01T00:00:00Z"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

            verifyNoInteractions(listReservations);
        }

        @Test
        @DisplayName("an unknown sort criterion responds 400")
        void rejectsUnknownSort() throws Exception {
            mockMvc.perform(get("/v1/reservations").param("sort", "price,asc"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.errors[0].field").value("sort"));

            verifyNoInteractions(listReservations);
        }

        @Test
        @DisplayName("an unknown status responds 400")
        void rejectsUnknownStatus() throws Exception {
            mockMvc.perform(get("/v1/reservations").param("status", "ON_HOLD")).andExpect(status().isBadRequest());

            verifyNoInteractions(listReservations);
        }
    }

    @Nested
    @DisplayName("PUT /v1/reservations/{id}")
    class Update {

        @Test
        @DisplayName("responds 200 and passes the If-Match version to the command")
        void updatesItinerary() throws Exception {
            when(modifyReservation.modify(any())).thenReturn(TestFixtures.storedReservation(4L));

            mockMvc.perform(put("/v1/reservations/10")
                            .header("If-Match", "\"3\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isOk())
                    .andExpect(header().string("ETag", "\"4\""))
                    .andExpect(jsonPath("$.id").value("10"));

            ArgumentCaptor<ModifyReservationCommand> command = ArgumentCaptor.captor();
            verify(modifyReservation).modify(command.capture());
            assertThat(command.getValue().reservationId()).isEqualTo(10L);
            assertThat(command.getValue().expectedVersion()).isEqualTo(3L);
            assertThat(command.getValue().newItinerary().segments()).hasSize(2);
        }

        @Test
        @DisplayName("invalidates the cached version: a write cannot allow serving an old 304")
        void invalidatesTheCachedVersion() throws Exception {
            versionCache.remember(ReservationId.of(10L), 3L);
            when(modifyReservation.modify(any())).thenReturn(TestFixtures.storedReservation(4L));

            mockMvc.perform(put("/v1/reservations/10")
                            .header("If-Match", "\"3\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isOk());

            assertThat(versionCache.find(ReservationId.of(10L)))
                    .as("it is deleted, not updated: a DEL is idempotent against partial failures")
                    .isEmpty();
        }

        @Test
        @DisplayName("after modifying, an If-None-Match with the old version no longer gives 304")
        void staleETagNoLongerMatchesAfterAWrite() throws Exception {
            versionCache.remember(ReservationId.of(10L), 3L);
            when(modifyReservation.modify(any())).thenReturn(TestFixtures.storedReservation(4L));
            when(getReservation.get(queryFor(10L))).thenReturn(TestFixtures.storedReservation(4L));

            mockMvc.perform(put("/v1/reservations/10")
                            .header("If-Match", "\"3\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isOk());

            // If this returned 304, the client would keep version 3 and its
            // next PUT would send If-Match: "3" → a perfectly avoidable 409.
            // It is the case the cache design has to rule out.
            mockMvc.perform(get("/v1/reservations/10").header(HttpHeaders.IF_NONE_MATCH, "\"3\""))
                    .andExpect(status().isOk())
                    .andExpect(header().string("ETag", "\"4\""));
        }

        @Test
        @DisplayName("accepts the ETag in its weak form, which is what some proxies return")
        void acceptsWeakETag() throws Exception {
            when(modifyReservation.modify(any())).thenReturn(TestFixtures.storedReservation(4L));

            mockMvc.perform(put("/v1/reservations/10")
                            .header("If-Match", "W/\"3\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isOk());

            ArgumentCaptor<ModifyReservationCommand> command = ArgumentCaptor.captor();
            verify(modifyReservation).modify(command.capture());
            assertThat(command.getValue().expectedVersion()).isEqualTo(3L);
        }

        @Test
        @DisplayName("without If-Match it responds 400: there is nothing to detect a concurrent write with")
        void rejectsMissingIfMatch() throws Exception {
            mockMvc.perform(put("/v1/reservations/10")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isBadRequest());

            verifyNoInteractions(modifyReservation);
        }

        @Test
        @DisplayName("with an If-Match that is not an ETag of this API it responds 400")
        void rejectsMalformedIfMatch() throws Exception {
            mockMvc.perform(put("/v1/reservations/10")
                            .header("If-Match", "*")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

            verifyNoInteractions(modifyReservation);
        }

        @Test
        @DisplayName("with an old version it responds 409")
        void mapsConcurrentUpdateToConflict() throws Exception {
            when(modifyReservation.modify(any()))
                    .thenThrow(new ConcurrentUpdateException(ReservationId.of(10L), 3L, 5L));

            mockMvc.perform(put("/v1/reservations/10")
                            .header("If-Match", "\"3\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("CONCURRENT_UPDATE"))
                    .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("ETag")));
        }

        @Test
        @DisplayName("on a cancelled reservation it responds 409")
        void mapsNotModifiableToConflict() throws Exception {
            when(modifyReservation.modify(any()))
                    .thenThrow(new ReservationNotModifiableException("10", ReservationStatus.CANCELLED));

            mockMvc.perform(put("/v1/reservations/10")
                            .header("If-Match", "\"3\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("RESERVATION_NOT_MODIFIABLE"));
        }

        @Test
        @DisplayName("an inconsistent itinerary responds 400")
        void mapsInvalidItineraryToBadRequest() throws Exception {
            when(modifyReservation.modify(any())).thenThrow(new InvalidItineraryException("The segments do not chain"));

            mockMvc.perform(put("/v1/reservations/10")
                            .header("If-Match", "\"3\"")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("INVALID_ITINERARY"));
        }
    }

    @Nested
    @DisplayName("DELETE /v1/reservations/{id}")
    class Cancel {

        @Test
        @DisplayName("responds 200 with the cancelled reservation, because the deletion is logical")
        void cancelsReservation() throws Exception {
            when(cancelReservation.cancel(any()))
                    .thenReturn(TestFixtures.storedReservation(4L, ReservationStatus.CANCELLED));

            mockMvc.perform(delete("/v1/reservations/10").header("If-Match", "\"3\""))
                    .andExpect(status().isOk())
                    .andExpect(header().string("ETag", "\"4\""))
                    .andExpect(jsonPath("$.status").value("CANCELLED"))
                    .andExpect(jsonPath("$.cancelledAt").exists());

            ArgumentCaptor<CancelReservationCommand> command = ArgumentCaptor.captor();
            verify(cancelReservation).cancel(command.capture());
            assertThat(command.getValue().reservationId()).isEqualTo(10L);
            assertThat(command.getValue().expectedVersion()).isEqualTo(3L);
        }

        @Test
        @DisplayName("also invalidates the cached version")
        void invalidatesTheCachedVersion() throws Exception {
            versionCache.remember(ReservationId.of(10L), 3L);
            when(cancelReservation.cancel(any()))
                    .thenReturn(TestFixtures.storedReservation(4L, ReservationStatus.CANCELLED));

            mockMvc.perform(delete("/v1/reservations/10").header("If-Match", "\"3\""))
                    .andExpect(status().isOk());

            assertThat(versionCache.find(ReservationId.of(10L))).isEmpty();
        }

        @Test
        @DisplayName("if it was already cancelled it responds 409")
        void mapsAlreadyCancelledToConflict() throws Exception {
            when(cancelReservation.cancel(any())).thenThrow(new ReservationAlreadyCancelledException("10"));

            mockMvc.perform(delete("/v1/reservations/10").header("If-Match", "\"3\""))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("RESERVATION_ALREADY_CANCELLED"));
        }

        @Test
        @DisplayName("if it does not exist it responds 404")
        void mapsNotFound() throws Exception {
            when(cancelReservation.cancel(any())).thenThrow(new ReservationNotFoundException(ReservationId.of(999L)));

            mockMvc.perform(delete("/v1/reservations/999").header("If-Match", "\"0\""))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("RESERVATION_NOT_FOUND"));
        }

        @Test
        @DisplayName("without If-Match it responds 400")
        void rejectsMissingIfMatch() throws Exception {
            mockMvc.perform(delete("/v1/reservations/10")).andExpect(status().isBadRequest());

            verifyNoInteractions(cancelReservation);
        }
    }

    @Nested
    @DisplayName("Protocol errors")
    class ProtocolErrors {

        @Test
        @DisplayName("an unsupported method also comes out as a ProblemDetail with a code")
        void unsupportedMethod() throws Exception {
            mockMvc.perform(put("/v1/reservations")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(UPDATE_BODY))
                    .andExpect(status().isMethodNotAllowed())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.code").value("UNSUPPORTED_REQUEST"));
        }

        @Test
        @DisplayName("malformed JSON responds 400 without leaking the parser error")
        void malformedJson() throws Exception {
            mockMvc.perform(post("/v1/reservations")
                            .header(ReservationController.IDEMPOTENCY_KEY_HEADER, IDEMPOTENCY_KEY)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"user\": "))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

            verify(createReservation, never()).create(any());
        }
    }
}
