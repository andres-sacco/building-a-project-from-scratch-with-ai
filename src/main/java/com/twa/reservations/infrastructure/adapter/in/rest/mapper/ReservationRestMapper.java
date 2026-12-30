package com.twa.reservations.infrastructure.adapter.in.rest.mapper;

import com.twa.reservations.application.port.in.CancelReservationCommand;
import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.ItineraryData;
import com.twa.reservations.application.port.in.ModifyReservationCommand;
import com.twa.reservations.application.port.in.PassengerData;
import com.twa.reservations.application.port.in.SegmentData;
import com.twa.reservations.application.query.ReservationSearchCriteria;
import com.twa.reservations.application.query.ReservationSortBy;
import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.application.query.SortDirection;
import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationStatus;
import com.twa.reservations.domain.model.Segment;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.CreateReservationRequest;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ItineraryRequest;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ItineraryResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ListReservationsParams;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.MoneyResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.PageMetadataResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.PassengerRequest;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.PassengerResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ReservationPageResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ReservationResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ReservationStatusDto;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.SegmentRequest;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.SegmentResponse;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * Translates between the DTOs of the HTTP contract and the application types.
 *
 * <p>It is the inbound equivalent of the persistence mappers, and it exists
 * for the same reason: so that the aggregate is not serialized. Without this
 * layer, adding a field to the domain would change the JSON of every client,
 * and renaming one would break the ones already in production.
 *
 * <p>It does not validate: by the time the mapper runs, Bean Validation has
 * already rejected malformed data and the domain takes care of the business
 * rules. Here it only translates.
 */
@Component
public class ReservationRestMapper {

    // ------------------------------------------------------------------
    // HTTP -> application
    // ------------------------------------------------------------------

    /**
     * The buyer does not come from the body but from the {@code actor}, which
     * the adapter obtained from the token. It is the translation that makes it
     * impossible to book in someone else's name: there is no path by which a
     * field of the request ends up being the identity of the holder.
     */
    public CreateReservationCommand toCommand(CreateReservationRequest request, UUID idempotencyKey, Actor actor) {
        Objects.requireNonNull(request, "The request is required");
        Objects.requireNonNull(idempotencyKey, "The idempotency key is required");
        Objects.requireNonNull(actor, "The requester is required");

        return new CreateReservationCommand(
                actor,
                idempotencyKey.toString(),
                toItineraryData(request.itinerary()),
                request.passengers().stream()
                        .map(ReservationRestMapper::toPassengerData)
                        .toList());
    }

    public ModifyReservationCommand toCommand(
            long reservationId, long expectedVersion, ItineraryRequest itinerary, Actor actor) {
        return new ModifyReservationCommand(reservationId, expectedVersion, toItineraryData(itinerary), actor);
    }

    public CancelReservationCommand toCancelCommand(long reservationId, long expectedVersion, Actor actor) {
        return new CancelReservationCommand(reservationId, expectedVersion, actor);
    }

    /**
     * Translates the query parameters into the search criteria.
     *
     * <p>This is where the vocabulary of the contract ({@code createdAt,desc})
     * becomes that of the application ({@code CREATED_AT} + {@code DESC}). The
     * accepted format was already guaranteed by the DTO validation.
     */
    public ReservationSearchCriteria toCriteria(ListReservationsParams params) {
        Objects.requireNonNull(params, "The parameters are required");

        String[] sort = params.sort().split(",", 2);
        ReservationSortBy sortBy = "firstDepartureAt".equals(sort[0])
                ? ReservationSortBy.FIRST_DEPARTURE_AT
                : ReservationSortBy.CREATED_AT;
        SortDirection direction = "asc".equals(sort[1]) ? SortDirection.ASC : SortDirection.DESC;

        Set<ReservationStatus> statuses =
                params.status().stream().map(ReservationStatusDto::toDomain).collect(Collectors.toUnmodifiableSet());

        return new ReservationSearchCriteria(
                // An empty 'userId=' means "no filter", not "user with an empty
                // email". And "no filter" no longer means "all": the use case
                // narrows the criteria to the requester's scope before querying.
                Optional.ofNullable(params.userId())
                        .filter(email -> !email.isBlank())
                        .map(Email::of),
                statuses,
                Optional.ofNullable(params.departureFrom()),
                Optional.ofNullable(params.departureTo()),
                params.page(),
                params.size(),
                sortBy,
                direction);
    }

    private static ItineraryData toItineraryData(ItineraryRequest request) {
        return new ItineraryData(
                new BigDecimal(request.price()),
                request.currency().toUpperCase(Locale.ROOT),
                request.segments().stream()
                        .map(ReservationRestMapper::toSegmentData)
                        .toList());
    }

    private static SegmentData toSegmentData(SegmentRequest request) {
        return new SegmentData(
                request.originAirportCode(),
                request.destinationAirportCode(),
                request.airline(),
                request.departureAt());
    }

    private static PassengerData toPassengerData(PassengerRequest request) {
        return new PassengerData(
                request.firstName(), request.lastName(), request.birthDate(), request.documentNumber());
    }

    // ------------------------------------------------------------------
    // Application -> HTTP
    // ------------------------------------------------------------------

    public ReservationResponse toResponse(Reservation reservation) {
        Objects.requireNonNull(reservation, "The reservation is required");

        return new ReservationResponse(
                reservation.requireId().toString(),
                ReservationStatusDto.from(reservation.status()),
                reservation.user().email().value(),
                toResponse(reservation.itinerary()),
                reservation.passengers().stream()
                        .map(ReservationRestMapper::toResponse)
                        .toList(),
                reservation.createdAt(),
                reservation.updatedAt(),
                cancelledAt(reservation));
    }

    public ReservationPageResponse toResponse(ResultPage<Reservation> page) {
        Objects.requireNonNull(page, "The page is required");

        return new ReservationPageResponse(
                page.items().stream().map(this::toResponse).toList(),
                new PageMetadataResponse(page.page(), page.size(), page.totalElements(), page.totalPages()));
    }

    /**
     * The cancellation has no date of its own in the data model, but it is not
     * needed: a cancelled reservation accepts no further operations, so its
     * last update <em>is</em> the moment it was cancelled.
     */
    private static Instant cancelledAt(Reservation reservation) {
        return reservation.status() == ReservationStatus.CANCELLED ? reservation.updatedAt() : null;
    }

    private static ItineraryResponse toResponse(Itinerary itinerary) {
        List<Segment> segments = itinerary.segments();
        List<SegmentResponse> segmentResponses = new ArrayList<>(segments.size());
        for (int index = 0; index < segments.size(); index++) {
            segmentResponses.add(toResponse(segments.get(index), index + 1));
        }

        return new ItineraryResponse(
                itinerary.id().map(Object::toString).orElse(null),
                new MoneyResponse(
                        itinerary.price().amount().toPlainString(),
                        itinerary.price().currency()),
                itinerary.origin().value(),
                itinerary.destination().value(),
                itinerary.firstDeparture(),
                List.copyOf(segmentResponses));
    }

    private static SegmentResponse toResponse(Segment segment, int position) {
        return new SegmentResponse(
                segment.id().map(Object::toString).orElse(null),
                position,
                segment.origin().value(),
                segment.destination().value(),
                segment.airline(),
                segment.departureAt());
    }

    private static PassengerResponse toResponse(Passenger passenger) {
        return new PassengerResponse(
                passenger.id().map(Object::toString).orElse(null),
                passenger.firstName(),
                passenger.lastName(),
                passenger.birthDate(),
                passenger.documentNumber().orElse(null));
    }
}
