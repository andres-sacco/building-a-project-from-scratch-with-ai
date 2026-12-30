package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.Instant;
import java.util.List;
import org.springframework.format.annotation.DateTimeFormat;

/**
 * Query parameters of the reservations listing.
 *
 * <p>They are grouped in an object instead of declared separately in the
 * controller signature for two reasons: declarative validation produces a
 * {@code MethodArgumentNotValidException} with the field flagged (the same
 * path as JSON bodies, so the 400 comes out with the same shape), and the rule
 * that crosses two parameters ({@code departureFrom} ≤ {@code departureTo})
 * needs to see them together.
 *
 * <p>The default values are resolved in the compact constructor: the binder
 * passes {@code null} for each missing parameter. Pagination is not optional,
 * so the whole collection is never returned.
 *
 * <p>There is a single constructor on purpose: the Spring binder builds the
 * record through its canonical constructor and cannot choose if there is more
 * than one.
 */
public record ListReservationsParams(
        @Schema(description = """
                Returns only the reservations of the given user, identified by their email.

                **Only a client with the backoffice role can use it.** For everyone else
                the listing is already limited to their own reservations, and sending
                another user's email responds 403. Sending your own is valid, although
                redundant.""", example = "ana.perez@example.com")
        @Email(message = "Must be a valid email address")
        @Size(max = 150, message = "The email cannot exceed 150 characters")
        String userId,

        @Schema(
                description = "Returns only the reservations in any of the given statuses. "
                        + "Repeatable: `?status=PENDING&status=CONFIRMED`.")
        List<ReservationStatusDto> status,

        @Schema(
                description = "Returns the reservations whose first segment departs at this " + "date/time or later.",
                example = "2027-03-01T00:00:00Z")
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
        Instant departureFrom,

        @Schema(
                description = "Returns the reservations whose first segment departs at this "
                        + "date/time or earlier. If it is before `departureFrom`, the response is 400.",
                example = "2027-03-31T23:59:59Z")
        @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME)
        Instant departureTo,

        @Schema(description = "Page number, 0-based.", defaultValue = "0")
        @Min(value = 0, message = "The page cannot be negative")
        Integer page,

        @Schema(description = "Number of items per page.", defaultValue = "20")
        @Min(value = 1, message = "The page size must be at least 1")
        @Max(value = 100, message = "The page size cannot exceed 100")
        Integer size,

        @Schema(
                description = "Sort criterion, as `field,direction`. The sortable fields "
                        + "are part of the contract and not of the internal model.",
                defaultValue = "createdAt,desc",
                allowableValues = {"createdAt,asc", "createdAt,desc", "firstDepartureAt,asc", "firstDepartureAt,desc"})
        @Pattern(regexp = ApiFormats.SORT, message = "Accepted values: createdAt|firstDepartureAt followed by asc|desc")
        String sort) {

    public static final int DEFAULT_PAGE = 0;
    public static final int DEFAULT_SIZE = 20;
    public static final String DEFAULT_SORT = "createdAt,desc";

    public ListReservationsParams {
        status = status == null ? List.of() : List.copyOf(status);
        page = page == null ? DEFAULT_PAGE : page;
        size = size == null ? DEFAULT_SIZE : size;
        sort = sort == null || sort.isBlank() ? DEFAULT_SORT : sort;
    }

    /** Default parameters: first page, no filters. */
    public static ListReservationsParams defaults() {
        return new ListReservationsParams(null, null, null, null, null, null, null);
    }

    /**
     * Rule that crosses two parameters. It is validated like the rest so that
     * the error comes out with the same shape as the others and pointing to a
     * field.
     */
    @Schema(hidden = true)
    @AssertTrue(message = "departureFrom cannot be later than departureTo")
    public boolean isDepartureRangeOrdered() {
        return departureFrom == null || departureTo == null || !departureFrom.isAfter(departureTo);
    }
}
