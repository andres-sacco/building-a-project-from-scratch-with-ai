package com.twa.reservations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.twa.reservations.application.outbox.OutboxDispatchResult;
import com.twa.reservations.application.port.in.CreateReservationCommand;
import com.twa.reservations.application.port.in.CreateReservationUseCase;
import com.twa.reservations.application.port.in.DispatchPendingNotificationsUseCase;
import com.twa.reservations.application.port.in.ItineraryData;
import com.twa.reservations.application.port.out.EventPublisherPort;
import com.twa.reservations.infrastructure.adapter.out.messaging.LoggingEventPublisher;
import com.twa.reservations.infrastructure.adapter.out.outbox.MeteredEventOutbox;
import com.twa.reservations.infrastructure.adapter.out.outbox.OutboxMetrics;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.SecurityTestSupport;
import com.twa.reservations.support.TestFixtures;
import io.micrometer.core.instrument.MeterRegistry;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The messaging operations tools, plugged in: real context, real PostgreSQL,
 * real HTTP and <strong>no broker</strong>.
 *
 * <p>That last part is the point, and it is an explicit design constraint:
 * turning the broker on has to be a configuration change, not a requirement to
 * start the application or to run the build. It is the same criterion with
 * which {@code CacheIT} verifies that the application starts without Redis.
 *
 * <p>What is tested here is that the three operational questions can be
 * answered from outside the process: how many are pending, how long the oldest
 * one has been stuck and how many ended up dead. Before, none had an answer:
 * the state lived in the heap and the only trace of a dead message was a log
 * line that disappeared with the restart.
 */
@AutoConfigureMockMvc
@DisplayName("Outbox operations (PostgreSQL, no broker)")
class OutboxOpsIT extends AbstractPostgresIT {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ApplicationContext context;

    @Autowired
    private CreateReservationUseCase createReservation;

    @Autowired
    private DispatchPendingNotificationsUseCase dispatchNotifications;

    @Autowired
    private MeterRegistry meterRegistry;

    private CreateReservationCommand createCommand() {
        Instant departure = Instant.now().plus(Duration.ofDays(30));
        return new CreateReservationCommand(
                TestFixtures.owner(),
                UUID.randomUUID().toString(),
                new ItineraryData(
                        new BigDecimal("1250.50"),
                        "USD",
                        List.of(TestFixtures.segmentData(TestFixtures.EZE, TestFixtures.SCL, departure))),
                TestFixtures.passengerData());
    }

    // =================================================================
    // Startup without a broker
    // =================================================================

    @Test
    @DisplayName("starts without a broker: the publisher is the one that only logs and the outbox is instrumented")
    void startsWithoutABroker() {
        assertThat(context.getBean(EventPublisherPort.class)).isInstanceOf(LoggingEventPublisher.class);
        assertThat(context.getBean(com.twa.reservations.application.port.out.EventOutboxPort.class))
                .isInstanceOf(MeteredEventOutbox.class);
        // The consumer does not start: it is another service.
        assertThat(context.getBeanNamesForType(
                        com.twa.reservations.infrastructure.adapter.in.messaging.ReservationEventListener.class))
                .isEmpty();
    }

    @Test
    @DisplayName("the API answers the same with the broker absent")
    void theApiWorksWithoutABroker() {
        assertThat(createReservation.create(createCommand()).created()).isTrue();

        assertThat(countOutbox("PENDING")).isEqualTo(1L);
    }

    // =================================================================
    // H5: metrics
    // =================================================================

