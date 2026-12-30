package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * Page of reservations.
 *
 * <p>The collection travels wrapped in an object and not as an array at the
 * root: that way metadata can be added to it (today pagination, tomorrow a
 * cursor or a filtered total) without breaking any client.
 */
@Schema(name = "ReservationPage", description = """
                Page of reservations.

                The collection travels wrapped in an object and never as an array at the
                root, so that metadata can be added to it without breaking clients.""")
public record ReservationPageResponse(
        @Schema(description = "Reservations of the page, in the requested order.")
        List<ReservationResponse> items,

        PageMetadataResponse page) {}
