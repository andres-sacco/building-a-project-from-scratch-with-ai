package com.twa.reservations.infrastructure.config;

import com.twa.reservations.infrastructure.security.crypto.PiiCipher;
import com.twa.reservations.infrastructure.security.crypto.PiiCipherProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wiring of the encryption of personal data at rest.
 *
 * <p>The {@link PiiCipher} is a bean and not a static instance because the
 * {@code AttributeConverter} that uses it requests it from the Spring
 * container: Hibernate resolves the converters through the
 * {@code BeanContainer}, which is what lets the converter have the key without
 * a global singleton or an initializer that someone could forget to run.
 */
@Configuration
@EnableConfigurationProperties(PiiCipherProperties.class)
public class PiiProtectionConfiguration {

    @Bean
    public PiiCipher piiCipher(PiiCipherProperties properties) {
        return new PiiCipher(properties);
    }
}
