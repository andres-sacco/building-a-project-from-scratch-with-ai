package com.twa.reservations.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.twa.reservations.application.port.in.ListReservationsQuery;
import com.twa.reservations.application.port.out.ReservationRepositoryPort;
import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.application.query.ReservationSortBy;
import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.application.query.SortDirection;
import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.access.ReservationAccessDeniedException;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.support.TestFixtures;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
@DisplayName("ListReservationsService")
class ListReservationsServiceTest {

    @Mock
    private ReservationRepositoryPort reservationRepository;

    private ListReservationsService service;

    @BeforeEach
    void setUp() {
        service = new ListReservationsService(reservationRepository);
    }

    private ResultPage<Reservation> list(ReservationSearchCriteria criteria, Actor actor) {
        return service.list(new ListReservationsQuery(criteria, actor));
    }

    @Test
    @DisplayName("delegates the rest of the criterion as is and returns the repository page")
    void delegatesToRepository() {
        ReservationSearchCriteria criteria = new ReservationSearchCriteria(
                Optional.of(Email.of(TestFixtures.USER_EMAIL)),
                Set.of(ReservationStatus.PENDING),
                Optional.empty(),
                Optional.empty(),
                1,
                10,
                ReservationSortBy.FIRST_DEPARTURE_AT,
                SortDirection.ASC);
        ResultPage<Reservation> expected = new ResultPage<>(List.of(TestFixtures.storedReservation(0L)), 1, 10, 25L);
        when(reservationRepository.search(criteria)).thenReturn(expected);

        assertThat(list(criteria, TestFixtures.owner())).isSameAs(expected);
        verify(reservationRepository).search(criteria);
    }

    @Test
    @DisplayName("without a user filter, the caller's own is imposed: it never returns everyone's reservations")
    void narrowsTheUnfilteredListingToTheCaller() {
        // It is the T-03 mitigation. Before, a GET /v1/reservations without
        // parameters returned the reservations of the whole system 100 per
        // page: the whole database, with the passengers' documents, in minutes
        // of scraping.
        when(reservationRepository.search(any())).thenReturn(ResultPage.empty(0, 20));

        list(ReservationSearchCriteria.unfiltered(), TestFixtures.owner());

        ArgumentCaptor<ReservationSearchCriteria> effective = ArgumentCaptor.captor();
        verify(reservationRepository).search(effective.capture());
        assertThat(effective.getValue().userEmail()).contains(Email.of(TestFixtures.USER_EMAIL));
    }

    @Test
    @DisplayName("asking for another user's listing is 403 and does not reach the repository")
    void rejectsListingSomeoneElse() {
        ReservationSearchCriteria criteria =
                ReservationSearchCriteria.unfiltered().restrictedTo(Optional.of(Email.of(TestFixtures.USER_EMAIL)));

        assertThatThrownBy(() -> list(criteria, TestFixtures.stranger()))
                .isInstanceOf(ReservationAccessDeniedException.class);

        verify(reservationRepository, never()).search(any());
    }

    @Test
    @DisplayName("backoffice can filter by another user")
    void backofficeCanListSomeoneElse() {
        ReservationSearchCriteria criteria =
                ReservationSearchCriteria.unfiltered().restrictedTo(Optional.of(Email.of(TestFixtures.USER_EMAIL)));
        when(reservationRepository.search(any())).thenReturn(ResultPage.empty(0, 20));

        list(criteria, TestFixtures.backoffice());

        ArgumentCaptor<ReservationSearchCriteria> effective = ArgumentCaptor.captor();
        verify(reservationRepository).search(effective.capture());
        assertThat(effective.getValue().userEmail()).contains(Email.of(TestFixtures.USER_EMAIL));
    }

    @Test
    @DisplayName("backoffice without a filter does see everything: it is the privilege, and it is explicit")
    void backofficeCanListEverything() {
        when(reservationRepository.search(any())).thenReturn(ResultPage.empty(0, 20));

        list(ReservationSearchCriteria.unfiltered(), TestFixtures.backoffice());

        ArgumentCaptor<ReservationSearchCriteria> effective = ArgumentCaptor.captor();
        verify(reservationRepository).search(effective.capture());
        assertThat(effective.getValue().userEmail()).isEmpty();
    }

    @Test
    @DisplayName("an empty page is not an error")
    void emptyPageIsNotAnError() {
        when(reservationRepository.search(any())).thenReturn(ResultPage.empty(9, 20));

        ResultPage<Reservation> page = list(ReservationSearchCriteria.unfiltered(), TestFixtures.owner());

        assertThat(page.items()).isEmpty();
        assertThat(page.totalElements()).isZero();
        assertThat(page.totalPages()).isZero();
    }

    @Test
    @DisplayName("without a criterion or a requester it fails at the edge and does not reach the repository")
    void rejectsIncompleteQuery() {
        assertThatThrownBy(() -> service.list(null)).isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ListReservationsQuery(null, TestFixtures.owner()))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ListReservationsQuery(ReservationSearchCriteria.unfiltered(), null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("the criterion rejects pagination that makes no sense")
    void criteriaValidatesItsOwnInvariants() {
        assertThatThrownBy(() -> new ReservationSearchCriteria(
                        Optional.empty(),
                        Set.of(),
                        Optional.empty(),
                        Optional.empty(),
                        -1,
                        20,
                        ReservationSortBy.CREATED_AT,
                        SortDirection.DESC))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("page");

        assertThatThrownBy(() -> new ReservationSearchCriteria(
                        Optional.empty(),
                        Set.of(),
                        Optional.empty(),
                        Optional.empty(),
                        0,
                        ReservationSearchCriteria.MAX_PAGE_SIZE + 1,
                        ReservationSortBy.CREATED_AT,
                        SortDirection.DESC))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("page size");

        assertThatThrownBy(() -> new ReservationSearchCriteria(
                        Optional.empty(),
                        Set.of(),
                        Optional.of(Instant.parse("2026-12-01T00:00:00Z")),
                        Optional.of(Instant.parse("2026-10-01T00:00:00Z")),
                        0,
                        20,
                        ReservationSortBy.CREATED_AT,
                        SortDirection.DESC))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("departureFrom");
    }

    @Test
    @DisplayName("the total number of pages is rounded up")
    void roundsTotalPagesUp() {
        assertThat(new ResultPage<>(List.of(), 0, 10, 0L).totalPages()).isZero();
        assertThat(new ResultPage<>(List.of(), 0, 10, 1L).totalPages()).isEqualTo(1);
        assertThat(new ResultPage<>(List.of(), 0, 10, 10L).totalPages()).isEqualTo(1);
        assertThat(new ResultPage<>(List.of(), 0, 10, 11L).totalPages()).isEqualTo(2);
    }
}
