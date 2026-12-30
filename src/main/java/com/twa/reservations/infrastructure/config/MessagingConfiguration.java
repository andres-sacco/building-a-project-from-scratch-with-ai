package com.twa.reservations.infrastructure.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.twa.reservations.application.port.in.ProcessReservationEventUseCase;
import com.twa.reservations.application.port.out.EventPublisherPort;
import com.twa.reservations.infrastructure.adapter.in.messaging.InboundEnvelopeParser;
import com.twa.reservations.infrastructure.adapter.in.messaging.ReservationEventListener;
import com.twa.reservations.infrastructure.adapter.out.messaging.CircuitBreakingEventPublisher;
import com.twa.reservations.infrastructure.adapter.out.messaging.DeadLetterQueue;
import com.twa.reservations.infrastructure.adapter.out.messaging.LoggingEventPublisher;
import com.twa.reservations.infrastructure.adapter.out.messaging.MessagingTopology;
import com.twa.reservations.infrastructure.adapter.out.messaging.RabbitDeadLetterQueue;
import com.twa.reservations.infrastructure.adapter.out.messaging.RabbitEventPublisher;
import com.twa.reservations.infrastructure.adapter.out.messaging.UnavailableDeadLetterQueue;
import com.twa.reservations.infrastructure.resilience.Circuit;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.FanoutExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wiring of the messaging.
 *
 * <h2>The rule that rules: the application starts without a broker</h2>
 * With {@code reservations.messaging.enabled=false} (or without RabbitMQ up)
 * the publisher is the one that only logs, the consumer does not start and the
 * events pile up in the outbox. It is the same criterion by which the
 * application already starts without Redis and without the external catalog,
 * and it is what lets {@code mvn test} run without a container.
 *
 * <p>A broker that is down does <b>not</b> take the service down either with
 * messaging on: the topology declaration is lazy and a publishing failure is a
 * retry of the relay, not an error in the user's request. And the RabbitMQ
 * <em>health indicator</em> is off, for the same reason as the Redis one:
 * marking ourselves {@code DOWN} would take us out of rotation for something
 * that does not affect clients.
 *
 * <h2>What is declared and what is not</h2>
 * In any environment, only the exchange: it is the only thing the producer
 * needs to know. The consumer queues are declared under
 * {@code declare-consumer-topology}, enabled only locally, so that
 * {@code docker compose up} leaves the full circuit running.
 */
@Configuration
@EnableConfigurationProperties(MessagingProperties.class)
public class MessagingConfiguration {

    private static final Logger log = LoggerFactory.getLogger(MessagingConfiguration.class);

    // -----------------------------------------------------------------
    // Publisher
    // -----------------------------------------------------------------

    /**
     * Real publisher. It is wired only with messaging on.
     *
     * <p>The {@code RabbitTemplate} comes from Spring Boot autoconfiguration,
     * which already reads {@code publisher-confirm-type} and
     * {@code publisher-returns} from {@code application.yml}: the confirm and
     * the return are not optional for this adapter, and declaring them in the
     * configuration (and not here) is what lets you see them without reading
     * the code.
     */
    @Bean
    @ConditionalOnProperty(name = "reservations.messaging.enabled", havingValue = "true", matchIfMissing = true)
    public EventPublisherPort rabbitEventPublisher(
            RabbitTemplate rabbitTemplate,
            ObjectMapper objectMapper,
            MessagingProperties properties,
            Circuit brokerCircuit,
            Clock clock) {
        log.info(
                "Messaging: publishing to '{}' as '{}' (confirm {} ms, with circuit)",
                properties.exchange(),
                properties.source(),
                properties.confirmTimeout().toMillis());
        // The circuit outside the publisher, and the scheduler gate outside
        // the use case: the first avoids paying connect + confirm per message,
        // the second avoids claiming the batch from the database only to
        // discard it. Both are needed.
        return new CircuitBreakingEventPublisher(
                new RabbitEventPublisher(
                        rabbitTemplate,
                        objectMapper,
                        properties.exchange(),
                        properties.source(),
                        properties.confirmTimeout(),
                        clock),
                brokerCircuit);
    }

    /** Replacement without a broker. See {@link LoggingEventPublisher}. */
    @Bean
    @ConditionalOnProperty(name = "reservations.messaging.enabled", havingValue = "false")
    public EventPublisherPort loggingEventPublisher(MessagingProperties properties) {
        log.warn("Messaging OFF (reservations.messaging.enabled=false): events are marked as "
                + "dispatched without being published anywhere. That is correct locally and in tests; "
                + "in any other environment it is a silent loss of notifications.");
        return new LoggingEventPublisher(properties.source());
    }

    // -----------------------------------------------------------------
    // Topology
    // -----------------------------------------------------------------

