package com.twa.reservations.support;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The set of patterns that can <b>never</b> appear in the output of the
 * suite.
 *
 * <p>It lives in a single place because three things use it: the gate that
 * greps the captured output of {@code mvn verify}, the test that triggers the
 * failure paths and asserts on the captured events, and {@code Throwables},
 * which redacts with the same patterns before writing.
 *
 * <h2>Why a list of patterns and not "being careful"</h2>
 * The audit reproduced the leak: {@code INFO … Requester
 * bruno.diaz@example.com cannot list another user's reservations}. The rule
 * existed and was written in the javadoc of {@code PiiMasker}, and it broke
 * anyway, in three different files, including one that declared it six lines
 * earlier. A rule held up by the discipline of whoever writes the line breaks
 * again; one held up by a test that fails the build does not.
 *
 * <h2>What this list does NOT cover, and it has to be said</h2>
 * It covers what we know how to recognize. A proper name that is not in the
 * fixtures, a document number with a new format or personal data in a field
 * that does not exist yet go through without anyone noticing. It is a net, not
 * a guarantee: what really closes the vector is that the default path
 * ({@code Throwables.redact}, {@code PiiMasker}, {@code LogSanitizer}) is the
 * safe one, and this is what warns when someone skips it.
 */
public final class ForbiddenPatterns {

    /**
     * Pattern by name, so the failure message says WHAT leaked and not just
     * that something leaked.
     */
    public static final Map<String, Pattern> PATTERNS = patterns();

    private ForbiddenPatterns() {}

    private static Map<String, Pattern> patterns() {
        Map<String, Pattern> patterns = new LinkedHashMap<>();
        // Plain-text email. The pseudonym domain and the examples of the
        // OpenAPI contract are excluded, since they are nobody's data.
        patterns.put("email", Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"));
        // A JWT, or anything shaped like one.
        patterns.put("jwt", Pattern.compile("eyJ[A-Za-z0-9_-]{10,}"));
        // The authorization header with its value.
        patterns.put("authorization", Pattern.compile("(?i)Authorization\\s*[:=]\\s*Bearer\\s+\\S+"));
        // The marker of the encryption key published in the repository. That
        // the value exists in the source code does not make it less serious in
        // a log: an indexed log with the key inside is the key replicated.
        patterns.put("pii-key", Pattern.compile("ZGV2LW9ubHk"));
        // The last names of the fixtures: they are the only "personal data"
        // the suite could ever write, and finding 6 had them inside domain
        // exception messages.
        patterns.put("passenger-name", Pattern.compile("\\b(P[eé]rez|D[ií]az)\\b"));
        patterns.put("document", Pattern.compile("\\bDNI[- ]?\\d{7,9}\\b"));
        // PostgreSQL's 'Detail: Key (column)=(value)', which is the exact form
        // in which a unique violation publishes the value of a column in plain
        // text.
        patterns.put("pg-detail", Pattern.compile("(?i)\\bDetail:\\s*Key\\s*\\([^)]*\\)\\s*=\\s*\\([^)]+\\)"));
        return Map.copyOf(patterns);
    }

    /**
     * The first pattern that matches, if any matches.
     *
     * @return {@code "name: fragment"} so the failure is actionable
     */
    public static Optional<String> firstMatch(String text) {
        if (text == null || text.isBlank()) {
            return Optional.empty();
        }
        for (Map.Entry<String, Pattern> entry : PATTERNS.entrySet()) {
            var matcher = entry.getValue().matcher(text);
            if (matcher.find()) {
                return Optional.of(entry.getKey() + ": '" + matcher.group() + "'");
            }
        }
        return Optional.empty();
    }
}
