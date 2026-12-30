package com.twa.reservations.infrastructure.cache;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Key prefixes and the digest used by the caches with a composite key.
 *
 * <p>The prefixes live here and are not scattered across each decorator
 * because they are the namespace of a shared database: seeing them together is
 * what lets you notice that two different uses are about to overwrite each
 * other.
 */
public final class CacheKeys {

    /** Whether a city exists in the external catalog: {@code catalog:city:EZE}. */
    public static final String CITY_PREFIX = "catalog:city:";

    /** Total of the listing for a combination of filters: {@code rsv:count:<digest>}. */
    public static final String RESERVATION_COUNT_PREFIX = "rsv:count:";

    /** Version of a reservation, to answer {@code 304}: {@code rsv:ver:1042}. */
    public static final String RESERVATION_VERSION_PREFIX = "rsv:ver:";

    /**
     * Bytes of the digest that go into the key. 16 bytes (128 bits) keep the
     * probability of a collision out of what matters for this volume and keep
     * the key at 32 characters, which is what counts in the memory of a free
     * tier.
     */
    private static final int DIGEST_BYTES = 16;

    private CacheKeys() {}

    /**
     * Stable digest of a descriptor.
     *
     * <p>It uses SHA-256 and not {@code String.hashCode()}: 32 bits collide for
     * real with thousands of live filter combinations, and a collision here is
     * not a lost entry but a wrong total served to a filter that was never
     * queried.
     *
     * <p>Being stable across JVMs matters: all the instances share the keys
     * against the same Redis.
     */
    public static String digest(String descriptor) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(descriptor.getBytes(StandardCharsets.UTF_8));
            byte[] truncated = new byte[DIGEST_BYTES];
            System.arraycopy(hash, 0, truncated, 0, DIGEST_BYTES);
            return HexFormat.of().formatHex(truncated);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256 is mandatory in every implementation of the platform.
            throw new IllegalStateException("SHA-256 is not available in this JVM", e);
        }
    }
}
