package com.twa.reservations.infrastructure.security.crypto;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Encryption key for the personal data stored in the database.
 *
 * <p>The key comes from the environment or from the secrets manager, never
 * from the repository. The value that {@code application.yml} carries is a
 * recognizable placeholder ({@link #DEV_KEY_MARKER}) and is only good for
 * starting the application locally: with it, anyone who reads the code can
 * decrypt the column, so {@link PiiCipher} warns on every startup and the
 * application refuses to use it when development tokens are off.
 *
 * @param key 256-bit AES key, in Base64
 */
@ConfigurationProperties(prefix = "reservations.security.pii")
public record PiiCipherProperties(String key) {

    /** Marker of the development placeholder; its presence is detected at startup. */
    public static final String DEV_KEY_MARKER = "ZGV2LW9ubHk";

    public boolean hasKey() {
        return key != null && !key.isBlank();
    }

    public boolean usesPublishedDevKey() {
        return hasKey() && key.startsWith(DEV_KEY_MARKER);
    }
}
