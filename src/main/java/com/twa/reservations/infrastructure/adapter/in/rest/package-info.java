/**
 * Inbound HTTP adapter.
 *
 * <p>The OpenAPI contract is generated from this code: springdoc builds it
 * from the mappings, the DTO types, their Bean Validation annotations and the
 * {@code @Operation} / {@code @Schema} that describe them, and publishes it at
 * {@code /v3/api-docs} with Swagger UI at {@code /swagger-ui.html}.
 *
 * <p>This makes the annotations part of the contract, not decoration: a
 * status code that is implemented and not declared is left undocumented.
 * {@code OpenApiContractTest} compares the generated document against the
 * registered routes, against the codes the adapter really returns and against
 * the body of a real error, so that this gap does not go unnoticed.
 *
 * <h2>What is here</h2>
 * <ul>
 *   <li>{@link com.twa.reservations.infrastructure.adapter.in.rest.ReservationController}
 *       — the five operations of the {@code /v1/reservations} resource.</li>
 *   <li>{@link com.twa.reservations.infrastructure.adapter.in.rest.ReservationExceptionHandler}
 *       — translates exceptions into HTTP codes with a uniform body
 *       ({@code ProblemDetail}, RFC 7807).</li>
 *   <li>{@link com.twa.reservations.infrastructure.adapter.in.rest.EntityVersion}
 *       — the aggregate version expressed as {@code ETag} / {@code If-Match}.</li>
 *   <li>{@code dto} — the request and response DTOs, with their validation and
 *       their description for the generated document.</li>
 *   <li>{@code mapper} — the translation between DTOs and commands/aggregates.</li>
 * </ul>
 *
 * <h2>Rules that hold up the architecture</h2>
 * <ul>
 *   <li>The controllers talk to the <b>inbound ports</b>
 *       ({@code CreateReservationUseCase} and friends), never to the concrete
 *       services or to the outbound adapters. {@code HexagonalArchitectureTest}
 *       verifies it.</li>
 *   <li>The aggregate <b>is not serialized</b>: the DTOs belong to this layer,
 *       so that the contract can evolve without dragging the model along, and
 *       vice versa.</li>
 *   <li>No {@code jakarta.persistence} or Spring Web types outside
 *       {@code infrastructure}.</li>
 * </ul>
 *
 * <h2>Error mapping</h2>
 * <ul>
 *   <li>{@code DomainException}, {@code UnknownAirportException},
 *       {@code UnknownUserException} and DTO validation → 400</li>
 *   <li>{@code ReservationNotFoundException} → 404</li>
 *   <li>{@code ConcurrentUpdateException},
 *       {@code ReservationAlreadyCancelledException},
 *       {@code ReservationNotModifiableException} and
 *       {@code DuplicateReservationException} → 409</li>
 * </ul>
 *
 * <p>Security is missing: authentication and authorization come in a later step.
 */
package com.twa.reservations.infrastructure.adapter.in.rest;
