package com.twa.reservations.infrastructure.adapter.in.rest.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * Pagination metadata.
 *
 * @param number        number of the returned page, 0-based
 * @param size          requested page size
 * @param totalElements total number of items that match the filter
 * @param totalPages    total number of pages for that size
 */
@Schema(name = "PageMetadata", description = "Pagination metadata of a listing.")
public record PageMetadataResponse(
        @Schema(description = "Number of the returned page, 0-based.", example = "0")
        int number,

        @Schema(description = "Requested page size.", example = "20")
        int size,

        @Schema(description = "Total number of reservations that match the filter.", example = "137")
        long totalElements,

        @Schema(description = "Total number of pages for the requested size.", example = "7")
        int totalPages) {}
