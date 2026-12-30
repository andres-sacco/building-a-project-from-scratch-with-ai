package com.twa.reservations.infrastructure.logging;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("PII masking in the logs")
class PiiMaskerTest {

    @Test
    @DisplayName("keeps the domain, which is useful for operations, and hides the person")
    void masksTheLocalPart() {
        assertThat(PiiMasker.mask("ana.perez@example.com")).isEqualTo("an***@example.com");
    }

    @Test
    @DisplayName("a short local part does not leak through the masking")
    void handlesShortLocalParts() {
        assertThat(PiiMasker.mask("a@example.com")).isEqualTo("a***@example.com");
    }

    @Test
    @DisplayName("anything that does not look like an email is fully redacted")
    void redactsAnythingThatIsNotAnEmail() {
        assertThat(PiiMasker.mask("30123456")).isEqualTo("***");
        assertThat(PiiMasker.mask(null)).isEqualTo("***");
        assertThat(PiiMasker.mask("  ")).isEqualTo("***");
    }

    @Test
    @DisplayName("a document is not partially masked: it is redacted")
    void redactsDocuments() {
        assertThat(PiiMasker.redact()).isEqualTo("***");
    }
}
