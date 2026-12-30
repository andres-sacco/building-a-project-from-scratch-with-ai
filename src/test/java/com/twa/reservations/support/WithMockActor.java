package com.twa.reservations.support;

import com.twa.reservations.domain.access.ActorRole;
import java.lang.annotation.ElementType;
import java.lang.annotation.Inherited;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.security.test.context.support.WithSecurityContext;

/**
 * Runs the test with an authenticated {@code Actor}.
 *
 * <p>Equivalent to {@code @WithMockUser}, but it produces the authentication
 * this system really uses (an {@code ActorAuthenticationToken} with the domain
 * model inside) instead of a generic Spring Security user. Writing it this way
 * keeps the edge tests from having to build a JWT to test authorization, which
 * is a different thing: token validation has its own test, and the integration
 * test exercises it end to end.
 *
 * <p>The defaults are the owner of the reservations in {@link TestFixtures},
 * which is the normal case. A test that needs another identity declares it.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.METHOD, ElementType.TYPE})
@Inherited
@WithSecurityContext(factory = WithMockActorSecurityContextFactory.class)
public @interface WithMockActor {

    String email() default TestFixtures.USER_EMAIL;

    String firstName() default "Ana";

    String lastName() default "Pérez";

    ActorRole[] roles() default {ActorRole.CUSTOMER};
}
