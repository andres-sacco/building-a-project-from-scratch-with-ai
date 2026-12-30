package com.twa.reservations.application.query;

import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.ReservationStatus;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * Filters, sorting and pagination of a reservation search.
 *
 * <p>It is the language the application uses to ask the repository for a
 * listing. A {@code Specification} or a {@code Pageable} deliberately does not
 * travel: the criterion is expressed in our own types and the adapter decides
 * how to translate it to its technology. That way the use case can be tested
 * without JPA, and changing provider does not force changes in the
 * application.
 *
 * <p>Empty filters mean "no filter": {@code Optional.empty()} or an empty set
 * do not restrict the result.
 *
 * @param userEmail     owner of the reservations, if filtering by user. It is the
 *                      email and not the internal id: it is what the client knows
 * @param statuses      accepted statuses; empty means all
 * @param departureFrom lower bound for the departure of the first segment
 * @param departureTo   upper bound for the departure of the first segment
 * @param page          page number, 0-based
 * @param size          page size
 * @param sortBy        sort field
 * @param direction     sort direction
 */
public record ReservationSearchCriteria(
        Optional<Email> userEmail,
        Set<ReservationStatus> statuses,
        Optional<Instant> departureFrom,
        Optional<Instant> departureTo,
        int page,
        int size,
        ReservationSortBy sortBy,
        SortDirection direction) {

    /** Hard limit on the page size: protects the database from an abusive request. */
    public static final int MAX_PAGE_SIZE = 100;

    public static final int DEFAULT_PAGE_SIZE = 20;

    public ReservationSearchCriteria {
        Objects.requireNonNull(userEmail, "The user is required (use Optional.empty() if not filtering)");
        Objects.requireNonNull(statuses, "The statuses are required (use an empty set if not filtering)");
        Objects.requireNonNull(departureFrom, "departureFrom is required (use Optional.empty() if not filtering)");
        Objects.requireNonNull(departureTo, "departureTo is required (use Optional.empty() if not filtering)");
        Objects.requireNonNull(sortBy, "The sort field is required");
        Objects.requireNonNull(direction, "The sort direction is required");

        if (page < 0) {
            throw new IllegalArgumentException("The page number cannot be negative");
        }
        if (size <= 0 || size > MAX_PAGE_SIZE) {
            throw new IllegalArgumentException("The page size must be between 1 and %d".formatted(MAX_PAGE_SIZE));
        }
        if (departureFrom.isPresent()
                && departureTo.isPresent()
                && departureFrom.get().isAfter(departureTo.get())) {
            throw new IllegalArgumentException("departureFrom cannot be later than departureTo");
        }
        statuses = Set.copyOf(statuses);
    }

    /** First page without filters, sorted by creation date descending. */
    public static ReservationSearchCriteria unfiltered() {
        return new ReservationSearchCriteria(
                Optional.empty(),
                Set.of(),
                Optional.empty(),
                Optional.empty(),
                0,
                DEFAULT_PAGE_SIZE,
                ReservationSortBy.CREATED_AT,
                SortDirection.DESC);
    }

    /** {@code true} if the result has to be restricted by status. */
    /**
     * The same criterion, but filtering by the given user.
     *
     * <p>{@code ListReservationsService} uses it to reduce what the client
     * asked for to the scope it is entitled to. It is a copy and not a
     * mutation: the requested criterion is kept, so the test can compare one
     * against the other and check that the reduction actually happened.
     *
     * @param owner the effective filter; {@code Optional.empty()} lets everything
     *              be seen, which is a privilege and not a default
     */
    public ReservationSearchCriteria restrictedTo(Optional<Email> owner) {
        Objects.requireNonNull(owner, "The filter is required (use Optional.empty() if not filtering)");
        return new ReservationSearchCriteria(
                owner, statuses, departureFrom, departureTo, page, size, sortBy, direction);
    }

    public boolean filtersByStatus() {
        return !statuses.isEmpty();
    }

    /** Offset of the first row of the page. */
    public int offset() {
        return page * size;
    }
}
