package com.twa.reservations.infrastructure.logging;

/**
 * Masking of personal data for the logs.
 *
 * <p>The logs of this service leave the perimeter: they go to an
 * observability SaaS, get copied to a bucket, get indexed and stay searchable
 * by far more people than can query the database. Every email in clear in an
 * {@code INFO} is regulated data replicated to a system that is outside the
 * scope of the processing.
 *
 * <p>What remains is enough to operate (you can correlate, you can recognize a
 * repeated email) and not enough to identify anyone. When real identification
 * is needed, the identifier is the user's internal id, which is not personal
 * data outside our database.
 */
public final class PiiMasker {

    private static final String REDACTED = "***";

    private PiiMasker() {}

    /**
     * {@code ana.perez@example.com} → {@code an***@example.com}.
     *
     * <p>The domain is kept: it is what helps to operate (telling a partner
     * from an end user, seeing that a batch all comes from the same corporate
     * domain) and it does not identify the person.
     */
    public static String mask(String email) {
        if (email == null || email.isBlank()) {
            return REDACTED;
        }
        int at = email.indexOf('@');
        if (at < 0) {
            // It does not look like an email; it is treated as sensitive data anyway.
            return REDACTED;
        }
        String local = email.substring(0, at);
        String domain = email.substring(at);
        int visible = Math.min(2, local.length());
        return local.substring(0, visible) + REDACTED + domain;
    }

    /**
     * Documents, names and any other passenger data are not partially masked:
     * they are omitted. There is no operational problem that gets solved by
     * seeing the first digits of a document in a log, so the value is never
     * written.
     */
    public static String redact() {
        return REDACTED;
    }
}
