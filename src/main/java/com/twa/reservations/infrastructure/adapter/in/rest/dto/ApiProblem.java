package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.net.URI;
import java.util.List;

/**
 * Shape of the error body, for the OpenAPI document.
 *
 * <p>At runtime the error responses are
 * {@code org.springframework.http.ProblemDetail}, which is the right thing: it
 * implements RFC 7807 and Spring also uses it for the errors the framework
 * resolves. But {@code ProblemDetail} stores the extensions in a map, so
 * documenting it directly would produce a schema with a
 * {@code properties: {}} and the client would never learn that {@code code}
 * and {@code errors} exist.
 *
 * <p>This record is never serialized: it exists so that the generator has
 * something concrete to describe. That it matches what really goes out is
 * verified by {@code OpenApiContractTest}, comparing this schema against the
 * body of a real error response.
 *
 * @param type     URI that identifies the problem type
 * @param title    human-readable summary of the problem type
 * @param status   HTTP code, repeated in the body to make logging easier
 * @param code     stable, machine-readable code
 * @param detail   specific explanation of this particular error
 * @param instance URI of the request that produced the error
 * @param errors   field-by-field detail, if the error can be attributed to fields
 */
@Schema(name = "Problem", description = """
                Error in RFC 7807 format (`application/problem+json`), extended with a
                `code` field.

                Clients must decide based on `status` and `code`, never based on
                `title` or `detail`: those two are text for humans and can change or be
                translated without notice.""")
public record ApiProblem(
        @Schema(
                description = "URI that identifies the problem type.",
                example = "https://api.twa.example/problems/reservation-not-found")
        URI type,

        @Schema(description = "Human-readable summary of the problem type.", example = "Reservation not found")
        String title,

        @Schema(
                description = "HTTP code, repeated in the body to make logging easier.",
                example = "404",
                minimum = "400",
                maximum = "599")
        Integer status,

        @Schema(
                description =
                        "Stable error code. It is the part of the error contract " + "clients can program against.",
                example = "RESERVATION_NOT_FOUND")
        ApiErrorCode code,

        @Schema(
                description = "Specific explanation of this particular error.",
                example = "Reservation 9999 does not exist")
        String detail,

        @Schema(description = "URI of the request that produced the error.", example = "/v1/reservations/9999")
        URI instance,

        @Schema(description = """
                Field-by-field detail, present when the error can be attributed to
                specific fields of the request. An error that points to no field (a
                nonexistent user, a concurrency conflict) does not carry it.""") List<FieldErrorResponse> errors) {}
