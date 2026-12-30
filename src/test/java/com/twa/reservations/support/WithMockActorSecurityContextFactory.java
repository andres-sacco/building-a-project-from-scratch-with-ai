package com.twa.reservations.support;

import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.model.Email;
import com.twa.reservations.infrastructure.security.ActorAuthenticationToken;
import java.util.Set;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.support.WithSecurityContextFactory;

/** Builds the security context that {@link WithMockActor} declares. */
public class WithMockActorSecurityContextFactory implements WithSecurityContextFactory<WithMockActor> {

    @Override
    public SecurityContext createSecurityContext(WithMockActor annotation) {
        Actor actor = new Actor(
                Email.of(annotation.email()),
                annotation.firstName(),
                annotation.lastName(),
                Set.of(annotation.roles()));

        SecurityContext context = SecurityContextHolder.createEmptyContext();
        // The token is not used inward: the principal is the Actor, which is
        // the only thing the controller and the use cases see.
        context.setAuthentication(new ActorAuthenticationToken(actor, null));
        return context;
    }
}
