package com.twa.reservations.infrastructure.adapter.out.outbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.twa.reservations.application.outbox.OutboxFailure;
import com.twa.reservations.application.outbox.OutboxMessage;
import com.twa.reservations.application.outbox.OutboxStatus;
import com.twa.reservations.application.port.out.EventOutboxPort;
import com.twa.reservations.domain.event.DomainEvent;
import com.twa.reservations.domain.event.ReservationCancelled;
import com.twa.reservations.domain.event.ReservationConfirmed;
import com.twa.reservations.domain.event.ReservationCreated;
import com.twa.reservations.support.AbstractPostgresIT;
import com.twa.reservations.support.TestFixtures;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * The durable outbox against a real PostgreSQL.
 *
 * <p>It is tested against the database and not with a test double because
 * what has to be validated is exactly what is specific to PostgreSQL: the
 * {@code FOR UPDATE SKIP LOCKED}, the {@code BIGSERIAL} that gives the order,
 * the partial index and the {@code jsonb}. With an in-memory double these
 * tests would pass without testing any of that: which is exactly what used to
 * happen.
 */
@DisplayName("JdbcEventOutbox (durable outbox)")
class JdbcEventOutboxIT extends AbstractPostgresIT {

    @Autowired
    private JdbcEventOutbox outbox;

    /** The port the use cases see: the instrumented decorator. */
    @Autowired
    private EventOutboxPort eventOutbox;

    @Autowired
    private com.twa.reservations.infrastructure.config.OutboxProperties outboxProperties;

    private DomainEvent created() {
        return ReservationCreated.of(TestFixtures.storedReservation(0L));
    }

    private DomainEvent confirmed() {
        return ReservationConfirmed.of(TestFixtures.storedReservation(1L));
    }

    private DomainEvent cancelled() {
        return ReservationCancelled.of(TestFixtures.storedReservation(2L).cancel(TestFixtures.NOW));
    }

    // =================================================================
    // The claim belongs to whoever took it
    // =================================================================

    @Nested
    @DisplayName("Claim ownership")
    class ClaimOwnership {

        @Test
        @DisplayName("a late markFailed does not revive a message that someone else already dispatched")
        void aLateMarkFailedDoesNotRevertADispatchedMessage() {
            // The finding: markDispatched and markFailed did not verify that
            // the claim was still theirs. With a lease that can expire in the
            // middle of a batch, another instance re-claims a message that is
            // still in flight; the double publication is absorbed by the
            // consumer's deduplication, but the late markFailed from the first
            // one sent an ALREADY DELIVERED message back to PENDING —endless
            // resending— and counted the attempt twice, speeding up its
            // arrival at the dead letter.
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            String messageId = outbox.pollPending(1).getFirst().id();

            // Instance B dispatches it.
            outbox.markDispatched(messageId);

            // Instance A, which had claimed it earlier, arrives late.
            outbox.markFailed(messageId, "the broker did not confirm", OutboxFailure.TRANSIENT);

            assertThat(statusOf(messageId)).isEqualTo("DISPATCHED");
            assertThat(attemptsOf(messageId))
                    .as("a single attempt: the late one does not count")
                    .isEqualTo(1);
        }

        @Test
        @DisplayName("a late markDispatched does not overwrite the state of whoever had it either")
        void aLateMarkDispatchedIsIgnored() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            String messageId = outbox.pollPending(1).getFirst().id();

            outbox.markFailed(messageId, "the broker did not confirm", OutboxFailure.TRANSIENT);
            outbox.markDispatched(messageId);

            assertThat(statusOf(messageId)).isEqualTo("PENDING");
            assertThat(attemptsOf(messageId)).isEqualTo(1);
        }

