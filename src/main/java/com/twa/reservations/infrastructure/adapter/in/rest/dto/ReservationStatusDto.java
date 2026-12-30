package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import com.twa.reservations.domain.model.ReservationStatus;
import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Status of the reservation as the API client sees it.
 *
 * <p>It duplicates the values of the domain enum on purpose: they are two
 * different contracts. That they match today is a convenient coincidence; the
 * day the domain adds an intermediate status, the API can keep exposing the
 * three its clients know until a decision is made to version.
 */
@Schema(name = "ReservationStatus", description = """
                Status of the reservation within the API contract. The set of values
                belongs to the API: the literals the internal storage uses do not leak
                here.

                - `PENDING`: created, not yet confirmed.
                - `CONFIRMED`: confirmed and active.
                - `CANCELLED`: cancelled; the record is kept for traceability.

                Clients must tolerate new values: adding a status is a compatible change
                within `/v1`.""", example = "PENDING")
public enum ReservationStatusDto {
    PENDING,
    CONFIRMED,
    CANCELLED;

    public static ReservationStatusDto from(ReservationStatus status) {
        return switch (status) {
            case PENDING -> PENDING;
            case CONFIRMED -> CONFIRMED;
            case CANCELLED -> CANCELLED;
        };
    }

    public ReservationStatus toDomain() {
        return switch (this) {
            case PENDING -> ReservationStatus.PENDING;
            case CONFIRMED -> ReservationStatus.CONFIRMED;
            case CANCELLED -> ReservationStatus.CANCELLED;
        };
    }
}
