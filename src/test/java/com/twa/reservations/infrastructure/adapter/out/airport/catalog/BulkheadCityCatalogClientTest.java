package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The bound on in-flight calls against the provider.
 *
 * <p>Virtual threads removed the <em>backpressure</em> that a bounded pool
 * used to give, and nothing replaced it: five hundred concurrent {@code POST}
 * requests against a slow catalog meant up to five hundred sockets against a
 * provider with about ten connections to its database. Our timeout became its
 * saturation and our retry became its outage.
 */
@DisplayName("Catalog bulkhead")
class BulkheadCityCatalogClientTest {

    private static final int PERMITS = 5;

    @Test
    @DisplayName("there are never more calls in flight than permits")
    void neverExceedsTheConfiguredConcurrency() throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(PERMITS);

        CityCatalogClient client = new BulkheadCityCatalogClient(
                code -> {
                    int current = inFlight.incrementAndGet();
                    peak.accumulateAndGet(current, Math::max);
                    started.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } finally {
                        inFlight.decrementAndGet();
                    }
                    return Optional.of(new CatalogCity(code, code));
                },
                bulkhead());

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 50; i++) {
                pool.submit(() -> {
                    try {
                        client.findByCode("BUE");
                    } catch (BulkheadFullException e) {
                        rejected.incrementAndGet();
                    }
                });
            }
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            release.countDown();
        }

        assertThat(peak)
                .as("fifty concurrent requests and the provider saw at most %d at a time", PERMITS)
                .hasValueLessThanOrEqualTo(PERMITS);
        assertThat(rejected)
                .as("the rest is rejected on the spot: the queue is ours and visible")
                .hasPositiveValue();
    }

    @Test
    @DisplayName("the wait is zero: without a permit, the rejection is immediate")
    void rejectsImmediatelyWithoutWaiting() throws Exception {
        Bulkhead full = bulkhead();
        for (int i = 0; i < PERMITS; i++) {
            assertThat(full.tryAcquirePermission()).isTrue();
        }

        CityCatalogClient client =
                new BulkheadCityCatalogClient(code -> Optional.of(new CatalogCity(code, code)), full);

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> client.findByCode("BUE")).isInstanceOf(BulkheadFullException.class);
        Duration elapsed = Duration.ofNanos(System.nanoTime() - startedAt);

        assertThat(elapsed)
                .as("a waiting queue here would be the same queue the bulkhead wants to avoid")
                .isLessThan(Duration.ofMillis(200));
    }

    @Test
    @DisplayName("with free permits it does not get in the way: the call goes through as usual")
    void doesNotInterfereWhenThereIsRoom() {
        CityCatalogClient client =
                new BulkheadCityCatalogClient(code -> Optional.of(new CatalogCity(code, "Buenos Aires")), bulkhead());

        assertThat(client.findByCode("BUE")).map(CatalogCity::name).contains("Buenos Aires");
    }

    private static Bulkhead bulkhead() {
        return Bulkhead.of(
                "catalog-test-" + System.nanoTime(),
                BulkheadConfig.custom()
                        .maxConcurrentCalls(PERMITS)
                        .maxWaitDuration(Duration.ZERO)
                        .build());
    }
}
