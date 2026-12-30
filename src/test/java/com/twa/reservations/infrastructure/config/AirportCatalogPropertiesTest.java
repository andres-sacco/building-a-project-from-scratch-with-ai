package com.twa.reservations.infrastructure.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("City catalog configuration")
class AirportCatalogPropertiesTest {

    private static AirportCatalogProperties withBaseUrl(String baseUrl) {
        return new AirportCatalogProperties(null, null, null, null, null, null, null, null, null, baseUrl, null, null);
    }

    @Test
    @DisplayName("requires HTTPS to the provider: the API key travels in a header")
    void requiresHttpsForRemoteCatalogs() {
        assertThat(withBaseUrl("https://catalog.example/api").usesSecureTransport())
                .isTrue();
        assertThat(withBaseUrl("http://catalog.example/api").usesSecureTransport())
                .as("over http:// the credential can be read in transit, and used to query on our behalf")
                .isFalse();
    }

    @Test
    @DisplayName("localhost is exempt: it is the container next door on the development machine")
    void allowsLocalhostOverPlainHttp() {
        // Requiring a certificate would only lead someone to turn off the
        // whole check so they can get work done.
        assertThat(withBaseUrl("http://localhost:6070/api").usesSecureTransport())
                .isTrue();
        assertThat(withBaseUrl("http://127.0.0.1:6070/api").usesSecureTransport())
                .isTrue();
    }

    @Test
    @DisplayName("without a remote catalog there is no transport to secure")
    void theInMemoryStubNeedsNoTransport() {
        assertThat(withBaseUrl("").usesSecureTransport()).isTrue();
        assertThat(withBaseUrl(null).usesSecureTransport()).isTrue();
        assertThat(withBaseUrl("").hasRemoteCatalog()).isFalse();
    }
}
