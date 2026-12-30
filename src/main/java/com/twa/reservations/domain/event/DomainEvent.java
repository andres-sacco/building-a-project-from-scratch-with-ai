package com.twa.reservations.domain.event;

import com.twa.reservations.domain.model.ItinerarySummary;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.domain.model.UserId;
import java.time.Instant;

/**
 * Business fact that already happened on a reservation.
 *
 * <p>Events are the mechanism that decouples reservations from the external
 * notification system: the use case records the fact and finishes; sending
 * happens later, outside the user's transaction. If the notification system
 * is down, reservations keep working.
 *
 * <p>The event identifies the recipient by {@link UserId} and not by their
 * email: the contact data is resolved by the notification system, which owns
 * it. That way an email change does not force events to be re-emitted, and
 * reservations do not need to read the user in order to notify.
 *
 * <p>Events are built from an <em>already persisted</em> reservation (see the
 * {@code of(...)} factories of each type), because until then the
 * {@link ReservationId} that the consumer needs does not exist.
 *
 * <p>The interface is {@code sealed} so that the compiler forces all cases to
 * be covered when pattern matching on the event type.
 */
public sealed interface DomainEvent
        permits ReservationCreated, ReservationConfirmed, ReservationModified, ReservationCancelled {

    ReservationId reservationId();

    /** User who owns the reservation and receives the notification. */
    UserId userId();

    /** Instant when the fact happened (not when the notification is sent). */
    Instant occurredAt();

    /** Stable event name; it is part of the contract with consumers. */
    String eventType();

    /** What was booked, in the summarized form that notifications consume. */
    ItinerarySummary itinerary();
}
