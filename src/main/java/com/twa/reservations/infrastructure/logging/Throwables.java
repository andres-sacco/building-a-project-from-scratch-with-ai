package com.twa.reservations.infrastructure.logging;

import java.util.regex.Pattern;

/**
 * How an exception is written to the log without turning it into a PII
 * channel.
 *
 * <h2>The problem, by name</h2>
 * The audit reproduced it three times:
 *
 * <ul>
 *   <li>an unrecognized {@code DataIntegrityViolationException} is rethrown
 *       as is, and the PostgreSQL message carries the SQL and the
 *       {@code Detail: Key (email)=(ana.perez@example.com) already exists};</li>
 *   <li>the consumer wrote {@code e.toString()}, with the comment on the line
 *       above promising exactly the opposite;</li>
 *   <li>Jackson's message when deserialization fails embeds a fragment of the
 *       provider's body, without going through {@link LogSanitizer}.</li>
 * </ul>
 *
 * <p>The common denominator is that an exception's message is <b>text chosen
 * by someone else</b>: the database, a library or a third party. Truncating it
 * is not enough (the data is in the first characters) and neither is the
 * encoder's {@code ShortenedThrowableConverter}, because it bounds the stack
 * and the message is the first line.
 *
 * <h2>The rule</h2>
 * At the edge two fields are written: {@link #classOf(Throwable)}, which is a
 * class name and carries no value, and {@link #reasonOf(Throwable)}, which is
 * the redacted and sanitized message. What gets redacted is what we know how
 * to recognize and explains nothing: emails, the PostgreSQL
 * {@code Detail: Key (…)=(…)}, and any string that looks like a token.
 *
 * <p>It does not claim to be exhaustive, and that is why the PII gate over the
 * suite's output is part of the deliverable: a list of patterns kept up by
 * discipline fails again as soon as a new format shows up. What this class
 * buys is that the default path (the one taken by whoever writes the line
 * without thinking about this) is the safe one.
 */
public final class Throwables {

    /** Length of the reason in the log. Enough to diagnose without paying for the rest. */
    private static final int MAX_REASON = 256;

    private static final String REDACTED = "redacted";

    /** Email. The pattern is the same one the suite's PII gate uses. */
    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");

    /**
     * The PostgreSQL {@code Detail: Key (column)=(value) …}. It is the exact
     * form in which a unique violation publishes the value of the column, and
     * the {@code email}, {@code first_name}, {@code last_name} and
     * {@code birth_date} columns are in clear in the model.
     */
    private static final Pattern PG_DETAIL_KEY =
            Pattern.compile("(?i)(\\bDetail:\\s*)?\\bKey\\s*\\([^)]*\\)\\s*=\\s*\\([^)]*\\)");

    /** A JWT, or any fragment that looks like one. */
    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{10,}");

    private Throwables() {}

    /**
     * The simple name of the class. It is what answers "what went wrong?"
     * without carrying a single value inside.
     */
    public static String classOf(Throwable e) {
        return e == null ? "<none>" : e.getClass().getSimpleName();
    }

    /**
     * The class name of the root cause, which is usually the useful data: a
     * {@code TransactionSystemException} says nothing, its cause does.
     */
    public static String rootClassOf(Throwable e) {
        if (e == null) {
            return "<none>";
        }
        Throwable current = e;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getClass().getSimpleName();
    }

    /**
     * The message, redacted and sanitized. Never {@code toString()}: that one
     * prepends the full class name and still carries the whole message.
     */
    public static String reasonOf(Throwable e) {
        return e == null ? "<no reason>" : redact(e.getMessage());
    }

    /**
     * Redacts and sanitizes text of foreign origin before writing it.
     *
     * <p>Public because the same treatment is needed in the three places where
     * text we did not write comes in: the message of an exception, the error
     * body of a third party and the raw value of a cache entry, which is a
     * shared store reachable over the network.
     */
    public static String redact(String text) {
        if (text == null || text.isBlank()) {
            return "<no reason>";
        }
        // The WHOLE construct is removed, including the `Detail:` prefix, and
        // not only the value: a `Detail: Key (…)=(«redacted»)` is still the
        // recognizable format of a leak and the PII gate would flag it anyway,
        // rightly so. What remains says there was an integrity violation,
        // which is the operational data; what the value was is in the
        // database.
        String redacted = PG_DETAIL_KEY.matcher(text).replaceAll("«integrity detail " + REDACTED + "»");
        redacted = EMAIL.matcher(redacted).replaceAll("«email " + REDACTED + "»");
        redacted = JWT.matcher(redacted).replaceAll("«token " + REDACTED + "»");
        return LogSanitizer.sanitize(redacted, MAX_REASON);
    }
}
