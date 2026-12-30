package com.twa.reservations.infrastructure.adapter.in.rest;

import com.twa.reservations.infrastructure.cache.InMemoryCacheStore;
import com.twa.reservations.support.MutableClock;
import com.twa.reservations.support.TestFixtures;
import java.time.Duration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Real version cache for the web slice.
 *
 * <p>It is real and not mocked because what has to be verified is the
 * end-to-end behavior of the conditional request (that the hit does not reach
 * the use case, and that a write does not allow serving a {@code 304} with the
 * old version), and with a mock that would be a fake assertion.
 */
@TestConfiguration
public class TestVersionCacheConfiguration {

    @Bean
    ReservationVersionCache reservationVersionCache() {
        return new ReservationVersionCache(
                new InMemoryCacheStore(MutableClock.at(TestFixtures.NOW), 100), Duration.ofSeconds(60));
    }
}
