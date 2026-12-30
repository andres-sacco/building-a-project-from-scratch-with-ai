package com.twa.reservations.infrastructure.security.crypto;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Objects;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Column-level encryption for the personal data that is stored.
 *
 * <h2>Which problem it solves and which it does not</h2>
 * A dump of the {@code passenger} table is a dump of PII in clear, and the
 * backup inherits the problem: the file travels, gets copied to a bucket,
 * someone restores it in a test environment. The engine's encryption at rest
 * does not cover that (it protects the disk, not the {@code pg_dump}).
 * Encrypting the column does: the dump comes out unreadable without the key,
 * which is not in the database.
 *
 * <p>What it does <b>not</b> solve: the application has the key, so anything
 * that runs with its privileges reads the data in clear. That is bounded by
 * the access controls above, not by this.
 *
 * <h2>AES-GCM and not AES-CBC</h2>
 * GCM is authenticated encryption: if someone with access to the database
 * edits a byte of the ciphertext, decryption fails instead of returning
 * garbage that looks like a document. With CBC the same change produces a
 * different, believable value.
 *
 * <h2>Why the result is not deterministic, and what was lost with that</h2>
 * Each encryption uses a random IV, so the same document produces different
 * ciphertexts. This <b>breaks on purpose</b> searching by document: you can no
 * longer do {@code WHERE document_number = ?}. That is exactly what had to be broken:
 * the {@code UNIQUE} on the document was what turned creating a reservation
 * into an oracle of other passengers' data. If searching by document is ever
 * needed, the way to do it is a blind index (an HMAC of the value with a
 * different key) in a separate column, not going back to deterministic
 * encryption.
 *
 * <h2>Compatibility with what is already written</h2>
 * The format carries a version prefix. A value without a prefix is a document
 * written before this change and is returned as is, instead of failing: the
 * migration leaves the existing ones in clear and each write converts them.
 * The prefix is also what allows rotating the algorithm without rewriting the
 * whole table at once.
 */
public class PiiCipher {

    /** Format version: {@code v1:}<base64(IV || ciphertext || tag)>. */
    static final String PREFIX = "v1:";

    private static final int IV_BYTES = 12;

    private static final int TAG_BITS = 128;

    private static final int KEY_BYTES = 32;

    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    private static final Logger log = LoggerFactory.getLogger(PiiCipher.class);

    private final SecretKey key;
    private final SecureRandom random = new SecureRandom();

    public PiiCipher(PiiCipherProperties properties) {
        Objects.requireNonNull(properties, "The encryption configuration is required");
        if (!properties.hasKey()) {
            throw new IllegalStateException("""
                    'reservations.security.pii.key' is missing: without a key a passenger's document \
                    cannot be stored, and storing it in clear is not an option.""");
        }
        byte[] material = decodeKey(properties.key());
        if (material.length != KEY_BYTES) {
            throw new IllegalStateException("The encryption key has to be AES-256 (%d bytes in Base64) and it has %d"
                    .formatted(KEY_BYTES, material.length));
        }
        if (properties.usesPublishedDevKey()) {
            // One log event, one physical record. The six-line ASCII banner
            // was, for a line-oriented collector without a multiline rule, one
            // record with a timestamp and five without a level, without a
            // logger and without a message, and precisely in the record that
            // says this environment runs with development secrets (finding
            // 30).
            //
            // The warning stays in the fixed `message` and the rest in fields.
            // The `reservations.security.pii.dev_key` gauge is what also makes
            // it alertable: a startup WARN shows up once in the life of the
            // process, and nobody is looking at it when it shows up.
            log.atWarn()
                    .addKeyValue("event", "startup.wiring")
                    .addKeyValue("component", "pii-cipher")
                    .addKeyValue("pii.key.source", "dev")
                    .addKeyValue("remediation", "PII_ENCRYPTION_KEY")
                    .log("Passenger documents are encrypted with the key published in the repository");
        }
        this.key = new SecretKeySpec(material, "AES");
    }

    public String encrypt(String plaintext) {
        if (plaintext == null) {
            return null;
        }
        try {
            byte[] iv = new byte[IV_BYTES];
            random.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            byte[] payload = ByteBuffer.allocate(iv.length + ciphertext.length)
                    .put(iv)
                    .put(ciphertext)
                    .array();
            return PREFIX + Base64.getEncoder().encodeToString(payload);
        } catch (GeneralSecurityException e) {
            // It does not degrade to storing in clear: failing the creation is preferable.
            throw new IllegalStateException("A piece of personal data could not be encrypted", e);
        }
    }

    public String decrypt(String stored) {
        if (stored == null) {
            return null;
        }
        if (!stored.startsWith(PREFIX)) {
            // Written before the column was encrypted.
            return stored;
        }
        try {
            byte[] payload = Base64.getDecoder().decode(stored.substring(PREFIX.length()));
            if (payload.length <= IV_BYTES) {
                throw new IllegalStateException("The encrypted value is truncated");
            }
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, payload, 0, IV_BYTES));
            byte[] plaintext = cipher.doFinal(payload, IV_BYTES, payload.length - IV_BYTES);
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // The message does not include the value: it is the data being protected.
            throw new IllegalStateException("A stored piece of personal data could not be decrypted", e);
        }
    }

    private static byte[] decodeKey(String encoded) {
        try {
            return Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("'reservations.security.pii.key' is not valid Base64", e);
        }
    }
}
