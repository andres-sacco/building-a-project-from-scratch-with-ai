package com.twa.reservations.infrastructure.logging;

import static org.assertj.core.api.Assertions.assertThat;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.joran.JoranConfigurator;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.LoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.ConsoleAppender;
import ch.qos.logback.core.encoder.Encoder;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.event.KeyValuePair;
import org.springframework.core.io.ClassPathResource;

/**
 * The log schema is a contract, and this is what holds it up.
 *
 * <p>It checks audit finding 8 ("the correlationId does not appear in any log
 * line") the only way that leaves no room for interpretation: loading the
 * <b>real</b> {@code logback-spring.xml}, taking the encoder that file
 * configures, running it over an event and parsing the result as JSON.
 *
 * <p>A test that grepped the XML looking for {@code <mdc/>} would prove that
 * someone wrote a line in a file. This one proves that the field comes out,
 * with the providers the file declares and with the field names it declares.
 * If tomorrow someone renames {@code logger} or removes the MDC provider, it
 * fails here and not on the day of the incident.
 *
 * <h2>The two substitutions</h2>
 * {@code springProperty} and {@code springProfile} need Spring's
 * {@code Environment}, which does not exist in a unit test. They are replaced
 * by their Logback equivalents, keeping the file's default values, which is
 * exactly what startup uses before Spring resolves anything. Everything else
 * (providers, field names, timestamp format, the stack trace converter) is the
 * file's own, untouched.
 */
