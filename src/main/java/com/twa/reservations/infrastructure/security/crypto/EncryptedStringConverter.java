package com.twa.reservations.infrastructure.security.crypto;

import jakarta.persistence.AttributeConverter;
import jakarta.persistence.Converter;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Encrypts and decrypts a text column transparently for the mapping.
 *
 * <p>It is an {@code AttributeConverter} and not adapter logic on purpose: this
 * way encryption does not depend on every write path remembering to apply it.
 * Every write of the entity goes through here, including the ones someone
 * adds tomorrow.
 *
 * <p>It is a {@code @Component} so that Hibernate requests it from the Spring
 * container (which is the one holding the {@link PiiCipher} with the key)
 * instead of instantiating it with the no-argument constructor.
 *
 * <p>{@code autoApply} stays {@code false}: columns are annotated one by one.
 * Automatic encryption over every {@code String} of every entity would also
 * encrypt the airline code and the reservation status, and would break the
 * queries that do need to filter by them.
 */
@Component
@Converter(autoApply = false)
public class EncryptedStringConverter implements AttributeConverter<String, String> {

    private final PiiCipher cipher;

    public EncryptedStringConverter(PiiCipher cipher) {
        this.cipher = Objects.requireNonNull(cipher, "The cipher is required");
    }

    @Override
    public String convertToDatabaseColumn(String attribute) {
        return cipher.encrypt(attribute);
    }

    @Override
    public String convertToEntityAttribute(String dbData) {
        return cipher.decrypt(dbData);
    }
}
