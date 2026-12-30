package com.twa.reservations.infrastructure.adapter.in.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

@DisplayName("EntityVersion")
class EntityVersionTest {

    @Nested
    @DisplayName("If-Match")
    class IfMatch {

        @Test
        @DisplayName("accepts the strong and the weak form")
        void acceptsBothForms() {
            assertThat(EntityVersion.parseIfMatch("\"7\"")).isEqualTo(7L);
            assertThat(EntityVersion.parseIfMatch("W/\"7\"")).isEqualTo(7L);
        }

        @Test
        @DisplayName("rejects anything that is not an ETag of this API, wildcard included")
        void rejectsAnythingElse() {
            assertThatThrownBy(() -> EntityVersion.parseIfMatch("*"))
                    .isInstanceOf(EntityVersion.InvalidIfMatchException.class);
            assertThatThrownBy(() -> EntityVersion.parseIfMatch("\"-1\""))
                    .isInstanceOf(EntityVersion.InvalidIfMatchException.class);
        }
    }

    @Nested
    @DisplayName("If-None-Match")
    class IfNoneMatch {

        @Test
        @DisplayName("matches the version the client already has")
        void matchesTheSameVersion() {
            assertThat(EntityVersion.matchesIfNoneMatch("\"7\"", 7L)).isTrue();
            assertThat(EntityVersion.matchesIfNoneMatch("W/\"7\"", 7L)).isTrue();
        }

        @Test
        @DisplayName("does not match another version: then the full representation has to be sent")
        void doesNotMatchAnotherVersion() {
            assertThat(EntityVersion.matchesIfNoneMatch("\"7\"", 8L)).isFalse();
        }

        @Test
        @DisplayName("accepts the comma-separated list")
        void acceptsAList() {
            assertThat(EntityVersion.matchesIfNoneMatch("\"5\", \"7\", W/\"9\"", 7L))
                    .isTrue();
            assertThat(EntityVersion.matchesIfNoneMatch("\"5\", \"6\"", 7L)).isFalse();
        }

        @Test
        @DisplayName("the wildcard means 'any representation that exists'")
        void wildcardAlwaysMatches() {
            assertThat(EntityVersion.matchesIfNoneMatch("*", 7L)).isTrue();
        }

        @Test
        @DisplayName("missing or malformed is not an error: it returns the full representation")
        void tolerantWithGarbage() {
            // Unlike If-Match, here a value that cannot be understood cannot
            // be a 400: the header only asks "did it change?".
            assertThat(EntityVersion.matchesIfNoneMatch(null, 7L)).isFalse();
            assertThat(EntityVersion.matchesIfNoneMatch("   ", 7L)).isFalse();
            assertThat(EntityVersion.matchesIfNoneMatch("basura", 7L)).isFalse();
        }
    }
}