    @Test
    @DisplayName("H5: pending, lag and dead letter are read through Actuator")
    void publishesOutboxMetrics() throws Exception {
        createReservation.create(createCommand());
        createReservation.create(createCommand());
        createReservation.create(createCommand());

        // Before, all three gave 404: there was no way to count the pending
        // ones from outside the process, because the state lived in the heap.
        // It is what made the hot retry and the silent dead letter invisible.
        assertThat(meterRegistry.get(OutboxMetrics.PENDING).gauge().value()).isEqualTo(3.0);
        assertThat(meterRegistry.get(OutboxMetrics.DEAD).gauge().value()).isZero();
        assertThat(meterRegistry.get(OutboxMetrics.LAG).gauge().value()).isGreaterThanOrEqualTo(0.0);
        // Without a broker the DLQ depth is "unknown" (-1) and not a false
        // zero, which on a dashboard with an alert on '> 0' would reassure.
        assertThat(meterRegistry.get(OutboxMetrics.DLQ_DEPTH).gauge().value()).isEqualTo(-1.0);

        mockMvc.perform(get("/actuator/metrics/" + OutboxMetrics.PENDING).with(SecurityTestSupport.asOwner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.measurements[0].value").value(3.0));
        mockMvc.perform(get("/actuator/metrics/" + OutboxMetrics.LAG).with(SecurityTestSupport.asOwner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.baseUnit").value("seconds"));
    }

    @Test
    @DisplayName("the lag grows with the age of the oldest pending message")
    void lagGrowsWithTheOldestPendingMessage() {
        createReservation.create(createCommand());
        jdbcTemplate.update("UPDATE outbox_message SET enqueued_at = " + NOW_UTC + " - interval '9 minutes'");

        // The number that translates "there are N pending" into "a
        // notification takes nine minutes", which is what the user cares
        // about.
        assertThat(meterRegistry.get(OutboxMetrics.LAG).gauge().value()).isGreaterThan(500.0);
    }

    @Test
    @DisplayName("the relay counters tell apart the type of failure")
    void countersTellApartTransientFromPermanentFailures() {
        // The DELTA is measured, not the absolute value.
        //
        // The database is truncated between tests but the Spring context is
        // shared (and with it the MeterRegistry), so a counter is cumulative for
        // the whole class and for any other that reuses the same context. The
        // absolute value only passed while this was the only IT that created
        // reservations against this context, which is a property of the
        // execution order and not of the code under test.
        double enqueuedBefore = count(MeteredEventOutbox.ENQUEUED);
        double dispatchedBefore = count(MeteredEventOutbox.DISPATCHED);
        double claimedBefore = count(MeteredEventOutbox.CLAIMED);

        createReservation.create(createCommand());
        dispatchNotifications.dispatchPending(10);

        assertThat(count(MeteredEventOutbox.ENQUEUED) - enqueuedBefore).isEqualTo(1.0);
        assertThat(count(MeteredEventOutbox.CLAIMED) - claimedBefore).isGreaterThanOrEqualTo(1.0);
        assertThat(count(MeteredEventOutbox.DISPATCHED) - dispatchedBefore).isEqualTo(1.0);
    }

    private double count(String meter) {
        var counter = meterRegistry.find(meter).counter();
        return counter == null ? 0.0 : counter.count();
    }

    // =================================================================
    // H2: the producer's dead letter, with a way back
    // =================================================================

    @Test
    @DisplayName("H2: the management endpoint lists the dead letter and requeues it")
    void theManagementEndpointListsAndReplaysTheDeadLetter() throws Exception {
        createReservation.create(createCommand());
        String messageId = jdbcTemplate.queryForObject("SELECT id::text FROM outbox_message", String.class);
        // It is killed by hand, which is what the relay would do with a broken payload.
        jdbcTemplate.update("UPDATE outbox_message SET status = 'FAILED', attempts = 3, failed_at = " + NOW_UTC
                + ", last_error = 'the stored payload is not valid JSON'");

        // This used to be a 404: the endpoint did not exist and the only trace
        // was a log line that was lost on restart.
        mockMvc.perform(get("/actuator/outbox").with(SecurityTestSupport.asOwner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.dead").value(1))
                .andExpect(jsonPath("$.pending").value(0))
                .andExpect(jsonPath("$.deadLetter[0].id").value(messageId))
                .andExpect(jsonPath("$.deadLetter[0].type").value("reservation.created"))
                .andExpect(jsonPath("$.deadLetter[0].lastError").value("the stored payload is not valid JSON"));

        mockMvc.perform(get("/actuator/outbox/{id}", messageId).with(SecurityTestSupport.asOwner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.attempts").value(3));

        // And it can be resent after fixing the cause.
        mockMvc.perform(post("/actuator/outbox")
                        .with(SecurityTestSupport.asOwner())
                        .contentType("application/json")
                        .content("{\"messageId\":\"%s\",\"dispatch\":true}".formatted(messageId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(1))
                .andExpect(jsonPath("$.dispatched").value(1));

        assertThat(countOutbox("FAILED")).isZero();
        assertThat(countOutbox("DISPATCHED")).isEqualTo(1L);
    }

    @Test
    @DisplayName("the consumer DLQ endpoint reports that it does not know when there is no broker")
    void theConsumerDlqEndpointSaysItDoesNotKnowWithoutABroker() throws Exception {
        mockMvc.perform(get("/actuator/messaging-dlq").with(SecurityTestSupport.asOwner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.depth").value(-1))
                .andExpect(jsonPath("$.known").value(false));
    }

    @Test
    @DisplayName("the endpoint purges old dispatched messages on demand")
    void theEndpointPurgesOldDispatchedMessages() throws Exception {
        createReservation.create(createCommand());
        dispatchNotifications.dispatchPending(10);
        jdbcTemplate.update("UPDATE outbox_message SET enqueued_at = " + NOW_UTC + " - interval '30 days'");

        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                                "/actuator/outbox?olderThanDays=7")
                        .with(SecurityTestSupport.asOwner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.purged").value(1));

        assertThat(countRows("outbox_message")).isZero();
    }

    // =================================================================
    // Durability: the process crashing between the commit and the send
    // =================================================================

    /**
     * The scenario the in-memory outbox could not survive: the reservation was
     * committed, the event was enqueued and the process died before
     * publishing. With the outbox in the heap the notification was lost
     * without a trace; with the table, the message is still there and the
     * relay picks it up.
     */
    @Test
    @DisplayName("a process that dies between the commit and the send does not lose the notification")
    void aCrashBetweenCommitAndPublishLosesNothing() {
        createReservation.create(createCommand());

        // The process dies here: nothing was dispatched yet. What survives is
        // what is in the database, and it is there.
        assertThat(countOutbox("PENDING")).isEqualTo(1L);

        // Restart: the relay of the starting instance finds it.
        OutboxDispatchResult afterRestart = dispatchNotifications.dispatchPending(50);

        assertThat(afterRestart.dispatched()).isEqualTo(1);
        assertThat(countOutbox("DISPATCHED")).isEqualTo(1L);
    }

    /**
     * The subtler variant: the process dies <em>after</em> claiming the
     * message. Without a lease it would stay {@code IN_FLIGHT} forever and the
     * notification would never go out, without anyone noticing.
     */
    @Test
    @DisplayName("a process that dies after claiming the message does not lose it either")
    void aCrashAfterClaimingLosesNothingEither() {
        createReservation.create(createCommand());
        jdbcTemplate.update("UPDATE outbox_message SET status = 'IN_FLIGHT', claimed_at = " + NOW_UTC);

        // While the lease is valid, another instance does not touch it: there is no double send.
        assertThat(dispatchNotifications.dispatchPending(50)).isEqualTo(OutboxDispatchResult.EMPTY);

        // When it expires, it becomes eligible again.
        jdbcTemplate.update("UPDATE outbox_message SET claimed_at = " + NOW_UTC + " - interval '10 minutes'");

        assertThat(dispatchNotifications.dispatchPending(50).dispatched()).isEqualTo(1);
    }
}
