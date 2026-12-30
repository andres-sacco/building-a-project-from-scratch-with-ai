package com.twa.reservations.infrastructure.logging;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Stable pseudonym of the requester, for the access log.
 *
 * <h2>Why it is not the {@code actorId} the design asked for</h2>
 * Section 1.3 of the design writes {@code actorId} and describes it as "the
 * internal id, never the email", set by {@code JwtActorConverter}. The
 * internal id does not exist at that point: {@code JwtActorConverter} turns a
 * token into a {@link com.twa.reservations.domain.access.Actor}, whose
 * identity is the email; the id of the {@code app_user} row is known only
 * inside the use case, after a {@code SELECT}, and on a 401 it is never known.
 * Putting a {@code SELECT} per request in the filter chain just to label a log
 * line means paying a database query for every 401 of a credential-stuffing
 * campaign, which is exactly the moment you least want to pay for it.
 *
 * <p>What is written instead is {@code actorRef}: the first 12 hex characters
 * of {@code sha256(email)}. It keeps the only thing the log needs (being able
 * to say "these 400 requests come from the same requester") and does not carry
 * the data. Domain events still carry {@code userId}, which is the internal id
 * and is available there.
 *
 * <p>It is not anonymization: with the list of emails, the hash is reversed by
 * trial. It is pseudonymization, and it is enough for what it does: the log
 * stops being an indexed, searchable list of emails in a system with a
 * different retention and a different perimeter. When the real identity is
 * needed, it is in the audit table, which lives in our database and writes the
 * email in clear on purpose.
 */
public final class ActorRef {

    /**
     * 12 hex = 48 bits. With the ~10⁵ users the design's volume scenario
     * considers, the probability of a collision is negligible, and the cost of
     * a collision is two requesters that look like one in a panel, not a wrong
     * decision.
     */
    private static final int LENGTH = 12;

    private static final String UNKNOWN = "anon";

    private ActorRef() {}

    public static String of(String identity) {
        if (identity == null || identity.isBlank()) {
            return UNKNOWN;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(
                    identity.trim().toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, LENGTH);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandatory in every JVM. If it is missing, the right
            // thing is to write nothing rather than the raw value.
            return UNKNOWN;
        }
    }
}
