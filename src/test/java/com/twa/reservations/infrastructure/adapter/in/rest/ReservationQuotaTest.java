package com.twa.reservations.infrastructure.adapter.in.rest;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.twa.reservations.application.port.in.CancelReservationUseCase;
import com.twa.reservations.application.port.in.CreateReservationUseCase;
import com.twa.reservations.application.port.in.GetReservationUseCase;
import com.twa.reservations.application.port.in.ListReservationsUseCase;
import com.twa.reservations.application.port.in.ModifyReservationUseCase;
import com.twa.reservations.infrastructure.adapter.in.rest.mapper.ReservationRestMapper;
import com.twa.reservations.infrastructure.security.SecurityConfiguration;
import com.twa.reservations.support.TestFixtures;
import com.twa.reservations.support.WebSliceConfiguration;
import com.twa.reservations.support.WithMockActor;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The request quota, plugged into the real chain.
 *
 * <p>The behavior of the counter is already tested by
 * {@code RateLimitFilterTest} with the clock in hand. What is left to verify
 * here is what only exists when the filter is in the chain: that the rejection
 * comes out with the same error body as the rest of the API and that it
 * happens <b>before</b> the use case, that is, without spending the query and
 * the transaction it was trying to protect.
 *
 * <p>A separate class with its own context: the counter is bean state, and
 * sharing it with the other security tests would make the result depend on
 * the execution order.
 */
@WebMvcTest(
        value = ReservationController.class,
        properties = {
            "reservations.security.rate-limit.enabled=true",
            "reservations.security.rate-limit.reads=3",
            // One hour: the test has to be able to exhaust the quota without the
            // window rolling over in the middle.
            "reservations.security.rate-limit.window=1h"
        })
@Import({
    ReservationRestMapper.class,
    SecurityConfiguration.class,
    WebSliceConfiguration.class,
    TestVersionCacheConfiguration.class
})
@WithMockActor
@DisplayName("Request quota at the edge")
class ReservationQuotaTest {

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

    @Test
    @DisplayName("once the quota is exceeded it responds 429 without reaching the use case")
    void rejectsTooManyReads() throws Exception {
        when(getReservation.get(any())).thenReturn(TestFixtures.storedReservation(0L));

        for (int i = 0; i < 3; i++) {
            mockMvc.perform(get("/v1/reservations/10")).andExpect(status().isOk());
        }

        mockMvc.perform(get("/v1/reservations/10"))
                .andExpect(status().isTooManyRequests())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("RATE_LIMIT_EXCEEDED"))
                .andExpect(jsonPath("$.instance").value("/v1/reservations/10"))
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

        // Exactly three: the fourth was cut off in the filter, before spending
        // a query, a pool connection and a transaction.
        verify(getReservation, times(3)).get(any());
    }
}
