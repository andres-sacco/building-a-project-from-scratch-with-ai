package com.twa.reservations.support;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.slf4j.LoggerFactory;
import org.slf4j.event.KeyValuePair;

/**
 * Capture of the emitted log records, to be able to assert on them.
 *
 * <p>It is the missing tool to make the audit findings <b>verifiable</b> and
 * not a matter of reading. The audit measured "0 occurrences of correlationId
 * in one startup plus 15 tests" by grepping the output by hand; this turns that
 * measurement into an assertion that fails the build.
 *
 * <p>It hooks into the root logger to also see what the fan-out virtual threads
 * and the Rabbit container thread write, which is exactly where the
 * correlation findings live.
 *
 * <h2>Assertions are on the key/value pairs, not on the text</h2>
 * {@link Captured#field(String)} reads the {@code KeyValuePair} of the event,
 * which is what the encoder turns into a JSON field. Asserting on the message
 * text would mean going back to the per-line-format regular expression that
 * the schema came to remove.
 */
public final class LogCapture implements AutoCloseable {

    private final Logger root;
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Level previousLevel;

    private LogCapture(Level level) {
        this.root = (Logger) LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
        this.previousLevel = root.getLevel();
        root.setLevel(level);
        appender.setContext(root.getLoggerContext());
        appender.start();
        root.addAppender(appender);
    }

    /** Captures from {@code INFO}, which is what is on in production. */
    public static LogCapture start() {
        return new LogCapture(Level.INFO);
    }

    /** Captures from the given level. {@code DEBUG} for the diagnostic paths. */
    public static LogCapture startAt(Level level) {
        return new LogCapture(level);
    }

    public List<Captured> events() {
        return appender.list.stream().map(Captured::new).toList();
    }

    /** The events with that value of {@code event}. */
    public List<Captured> withEvent(String event) {
        return events().stream()
                .filter(captured -> event.equals(captured.field("event")))
                .toList();
    }

    public boolean hasEvent(String event) {
        return !withEvent(event).isEmpty();
    }

    public List<Captured> matching(Predicate<Captured> predicate) {
        return events().stream().filter(predicate).toList();
    }

    public void clear() {
        appender.list.clear();
    }

    @Override
    public void close() {
        root.detachAppender(appender);
        appender.stop();
        root.setLevel(previousLevel);
    }

    /** A captured log record, with its fields accessible by name. */
    public record Captured(ILoggingEvent event) {

        public String level() {
            return event.getLevel().toString();
        }

        public String message() {
            return event.getFormattedMessage();
        }

        public String logger() {
            return event.getLoggerName();
        }

        /** MDC value, which is where {@code correlationId} and {@code traceId} come from. */
        public String mdc(String key) {
            Map<String, String> mdc = event.getMDCPropertyMap();
            return mdc == null ? null : mdc.get(key);
        }

        /** Value of a key/value pair, as text. */
        public String field(String key) {
            Object value = rawField(key);
            return value == null ? null : String.valueOf(value);
        }

        public Object rawField(String key) {
            List<KeyValuePair> pairs = event.getKeyValuePairs();
            if (pairs == null) {
                return null;
            }
            return pairs.stream()
                    .filter(pair -> pair.key.equals(key))
                    .map(pair -> pair.value)
                    .findFirst()
                    .orElse(null);
        }

        public Map<String, Object> fields() {
            List<KeyValuePair> pairs = event.getKeyValuePairs();
            if (pairs == null) {
                return Map.of();
            }
            return pairs.stream()
                    .collect(Collectors.toMap(
                            pair -> pair.key, pair -> pair.value == null ? "" : pair.value, (first, second) -> first));
        }

        /**
         * All the text this record produces: message, chain of causes and the
         * values of the fields.
         *
         * <p>It is what the PII gate has to check. An email that arrives through
         * the message of the cause of the cause is exactly finding 3, and
         * looking only at {@code getFormattedMessage()} does not see it.
         */
        public String allText() {
            StringBuilder text = new StringBuilder(message());
            fields().forEach((key, value) ->
                    text.append(' ').append(key).append('=').append(value));
            Throwable cause = event.getThrowableProxy() == null ? null : throwableOf(event);
            while (cause != null) {
                text.append(' ').append(cause.getClass().getName()).append(": ").append(cause.getMessage());
                cause = cause.getCause() == cause ? null : cause.getCause();
            }
            return text.toString();
        }

        private static Throwable throwableOf(ILoggingEvent event) {
            return event.getThrowableProxy() instanceof ch.qos.logback.classic.spi.ThrowableProxy proxy
                    ? proxy.getThrowable()
                    : null;
        }
    }
}