    /**
     * The exchange the relay publishes to.
     *
     * <p>{@code TopicExchange} and not {@code DirectExchange} because
     * declarative routing is exactly what we bought: the producer publishes
     * with the type of the fact as the routing key and names no recipient. A
     * new consumer subscribes without a line changing here.
     */
    @Bean
    public TopicExchange reservationEventsExchange(MessagingProperties properties) {
        return new TopicExchange(properties.exchange(), true, false);
    }

    /**
     * {@code RabbitAdmin} with lazy, tolerant declaration.
     *
     * <p>{@code setFailFast(false)}: a broker that is down at startup cannot
     * prevent the application from starting. It is the difference between
     * "messaging is degraded" and "the service does not start".
     */
    @Bean
    public RabbitAdmin rabbitAdmin(ConnectionFactory connectionFactory) {
        RabbitAdmin admin = new RabbitAdmin(connectionFactory);
        admin.setIgnoreDeclarationExceptions(true);
        admin.afterPropertiesSet();
        return admin;
    }

    /**
     * Reference topology of the consumer.
     *
     * <p>These queues belong to <b>the notification service</b>, not to us.
     * They are declared here, and only under
     * {@code declare-consumer-topology}, so that the repository works end to
     * end locally: {@code docker compose up} leaves the full circuit running.
     * In any other environment the application declares only the exchange and
     * each consumer declares and binds its own queue.
     *
     * <p>Declaring them is, technically, knowing who consumes. It is accepted
     * with two limits: it is behind a flag that is off by default, and the
     * business code does not mention any queue in any case.
     *
     * <p>It goes in a nested class so that it is clear that it is an optional
     * block that comes out whole the day the consumer really is another
     * service.
     */
    @Configuration
    @ConditionalOnProperty(
            name = {"reservations.messaging.enabled", "reservations.messaging.declare-consumer-topology"},
            havingValue = "true")
    public static class ConsumerTopology {

        private final MessagingProperties properties;

        ConsumerTopology(MessagingProperties properties) {
            this.properties = properties;
        }

        /**
         * Work queue.
         *
         * <p>Quorum and durable: the work has to wait for the consumer even
         * if it is down, and that is provided by the queue, not the exchange
         * (an exchange without bound queues discards what it receives).
         *
         * <p>{@code x-dead-letter-exchange} points to the DLQ and <b>never</b>
         * to the waiting queue: if the broker's rejection and the retry
         * pointed to the same place, a message could enter a
         * wait → reinjection → wait loop. Retries are decided explicitly by
         * the consumer.
         *
         * <p>{@code x-delivery-limit} breaks the crash loop: a consumer that
         * dies before acknowledging makes the queue redeliver, and without
         * this cap it would do so forever.
         *
         * <p>{@code reject-publish} instead of {@code drop-head}: when it is
         * full, the queue makes <em>our</em> publication fail, the relay
         * retries it with backoff and the row piles up in the outbox, where it
         * can be seen and drained. {@code drop-head} would discard
         * notifications silently.
         */
        @Bean
        public Queue reservationEventsQueue() {
            return QueueBuilder.durable(MessagingTopology.CONSUMER_QUEUE)
                    .quorum()
                    .deadLetterExchange(MessagingTopology.DLQ_EXCHANGE)
                    .maxLength(properties.queueMaxLength())
                    .overflow(QueueBuilder.Overflow.rejectPublish)
                    .deliveryLimit(properties.maxRetryRounds())
                    .build();
        }

        /**
         * Retry waiting queue: no consumer, with a TTL and a DLX toward the
         * reinjection exchange. The TTL <b>is</b> the backoff.
         */
        /**
         * The waiting queue for the consumer's retries.
         *
         * <p>Two changes from the previous version:
         *
         * <p><strong>The queue TTL is the ceiling, not the delay.</strong>
         * Before, it was a fixed {@code retry-delay}, so all the messages that
         * failed together came back together, exactly 30 s later, against a
         * destination that was still down: five synchronized rounds and off to
         * the dead letter in bulk. Now the real wait is set by each message
         * with its own expiration (exponential and with jitter, computed by
         * the listener) and the queue TTL is only the ceiling none of them can
         * exceed.
         *
         * <p><strong>It has a bound and an overflow policy</strong>, with the
         * same criterion as the main one. Without a bound, with the
         * destination down this queue grows without limit in the broker and
         * the RabbitMQ disk alarm ends up blocking the relay's publications:
         * the lack of a limit on an internal queue becomes the outage of the
         * whole broker. With {@code reject-publish}, the overflow is visible
         * instead of silent.
         */
        @Bean
        public Queue reservationEventsRetryQueue() {
            return QueueBuilder.durable(MessagingTopology.RETRY_QUEUE)
                    .ttl((int) properties.maxRetryDelay().toMillis())
                    .deadLetterExchange(MessagingTopology.REQUEUE_EXCHANGE)
                    .maxLength(properties.retryQueueMaxLength())
                    .overflow(QueueBuilder.Overflow.rejectPublish)
                    .build();
        }

