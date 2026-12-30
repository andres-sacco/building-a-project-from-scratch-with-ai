package com.twa.reservations.infrastructure.logging;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.MDC;
import org.springframework.core.task.TaskDecorator;

/**
 * Gives a correlation identity to what is not born from an HTTP request.
 *
 * <h2>What it fixes</h2>
 * The two tasks of {@code adapter/in/scheduling} (the outbox relay and the
 * purge) run on the {@code ThreadPoolTaskScheduler} and had no identifier: the
 * relay tick, the purge line and everything they write underneath came out
 * with nothing to group them by. The practical consequence is that you could
 * not ask "what did the 03:17 run do?", which is exactly the question of an
 * investigation into the relay.
 *
 * <p>The id is <b>synthetic and per run</b>: {@code job-<name>-<8 hex>}. It
 * is not a request id and does not pretend to be one. Its only job is to let
 * the N lines of the same round be grouped and to make the rule "every log
 * record carries a correlation id" have no exceptions.
 *
 * <h2>The decorator sets the floor; the task refines it</h2>
 * There is a single decorator, shared by all the scheduler's tasks, so it
 * cannot know which one is running: it sets a generic id and guarantees that
 * <b>no task can be born without one</b>, which is the part that cannot be
 * left to the author of a new {@code @Scheduled} remembering it. Each task
 * calls {@link #adopt(String)} in its first line and ends up with an id that
 * names it.
 *
 * <h2>It is restored, not cleared</h2>
 * The {@code finally} restores the MDC that was there before instead of
 * clearing it. It looks like a detail and it is finding 10 of the audit:
 * {@code MDC.remove} in the relay meant that, after dispatching the first
 * message (which overwrites the run id with the id of the request that
 * originated the fact), the rest of the round came out <b>without any id</b>.
 * Including the tick's {@code INFO} line, which is the one that section 1.4 of
 * the design shows as an example carrying it.
 */
public class MdcTaskDecorator implements TaskDecorator {

    /** Prefix of the synthetic id. It makes it obvious in the log that it is not a request id. */
    static final String PREFIX = "job-";

    /** Name carried by a task that has not identified itself yet. */
    private static final String UNNAMED = "scheduled";

    /**
     * 8 hex. The run id only has to tell apart consecutive rounds of the same
     * job within the window in which someone looks at the log, not be unique
     * in the universe; and the format still has to comply with the
     * {@code [A-Za-z0-9_-]{8,64}} that {@code CorrelationIdFilter} validates,
     * so that the same field means the same thing wherever it comes from.
     */
    private static final int RUN_ID_LENGTH = 8;

    @Override
    public Runnable decorate(Runnable runnable) {
        Objects.requireNonNull(runnable, "The task is required");
        return () -> {
            Map<String, String> previous = MDC.getCopyOfContextMap();
            MDC.put(LogFields.CORRELATION_ID, runIdFor(UNNAMED));
            MDC.put(LogFields.JOB, UNNAMED);
            try {
                runnable.run();
            } finally {
                restore(previous);
            }
        };
    }

    /**
     * The task identifies itself: the decorator's generic id is replaced by one
     * that names it.
     *
     * @param job name of the task, from a closed vocabulary
     * @return the {@code job.runId} of this run, to write it as a field
     */
    public static String adopt(String job) {
        Objects.requireNonNull(job, "The task name is required");
        String runId = runIdFor(job);
        MDC.put(LogFields.CORRELATION_ID, runId);
        MDC.put(LogFields.JOB, job);
        return runId;
    }

    private static String runIdFor(String job) {
        return PREFIX + job + "-"
                + UUID.randomUUID().toString().replace("-", "").substring(0, RUN_ID_LENGTH);
    }

    /**
     * Returns the MDC to its previous state.
     *
     * <p>{@code setContextMap(null)} throws {@code IllegalArgumentException},
     * so the "there was nothing" case is written by hand. With a thread pool,
     * leaving the map as it was is what keeps a job's run from lending its id
     * to the next task that takes that thread.
     */
    public static void restore(Map<String, String> previous) {
        if (previous == null || previous.isEmpty()) {
            MDC.clear();
        } else {
            MDC.setContextMap(previous);
        }
    }
}
