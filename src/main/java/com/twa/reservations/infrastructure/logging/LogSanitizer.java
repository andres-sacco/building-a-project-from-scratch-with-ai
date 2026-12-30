package com.twa.reservations.infrastructure.logging;

/**
 * Sanitizes any data of external origin before writing it to a log.
 *
 * <p>The vector is old and still alive: in a text log the record separator is
 * the line break, so an external value that contains {@code \n} does not add
 * a line to a record, <b>it adds a record</b>. A compromised provider (or
 * simply a provider that returns an HTML error page) can forge entries that
 * look like ours, and with that hide or invent evidence right where it will be
 * looked for later.
 *
 * <p>Two things are sanitized and the value is truncated:
 * <ul>
 *   <li>line feeds and carriage returns, which break the record;</li>
 *   <li>control characters, which break the viewer and the ANSI sequences of
 *       a terminal;</li>
 *   <li>the length, because a 2 MB error body in a {@code WARN} is a cost and
 *       availability problem for the log system itself.</li>
 * </ul>
 *
 * <p>This does not replace the real solution, which is logging structured
 * JSON: there the line break is an escaped character inside a field and stops
 * being a separator. But sanitizing still helps, because the log viewer is not
 * the only one that reads these lines.
 */
public final class LogSanitizer {

    /** Enough to understand a provider's error; the rest is noise. */
    public static final int MAX_LENGTH = 512;

    private static final String ELLIPSIS = "…";
    private static final String EMPTY = "<empty>";

    private LogSanitizer() {}

    public static String sanitize(String value) {
        return sanitize(value, MAX_LENGTH);
    }

    public static String sanitize(String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return EMPTY;
        }
        StringBuilder clean = new StringBuilder(Math.min(value.length(), maxLength));
        for (int i = 0; i < value.length() && clean.length() < maxLength; i++) {
            char c = value.charAt(i);
            clean.append(Character.isISOControl(c) ? ' ' : c);
        }
        return value.length() > maxLength ? clean + ELLIPSIS : clean.toString();
    }
}
