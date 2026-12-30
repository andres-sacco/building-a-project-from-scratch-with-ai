package com.twa.reservations.infrastructure.logging;

import io.micrometer.context.ThreadLocalAccessor;
import java.util.Map;
import org.slf4j.MDC;

/**
 * Teaches {@code context-propagation} to carry the MDC along.
 *
 * <h2>Why it has to be written</h2>
 * {@code io.micrometer:context-propagation} knows nothing about the MDC on its
 * own: it propagates the {@code ThreadLocal}s someone has registered, and out
 * of the box the only one registered (when there is tracing) is the
 * observation scope. The {@code correlationId}, which is the field every
 * investigation relies on, is a Logback {@code ThreadLocal} and stayed on the
 * request thread.
 *
 * <p>Without this accessor, the {@code ContextSnapshot.wrap()} of
 * {@code BudgetedCityCatalogFanout} would propagate the trace context and not
 * the {@code correlationId}: half of the fix, and precisely the half that also
 * exists when tracing is off or the request was not sampled.
 *
 * <h2>The contract</h2>
 * {@code setValue} <b>replaces</b> the MDC of the target thread and
 * {@code restore} returns it to what it was. It is important that it is a
 * replacement and not a merge: a fan-out virtual thread is new and has
 * nothing, but the executor reuses them in other calls, and a merge would
 * leave a request's {@code correlationId} stuck to the next one that takes
 * that thread, which is exactly the bug {@code CorrelationIdFilter} avoids
 * with its {@code finally}.
 */
public class MdcThreadLocalAccessor implements ThreadLocalAccessor<Map<String, String>> {

    /** Key of the accessor inside the propagated context. */
    public static final String KEY = "mdc";

    @Override
    public Object key() {
        return KEY;
    }

    @Override
    public Map<String, String> getValue() {
        return MDC.getCopyOfContextMap();
    }

    @Override
    public void setValue(Map<String, String> value) {
        if (value == null || value.isEmpty()) {
            MDC.clear();
        } else {
            MDC.setContextMap(value);
        }
    }

    /**
     * {@code setValue} was called with {@code null}: the source thread had no
     * MDC, so the target must not have one either.
     */
    @Override
    public void setValue() {
        MDC.clear();
    }

    @Override
    public void restore(Map<String, String> previous) {
        setValue(previous);
    }

    @Override
    public void restore() {
        MDC.clear();
    }
}
