package com.twa.reservations.domain.access;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.exception.InvalidUserException;
import com.twa.reservations.domain.model.Email;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Actor")
class ActorTest {

    private static final Email EMAIL = Email.of("ana.perez@example.com");

    @Test
    @DisplayName("the owner does not act on behalf of anyone else")
    void customerActsOnlyForThemselves() {
        Actor actor = Actor.customer(EMAIL, "Ana", "Pérez");

        assertThat(actor.hasRole(ActorRole.CUSTOMER)).isTrue();
        assertThat(actor.actsOnBehalfOfOthers()).isFalse();
    }

    @Test
    @DisplayName("backoffice does")
    void backofficeActsForOthers() {
        assertThat(Actor.backoffice(EMAIL, "Ana", "Pérez").actsOnBehalfOfOthers())
                .isTrue();
    }

    @Test
    @DisplayName("an actor without roles does not exist: privilege is granted, not inferred")
    void rejectsAnActorWithoutRoles() {
        assertThatThrownBy(() -> new Actor(EMAIL, "Ana", "Pérez", Set.of())).isInstanceOf(InvalidUserException.class);
    }

    @Test
    @DisplayName("requires first and last name: they are the data used to register the user")
    void requiresAName() {
        assertThatThrownBy(() -> Actor.customer(EMAIL, "  ", "Pérez"))
                .isInstanceOf(InvalidUserException.class)
                .hasMessageContaining("first name");
        assertThatThrownBy(() -> Actor.customer(EMAIL, "Ana", null))
                .isInstanceOf(InvalidUserException.class)
                .hasMessageContaining("last name");
    }

    @Test
    @DisplayName("requires an identity")
    void requiresAnEmail() {
        assertThatThrownBy(() -> Actor.customer(null, "Ana", "Pérez")).isInstanceOf(NullPointerException.class);
    }

    @Test
    @DisplayName("roles are immutable from the outside")
    void rolesAreDefensivelyCopied() {
        Set<ActorRole> mutable = new java.util.HashSet<>(Set.of(ActorRole.CUSTOMER));
        Actor actor = new Actor(EMAIL, "Ana", "Pérez", mutable);

        mutable.add(ActorRole.BACKOFFICE);

        assertThat(actor.actsOnBehalfOfOthers())
                .as("escalating privileges by mutating the set passed to the constructor")
                .isFalse();
    }
}