        /** Dead letter of the consumer: durable and without a TTL. Alerts with depth &gt; 0. */
        @Bean
        public Queue reservationEventsDlq() {
            return QueueBuilder.durable(MessagingTopology.DLQ).build();
        }

        @Bean
        public FanoutExchange retryExchange() {
            return new FanoutExchange(MessagingTopology.RETRY_EXCHANGE, true, false);
        }

        @Bean
        public FanoutExchange requeueExchange() {
            return new FanoutExchange(MessagingTopology.REQUEUE_EXCHANGE, true, false);
        }

        @Bean
        public FanoutExchange dlqExchange() {
            return new FanoutExchange(MessagingTopology.DLQ_EXCHANGE, true, false);
        }

        /**
         * {@code reservation.*} and never {@code reservation.#}: {@code *}
         * matches exactly one word, so a future major version
         * ({@code reservation.created.v2}) does not reach this consumer. With
         * {@code #} it would receive v1 and v2 and duplicate everything.
         */
        @Bean
        public Binding reservationEventsBinding(TopicExchange reservationEventsExchange) {
            return BindingBuilder.bind(reservationEventsQueue())
                    .to(reservationEventsExchange)
                    .with(MessagingTopology.CONSUMER_BINDING);
        }

        @Bean
        public Binding retryBinding() {
            return BindingBuilder.bind(reservationEventsRetryQueue()).to(retryExchange());
        }

        /** Second binding of the main queue: the ones that waited come back through here. */
        @Bean
        public Binding requeueBinding() {
            return BindingBuilder.bind(reservationEventsQueue()).to(requeueExchange());
        }

        @Bean
        public Binding dlqBinding() {
            return BindingBuilder.bind(reservationEventsDlq()).to(dlqExchange());
        }
    }

    // -----------------------------------------------------------------
    // Consumer
    // -----------------------------------------------------------------

