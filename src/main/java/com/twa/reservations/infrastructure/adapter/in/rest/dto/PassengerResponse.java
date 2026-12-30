package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;

/** Passenger included in the reservation. */
@Schema(name = "Passenger", description = "Passenger included in the reservation.")
public record PassengerResponse(
        @Schema(description = "Opaque identifier of the passenger.", example = "118")
        String id,

        @Schema(example = "Ana") String firstName,

        @Schema(example = "Pérez") String lastName,

        @Schema(description = "Date of birth, without time or time zone.", example = "1990-04-17")
        LocalDate birthDate,

        @Schema(
                description = "ID document number. Null if the passenger does not have one on file.",
                example = "30123456",
                nullable = true)
        String documentNumber) {}
