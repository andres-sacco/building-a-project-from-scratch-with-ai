package com.twa.reservations.domain.event;

import com.twa.reservations.domain.model.ItinerarySummary;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.UserId;
import java.time.Instant;
import java.util.Objects;

/** A reservation was cancelled. */
public record ReservationCancelled(
        ReservationId reservationId, UserId userId, ItinerarySummary itinerary, Instant occurredAt)
        implements DomainEvent {

    public static final String TYPE = "reservation.cancelled";

    public ReservationCancelled {
        Objects.requireNonNull(reservationId, "reservationId is required");
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(itinerary, "itinerary is required");
        Objects.requireNonNull(occurredAt, "occurredAt is required");
    }

    public static ReservationCancelled of(Reservation reservation) {
        return new ReservationCancelled(
                reservation.requireId(),
                reservation.userId(),
                reservation.itinerary().summary(),
                reservation.updatedAt());
    }

    @Override
    public String eventType() {
        return TYPE;
    }
}
