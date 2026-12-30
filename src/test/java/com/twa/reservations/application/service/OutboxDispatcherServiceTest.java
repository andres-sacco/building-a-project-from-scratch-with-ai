package com.twa.reservations.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.twa.reservations.application.exception.EventPublishException;
import com.twa.reservations.application.exception.EventPublisherUnavailableException;
import com.twa.reservations.application.outbox.OutboxDispatchResult;
import com.twa.reservations.application.outbox.OutboxFailure;
import com.twa.reservations.application.outbox.OutboxMessage;
import com.twa.reservations.application.outbox.OutboxStatus;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.application.port.out.EventPublisherPort;
import com.twa.reservations.support.TestFixtures;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;

@ExtendWith(MockitoExtension.class)
@DisplayName("OutboxDispatcherService (outbox relay)")
class OutboxDispatcherServiceTest {

    @Mock
    private EventOutboxPort eventOutbox;

    @Mock
    private EventPublisherPort eventPublisher;

    private OutboxDispatcherService service;

    @BeforeEach
    void setUp() {
        service = new OutboxDispatcherService(eventOutbox, eventPublisher);
    }

    private static OutboxMessage message(String id, String type, String subject, long sequence) {
        return new OutboxMessage(
                id,
                type,
                1,
                subject,
                sequence,
                "{}",
                "corr-1",
                TestFixtures.NOW,
                TestFixtures.NOW,
                0,
                OutboxStatus.IN_FLIGHT);
    }

    // =================================================================
    // The relay run id (finding 10 of the audit)
    // =================================================================

    @Test
    @DisplayName("when done, the MDC goes back to the run id instead of being left empty")
    void restoresTheRunIdInsteadOfClearingIt() {
        // It was finding 10: the dispatcher overwrote the correlationId with
        // the message's and REMOVED it when done. With the relay run id set by
        // the scheduler decorator, that made the rest of the round (after the
        // first message) go out without any id: the dispatcher's two closing
        // lines and, above all, the INFO tick line, which is the one §1.4 of
        // the design shows as an example carrying it.
        MDC.put("correlationId", "job-outbox-relay-3f2a91c4");
        try {
            when(eventOutbox.pollPending(anyInt()))
                    .thenReturn(List.of(message("m-1", "reservation.created", "10241", 1)));

            service.dispatchPending(10);

            assertThat(MDC.get("correlationId"))
                    .withFailMessage("The relay left the MDC empty: the rest of the round goes out without an id")
                    .isEqualTo("job-outbox-relay-3f2a91c4");
        } finally {
            MDC.clear();
        }
    }

    @Test
    @DisplayName("while publishing, the MDC carries the id of the request that originated the fact")
    void usesTheOriginatingRequestIdWhilePublishing() {
        // It is the best-solved jump in the system and it is left alone: the
        // trace crosses the edge from synchronous to asynchronous because the
        // envelope carries the id of the request that originated the fact.
        MDC.put("correlationId", "job-outbox-relay-3f2a91c4");
        List<String> seenWhilePublishing = new ArrayList<>();
        try {
            when(eventOutbox.pollPending(anyInt()))
                    .thenReturn(List.of(message("m-1", "reservation.created", "10241", 1)));
            doAnswer(invocation -> {
                        seenWhilePublishing.add(MDC.get("correlationId"));
                        return null;
                    })
                    .when(eventPublisher)
                    .publish(any(OutboxMessage.class));

            service.dispatchPending(10);

            assertThat(seenWhilePublishing).containsExactly("corr-1");
        } finally {
            MDC.clear();
        }
    }

    @Test
    @DisplayName("without a previous id, the MDC is left clean and does not blow up")
    void withoutAPreviousIdTheMdcIsLeftClean() {
        // `MDC.setContextMap(null)` throws IllegalArgumentException, and "there
        // was nothing" is the normal case in a test and in a manual reprocess.
        MDC.clear();
        when(eventOutbox.pollPending(anyInt())).thenReturn(List.of(message("m-1", "reservation.created", "10241", 1)));

        service.dispatchPending(10);

        assertThat(MDC.get("correlationId")).isNull();
    }

