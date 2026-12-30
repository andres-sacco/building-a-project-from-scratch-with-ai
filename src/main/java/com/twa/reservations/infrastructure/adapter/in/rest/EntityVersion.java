package com.twa.reservations.infrastructure.adapter.in.rest;

import java.util.Objects;

/**
 * Translation between the aggregate version and the HTTP {@code ETag}.
 *
 * <p>The use cases control concurrency with a version number
 * ({@code expectedVersion}); HTTP does it with {@code ETag} and
 * {@code If-Match}. They are the same mechanism with two vocabularies, and this
 * class is the only place where they meet: that way the client never sees the
 * version number as a resource field, and the use cases never see a header.
 *
 * <p>The weak form ({@code W/"7"}) is accepted in addition to the strong one:
 * some proxies rewrite the {@code ETag} when compressing the response, and
 * rejecting what they generated themselves would leave the client unable to
 * modify anything.
 */
public final class EntityVersion {

    private EntityVersion() {}

    /** {@code ETag} for the given version, in its strong form. */
    public static String toETag(long version) {
        return "\"%d\"".formatted(version);
    }

    /**
     * Version represented by the received {@code If-Match}.
     *
     * @throws InvalidIfMatchException if the header does not have the shape of
     *                                 an {@code ETag} issued by this API
     */
    public static long parseIfMatch(String ifMatch) {
        Objects.requireNonNull(ifMatch, "The If-Match header is required");

        String value = ifMatch.trim();
        if (value.startsWith("W/")) {
            value = value.substring(2).trim();
        }
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }

        try {
            long version = Long.parseLong(value);
            if (version < 0) {
                throw new InvalidIfMatchException(ifMatch);
            }
            return version;
        } catch (NumberFormatException e) {
            // This includes the '*' wildcard: it makes no sense here, because
            // the client has to declare which version it worked on.
            throw new InvalidIfMatchException(ifMatch);
        }
    }

    /**
     * {@code true} if the received {@code If-None-Match} includes the given
     * version, that is: if the client already has this representation.
     *
     * <p>Unlike {@link #parseIfMatch(String)}, nothing is rejected here. The
     * semantics of the two headers are opposite: {@code If-Match} protects a
     * write and without it there is no way to detect a race, so a malformed
     * value has to be a 400. {@code If-None-Match} only asks "did it change?",
     * and for a value that cannot be understood the correct answer is the full
     * representation (a {@code 200}, not an error): the client loses the
     * savings and nothing else.
     *
     * <p>The comma-separated list and the {@code *} wildcard are accepted; the
     * latter means "any existing representation": if we got this far, the
     * reservation exists.
     */
    public static boolean matchesIfNoneMatch(String ifNoneMatch, long version) {
        if (ifNoneMatch == null || ifNoneMatch.isBlank()) {
            return false;
        }

        String expected = toETag(version);
        for (String candidate : ifNoneMatch.split(",")) {
            String value = candidate.trim();
            if ("*".equals(value)) {
                return true;
            }
            if (value.startsWith("W/")) {
                value = value.substring(2).trim();
            }
            if (expected.equals(value)) {
                return true;
            }
        }
        return false;
    }

    /** The received {@code If-Match} is not an {@code ETag} of this API. */
    public static class InvalidIfMatchException extends RuntimeException {

        public InvalidIfMatchException(String received) {
            super("The If-Match header '%s' is not a valid ETag of this API".formatted(received));
        }
    }
}