        @Test
        @DisplayName("the probe claims a single one and releasing it does not cost an attempt")
        void theProbeClaimsOneAndReleasingItCostsNothing() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created(), confirmed(), cancelled())));

            List<OutboxMessage> probe = outbox.pollProbe();

            assertThat(probe).hasSize(1);
            outbox.release(List.of(probe.getFirst().id()));

            assertThat(statusOf(probe.getFirst().id())).isEqualTo("PENDING");
            assertThat(attemptsOf(probe.getFirst().id()))
                    .as("a probe is not a delivery attempt")
                    .isZero();
        }

        @Test
        @DisplayName("the probe does not always take the same message: it spreads the risk")
        void theProbeSpreadsTheRisk() {
            // With a small backlog, the probe fires again and again during the
            // whole outage. If it always took the oldest one, the same message
            // would always be the one at risk —and with the natural order that
            // is the reservation.created of the oldest reservation, the one
            // that matters most—.
            inTransaction(() -> eventOutbox.enqueue(List.of(created(), confirmed(), cancelled())));

            Set<String> picked = new java.util.HashSet<>();
            for (int i = 0; i < 40; i++) {
                List<OutboxMessage> probe = outbox.pollProbe();
                if (!probe.isEmpty()) {
                    picked.add(probe.getFirst().id());
                    outbox.release(List.of(probe.getFirst().id()));
                }
            }

            assertThat(picked)
                    .as("forty probes over three messages touched more than one")
                    .hasSizeGreaterThan(1);
        }

        private String statusOf(String messageId) {
            return jdbcTemplate.queryForObject(
                    "SELECT status FROM outbox_message WHERE id = ?::uuid", String.class, messageId);
        }

        private int attemptsOf(String messageId) {
            Integer attempts = jdbcTemplate.queryForObject(
                    "SELECT attempts FROM outbox_message WHERE id = ?::uuid", Integer.class, messageId);
            return attempts == null ? -1 : attempts;
        }
    }

    // =================================================================
    // H4 — transactional enqueue
    // =================================================================

    @Nested
    @DisplayName("H4: the enqueue takes part in the use case transaction")
    class TransactionalEnqueue {

        @Test
        @DisplayName("the event is committed together with the reservation")
        void commitsWithTheReservation() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));

            assertThat(countOutbox("PENDING")).isEqualTo(1L);
        }

        /**
         * The <b>reverse</b> problem of the one the in-memory stub documented,
         * and the hardest one to see: an event is not lost, a <em>phantom</em>
         * one was emitted. Two concurrent confirmations where one loses the
         * optimistic conflict left two events, and the user received two
         * notices for a single confirmation.
         */
        @Test
        @DisplayName("a rollback takes the event with it: a fact that did not happen is not notified")
        void aRollbackTakesTheEventWithIt() {
            assertThat(countOutbox("PENDING")).isZero();

            try {
                inTransaction(() -> {
                    eventOutbox.enqueue(List.of(created()));
                    // Any failure after the enqueue: a UNIQUE, an optimistic
                    // conflict, the audit blowing up.
                    throw new IllegalStateException("the transaction fails after enqueuing");
                });
            } catch (IllegalStateException expected) {
                // This is the test scenario.
            }

            assertThat(countRows("outbox_message")).isZero();
        }

        @Test
        @DisplayName("several events of the same transaction are committed together")
        void enqueuesABatchAtomically() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created(), confirmed(), cancelled())));

            assertThat(outboxTypes("PENDING"))
                    .containsExactly("reservation.created", "reservation.confirmed", "reservation.cancelled");
        }
    }

    // =================================================================
    // H10 — the claim
    // =================================================================

    @Nested
    @DisplayName("H10: pollPending claims the message, it does not just read it")
    class Claiming {

        @Test
        @DisplayName("a second poll without resolving anything returns empty")
        void aSecondPollReturnsNothing() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created(), confirmed())));

            assertThat(outbox.pollPending(10)).hasSize(2);
            // It used to return the SAME messages, and the only thing that
            // prevented the double send was that there was a single caller.
            assertThat(outbox.pollPending(10)).isEmpty();
            assertThat(countOutbox("IN_FLIGHT")).isEqualTo(2L);
        }

        /**
         * The proof that several instances can dispatch in parallel: the
         * requirement that makes a distributed lock unnecessary.
         */
        @Test
        @DisplayName("two concurrent dispatchers do not claim the same message")
        void concurrentDispatchersNeverClaimTheSameMessage() throws Exception {
            int events = 60;
            inTransaction(() -> eventOutbox.enqueue(
                    IntStream.range(0, events).mapToObj(i -> created()).toList()));

            int dispatchers = 4;
            ConcurrentLinkedQueue<String> claimedIds = new ConcurrentLinkedQueue<>();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(dispatchers);

            try (ExecutorService pool = Executors.newFixedThreadPool(dispatchers)) {
                for (int i = 0; i < dispatchers; i++) {
                    pool.submit(() -> {
                        try {
                            start.await();
                            // Several rounds: with SKIP LOCKED each thread
                            // takes a disjoint subset and none of them waits.
                            for (int round = 0; round < 10; round++) {
                                outbox.pollPending(7).forEach(message -> claimedIds.add(message.id()));
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            done.countDown();
                        }
                    });
                }
                start.countDown();
                assertThat(done.await(30, TimeUnit.SECONDS)).isTrue();
            }

            Set<String> unique = Set.copyOf(claimedIds);
            // Each message delivered to exactly one dispatcher.
            assertThat(claimedIds).hasSize(unique.size());
            assertThat(unique).hasSize(events);
        }

        /**
         * The "process that dies between the commit and the send" scenario
         * when it had already claimed the message: without a lease it would
         * stay {@code IN_FLIGHT} forever and the notification would never be
         * sent without anyone noticing.
         */
        @Test
        @DisplayName("a claim whose lease expired becomes eligible again")
        void anExpiredClaimBecomesEligibleAgain() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            List<OutboxMessage> claimed = outbox.pollPending(10);
            assertThat(claimed).hasSize(1);

            // The process dies here: the message stays claimed and unresolved.
            assertThat(outbox.pollPending(10)).isEmpty();

            // The lease expiration is simulated by aging the claim.
            jdbcTemplate.update("UPDATE outbox_message SET claimed_at = claimed_at - interval '10 minutes'");

            assertThat(outbox.pollPending(10))
                    .extracting(OutboxMessage::id)
                    .containsExactly(claimed.getFirst().id());
        }

        @Test
        @DisplayName("release returns the message to pending without spending an attempt")
        void releaseDoesNotConsumeAnAttempt() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            OutboxMessage claimed = outbox.pollPending(10).getFirst();

            outbox.release(List.of(claimed.id()));

            List<OutboxMessage> again = outbox.pollPending(10);
            assertThat(again).hasSize(1);
            assertThat(again.getFirst().attempts()).isZero();
        }
    }

    // =================================================================
    // H6 — order
    // =================================================================

    @Nested
    @DisplayName("H6: the sequence crosses the port and orders the delivery")
    class Ordering {

        @Test
        @DisplayName("the sequence reaches the message and is monotonic")
        void sequenceReachesTheMessage() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created(), confirmed(), cancelled())));

            List<OutboxMessage> claimed = outbox.pollPending(10);

            // The sequence used to be discarded at the edge of the port: the
            // ordering guarantee died there and the consumer did not get the
            // number to order by, so the assertion could not be written.
            assertThat(claimed).extracting(OutboxMessage::sequence).isSorted();
            assertThat(claimed)
                    .allSatisfy(message -> assertThat(message.sequence()).isPositive());
            assertThat(claimed)
                    .extracting(OutboxMessage::type)
                    .containsExactly("reservation.created", "reservation.confirmed", "reservation.cancelled");
        }

        @Test
        @DisplayName("the subject is the reservation: it is the scope of the order")
        void subjectIsTheReservation() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));

            assertThat(outbox.pollPending(10).getFirst().subject()).isEqualTo(TestFixtures.RESERVATION_ID.toString());
        }
    }

    // =================================================================
    // H1 — backoff
    // =================================================================

    @Nested
    @DisplayName("H1: the retry is not immediate")
    class Backoff {

        @Test
        @DisplayName("a message that just failed does not come back in the next run")
        void aJustFailedMessageIsNotEligibleYet() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            OutboxMessage claimed = outbox.pollPending(10).getFirst();

            outbox.markFailed(claimed.id(), "the broker did not confirm", OutboxFailure.TRANSIENT);

            // It used to return the same message immediately: with a
            // dispatch-interval of 5s, the five attempts were used up in 20
            // seconds and a half-minute blip sent the whole outbox to the
            // dead letter.
            assertThat(outbox.pollPending(10)).isEmpty();
            assertThat(countOutbox("PENDING")).isEqualTo(1L);
            assertThat(countOutbox("FAILED")).isZero();
        }

        @Test
        @DisplayName("the wait grows with the attempts and has a ceiling")
        void theWaitGrowsAndIsCapped() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            String id = outbox.pollPending(10).getFirst().id();

            Duration first = failAndReadBackoff(id);
            for (int i = 0; i < 6; i++) {
                makeEligible(id);
                outbox.pollPending(10);
                failAndReadBackoff(id);
            }
            Duration later = readBackoff(id);

            // It grows —the jitter is drawn over an interval that doubles— and
            // never goes over the configured ceiling (5 min).
            assertThat(later).isGreaterThan(first);
            assertThat(later).isLessThanOrEqualTo(Duration.ofMinutes(5).plusSeconds(1));
        }

        /**
         * The scenario of the finding, end to end: fifty messages against a
         * destination that is down. Before, all fifty ended up in
         * {@code FAILED} in twenty seconds.
         */
        @Test
        @DisplayName("fifty messages against a destination that is down stay pending, not in the dead letter")
        void fiftyMessagesAgainstADeadDestinationStayPending() {
            inTransaction(() -> eventOutbox.enqueue(
                    IntStream.range(0, 50).mapToObj(i -> created()).toList()));

            // Four relay rounds, each one failing everything: that is more than
            // the twenty seconds that used to be enough to destroy them.
            for (int round = 0; round < 4; round++) {
                jdbcTemplate.update("UPDATE outbox_message SET next_attempt_at = " + NOW_UTC + ", claimed_at = NULL");
                outbox.pollPending(50)
                        .forEach(message ->
                                outbox.markFailed(message.id(), "destination down", OutboxFailure.TRANSIENT));
            }

            assertThat(countOutbox("FAILED")).isZero();
            assertThat(countOutbox("PENDING")).isEqualTo(50L);
            assertThat(jdbcTemplate.queryForObject("SELECT max(attempts) FROM outbox_message", Integer.class))
                    .isEqualTo(4);
        }

        private Duration failAndReadBackoff(String id) {
            outbox.markFailed(id, "the broker did not confirm", OutboxFailure.TRANSIENT);
            return readBackoff(id);
        }

        private Duration readBackoff(String id) {
            Long millis = jdbcTemplate.queryForObject(
                    "SELECT (extract(epoch from (next_attempt_at - " + NOW_UTC + ")) * 1000)::bigint "
                            + "FROM outbox_message WHERE id = ?::uuid",
                    Long.class,
                    id);
            return Duration.ofMillis(millis == null ? 0L : millis);
        }

        private void makeEligible(String id) {
            jdbcTemplate.update(
                    "UPDATE outbox_message SET next_attempt_at = " + NOW_UTC + ", claimed_at = NULL WHERE id = ?::uuid",
                    id);
        }
    }

    // =================================================================
    // H9 / H2 — dead letter and replay
    // =================================================================

    @Nested
    @DisplayName("H9 and H2: the producer's dead letter has a way in and a way out")
    class DeadLetter {

        @Test
        @DisplayName("H9: a permanent failure goes to the dead letter on the first attempt")
        void aPermanentFailureDiesImmediately() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            String id = outbox.pollPending(10).getFirst().id();

            outbox.markFailed(id, "the stored payload is not valid JSON", OutboxFailure.PERMANENT);

            // Without this distinction, a poison message burned all the
            // attempts and twenty-five seconds of the dispatcher for nothing.
            assertThat(countOutbox("FAILED")).isEqualTo(1L);
            assertThat(outbox.deadLetter(10)).singleElement().satisfies(dead -> {
                assertThat(dead.attempts()).isEqualTo(1);
                assertThat(dead.lastError()).contains("is not valid JSON");
            });
        }

        @Test
        @DisplayName("a transient failure dies when it runs out of attempts")
        void aTransientFailureDiesWhenAttemptsRunOut() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            String id = outbox.pollPending(10).getFirst().id();

            // The limit is read from the configuration and not written here:
            // it went up from 10 to 80 so that the six-hour ceiling is the
            // cutoff that rules, and a literal number here would have gone
            // stale silently.
            for (int i = 0; i < outboxProperties.maxAttempts() + 2; i++) {
                outbox.markFailed(id, "destination down", OutboxFailure.TRANSIENT);
                jdbcTemplate.update(
                        "UPDATE outbox_message SET next_attempt_at = " + NOW_UTC
                                + ", claimed_at = NULL WHERE id = ?::uuid",
                        id);
                outbox.pollPending(10);
            }

            assertThat(countOutbox("FAILED")).isEqualTo(1L);
        }

        @Test
        @DisplayName("a transient failure dies when it goes over the time ceiling, even if it has attempts left")
        void aTransientFailureDiesWhenTheCeilingIsReached() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            String id = outbox.pollPending(10).getFirst().id();
            // It has been waiting for more than the six-hour ceiling.
            jdbcTemplate.update(
                    "UPDATE outbox_message SET enqueued_at = " + NOW_UTC + " - interval '7 hours' WHERE id = ?::uuid",
                    id);

            outbox.markFailed(id, "the broker is still down", OutboxFailure.TRANSIENT);

            assertThat(countOutbox("FAILED")).isEqualTo(1L);
            assertThat(outbox.deadLetter(10).getFirst().attempts()).isEqualTo(1);
        }

        @Test
        @DisplayName("H2: the dead letter is listed and requeued")
        void theDeadLetterCanBeListedAndReplayed() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            String id = outbox.pollPending(10).getFirst().id();
            outbox.markFailed(id, "invalid payload", OutboxFailure.PERMANENT);

            assertThat(outbox.stats().dead()).isEqualTo(1L);
            assertThat(outbox.deadLetter(10))
                    .singleElement()
                    .satisfies(dead -> assertThat(dead.id()).isEqualTo(id));

            assertThat(outbox.replay(id)).isTrue();

            // It becomes eligible again with zero attempts: the replay happens
            // after fixing the cause, so starting with the counter exhausted
            // would send it back to the dead letter at the first stumble.
            assertThat(countOutbox("FAILED")).isZero();
            assertThat(outbox.pollPending(10)).singleElement().satisfies(message -> {
                assertThat(message.id()).isEqualTo(id);
                assertThat(message.attempts()).isZero();
            });
        }

        @Test
        @DisplayName("replaying an id that is not dead does nothing")
        void replayingAnUnknownIdDoesNothing() {
            assertThat(outbox.replay("11111111-1111-1111-1111-111111111111")).isFalse();
        }

        @Test
        @DisplayName("replayAll requeues the whole dead letter")
        void replayAllRequeuesEverything() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created(), confirmed(), cancelled())));
            outbox.pollPending(10)
                    .forEach(message -> outbox.markFailed(message.id(), "invalid payload", OutboxFailure.PERMANENT));

            assertThat(outbox.replayAll()).isEqualTo(3);
            assertThat(countOutbox("PENDING")).isEqualTo(3L);
        }
    }

    // =================================================================
    // H5 — metrics
    // =================================================================

    @Nested
    @DisplayName("H5: the outbox can be measured from outside the process")
    class Metrics {

        @Test
        @DisplayName("stats counts pending, dead and dispatched in a single query")
        void statsCountsEverything() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created(), confirmed(), cancelled())));
            List<OutboxMessage> claimed = outbox.pollPending(10);
            outbox.markDispatched(claimed.get(0).id());
            outbox.markFailed(claimed.get(1).id(), "invalid payload", OutboxFailure.PERMANENT);
            outbox.release(List.of(claimed.get(2).id()));

            OutboxStats stats = outbox.stats();

            assertThat(stats.pending()).isEqualTo(1L);
            assertThat(stats.dead()).isEqualTo(1L);
            assertThat(stats.dispatched()).isEqualTo(1L);
        }

        /**
         * The number that matters: not how many there are, but how long the
         * oldest one has been waiting. It is what translates "there are 4,000
         * pending" into "a notification takes 40 minutes".
         */
        @Test
        @DisplayName("the lag is the age of the oldest pending message")
        void lagIsTheAgeOfTheOldestPending() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            jdbcTemplate.update("UPDATE outbox_message SET enqueued_at = " + NOW_UTC + " - interval '12 minutes'");

            assertThat(outbox.stats().lag()).isBetween(Duration.ofMinutes(11), Duration.ofMinutes(13));
        }

        @Test
        @DisplayName("with nothing pending the lag is zero, not an old value")
        void lagIsZeroWithoutPendingMessages() {
            assertThat(outbox.stats().lag()).isZero();
            assertThat(outbox.stats().pending()).isZero();
        }
    }

    // =================================================================
    // H11 — purge
    // =================================================================

    @Nested
    @DisplayName("H11: the table does not grow forever")
    class Purge {

        @Test
        @DisplayName("old dispatched messages are deleted and pending ones are not touched")
        void purgesOldDispatchedOnly() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created(), confirmed(), cancelled())));
            List<OutboxMessage> claimed = outbox.pollPending(10);
            outbox.markDispatched(claimed.get(0).id());
            outbox.markDispatched(claimed.get(1).id());
            outbox.markFailed(claimed.get(2).id(), "invalid payload", OutboxFailure.PERMANENT);
            jdbcTemplate.update("UPDATE outbox_message SET enqueued_at = " + NOW_UTC + " - interval '10 days'");

            int purged = outbox.purgeDispatchedBefore(Instant.now().minus(Duration.ofDays(7)));

            assertThat(purged).isEqualTo(2);
            // The dead letter is NOT purged: it is kept until resolved, because
            // it is precisely what someone has to look at and requeue.
            assertThat(countOutbox("FAILED")).isEqualTo(1L);
        }

        @Test
        @DisplayName("a recently dispatched message is not purged")
        void keepsRecentDispatchedMessages() {
            inTransaction(() -> eventOutbox.enqueue(List.of(created())));
            outbox.markDispatched(outbox.pollPending(10).getFirst().id());

            assertThat(outbox.purgeDispatchedBefore(Instant.now().minus(Duration.ofDays(7))))
                    .isZero();
            assertThat(countOutbox("DISPATCHED")).isEqualTo(1L);
        }
    }

    @Test
    @DisplayName("the payload is stored serialized and without sensitive data")
    void storesTheSerializedPayloadWithoutSensitiveData() {
        inTransaction(() -> eventOutbox.enqueue(List.of(created())));

        String payload = jdbcTemplate.queryForObject("SELECT payload::text FROM outbox_message", String.class);

        assertThat(payload)
                .contains("\"reservationId\"")
                .contains("\"userId\"")
                .doesNotContain(TestFixtures.USER_EMAIL)
                .doesNotContain("30123456");
    }

    @Test
    @DisplayName("the status of a claimed message is IN_FLIGHT")
    void claimedMessagesAreInFlight() {
        inTransaction(() -> eventOutbox.enqueue(List.of(created())));

        assertThat(outbox.pollPending(10).getFirst().status()).isEqualTo(OutboxStatus.IN_FLIGHT);
    }

    @Test
    @DisplayName("the poll honors the batch size")
    void honoursTheBatchSize() {
        inTransaction(() -> eventOutbox.enqueue(
                IntStream.range(0, 10).mapToObj(i -> created()).collect(Collectors.toList())));

        assertThat(outbox.pollPending(4)).hasSize(4);
        assertThat(outbox.pollPending(4)).hasSize(4);
        assertThat(outbox.pollPending(4)).hasSize(2);
    }
}