    // =================================================================
    // The broker circuit as seen from the relay
    // =================================================================

    @Test
    @DisplayName("if the publisher reports that the destination is down, the message does NOT use up its attempt")
    void anUnavailablePublisherDoesNotSpendTheAttempt() {
        // It is the whole value of the circuit on top of the outbox. Without
        // this distinction, a long broker outage burns the retry limit of
        // perfectly recoverable messages and sends them to the dead letter,
        // where someone has to drain them by hand: it is the difference between
        // "the notification arrived late" and "the notification was lost".
        when(eventOutbox.pollPending(10))
                .thenReturn(List.of(
                        message("m1", "reservation.created", "10", 1L),
                        message("m2", "reservation.created", "11", 2L)));
        doThrow(new EventPublisherUnavailableException("circuit open"))
                .when(eventPublisher)
                .publish(any(OutboxMessage.class));

        OutboxDispatchResult result = service.dispatchPending(10);

        assertThat(result.dispatched()).isZero();
        assertThat(result.failed())
                .as("they did not fail: they were never attempted")
                .isZero();
        verify(eventOutbox, never()).markFailed(anyString(), anyString(), any(OutboxFailure.class));
        verify(eventOutbox).release(List.of("m1", "m2"));
    }

    @Test
    @DisplayName("with the destination down it stops the whole batch on the first notice")
    void stopsTheWholeBatchOnTheFirstUnavailableAnswer() {
        when(eventOutbox.pollPending(10))
                .thenReturn(List.of(
                        message("m1", "reservation.created", "10", 1L),
                        message("m2", "reservation.created", "11", 2L),
                        message("m3", "reservation.created", "12", 3L)));
        doThrow(new EventPublisherUnavailableException("circuit open"))
                .when(eventPublisher)
                .publish(any(OutboxMessage.class));

        service.dispatchPending(10);

        // A single call to the publisher: the remaining ones would get the same
        // answer, and asking the same thing three times is wasted work.
        verify(eventPublisher, org.mockito.Mockito.times(1)).publish(any(OutboxMessage.class));
    }

    @Test
    @DisplayName("a probe that does not succeed releases the message without counting the attempt")
    void aFailedProbeReleasesTheMessage() {
        // The probe of the half-open circuit fires again and again during the
        // whole outage. Charging the attempt to the message that had the bad
        // luck of being chosen brings it closer to the dead letter because of a
        // problem that is not its own: with five pending messages in the early
        // morning, each one exhausted its limit in less than an hour and died
        // anyway, which is exactly what the circuit was meant to prevent.
        when(eventOutbox.pollProbe()).thenReturn(List.of(message("m1", "reservation.created", "10", 1L)));
        doThrow(new EventPublishException("the broker did not confirm"))
                .when(eventPublisher)
                .publish(any(OutboxMessage.class));

        OutboxDispatchResult result = service.dispatchProbe();

        assertThat(result.dispatched()).isZero();
        verify(eventOutbox, never()).markFailed(anyString(), anyString(), any(OutboxFailure.class));
        verify(eventOutbox).release(List.of("m1"));
    }

    @Test
    @DisplayName("a probe that succeeds DOES dispatch the message: it is not a fake call")
    void aSuccessfulProbeActuallyDelivers() {
        when(eventOutbox.pollProbe()).thenReturn(List.of(message("m1", "reservation.created", "10", 1L)));

        OutboxDispatchResult result = service.dispatchProbe();

        assertThat(result.dispatched()).isEqualTo(1);
        verify(eventOutbox).markDispatched("m1");
    }

    @Test
    @DisplayName("an ordinary publishing failure DOES use up the attempt: the circuit does not change that")
    void anOrdinaryFailureStillSpendsTheAttempt() {
        when(eventOutbox.pollPending(10)).thenReturn(List.of(message("m1", "reservation.created", "10", 1L)));
        doThrow(new EventPublishException("the broker did not confirm"))
                .when(eventPublisher)
                .publish(any(OutboxMessage.class));

        OutboxDispatchResult result = service.dispatchPending(10);

        assertThat(result.failed()).isEqualTo(1);
        verify(eventOutbox).markFailed(eq("m1"), anyString(), eq(OutboxFailure.TRANSIENT));
    }

