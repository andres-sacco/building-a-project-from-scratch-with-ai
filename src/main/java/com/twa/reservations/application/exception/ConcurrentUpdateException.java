package com.twa.reservations.application.exception;

import com.twa.reservations.domain.model.ReservationId;

/**
 * Another process modified the reservation between the read and the write
 * (optimistic locking conflict).
 *
 * <p>It is the expected scenario with many concurrent users operating on the
 * same reservation: the client must read again and retry with the current
 * version. In REST it maps to 409 Conflict.
 */
public class ConcurrentUpdateException extends ApplicationException {

    private final ReservationId reservationId;
    private final long expectedVersion;

    public ConcurrentUpdateException(ReservationId reservationId, long expectedVersion, long actualVersion) {
        super("Reservation %s was modified by another process (expected version %d, actual %d)"
                .formatted(reservationId, expectedVersion, actualVersion));
        this.reservationId = reservationId;
        this.expectedVersion = expectedVersion;
    }

    public ConcurrentUpdateException(ReservationId reservationId, long expectedVersion, Throwable cause) {
        super(
                "Reservation %s was modified by another process (expected version %d)"
                        .formatted(reservationId, expectedVersion),
                cause);
        this.reservationId = reservationId;
        this.expectedVersion = expectedVersion;
    }

    public ReservationId reservationId() {
        return reservationId;
    }

    public long expectedVersion() {
        return expectedVersion;
    }
}
