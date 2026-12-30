package com.twa.reservations.infrastructure.adapter.in.rest;

import com.twa.reservations.application.exception.DuplicateReservationException;
import com.twa.reservations.application.port.in.CancelReservationUseCase;
import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.CreateReservationResult;
import com.twa.reservations.application.port.in.CreateReservationUseCase;
import com.twa.reservations.application.port.in.GetReservationQuery;
import com.twa.reservations.application.port.in.GetReservationUseCase;
import com.twa.reservations.application.port.in.ListReservationsQuery;
import com.twa.reservations.application.port.in.ListReservationsUseCase;
import com.twa.reservations.application.port.in.ModifyReservationUseCase;
import com.twa.reservations.application.query.ResultPage;
import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.model.Reservation;
import com.twa.reservations.domain.model.ReservationId;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ApiProblem;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.CreateReservationRequest;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ListReservationsParams;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ReservationPageResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.ReservationResponse;
import com.twa.reservations.infrastructure.adapter.in.rest.dto.UpdateReservationRequest;
import com.twa.reservations.infrastructure.adapter.in.rest.mapper.ReservationRestMapper;
import com.twa.reservations.infrastructure.config.OpenApiConfiguration;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.headers.Header;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.security.SecurityRequirement;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.net.URI;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springdoc.core.annotations.ParameterObject;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

/**
 * Inbound HTTP adapter for the {@code reservations} resource.
 *
 * <p>It talks only to the inbound ports: it does not know the services that
 * implement them or any outbound adapter, and that rule is verified by
 * {@code HexagonalArchitectureTest}.
 *
 * <p>The {@code @Operation} and {@code @ApiResponse} annotations are not
 * decoration: they are the contract. springdoc generates the OpenAPI document
 * from them plus the mappings and the DTOs, so a status code that is
 * implemented and not declared here is left out of the documentation.
 * {@code OpenApiContractTest} is what keeps that from going unnoticed.
 *
 * <p>The controller has no business logic. Its job is exactly three things:
 * translate HTTP into commands, translate aggregates into DTOs and translate
 * the result into a status code. Everything that looks like a decision (what
 * happens with a retry, what happens with an old version) is decided by the
 * use case; here it is only expressed in the vocabulary of the protocol.
 *
 * <h2>Two design details, in HTTP terms</h2>
 * <ul>
 *   <li><b>Idempotency</b> → {@code Idempotency-Key} header on creation. It
 *       belongs to the attempt, not to the resource, so it goes in a header and
 *       not in the body.</li>
 *   <li><b>Optimistic concurrency</b> → {@code ETag} in the responses and
 *       {@code If-Match} in the operations that write. It is the standard HTTP
 *       mechanism for the same thing {@code expectedVersion} does.</li>
 * </ul>
 *
 * <h2>What this adapter does with the cache</h2>
 * Two things, and both are about the protocol:
 *
 * <ul>
 *   <li><b>Conditional requests.</b> The {@code ETag} was already emitted; now
 *       {@code If-None-Match} is accepted on the read by id and the response is
 *       {@code 304 Not Modified} when the client already has that version.
 *       {@link ReservationVersionCache} lets us resolve that 304 without
 *       touching the database: it is the only thing cached from this endpoint,
 *       because the body carries the ID document and date of birth of natural
 *       persons.</li>
 *   <li><b>{@code Cache-Control: no-store, private} on every reservation
 *       response.</b> For the same reason: the API does not have
 *       authentication yet, so a representation stored by a shared proxy, a
 *       CDN or the browser disk is readable by anyone who reaches it. The
 *       savings of the 304 are not lost: the client that resends the
 *       {@code ETag} is the same one that already has to keep it to be able to
 *       send {@code If-Match}, and that is application state, not an HTTP
 *       cache.</li>
 * </ul>
 *
 * <p>Every operation that writes invalidates the cached version after the use
 * case returned (that is, with the transaction already committed). See
 * {@link ReservationVersionCache} for why it is deleted and not updated, and
 * why this cannot cause an avoidable {@code 409}.
 */
@RestController
@RequestMapping(path = "/v1/reservations", produces = MediaType.APPLICATION_JSON_VALUE)
@Tag(name = OpenApiConfiguration.RESERVATIONS_TAG)
// All five operations require a token. It is declared on the controller and
// not operation by operation so that a new endpoint inherits it without anyone
// having to remember to add it: the scheme is defined in OpenApiConfiguration.
@SecurityRequirement(name = OpenApiConfiguration.BEARER_SCHEME)
public class ReservationController {

