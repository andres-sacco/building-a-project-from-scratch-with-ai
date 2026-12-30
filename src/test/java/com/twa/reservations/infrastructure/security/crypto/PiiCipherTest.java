package com.twa.reservations.infrastructure.security.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Encryption of personal data at rest")
class PiiCipherTest {

    private static final String KEY = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes());

    private final PiiCipher cipher = new PiiCipher(new PiiCipherProperties(KEY));

    @Test
    @DisplayName("what is encrypted can be recovered")
    void roundTrips() {
        assertThat(cipher.decrypt(cipher.encrypt("30123456"))).isEqualTo("30123456");
    }

    @Test
    @DisplayName("the stored value does not contain the document and carries a version prefix")
    void theStoredValueIsOpaque() {
        String stored = cipher.encrypt("30123456");

        assertThat(stored).startsWith("v1:").doesNotContain("30123456");
    }

    @Test
    @DisplayName("the same document produces different ciphertexts")
    void isNotDeterministic() {
        // It is not a detail: it is what makes it impossible to infer, by
        // looking at the table, that two reservations carry the same
        // passenger, and also what broke (on purpose) the global deduplication
        // by document that turned creation into an oracle for other people's
        // data.
        assertThat(cipher.encrypt("30123456")).isNotEqualTo(cipher.encrypt("30123456"));
    }

    @Test
    @DisplayName("a tampered ciphertext is not decrypted: it fails, it does not return believable garbage")
    void detectsTampering() {
        String stored = cipher.encrypt("30123456");
        String tampered = stored.substring(0, stored.length() - 4) + "AAA=";

        assertThatThrownBy(() -> cipher.decrypt(tampered))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageNotContaining("30123456");
    }

    @Test
    @DisplayName("a value without a prefix is returned as is: it is a row from before encryption")
    void readsLegacyPlaintext() {
        assertThat(cipher.decrypt("30123456")).isEqualTo("30123456");
    }

    @Test
    @DisplayName("null travels as null: the document is optional")
    void toleratesNulls() {
        assertThat(cipher.encrypt(null)).isNull();
        assertThat(cipher.decrypt(null)).isNull();
    }

    @Test
    @DisplayName("without a key the application does not start: storing in plaintext is not an option")
    void refusesToStartWithoutAKey() {
        assertThatThrownBy(() -> new PiiCipher(new PiiCipherProperties(null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("reservations.security.pii.key");
    }

    @Test
    @DisplayName("rejects a key that is not AES-256")
    void rejectsAWeakKey() {
        String tooShort = Base64.getEncoder().encodeToString("short".getBytes());

        assertThatThrownBy(() -> new PiiCipher(new PiiCipherProperties(tooShort)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("AES-256");
    }

    @Test
    @DisplayName("rejects a key that is not Base64")
    void rejectsGarbage() {
        assertThatThrownBy(() -> new PiiCipher(new PiiCipherProperties("not base64 ###")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Base64");
    }

    @Test
    @DisplayName("recognizes the development key published in the repository")
    void detectsThePublishedDevelopmentKey() {
        // Detection is what allows a warning on every startup: a key that is
        // in the repository is not a secret, anyone who reads the code can
        // decrypt the column.
        assertThat(new PiiCipherProperties("ZGV2LW9ubHkta2V5LTMyLWJ5dGVzLWRlbW8tMDEyMzQ=").usesPublishedDevKey())
                .isTrue();
        assertThat(new PiiCipherProperties(KEY).usesPublishedDevKey()).isFalse();
    }
}
