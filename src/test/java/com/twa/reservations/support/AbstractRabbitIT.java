package com.twa.reservations.support;

import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Base for the integration tests that need a real broker.
 *
 * <p>With real RabbitMQ and not a test double, because what has to be
 * validated is exactly what a double cannot reproduce: the <em>publisher
 * confirms</em>, {@code mandatory} on an exchange without bindings, the TTL of
 * the wait queue that returns the message through its DLX and the
 * {@code x-delivery-limit} of the quorum queue. With a mock, these tests would
 * pass without testing any of that.
 *
 * <p>It extends {@link AbstractPostgresIT} and <b>turns messaging on</b>: that
 * class runs without a broker on purpose (it is the one that verifies the
 * application starts without it), and here that decision is reversed only for
 * these tests.
 *
 * <p>The container starts once for all of them: starting one per class would
 * multiply the build time without adding isolation, because the queues are
 * purged in each test.
 *
 * <h2>A single live consumer at a time</h2>
 * {@code @DirtiesContext} is not a generic precaution, it solves a concrete
 * problem: each class that uses {@code @MockitoSpyBean} or
 * {@code @AutoConfigureMockMvc} has its <b>own</b> context, and Spring keeps
 * them cached when the class ends. With two live contexts there are two
 * listener containers bound to the same queue, so the messages of one class
 * are eaten by the consumer of the other (which may also be using a double
 * that fails on purpose) and the tests become flaky depending on the execution
 * order. By closing the context when each class ends, there is never more than
 * one consumer listening.
 *
 * <p>The properties go in {@code @TestPropertySource} and <b>not</b> in another
 * {@code @SpringBootTest}: a second {@code @SpringBootTest} in the subclass
 * replaces the parent's instead of adding to it, and the ones that keep the
 * build from depending on external services (the catalog stub, the in-memory
 * cache, the development tokens) would be lost.
 */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestPropertySource(
        properties = {
            "reservations.messaging.enabled=true",
            // Declares the consumer queues: without this there is no full circuit
            // to test. It is the same flag the local profile turns on.
            "reservations.messaging.declare-consumer-topology=true",
            "reservations.messaging.consumer-enabled=true",
            // Short retry: the test cannot wait the 30 s of production, and what
            // is being tested is the mechanism, not the value.
            "reservations.messaging.retry-delay=1s",
            // Ceiling equal to the first step: the consumer backoff is
            // exponential with jitter, and what is tested here is the retry and
            // dead-letter mechanism, not the progression (which has its own unit
            // test). Without this, two rounds would take three seconds instead
            // of one and the tests would become slow without verifying anything
            // new.
            "reservations.messaging.max-retry-delay=1s",
            "reservations.messaging.max-retry-rounds=2"
        })
public abstract class AbstractRabbitIT extends AbstractPostgresIT {

    private static final RabbitMQContainer RABBIT =
            new RabbitMQContainer(DockerImageName.parse("rabbitmq:4-management-alpine"));

    static {
        RABBIT.start();
    }

    @DynamicPropertySource
    static void rabbitProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.rabbitmq.host", RABBIT::getHost);
        registry.add("spring.rabbitmq.port", RABBIT::getAmqpPort);
        registry.add("spring.rabbitmq.username", RABBIT::getAdminUsername);
        registry.add("spring.rabbitmq.password", RABBIT::getAdminPassword);
    }
}