    private static final Logger log = LoggerFactory.getLogger(ReservationController.class);

    /** Idempotency key for creation, generated by the client. */
    public static final String IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";

    private static final String PROBLEM_JSON = MediaType.APPLICATION_PROBLEM_JSON_VALUE;

    private static final String ETAG_DESCRIPTION =
            "Current version of the resource. Send it as is in `If-Match` when updating or cancelling.";

    private static final String IF_MATCH_DESCRIPTION = """
            `ETag` of the last representation of the reservation that was read. It is used
            to detect concurrent writes.

            If it is missing or malformed, the response is 400: without knowing which version
            the client worked on there is no way to detect a concurrent write, and two
            simultaneous requests would silently overwrite each other. The weak form
            (`W/"7"`) is also accepted, because some proxies rewrite the `ETag` they
            compressed themselves that way.""";

    private static final String NOT_FOUND_DESCRIPTION = """
            There is no reservation with that identifier **for the requester**.

            A reservation of another user returns exactly this and not a 403: if the two
            cases could be told apart, walking through the identifiers would reveal how many
            reservations there are in the system and which ones are taken.""";

    private static final String UNAUTHORIZED_DESCRIPTION = """
            The Bearer token is missing, expired or does not validate. The response does not
            say which of the three: the detail would tell whoever is trying tokens what to fix.""";

    private static final String FORBIDDEN_DESCRIPTION = """
            The token is valid but not enough for this operation.""";

    private static final String TOO_MANY_REQUESTS_DESCRIPTION = """
            The request quota of the identity (or of the IP, if the request is not
            authenticated) was exceeded. Retryable, respecting the `Retry-After` header.""";

    private static final String IF_NONE_MATCH_DESCRIPTION = """
            `ETag` of the representation the client already has. If it matches the
            current version, the response is **304** with no body.

            Unlike `If-Match`, it is optional and tolerant: a value that cannot be
            understood is not a 400, it simply returns the full representation. The
            comma-separated list, the weak form (`W/\"7\"`) and the `*` wildcard are
            accepted.""";

    /**
     * No reservation representation can be stored outside the client: they
     * carry the ID document and date of birth of the passengers.
     *
     * <p>It is still {@code no-store} now that there is authentication, all the
     * more so: an authenticated response stored by a shared proxy can be served
     * to the next request, which carries another token.
     */
    private static final CacheControl NO_STORE = CacheControl.noStore().cachePrivate();

    private final CreateReservationUseCase createReservation;
    private final GetReservationUseCase getReservation;
    private final ListReservationsUseCase listReservations;
    private final ModifyReservationUseCase modifyReservation;
    private final CancelReservationUseCase cancelReservation;
    private final ReservationRestMapper mapper;
    private final ReservationVersionCache versionCache;

    public ReservationController(
            CreateReservationUseCase createReservation,
            GetReservationUseCase getReservation,
            ListReservationsUseCase listReservations,
            ModifyReservationUseCase modifyReservation,
            CancelReservationUseCase cancelReservation,
            ReservationRestMapper mapper,
            ReservationVersionCache versionCache) {
        this.createReservation = Objects.requireNonNull(createReservation);
        this.getReservation = Objects.requireNonNull(getReservation);
        this.listReservations = Objects.requireNonNull(listReservations);
        this.modifyReservation = Objects.requireNonNull(modifyReservation);
        this.cancelReservation = Objects.requireNonNull(cancelReservation);
        this.mapper = Objects.requireNonNull(mapper);
        this.versionCache = Objects.requireNonNull(versionCache);
    }