    @Test
    @DisplayName("does nothing if there are no eligible messages")
    void doesNothingWhenEmpty() {
        when(eventOutbox.pollPending(anyInt())).thenReturn(List.of());

        assertThat(service.dispatchPending(10)).isEqualTo(OutboxDispatchResult.EMPTY);

        verifyNoInteractions(eventPublisher);
    }

    @Test
    @DisplayName("publishes each claimed message and marks it as dispatched")
    void dispatchesClaimedMessages() {
        when(eventOutbox.pollPending(10))
                .thenReturn(List.of(
                        message("m1", "reservation.created", "10", 1L),
                        message("m2", "reservation.cancelled", "11", 2L)));

        OutboxDispatchResult result = service.dispatchPending(10);

        assertThat(result).isEqualTo(new OutboxDispatchResult(2, 0, 0));
        verify(eventOutbox).markDispatched("m1");
        verify(eventOutbox).markDispatched("m2");
        verify(eventOutbox, never()).markFailed(anyString(), anyString(), any());
    }

    /**
     * H3: the {@code messageId} and the {@code sequence} have to reach the
     * publisher.
     *
     * <p>The dispatcher used to pass {@code message.event()}: the idempotency
     * key that the contract asks it to propagate to the consumer did not exist
     * on the other side of the port, so <b>there was nowhere to assert the
     * key</b>. That was the proof. Now the whole message crosses, and this test
     * pins it down.
     */
    @Test
    @DisplayName("H3: the whole message crosses the port, with its idempotency key and its order")
    void passesTheIdempotencyKeyAndOrderToThePublisher() {
        OutboxMessage claimed =
                message("0f7a6f2e-6b77-4a3a-9a5f-3c4a6b2f10d1", "reservation.confirmed", "8421", 10_688L);
        when(eventOutbox.pollPending(10)).thenReturn(List.of(claimed));

        service.dispatchPending(10);

        ArgumentCaptor<OutboxMessage> published = ArgumentCaptor.forClass(OutboxMessage.class);
        verify(eventPublisher).publish(published.capture());
        assertThat(published.getValue().id()).isEqualTo("0f7a6f2e-6b77-4a3a-9a5f-3c4a6b2f10d1");
        assertThat(published.getValue().sequence()).isEqualTo(10_688L);
        assertThat(published.getValue().subject()).isEqualTo("8421");
        assertThat(published.getValue().correlationId()).isEqualTo("corr-1");
    }

    @Test
    @DisplayName("a failure in one message does not interrupt the rest of the batch")
    void isolatesFailures() {
        OutboxMessage failing = message("m1", "reservation.created", "10", 1L);
        when(eventOutbox.pollPending(10))
                .thenReturn(List.of(failing, message("m2", "reservation.cancelled", "99", 2L)));
        doThrow(new EventPublishException("the broker did not confirm"))
                .when(eventPublisher)
                .publish(failing);

        OutboxDispatchResult result = service.dispatchPending(10);

        assertThat(result).isEqualTo(new OutboxDispatchResult(1, 1, 0));
        verify(eventOutbox).markFailed(eq("m1"), anyString(), eq(OutboxFailure.TRANSIENT));
        verify(eventOutbox).markDispatched("m2");
        verify(eventOutbox, never()).markDispatched("m1");
    }

    /**
     * H9: transient and permanent do not go down the same path.
     *
     * <p>Before, both used up the five attempts and ended in {@code FAILED}: a
     * poison message burned the dispatcher for nothing and a broker that was
     * down for ten minutes sent to the dead letter messages whose failure was
     * 100% recoverable. The test did not tell them apart because the code did
     * not either.
     */
    @Test
    @DisplayName("H9: the publishing exception is transient and any other is permanent")
    void classifiesFailures() {
        OutboxMessage transitory = message("m1", "reservation.created", "10", 1L);
        OutboxMessage poison = message("m2", "reservation.created", "20", 2L);
        when(eventOutbox.pollPending(10)).thenReturn(List.of(transitory, poison));
        doThrow(new EventPublishException("503 from the broker"))
                .when(eventPublisher)
                .publish(transitory);
        // The stored payload is not JSON: insisting gives the same result.
        doThrow(new IllegalStateException("invalid payload"))
                .when(eventPublisher)
                .publish(poison);

        assertThat(service.dispatchPending(10)).isEqualTo(new OutboxDispatchResult(0, 2, 0));

        verify(eventOutbox).markFailed(eq("m1"), anyString(), eq(OutboxFailure.TRANSIENT));
        verify(eventOutbox).markFailed(eq("m2"), anyString(), eq(OutboxFailure.PERMANENT));
    }

