package com.twa.reservations.infrastructure.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Log forging from an external provider.
 *
 * <p>The vector is old and still alive: in a text log the record separator is
 * the newline, so an error body that contains one does not add a line to our
 * record, it adds whole records.
 */
@DisplayName("Sanitizing external data before logging it")
class LogSanitizerTest {

    @Test
    @DisplayName("neutralizes newlines: they are the log record separator")
    void neutralisesNewlines() {
        String forged = "not found\n2026-09-23 INFO [reservations] Reservation 42 canceled by admin";

        assertThat(LogSanitizer.sanitize(forged))
                .doesNotContain("\n")
                .doesNotContain("\r")
                .contains("not found")
                .contains("Reservation 42 canceled by admin");
    }

    @Test
    @DisplayName("neutralizes carriage returns and terminal escape sequences")
    void neutralisesControlCharacters() {
        assertThat(LogSanitizer.sanitize("a\rb\tc\u001b[31md")).isEqualTo("a b c [31md");
    }

    @Test
    @DisplayName("truncates: a provider error body cannot flood the log")
    void truncates() {
        String huge = "x".repeat(LogSanitizer.MAX_LENGTH * 3);

        assertThat(LogSanitizer.sanitize(huge))
                .hasSize(LogSanitizer.MAX_LENGTH + 1)
                .endsWith("…");
    }

    @Test
    @DisplayName("honors a smaller maximum length, such as a column's")
    void honoursACustomLimit() {
        assertThat(LogSanitizer.sanitize("abcdefghij", 4)).isEqualTo("abcd…");
    }

    @Test
    @DisplayName("an empty or null value is made explicit, not left as a gap in the line")
    void marksEmptyValues() {
        assertThat(LogSanitizer.sanitize(null)).isEqualTo("<empty>");
        assertThat(LogSanitizer.sanitize("   ")).isEqualTo("<empty>");
    }

    @Test
    @DisplayName("a normal value passes unchanged")
    void leavesNormalValuesAlone() {
        assertThat(LogSanitizer.sanitize("{\"error\":\"not found\"}")).isEqualTo("{\"error\":\"not found\"}");
    }
}
