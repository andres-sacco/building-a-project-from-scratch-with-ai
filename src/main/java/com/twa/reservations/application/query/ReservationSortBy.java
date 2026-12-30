package com.twa.reservations.application.query;

/**
 * Fields a reservation listing can be sorted by.
 *
 * <p>It is a closed enum and not a free field name: if the sort criterion
 * arrived as text from the adapter, any rename in the persistence would become
 * a contract change, and an arbitrary value could end up in an SQL clause.
 */
public enum ReservationSortBy {

    /** Creation date of the reservation. */
    CREATED_AT,

    /** Departure of the first segment of the itinerary. */
    FIRST_DEPARTURE_AT
}