    /**
     * Creates a reservation, or returns the one that already exists for that
     * idempotency key.
     *
     * <p>It responds {@code 201} with {@code Location} when the creation is
     * effective and {@code 200} when it is a retry: the client can tell whether
     * its request created something or whether it is seeing the result of a
     * previous attempt.
     *
     * <p>The header arrives typed as {@link UUID}: if it is not one, the
     * conversion fails before entering here and the response is a 400, without
     * the use case ever knowing.
     */
    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "createReservation", summary = "Create a reservation", description = """
                    Creates a reservation in `PENDING` status in the name of the requester.

                    ## The user

                    It comes from the token, not from the body. The email in the `email`
                    claim (or in `sub`, if it is an email) identifies the buyer; `given_name`
                    and `family_name` complete their registration the first time they book.
                    If they booked before, their record is reused and their stored name is
                    not modified. There is no need (and no way) to register them separately:
                    the API does not expose a users resource.

                    **There is no way to book in someone else's name.** That was the problem
                    with the previous scheme, where the email traveled in the body: anyone
                    could create a reservation in a victim's name and the "your reservation"
                    notification reached the victim from our channel.

                    The email is also their identifier in the rest of the API: it comes back
                    in the `userId` of the response.

                    ## Idempotency

                    The `Idempotency-Key` header is required: the client generates a UUID
                    per reservation attempt and resends it on every retry.

                    - New key → the reservation is created and the response is **201**, with
                      `Location` pointing to the created resource.
                    - Key already used → the response is **200** with the reservation that
                      was created with that key. The retry is safe and duplicates nothing.

                    The key wins over the body: if a retry arrives with the same key and
                    different content, the original reservation is returned anyway and the
                    new content is ignored. The key identifies *the attempt*, and two
                    attempts with the same key are the same request for the client.

                    When two requests with the same key arrive at the same time, the
                    uniqueness constraint of the storage lets only one through; the other
                    is resolved internally and also receives **200** with the winning
                    reservation.""")
    @ApiResponses({
        @ApiResponse(
                responseCode = "201",
                description = "Reservation created.",
                headers = {
                    @Header(
                            name = "Location",
                            description = "URI of the created reservation.",
                            schema = @Schema(type = "string", example = "/v1/reservations/1042")),
                    @Header(
                            name = "ETag",
                            description = ETAG_DESCRIPTION,
                            schema = @Schema(type = "string", example = "\"0\""))
                }),
        @ApiResponse(
                responseCode = "200",
                description = "Retry: the key had already been used. Returns the "
                        + "reservation created with that key, without creating a new one.",
                headers =
                        @Header(
                                name = "ETag",
                                description = ETAG_DESCRIPTION,
                                schema = @Schema(type = "string", example = "\"0\""))),
        @ApiResponse(
                responseCode = "400",
                description = """
                            The request is invalid. Besides format errors, it includes data
                            that is well formed but does not resolve:

                            - `USER_NOT_FOUND`: the user in the body could not be
                              resolved. It is 400 and not 404 because the resource the URI
                              identifies (the reservations collection) does exist: what is
                              wrong is a field in the body.
                            - `UNKNOWN_AIRPORT`: some airport code is not in the
                              catalog.
                            - `ITINERARY_ALREADY_DEPARTED`: the first segment already departed.""",
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "409",
                description = "The race on the `Idempotency-Key` could not be resolved. "
                        + "It is an exceptional situation: the normal case of a "
                        + "repeated key responds 200.",
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "401",
                description = UNAUTHORIZED_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "429",
                description = TOO_MANY_REQUESTS_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class)))
    })
    public ResponseEntity<ReservationResponse> create(
            @Parameter(
                            name = IDEMPOTENCY_KEY_HEADER,
                            in = ParameterIn.HEADER,
                            required = true,
                            description = """
                            UUID generated by the client that identifies the creation
                            attempt. It must stay the same across retries of the same
                            request and be different between different requests.""",
                            example = "3f1a9c7e-0f6e-4a39-9d2c-8b5f0c1e7a44")
                    @RequestHeader(IDEMPOTENCY_KEY_HEADER)
                    UUID idempotencyKey,
            @Valid @RequestBody CreateReservationRequest request,
            @Parameter(hidden = true) @AuthenticationPrincipal Actor actor) {

        CreateReservationCommand command = mapper.toCommand(request, idempotencyKey, actor);
        CreateReservationResult result = createOnce(command);
        Reservation reservation = result.reservation();

        // It invalidates nothing, unlike PUT and DELETE. An effective creation
        // uses a brand-new id, which by definition has no cached version; and a
        // retry returns the already created reservation without changing its
        // version, so whatever was in the cache is still correct.

        ResponseEntity.BodyBuilder response =
                result.created() ? ResponseEntity.created(locationOf(reservation)) : ResponseEntity.ok();

        return response.eTag(EntityVersion.toETag(reservation.version()))
                .cacheControl(NO_STORE)
                .body(mapper.toResponse(reservation));
    }

    /**
     * Runs the creation, resolving the race on the idempotency key.
     *
     * <p>When two requests with the same key run at the same time, the use
     * case's prior lookup is not enough (neither sees the other yet) and the
     * database {@code UNIQUE} leaves the loser with
     * {@link DuplicateReservationException}, with its transaction already
     * discarded.
     *
     * <p>The retry has to happen here and not inside the use case: a
     * constraint violation leaves the transaction marked as
     * <em>rollback-only</em>, so querying again in that same context would be
     * useless. From the adapter, instead, the second attempt opens a new
     * transaction and finds the winning reservation.
     *
     * <p>A single retry: if it fails again it is not a race but a real
     * problem, and the response is 409 instead of insisting.
     */
    private CreateReservationResult createOnce(CreateReservationCommand command) {
        try {
            return createReservation.create(command);
        } catch (DuplicateReservationException e) {
            log.info(
                    "Race on idempotency key {}: retrying to return the winning reservation", command.idempotencyKey());
            return createReservation.create(command);
        }
    }

    /**
     * Returns the reservation, with its {@code ETag} so it can be modified
     * later, or {@code 304} if the client already has that version.
     *
     * <p>The 304 is resolved at two levels, and the order matters:
     * <ol>
     *   <li>If the version is in {@link ReservationVersionCache} and matches
     *       the {@code If-None-Match}, the response is sent without calling the
     *       use case: no query, no hydration of five tables, no serialization
     *       of a single passenger field. That is the saving that justifies the
     *       cache.</li>
     *   <li>If it is not there (cold cache or just invalidated), it is read
     *       from the source and compared against the real version. There the
     *       304 saves the payload but not the query, and it also leaves the
     *       version cached for the next time.</li>
     * </ol>
     *
     * <p>An outdated entry cannot cause an avoidable {@code 409}: see the full
     * reasoning in {@link ReservationVersionCache}.
     */
    @GetMapping("/{reservationId}")
    @Operation(operationId = "getReservation", summary = "Get a reservation", description = """
                    Returns the full representation of the reservation, with its itinerary
                    and its passengers resolved.

                    The `ETag` of the response is the one to send in `If-Match` to update
                    or cancel the reservation.

                    ## Conditional reads

                    By resending that same `ETag` in `If-None-Match`, a reservation that has
                    not changed is answered with **304** and no body. This is recommended
                    for screens that refresh periodically.

                    ## Why the response is `no-store`

                    The body includes the ID document and date of birth of the passengers,
                    and the API does not have authentication yet. `Cache-Control: no-store,
                    private` prevents a shared proxy, a CDN or the browser disk from
                    keeping that data. Keeping the `ETag` in the client application state
                    (which is already needed to be able to send `If-Match`) is not affected
                    by this.""")
    @ApiResponses({
        @ApiResponse(
                responseCode = "200",
                description = "Reservation found.",
                headers =
                        @Header(
                                name = "ETag",
                                description = ETAG_DESCRIPTION,
                                schema = @Schema(type = "string", example = "\"7\""))),
        @ApiResponse(
                responseCode = "304",
                description = "The reservation has not changed since the `ETag` sent in "
                        + "`If-None-Match`. It has no body.",
                headers =
                        @Header(
                                name = "ETag",
                                description = ETAG_DESCRIPTION,
                                schema = @Schema(type = "string", example = "\"7\""))),
        @ApiResponse(
                responseCode = "400",
                description = "The identifier is not valid.",
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "404",
                description = NOT_FOUND_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "401",
                description = UNAUTHORIZED_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "429",
                description = TOO_MANY_REQUESTS_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class)))
    })
    public ResponseEntity<ReservationResponse> getById(
            @Parameter(description = "Opaque identifier of the reservation.", example = "1042") @PathVariable
                    long reservationId,
            @Parameter(
                            name = "If-None-Match",
                            in = ParameterIn.HEADER,
                            description = IF_NONE_MATCH_DESCRIPTION,
                            example = "\"7\"")
                    @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false)
                    String ifNoneMatch,
            @Parameter(hidden = true) @AuthenticationPrincipal Actor actor) {

        ReservationId id = ReservationId.of(reservationId);

        // The 304 shortcut still requires the client to bring the ETag of
        // THAT version, which it could only have obtained from a previous
        // authorized read. It is not an authorization bypass: it is an empty
        // response to someone who already had the content.
        OptionalLong knownVersion = ifNoneMatch == null ? OptionalLong.empty() : versionCache.find(id);
        if (knownVersion.isPresent() && EntityVersion.matchesIfNoneMatch(ifNoneMatch, knownVersion.getAsLong())) {
            return notModified(knownVersion.getAsLong());
        }

        Reservation reservation = getReservation.get(new GetReservationQuery(id, actor));
        versionCache.remember(id, reservation.version());

        if (EntityVersion.matchesIfNoneMatch(ifNoneMatch, reservation.version())) {
            return notModified(reservation.version());
        }

        return ResponseEntity.ok()
                .eTag(EntityVersion.toETag(reservation.version()))
                .cacheControl(NO_STORE)
                .body(mapper.toResponse(reservation));
    }

    /** {@code 304} with the {@code ETag} the client has to keep using. */
    private static ResponseEntity<ReservationResponse> notModified(long version) {
        return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                .eTag(EntityVersion.toETag(version))
                .cacheControl(NO_STORE)
                .build();
    }

    /**
     * Lists reservations with filters and pagination.
     *
     * <p>It carries no {@code ETag}: the header identifies the version of
     * <em>one</em> resource, and a page is a composition of several. To modify
     * a reservation from the list you have to read it first.
     */
    @GetMapping
    @Operation(operationId = "listReservations", summary = "List reservations", description = """
                    Returns a page of **your** reservations, from the most recent to the
                    oldest.

                    The scope is not chosen: it is derived from the token. A client without
                    the backoffice role sees its own reservations and only those, whatever
                    it sends in `userId`; with someone else's email, the response is 403. A
                    backoffice client can filter by any user, or by none.

                    The other filters are optional and are combined with AND. Pagination
                    is mandatory and unconditional: if the client does not send `page` and
                    `size` the default values are applied; the full collection is never
                    returned.""")
    @ApiResponses({
        @ApiResponse(
                responseCode = "200",
                description = "Page of reservations. It may be empty; that is not an error."),
        @ApiResponse(
                responseCode = "400",
                description = "Some query parameter is invalid.",
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "403",
                description = "The listing of another user was requested without the role that allows it.",
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "401",
                description = UNAUTHORIZED_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "429",
                description = TOO_MANY_REQUESTS_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class)))
    })
    public ResponseEntity<ReservationPageResponse> list(
            // @ParameterObject expands the record into its query parameters.
            // Without it the document declares a single object-typed 'params'
            // parameter, which tells nobody how to call the API.
            @ParameterObject @Valid @ModelAttribute ListReservationsParams params,
            @Parameter(hidden = true) @AuthenticationPrincipal Actor actor) {
        ResultPage<Reservation> page =
                listReservations.list(new ListReservationsQuery(mapper.toCriteria(params), actor));
        return ResponseEntity.ok().cacheControl(NO_STORE).body(mapper.toResponse(page));
    }

    /**
     * Replaces the itinerary of the reservation.
     *
     * <p>{@code If-Match} is required: without it there is no way to know which
     * version the client worked on, and two concurrent requests would silently
     * overwrite each other. If the version does not match, the use case stops
     * with {@code ConcurrentUpdateException} and the response is 409, without
     * writing.
     */
    @PutMapping(path = "/{reservationId}", consumes = MediaType.APPLICATION_JSON_VALUE)
    @Operation(operationId = "updateReservation", summary = "Update the itinerary of a reservation", description = """
                    Replaces the itinerary of an active reservation. It is a full
                    replacement: the list of segments sent becomes the only one in the
                    itinerary.

                    The passengers and the user are not modified by this operation: they
                    are part of the commercial identity of the reservation. Changing them
                    means cancelling and booking again.

                    Requires `If-Match` with the `ETag` obtained in the last read. If the
                    reservation changed in the meantime, the operation is rejected with
                    **409** and writes nothing; the client must read again and decide.""")
    @ApiResponses({
        @ApiResponse(
                responseCode = "200",
                description = "Reservation updated.",
                headers =
                        @Header(
                                name = "ETag",
                                description = ETAG_DESCRIPTION,
                                schema = @Schema(type = "string", example = "\"8\""))),
        @ApiResponse(
                responseCode = "400",
                description = "The body is invalid, the `If-Match` is missing or "
                        + "malformed, or the current itinerary already departed "
                        + "(`ITINERARY_ALREADY_DEPARTED`).",
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "404",
                description = NOT_FOUND_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "409",
                description = """
                            The operation conflicts with the current state of the resource:

                            - `CONCURRENT_UPDATE`: the `If-Match` does not match the stored
                              version.
                            - `RESERVATION_NOT_MODIFIABLE`: the reservation is cancelled.""",
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "401",
                description = UNAUTHORIZED_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "429",
                description = TOO_MANY_REQUESTS_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class)))
    })
    public ResponseEntity<ReservationResponse> update(
            @Parameter(description = "Opaque identifier of the reservation.", example = "1042") @PathVariable
                    long reservationId,
            @Parameter(
                            name = "If-Match",
                            in = ParameterIn.HEADER,
                            required = true,
                            description = IF_MATCH_DESCRIPTION,
                            example = "\"7\"")
                    @RequestHeader(HttpHeaders.IF_MATCH)
                    String ifMatch,
            @Valid @RequestBody UpdateReservationRequest request,
            @Parameter(hidden = true) @AuthenticationPrincipal Actor actor) {

        long expectedVersion = EntityVersion.parseIfMatch(ifMatch);
        Reservation modified =
                modifyReservation.modify(mapper.toCommand(reservationId, expectedVersion, request.itinerary(), actor));

        // After the use case, that is, with the transaction already committed:
        // if it were deleted before, a concurrent read could repopulate the
        // cache with the old version between the deletion and the commit.
        versionCache.forget(ReservationId.of(reservationId));

        return ResponseEntity.ok()
                .eTag(EntityVersion.toETag(modified.version()))
                .cacheControl(NO_STORE)
                .body(mapper.toResponse(modified));
    }

    /**
     * Cancels the reservation.
     *
     * <p>The deletion is logical (the reservation stays in {@code CANCELLED}
     * and can still be queried), so the response is 200 with the resulting
     * representation and not 204: the client needs to see the final status
     * and the cancellation date.
     */
    @DeleteMapping("/{reservationId}")
    @Operation(operationId = "cancelReservation", summary = "Cancel a reservation", description = """
                    Cancels the reservation. The cancellation is **logical**: the reservation
                    moves to `CANCELLED` and is kept for traceability, penalties and refunds.
                    The resource is still accessible through `GET` after cancelling it.

                    That is why the response is **200** with the resulting representation and
                    not a `204`: the client needs to see the final status and the
                    cancellation date.

                    Requires `If-Match`, just like the update.""")
    @ApiResponses({
        @ApiResponse(
                responseCode = "200",
                description = "Reservation cancelled.",
                headers =
                        @Header(
                                name = "ETag",
                                description = ETAG_DESCRIPTION,
                                schema = @Schema(type = "string", example = "\"8\""))),
        @ApiResponse(
                responseCode = "400",
                description = "The `If-Match` is missing or malformed, or the itinerary "
                        + "already departed (`ITINERARY_ALREADY_DEPARTED`).",
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "404",
                description = NOT_FOUND_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "409",
                description = """
                            The operation conflicts with the current state of the resource:

                            - `CONCURRENT_UPDATE`: the `If-Match` does not match the stored
                              version.
                            - `RESERVATION_ALREADY_CANCELLED`: the reservation was already
                              cancelled.""",
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "401",
                description = UNAUTHORIZED_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class))),
        @ApiResponse(
                responseCode = "429",
                description = TOO_MANY_REQUESTS_DESCRIPTION,
                content = @Content(mediaType = PROBLEM_JSON, schema = @Schema(implementation = ApiProblem.class)))
    })
    public ResponseEntity<ReservationResponse> cancel(
            @Parameter(description = "Opaque identifier of the reservation.", example = "1042") @PathVariable
                    long reservationId,
            @Parameter(
                            name = "If-Match",
                            in = ParameterIn.HEADER,
                            required = true,
                            description = IF_MATCH_DESCRIPTION,
                            example = "\"7\"")
                    @RequestHeader(HttpHeaders.IF_MATCH)
                    String ifMatch,
            @Parameter(hidden = true) @AuthenticationPrincipal Actor actor) {

        long expectedVersion = EntityVersion.parseIfMatch(ifMatch);
        Reservation cancelled = cancelReservation.cancel(mapper.toCancelCommand(reservationId, expectedVersion, actor));

        versionCache.forget(ReservationId.of(reservationId));

        return ResponseEntity.ok()
                .eTag(EntityVersion.toETag(cancelled.version()))
                .cacheControl(NO_STORE)
                .body(mapper.toResponse(cancelled));
    }

    private static URI locationOf(Reservation reservation) {
        return UriComponentsBuilder.fromPath("/v1/reservations/{id}")
                .buildAndExpand(reservation.requireId().value())
                .toUri();
    }
}