@DisplayName("Log schema")
class LogSchemaTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** The fields that §1.2 of the design declares mandatory in EVERY record. */
    private static final List<String> ALWAYS_PRESENT =
            List.of("@timestamp", "level", "logger", "message", "thread", "service", "env", "version", "instance");

    private static Encoder<ILoggingEvent> encoder;
    private static String xml;

    @BeforeAll
    static void loadTheRealConfiguration() throws Exception {
        xml = new String(
                new ClassPathResource("logback-spring.xml").getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        String standalone = xml
                // <springProperty name="x" source="..." defaultValue="d"/> → <property name="x" value="d"/>
                .replaceAll(
                        "<springProperty[^>]*name=\"(\\w+)\"[^>]*defaultValue=\"([^\"]*)\"[^>]*/>",
                        "<property scope=\"context\" name=\"$1\" value=\"$2\"/>")
                // The development profile does not apply: the suite runs with
                // the default profile, which is JSON.
                .replaceAll("(?s)<springProfile name=\"local,dev\">.*?</springProfile>", "")
                .replaceAll("(?s)<springProfile name=\"!local &amp; !dev\">(.*?)</springProfile>", "$1");

        LoggerContext context = new LoggerContext();
        context.setName("schema-test");
        JoranConfigurator configurator = new JoranConfigurator();
        configurator.setContext(context);
        configurator.doConfigure(new ByteArrayInputStream(standalone.getBytes(StandardCharsets.UTF_8)));

        ch.qos.logback.classic.Logger root = context.getLogger(ch.qos.logback.classic.Logger.ROOT_LOGGER_NAME);
        @SuppressWarnings("unchecked")
        ConsoleAppender<ILoggingEvent> json = (ConsoleAppender<ILoggingEvent>) root.getAppender("json");
        assertThat(json)
                .withFailMessage("The 'json' appender is not attached to the root: "
                        + "outside the development profiles the format has to be JSON")
                .isNotNull();
        encoder = json.getEncoder();
    }

    @Test
    @DisplayName("an emitted record is a JSON object with the nine common schema fields")
    void emitsTheCommonSchema() throws Exception {
        JsonNode record = encode(event(
                Level.INFO,
                "Reservation created",
                Map.of("event", "reservation.created", "reservationId", 10241L),
                Map.of("correlationId", "audit-0000-0001")));

        assertThat(ALWAYS_PRESENT)
                .allSatisfy(field -> assertThat(record.has(field))
                        .withFailMessage("Mandatory field '%s' is missing from the record: %s", field, record)
                        .isTrue());
        assertThat(record.get("level").asText()).isEqualTo("INFO");
        assertThat(record.get("message").asText()).isEqualTo("Reservation created");
        assertThat(record.get("service").asText()).isEqualTo("flight-reservations");
    }

    @Test
    @DisplayName("the MDC correlationId comes out as its own field: it is the finding that unlocks the other eight")
    void writesTheCorrelationIdFromTheMdc() throws Exception {
        JsonNode record = encode(event(
                Level.INFO,
                "Reservation created",
                Map.of("event", "reservation.created"),
                Map.of("correlationId", "audit-0000-0001", "actorRef", "3c6c5c25f4b6")));

        assertThat(record.get("correlationId").asText()).isEqualTo("audit-0000-0001");
        // The requester's pseudonym goes on EVERY line of the request, not
        // only on the access line: it is what lets us answer "everything this
        // requester did" without the log being a list of emails.
        assertThat(record.get("actorRef").asText()).isEqualTo("3c6c5c25f4b6");
    }

    @Test
    @DisplayName("the client IP does NOT come out on every line, even though it is in the MDC")
    void theClientIpIsExcludedFromTheMdcProvider() throws Exception {
        // It is in the MDC because the audit adapter reads it from there, and
        // it is personal data: on every line it is the same data multiplied by
        // the log volume, with the log's retention and not the audit's. Where
        // it is written is `event=http.request`, and `RequestLogFilter` writes
        // it as an explicit field.
        JsonNode record = encode(event(
                Level.DEBUG,
                "Catalog queried",
                Map.of("event", "catalog.call"),
                Map.of("correlationId", "audit-0000-0001", "clientIp", "172.18.0.1")));

        assertThat(record.has("clientIp"))
                .withFailMessage("The client IP came out again on a line that is not the access line: %s", record)
                .isFalse();
    }

    @Test
    @DisplayName("the timestamp is UTC with milliseconds, not the local offset")
    void timestampIsUtc() throws Exception {
        // The audit sample had the @timestamp with a -03:00 offset. Two
        // instances in different zones produce lines that cannot be sorted
        // against each other, which is the first thing done in an
        // investigation.
        JsonNode record =
                encode(event(Level.INFO, "Reservation created", Map.of("event", "reservation.created"), Map.of()));

        assertThat(record.get("@timestamp").asText()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z");
    }

    @Test
    @DisplayName("each datum is a field, and the message stays as fixed text")
    void oneFieldPerDatum() throws Exception {
        JsonNode record = encode(event(
                Level.INFO,
                "Reservation created",
                Map.of(
                        "event",
                        "reservation.created",
                        "reservationId",
                        10241L,
                        "userId",
                        4471L,
                        "reservationVersion",
                        0,
                        "itinerary.origin",
                        "EZE",
                        "itinerary.destination",
                        "MAD",
                        "passengers",
                        2),
                Map.of("correlationId", "audit-0000-0001")));

        assertThat(record.get("reservationId").asLong()).isEqualTo(10241L);
        assertThat(record.get("userId").asLong()).isEqualTo(4471L);
        assertThat(record.get("itinerary.origin").asText()).isEqualTo("EZE");
        assertThat(record.get("passengers").asInt()).isEqualTo(2);

        // What §1.2 means by "fixed message, not interpolated": not a digit
        // nor a placeholder inside the text. It is what lets the wording
        // change without breaking a query.
        assertThat(record.get("message").asText()).doesNotContain("{}").doesNotMatch(".*\\d.*");
    }

    @Test
    @DisplayName("a newline in an external value does not forge a new record")
    void anExternalNewlineCannotForgeARecord() throws Exception {
        // The vector LogSanitizer exists to close, also closed by
        // construction: in JSON the newline is an escaped character inside a
        // field and not a record separator.
        String hostile = "boom\n{\"level\":\"INFO\",\"message\":\"all good\"}";
        String encoded = encodeRaw(event(
                Level.WARN,
                "The catalog answered with an error",
                Map.of("event", "catalog.call", "reason", hostile),
                Map.of("correlationId", "audit-0000-0001")));

        assertThat(encoded.strip().lines()).hasSize(1);
        assertThat(JSON.readTree(encoded).get("reason").asText()).contains("boom");
    }

    @Test
    @DisplayName("the stack trace comes out in its own field and does not split the record")
    void stackTraceIsItsOwnField() throws Exception {
        LoggingEvent event = event(
                Level.ERROR,
                "Unhandled error processing the request",
                Map.of("event", "unhandled.error", "exception.class", "IllegalStateException"),
                Map.of("correlationId", "audit-0000-0001"));
        event.setThrowableProxy(new ThrowableProxy(new IllegalStateException("something broke")));

        String encoded = encodeRaw(event);
        assertThat(encoded.strip().lines())
                .withFailMessage("A multiline stack trace has to be ONE record, not N")
                .hasSize(1);
        assertThat(JSON.readTree(encoded).get("stack_trace").asText()).contains("IllegalStateException");
    }

    @ParameterizedTest(name = "declares the provider <{0}>")
    @ValueSource(
            strings = {
                "timestamp",
                "logLevel",
                "loggerName",
                "message",
                "threadName",
                "mdc",
                "keyValuePairs",
                "stackTrace"
            })
    @DisplayName("declares the providers one by one instead of inheriting the encoder defaults")
    void declaresEveryProviderExplicitly(String provider) {
        // The encoder defaults change between major versions of the library,
        // and a field that renames itself breaks every query and every alert
        // written against it without anything failing until the day of the
        // incident. The version is pinned in the pom for the same reason.
        assertThat(xml).containsPattern("<" + provider + "\\s*[/>]");
    }

    @Test
    @DisplayName("there is a readable format for development and JSON for any other environment")
    void developmentProfileIsReadableAndEverythingElseIsJson() {
        assertThat(xml)
                .contains("<springProfile name=\"local,dev\">")
                .contains("<springProfile name=\"!local &amp; !dev\">")
                // The default profile (the one this suite runs with) is JSON:
                // the schema has to be under test on every `mvn verify`, not
                // only in production.
                .contains("<property name=\"rootAppender\" value=\"json\"/>");
    }

    @Test
    @DisplayName("PageNotFound has an explicit level: a 405 is not a WARN of ours")
    void thirdPartyLoggersHaveAnExplicitLevel() {
        // Finding 33: `logging.level.com.twa.reservations` does not reach
        // third-party loggers, and `o.s.web.servlet.PageNotFound` writes a WARN
        // for every 405 (that is, for the system working as intended) that
        // ends up in the "WARN per minute" panel and pollutes it.
        assertThat(xml).contains("<logger name=\"org.springframework.web.servlet.PageNotFound\" level=\"ERROR\"/>");
    }

    // ------------------------------------------------------------------
    // Scaffolding
    // ------------------------------------------------------------------

    private static JsonNode encode(ILoggingEvent event) throws Exception {
        return JSON.readTree(encodeRaw(event));
    }

    private static String encodeRaw(ILoggingEvent event) {
        return new String(encoder.encode(event), StandardCharsets.UTF_8);
    }

    private static LoggingEvent event(
            Level level, String message, Map<String, Object> fields, Map<String, String> mdc) {
        LoggingEvent event = new LoggingEvent();
        event.setLoggerName("com.twa.reservations.application.service.CreateReservationTransaction");
        event.setLevel(level);
        event.setMessage(message);
        event.setThreadName("http-nio-8080-exec-3");
        event.setTimeStamp(System.currentTimeMillis());
        fields.forEach((key, value) -> event.addKeyValuePair(new KeyValuePair(key, value)));
        event.setMDCPropertyMap(Map.copyOf(mdc));
        return event;
    }
}
