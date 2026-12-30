package com.twa.reservations.infrastructure.adapter.out.persistence.entity;

import com.twa.reservations.domain.model.ReservationStatus;

/**
 * Values of the {@code reservation.status} column, as defined by the {@code CHECK}
 * of the data model.
 *
 * <p>It exists so the domain is not tied to the database literals: the domain
 * enum is in English like the rest of the code, and the translation lives here,
 * on the infrastructure side.
 */
public enum ReservationStatusJpa {
    PENDING(ReservationStatus.PENDING),
    CONFIRMED(ReservationStatus.CONFIRMED),
    CANCELLED(ReservationStatus.CANCELLED);

    private final ReservationStatus domainStatus;

    ReservationStatusJpa(ReservationStatus domainStatus) {
        this.domainStatus = domainStatus;
    }

    public ReservationStatus toDomain() {
        return domainStatus;
    }

    public static ReservationStatusJpa fromDomain(ReservationStatus status) {
        for (ReservationStatusJpa candidate : values()) {
            if (candidate.domainStatus == status) {
                return candidate;
            }
        }
        throw new IllegalArgumentException("Reservation status with no equivalent in the database: " + status);
    }
}
