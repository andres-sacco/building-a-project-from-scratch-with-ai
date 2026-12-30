package com.twa.reservations.domain.event;

import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.ItinerarySummary;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.UserId;
import java.time.Instant;
import java.util.Objects;

/**
 * The itinerary of a reservation was changed.
 *
 * <p>It carries the previous itinerary as well as the new one so that the
 * notification can show the change ("your flight moved from the 12th to the
 * 14th") instead of only the final state.
 */
public record ReservationModified(
        ReservationId reservationId,
        UserId userId,
        ItinerarySummary previousItinerary,
        ItinerarySummary itinerary,
        Instant occurredAt)
        implements DomainEvent {

    public static final String TYPE = "reservation.modified";

    public ReservationModified {
        Objects.requireNonNull(reservationId, "reservationId is required");
        Objects.requireNonNull(userId, "userId is required");
        Objects.requireNonNull(previousItinerary, "previousItinerary is required");
        Objects.requireNonNull(itinerary, "itinerary is required");
        Objects.requireNonNull(occurredAt, "occurredAt is required");
    }

    public static ReservationModified of(Reservation reservation, Itinerary previousItinerary) {
        Objects.requireNonNull(previousItinerary, "The previous itinerary is required");
        return new ReservationModified(
                reservation.requireId(),
                reservation.userId(),
                previousItinerary.summary(),
                reservation.itinerary().summary(),
                reservation.updatedAt());
    }

    @Override
    public String eventType() {
        return TYPE;
    }
}
