package com.twa.reservations.domain.model;

/** Identifier of the segment ({@code BIGSERIAL} in the data model). */
public record SegmentId(long value) {

    public SegmentId {
        if (value <= 0) {
            throw new IllegalArgumentException("The segment id must be positive");
        }
    }

    public static SegmentId of(long value) {
        return new SegmentId(value);
    }

    @Override
    public String toString() {
        return Long.toString(value);
    }
}
