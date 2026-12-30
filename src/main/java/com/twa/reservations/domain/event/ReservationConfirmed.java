package com.twa.reservations.domain.event;

import com.twa.reservations.domain.model.ItinerarySummary;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.UserId;
import java.time.Instant;
import java.util.Objects;

/** A pending reservation was confirmed. */
public record ReservationConfirmed(
        ReservationId reservationId, UserId userId, ItinerarySummary itinerary, Instant occurredAt)
        implements DomainEvent {

    public static final String TYPE = "reservation.confirmed";

    public ReservationConfirmed {
        Objects.requireNonNull(reservationId, "reservationId is required");
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(itinerary, "itinerary is required");
        Objects.requireNonNull(occurredAt, "occurredAt is required");
    }

    public static ReservationConfirmed of(Reservation reservation) {
        return new ReservationConfirmed(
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
