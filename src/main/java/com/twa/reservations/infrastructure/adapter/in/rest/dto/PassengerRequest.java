package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Past;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/** Passenger of the reservation, as it arrives in the request body. */
@Schema(name = "PassengerRequest", description = "Passenger to include in the reservation.")
public record PassengerRequest(
        @Schema(description = "First name of the passenger.", example = "Ana")
        @NotBlank(message = "The first name is required")
        @Size(max = 100, message = "The first name cannot exceed 100 characters")
        String firstName,

        @Schema(description = "Last name of the passenger.", example = "Pérez")
        @NotBlank(message = "The last name is required")
        @Size(max = 100, message = "The last name cannot exceed 100 characters")
        String lastName,

        @Schema(description = "Date of birth, without time or time zone.", example = "1990-04-17")
        @NotNull(message = "The date of birth is required")
        @Past(message = "The date of birth must be in the past")
        LocalDate birthDate,

        @Schema(
                description = "ID document number. Optional; if sent, it uniquely identifies "
                        + "the passenger and allows recognizing them in later reservations.",
                example = "30123456")
        @Size(max = 50, message = "The document cannot exceed 50 characters")
        String documentNumber) {}
