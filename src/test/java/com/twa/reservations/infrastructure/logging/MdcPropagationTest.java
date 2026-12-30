package com.twa.reservations.infrastructure.logging;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.context.ThreadLocalAccessor;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

/**
 * The three correlation hops the audit found broken, one per test.
 */
@DisplayName("Correlation id propagation")
class MdcPropagationTest {

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    @DisplayName("the MDC accessor registers itself through ServiceLoader")
    void theMdcAccessorIsDiscoveredAutomatically() {
        // If this fails, the fan-out ContextSnapshot propagates the trace
        // context and NOT the correlationId: half of the fix, and precisely the
        // half that also exists when tracing is turned off.
        assertThat(ContextRegistry.getInstance().getThreadLocalAccessors())
                .extracting(ThreadLocalAccessor::key)
                .contains(MdcThreadLocalAccessor.KEY);
    }

    @Test
    @DisplayName("a fan-out virtual thread inherits the correlationId of the calling thread")
    void virtualThreadsInheritTheMdc() throws Exception {
        // Finding 11: `CompletableFuture.supplyAsync(..., workers)` carries
        // nothing, and the 14 lines the catalog writes for a degraded POST came
        // out without an id. They are exactly the ones you go looking for when
        // a POST comes out degraded.
        MDC.put(LogFields.CORRELATION_ID, "audit-0000-0001");
        ContextSnapshot snapshot = ContextSnapshotFactory.builder().build().captureAll();

        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            String seenInsideTheTask = CompletableFuture.supplyAsync(
                            () -> {
                                try (ContextSnapshot.Scope ignored = snapshot.setThreadLocals()) {
                                    return MDC.get(LogFields.CORRELATION_ID);
                                }
                            },
                            workers)
                    .get();

            assertThat(seenInsideTheTask).isEqualTo("audit-0000-0001");
        }
    }

    @Test
    @DisplayName("the virtual thread is left clean when done: the executor reuses them")
    void theVirtualThreadIsLeftClean() throws Exception {
        MDC.put(LogFields.CORRELATION_ID, "audit-0000-0001");
        ContextSnapshot snapshot = ContextSnapshotFactory.builder().build().captureAll();

        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            String afterTheScope = CompletableFuture.supplyAsync(
                            () -> {
                                try (ContextSnapshot.Scope ignored = snapshot.setThreadLocals()) {
                                    assertThat(MDC.get(LogFields.CORRELATION_ID))
                                            .isEqualTo("audit-0000-0001");
                                }
                                // Outside the scope, nothing: an id that outlives the request lies
                                // to the next one that takes that thread.
                                return MDC.get(LogFields.CORRELATION_ID);
                            },
                            workers)
                    .get();

            assertThat(afterTheScope).isNull();
        }
    }

    @Test
    @DisplayName("a scheduled task starts with a synthetic id that names it")
    void scheduledTasksGetASyntheticId() {
        MdcTaskDecorator decorator = new MdcTaskDecorator();
        StringBuilder seen = new StringBuilder();

        decorator
                .decorate(() -> {
                    MdcTaskDecorator.adopt("outbox-relay");
                    seen.append(MDC.get(LogFields.CORRELATION_ID));
                })
                .run();

        assertThat(seen.toString())
                .startsWith("job-outbox-relay-")
                // Same format CorrelationIdFilter accepts from the client: the
                // field has to mean the same thing wherever it comes from.
                .matches("[A-Za-z0-9_-]{8,64}");
    }

    @Test
    @DisplayName("the decorator RESTORES the previous MDC instead of deleting it")
    void theDecoratorRestoresInsteadOfRemoving() {
        // Finding 10, in its general form: with `remove`, after a task
        // overwrites the correlationId, the rest of the run comes out WITHOUT one.
        MDC.put(LogFields.CORRELATION_ID, "run-id");
        MDC.put("other", "value");

        new MdcTaskDecorator()
                .decorate(() -> MdcTaskDecorator.adopt("messaging-purge"))
                .run();

        assertThat(MDC.get(LogFields.CORRELATION_ID)).isEqualTo("run-id");
        assertThat(MDC.get("other")).isEqualTo("value");
        assertThat(MDC.get(LogFields.JOB)).isNull();
    }

    @Test
    @DisplayName("restoring an empty MDC leaves it empty and does not blow up")
    void restoringAnEmptyMdcIsSafe() {
        // `MDC.setContextMap(null)` throws IllegalArgumentException, and the
        // "there was nothing" case is the normal one on the scheduler thread.
        MDC.clear();
        new MdcTaskDecorator()
                .decorate(() -> MdcTaskDecorator.adopt("outbox-relay"))
                .run();
        assertThat(MDC.getCopyOfContextMap()).isNullOrEmpty();
    }

    @Test
    @DisplayName("the accessor replaces the target thread's MDC instead of merging it")
    void theAccessorReplacesRatherThanMerges() {
        // A merge would leave one request's correlationId stuck to the next
        // one that takes that thread, which is the bug CorrelationIdFilter
        // avoids with its finally.
        MdcThreadLocalAccessor accessor = new MdcThreadLocalAccessor();
        MDC.put("old", "from the previous thread");

        accessor.setValue(Map.of(LogFields.CORRELATION_ID, "audit-0000-0001"));

        assertThat(MDC.get(LogFields.CORRELATION_ID)).isEqualTo("audit-0000-0001");
        assertThat(MDC.get("old")).isNull();
    }
}