    /**
     * H6: blocking per reservation.
     *
     * <p>Without this, a creation that fails once and a cancellation that goes
     * through produce "your reservation was cancelled" before "we registered
     * your reservation".
     */
    @Test
    @DisplayName("H6: if a message of a reservation fails, the following ones of THAT reservation are not published")
    void blocksBySubjectWhenAMessageFails() {
        OutboxMessage created = message("m1", "reservation.created", "8421", 10L);
        OutboxMessage cancelled = message("m2", "reservation.cancelled", "8421", 11L);
        OutboxMessage otherReservation = message("m3", "reservation.created", "9999", 12L);
        when(eventOutbox.pollPending(10)).thenReturn(List.of(created, cancelled, otherReservation));

        // What the publisher sees is recorded, in the order it sees it: it is
        // the only way to assert that the cancellation was NOT attempted.
        List<String> publishedOrder = new ArrayList<>();
        doAnswer(invocation -> {
                    OutboxMessage message = invocation.getArgument(0, OutboxMessage.class);
                    if (message.id().equals("m1")) {
                        throw new EventPublishException("the broker did not confirm");
                    }
                    publishedOrder.add(message.id());
                    return null;
                })
                .when(eventPublisher)
                .publish(any());

        OutboxDispatchResult result = service.dispatchPending(10);

        // The cancellation does NOT go out: its creation has not gone out yet.
        assertThat(publishedOrder).containsExactly("m3");
        assertThat(result).isEqualTo(new OutboxDispatchResult(1, 1, 1));
        // And no attempt is used up on it: it did not fail, it only waited.
        verify(eventOutbox).release(List.of("m2"));
        verify(eventOutbox, never()).markFailed(eq("m2"), anyString(), any());
        // The rest of the batch goes on: blocking is per reservation, not per batch.
        verify(eventOutbox).markDispatched("m3");
    }

    @Test
    @DisplayName("the order within a reservation is the sequence order")
    void publishesInSequenceOrderWithinAReservation() {
        List<Long> sequences = new ArrayList<>();
        when(eventOutbox.pollPending(10))
                .thenReturn(List.of(
                        message("m1", "reservation.created", "8421", 10L),
                        message("m2", "reservation.confirmed", "8421", 11L)));
        doAnswer(invocation -> sequences.add(
                        invocation.getArgument(0, OutboxMessage.class).sequence()))
                .when(eventPublisher)
                .publish(any());

        service.dispatchPending(10);

        assertThat(sequences).containsExactly(10L, 11L);
    }

    @Test
    @DisplayName("nothing is released if no messages were deferred")
    void doesNotReleaseWhenNothingWasDeferred() {
        when(eventOutbox.pollPending(10)).thenReturn(List.of(message("m1", "reservation.created", "10", 1L)));

        service.dispatchPending(10);

        verify(eventOutbox, never()).release(anyCollection());
    }

    @Test
    @DisplayName("rejects a non-positive batch size")
    void rejectsNonPositiveBatchSize() {
        assertThatThrownBy(() -> service.dispatchPending(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.dispatchPending(-1)).isInstanceOf(IllegalArgumentException.class);

        verifyNoInteractions(eventOutbox, eventPublisher);
    }

    @Test
    @DisplayName("requires both ports")
    void requiresPorts() {
        assertThatThrownBy(() -> new OutboxDispatcherService(null, eventPublisher))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new OutboxDispatcherService(eventOutbox, null))
                .isInstanceOf(NullPointerException.class);
    }
}
