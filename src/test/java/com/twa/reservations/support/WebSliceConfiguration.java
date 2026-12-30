package com.twa.reservations.support;

import com.twa.reservations.infrastructure.observability.BusinessMetrics;
import com.twa.reservations.infrastructure.observability.SecurityMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * What the web slice needs and does not bring on its own.
 *
 * <p>The clock: the security chain uses it for the request quota window, and a
 * {@code @WebMvcTest} does not load {@code AdapterConfiguration}, which is what
 * publishes it in the real application.
 *
 * <p>And the two observability meters, for the same reason: the security chain
 * now counts rejections by credential and by quota, and
 * {@code ObservabilityConfiguration} (which publishes them) is not part of the
 * slice. They are built on their own {@link SimpleMeterRegistry}: the slice
 * does not need a real registry, and one per context keeps the counters of one
 * test from carrying over to the next.
 */
@TestConfiguration(proxyBeanMethods = false)
public class WebSliceConfiguration {

    @Bean
    public Clock clock() {
        return TestFixtures.fixedClock();
    }

    @Bean
    public MeterRegistry meterRegistry() {
        return new SimpleMeterRegistry();
    }

    @Bean
    public SecurityMetrics securityMetrics(MeterRegistry registry) {
        return new SecurityMetrics(registry);
    }

    @Bean
    public BusinessMetrics businessMetrics(MeterRegistry registry) {
        return new BusinessMetrics(registry);
    }
}