    /**
     * Dedicated connection for the consuming side.
     *
     * <p>It is not gratuitous duplication: <b>confirms and channel
     * transactions are incompatible on the same channel</b>. The broker
     * refuses to switch from {@code tx} to {@code confirm} with a
     * {@code PRECONDITION_FAILED}, and both things are really needed: the
     * publisher cannot mark {@code DISPATCHED} without the broker's ack, and
     * the consumer cannot requeue and acknowledge in two separate operations
     * without opening the window in which the message multiplies.
     *
     * <p>The underlying network connection is reused: what changes is the
     * channel configuration.
     *
     * <p>{@code defaultCandidate = false} so that this bean does not compete
     * with the autoconfigured one in injections by type: it is always
     * requested by name, which makes explicit which of the two each piece
     * uses.
     */
    @Bean(defaultCandidate = false)
    public CachingConnectionFactory consumerConnectionFactory(CachingConnectionFactory rabbitConnectionFactory) {
        CachingConnectionFactory consumer =
                new CachingConnectionFactory(rabbitConnectionFactory.getRabbitConnectionFactory());
        consumer.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.NONE);
        consumer.setPublisherReturns(false);
        consumer.setConnectionNameStrategy(factory -> "reservations-consumer");
        return consumer;
    }

    /**
     * Transacted template for the consuming side.
     *
     * <p>The listener uses it to requeue and to send to the DLQ. It shares the
     * container's connection, which is what makes its publication go into the
     * <b>same channel transaction</b> as the {@code ack} of the original
     * message.
     */
    @Bean(defaultCandidate = false)
    public RabbitTemplate consumerRabbitTemplate(
            @Qualifier("consumerConnectionFactory") CachingConnectionFactory consumerConnectionFactory) {
        RabbitTemplate template = new RabbitTemplate(consumerConnectionFactory);
        template.setChannelTransacted(true);
        return template;
    }

    /**
     * Template for the consuming side <b>without</b> a transaction, to inspect
     * the dead letter.
     *
     * <p>It exists because {@code basic.nack} is not transactional in
     * RabbitMQ: if the peek's requeue happened inside a {@code tx.commit} it
     * would be discarded, and looking at the dead letter would empty it.
     */
    @Bean(defaultCandidate = false)
    public RabbitTemplate dlqInspectionRabbitTemplate(
            @Qualifier("consumerConnectionFactory") CachingConnectionFactory consumerConnectionFactory) {
        return new RabbitTemplate(consumerConnectionFactory);
    }

    /**
     * Consumer container, with a <b>transacted channel</b>.
     *
     * <p>It is not an optimization: it fixes a concrete window. The consumer,
     * when it fails transiently, publishes the message to the waiting queue
     * and acknowledges the original. With two separate operations, a crash in
     * between leaves the message in the waiting queue <em>and</em>
     * unacknowledged, so the queue delivers it again and the message
     * multiplies on every round. With the channel transaction, publication and
     * acknowledgment are committed together in the broker.
     *
     * <p><b>No {@code transactionManager}</b>, and it is deliberate. Tying the
     * database transaction to the channel one looks tidier and breaks error
     * handling: the use case is {@code @Transactional}, so an exception from
     * it would mark the container transaction as <em>rollback-only</em> and
     * the later commit would fail, right on the path where the listener has
     * already decided to send the message to the DLQ. Without it, the order is
     * the right one: the database commits first (when the use case returns)
     * and the channel afterwards (when the listener returns). They are not
     * atomic with each other, and they do not need to be: a crash between the
     * two commits produces a redelivery, and deduplication absorbs the
     * redelivery.
     *
     * <p>{@code prefetch=1}: the consumer processes one notification at a
     * time. With the volume of a reservation operation there is nothing to
     * gain by parallelizing, and as a bonus it keeps the <em>best effort</em>
     * order that a larger prefetch would break.
     *
     * <p>{@code defaultRequeueRejected=false}: if an exception escaped the
     * listener, the message does not go back to the queue hot. The
     * destination is decided explicitly in the listener.
     */
    @Bean
    public SimpleRabbitListenerContainerFactory rabbitListenerContainerFactory(
            @Qualifier("consumerConnectionFactory") CachingConnectionFactory consumerConnectionFactory) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(consumerConnectionFactory);
        factory.setChannelTransacted(true);
        factory.setPrefetchCount(1);
        factory.setDefaultRequeueRejected(false);
        // Lazy startup: without the queue declared (or without a broker) the
        // container retries instead of preventing startup.
        factory.setMissingQueuesFatal(false);
        return factory;
    }

    /**
     * Reference consumer of this repository.
     *
     * <p>In production the consumer is the notification service, which owns
     * it: ours exists so that the circuit can be started and tested end to
     * end here, and that is why it is behind its own flag.
     *
     * <p>It requires <b>both</b> flags, and the first one is not redundant:
     * with messaging off (which is the documented switch to start without a
     * broker) an enabled consumer still opens its container and keeps retrying
     * the connection against a broker that is not there, filling the log with
     * "Connection refused" and "Failed to check/redeclare queue". That is
     * exactly the noise that switch has to avoid.
     */
    @Bean
    @ConditionalOnProperty(
            name = {"reservations.messaging.enabled", "reservations.messaging.consumer-enabled"},
            havingValue = "true")
    public ReservationEventListener reservationEventListener(
            ProcessReservationEventUseCase processEvent,
            ObjectMapper objectMapper,
            @Qualifier("consumerRabbitTemplate") RabbitTemplate rabbitTemplate,
            MessagingProperties properties,
            MeterRegistry registry) {
        log.info(
                "Messaging: reference consumer started on '{}' ({} rounds, backoff from {} ms to {} ms)",
                MessagingTopology.CONSUMER_QUEUE,
                properties.maxRetryRounds(),
                properties.retryDelay().toMillis(),
                properties.maxRetryDelay().toMillis());
        return new ReservationEventListener(
                processEvent,
                new InboundEnvelopeParser(objectMapper),
                rabbitTemplate,
                properties.maxRetryRounds(),
                properties.retryDelay(),
                properties.maxRetryDelay(),
                registry);
    }

    // -----------------------------------------------------------------
    // Dead letter of the consumer
    // -----------------------------------------------------------------

    /**
     * The peek and the replay move messages between queues, so they run on the
     * transacted template of the consuming side: either the message moved or
     * it is still where it was, never in both queues or in neither.
     */
    @Bean
    @ConditionalOnProperty(name = "reservations.messaging.enabled", havingValue = "true", matchIfMissing = true)
    public DeadLetterQueue rabbitDeadLetterQueue(
            @Qualifier("consumerRabbitTemplate") RabbitTemplate consumerRabbitTemplate,
            @Qualifier("dlqInspectionRabbitTemplate") RabbitTemplate dlqInspectionRabbitTemplate,
            RabbitAdmin rabbitAdmin) {
        return new RabbitDeadLetterQueue(consumerRabbitTemplate, dlqInspectionRabbitTemplate, rabbitAdmin);
    }

    @Bean
    @ConditionalOnProperty(name = "reservations.messaging.enabled", havingValue = "false")
    public DeadLetterQueue unavailableDeadLetterQueue() {
        return new UnavailableDeadLetterQueue();
    }
}
