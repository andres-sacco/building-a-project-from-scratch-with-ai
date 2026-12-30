package com.twa.reservations.infrastructure.adapter.out.airport.catalog;

import io.github.resilience4j.bulkhead.Bulkhead;
import java.util.Objects;
import java.util.Optional;

/**
 * Limit on concurrent calls to {@code api-catalog}.
 *
 * <p>It is the explicit replacement for the <em>backpressure</em> that virtual
 * threads removed. With a pool of platform threads, the pool size was an
 * implicit limit on in-flight calls; with virtual threads that limit
 * disappeared and nothing replaced it. Five hundred concurrent {@code POST}s
 * against a slow catalog are up to five hundred sockets against a provider
 * with a dozen connections to its database: our timeout becomes its
 * saturation, and our retry its outage. With the bulkhead the queue is
 * <strong>ours and visible</strong> instead of theirs.
 *
 * <p><strong>It goes between the circuit and the retry</strong>, not in the
 * innermost position, which is where the default order would put it. If it
 * were inside the retry, a rejection due to a full bulkhead would be retried,
 * which is exactly the opposite of what you should do when there are already
 * too many of your own calls in flight; and a burst could pass the bulkhead on
 * the first attempt and take it again on the second. Above the retry, the
 * permit represents "this request is keeping the provider busy" and is held
 * during the whole retried sequence. The price is that the permit stays taken
 * during the backoff; with a ceiling of 200 ms and 50 permits, that is
 * acceptable.
 *
 * <p>The wait is <strong>zero</strong>: if there is no permit, it is rejected
 * on the spot with {@code BulkheadFullException}, which the classifier counts
 * for the circuit and does not retry. A wait queue here would be the same
 * queue the bulkhead wants to avoid, only on our side and with no visible
 * bound.
 */
public class BulkheadCityCatalogClient implements CityCatalogClient {

    private final CityCatalogClient delegate;
    private final Bulkhead bulkhead;

    public BulkheadCityCatalogClient(CityCatalogClient delegate, Bulkhead bulkhead) {
        this.delegate = Objects.requireNonNull(delegate, "Delegate is required");
        this.bulkhead = Objects.requireNonNull(bulkhead, "Bulkhead is required");
    }

    @Override
    public Optional<CatalogCity> findByCode(String code) {
        return bulkhead.executeSupplier(() -> delegate.findByCode(code));
    }
}
