package com.twa.reservations.infrastructure.security;

import com.twa.reservations.infrastructure.logging.ActorRef;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * Who is executing a manual action on production data.
 *
 * <h2>Why it exists</h2>
 * Requeuing the dead letter and purging the outbox are writes by a person on
 * production state: {@code replay} clears the failure state of dead messages
 * and {@code purge} deletes rows. The audit found that the first one logged
 * only the count and the second one <b>logged nothing</b>, so after an
 * incident it was impossible to reconstruct who requeued what, or that
 * someone had deleted rows from the outbox.
 *
 * <p>Section 3.1 of the design already required {@code outbox.requeued}
 * "because it is an action by a human on production data: it has to be
 * written down", and it did not ask for the human. This class is that missing
 * field.
 *
 * <h2>Which value it writes</h2>
 * The same pseudonym as the access log ({@link ActorRef}) and not the email:
 * an operations action is no reason to replicate personal data to the logging
 * SaaS, and the {@code actorRef} is enough to cross this line with the
 * operator's lines in the rest of the system. When the real identity is
 * needed, it is in the {@code audit_log} row.
 *
 * <p>{@code system} when there is no authentication: the same operation is
 * also triggered by the purge scheduler and by the tests, and saying "system"
 * is more honest than leaving the field empty or making up a user.
 */
public final class OpsActor {

    /** Value when the action does not come from an authenticated person. */
    public static final String SYSTEM = "system";

    private OpsActor() {}

    public static String current() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated() || authentication.getName() == null) {
            return SYSTEM;
        }
        return ActorRef.of(authentication.getName());
    }
}
