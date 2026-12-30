package com.twa.reservations.domain.event;

import com.twa.reservations.domain.model.ItinerarySummary;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.UserId;
import java.time.Instant;
import java.util.Objects;

/** A reservation was created. */
public record ReservationCreated(
        ReservationId reservationId, UserId userId, ItinerarySummary itinerary, int passengerCount, Instant occurredAt)
        implements DomainEvent {

    public static final String TYPE = "reservation.created";

    public ReservationCreated {
        Objects.requireNonNull(reservationId, "reservationId is required");
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(itinerary, "itinerary is required");
        Objects.requireNonNull(occurredAt, "occurredAt is required");
        if (passengerCount < 1) {
            throw new IllegalArgumentException("passengerCount must be at least 1");
        }
    }

    /**
     * Builds the event from the newly persisted reservation.
     *
     * @throws IllegalStateException if the reservation does not have an id yet
     */
    public static ReservationCreated of(Reservation reservation) {
        return new ReservationCreated(
                reservation.requireId(),
                reservation.userId(),
                reservation.itinerary().summary(),
                reservation.passengers().size(),
                reservation.createdAt());
    }

    @Override
    public String eventType() {
        return TYPE;
    }
}
