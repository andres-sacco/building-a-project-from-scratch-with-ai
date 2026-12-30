package com.twa.reservations.application.query;

import java.util.List;
import java.util.Objects;

/**
 * A page of results, expressed in the application's own types.
 *
 * <p>It exists so that use cases can paginate without knowing
 * {@code org.springframework.data.domain.Page}: that type belongs to the
 * persistence provider and, if it crossed the port, the application would be
 * tied to Spring Data and the REST adapter would end up serializing its
 * internal structure.
 *
 * @param items         elements of the page, already in the requested order
 * @param page          page number, 0-based
 * @param size          requested page size
 * @param totalElements total number of elements that match the filter
 */
public record ResultPage<T>(List<T> items, int page, int size, long totalElements) {

    public ResultPage {
        Objects.requireNonNull(items, "The items are required");
        if (page < 0) {
            throw new IllegalArgumentException("The page number cannot be negative");
        }
        if (size <= 0) {
            throw new IllegalArgumentException("The page size must be positive");
        }
        if (totalElements < 0) {
            throw new IllegalArgumentException("The total number of elements cannot be negative");
        }
        items = List.copyOf(items);
    }

    /** Empty page, keeping the parameters it was queried with. */
    public static <T> ResultPage<T> empty(int page, int size) {
        return new ResultPage<>(List.of(), page, size, 0L);
    }

    /** Total number of pages for the requested size. */
    public int totalPages() {
        return (int) Math.ceilDiv(totalElements, size);
    }
}
