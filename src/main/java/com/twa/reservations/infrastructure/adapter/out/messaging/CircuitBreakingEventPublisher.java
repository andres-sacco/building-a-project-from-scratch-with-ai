package com.twa.reservations.infrastructure.adapter.out.messaging;

import com.twa.reservations.application.exception.EventPublisherUnavailableException;
import com.twa.reservations.application.outbox.OutboxMessage;
import com.twa.reservations.application.port.out.EventPublisherPort;
import com.twa.reservations.infrastructure.resilience.Circuit;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import java.util.Objects;

/**
 * The broker circuit.
 *
 * <p>This circuit <strong>does not protect latency</strong>: nobody is waiting
 * for a publication, the user already got their reservation. It protects the
 * message's <em>retry budget</em>, which is what separates "the notification
 * arrived late" from "the notification has to be resent by hand".
 *
 * <p>Without a circuit, with the broker down every relay tick claims a batch,
 * each message pays the {@code connection-timeout} plus the
 * {@code confirm-timeout} and <strong>spends one of its attempts</strong>. A
 * twenty-minute outage uses up the limit of messages whose failure was 100 %
 * recoverable and sends them to the producer dead letter, where someone has to
 * drain them by hand.
 *
 * <p>With the circuit, that attempt is not spent: the rejection comes out as
 * {@link EventPublisherUnavailableException}, which the dispatcher tells apart
 * from a publishing failure and handles with {@code release} instead of
 * {@code markFailed}. The message stays exactly where it was.
 *
 * <p>A message returned for lack of a binding ({@code EventRoutingException})
 * goes through here without counting: it is our own topology error, and opening
 * the circuit over an orphan routing key would stop the delivery of all the
 * other events. That decision lives in the failure classifier, not in this
 * class.
 */
public class CircuitBreakingEventPublisher implements EventPublisherPort {

    private final EventPublisherPort delegate;
    private final Circuit circuit;

    public CircuitBreakingEventPublisher(EventPublisherPort delegate, Circuit circuit) {
        this.delegate = Objects.requireNonNull(delegate, "Delegate is required");
        this.circuit = Objects.requireNonNull(circuit, "Circuit is required");
    }

    @Override
    public void publish(OutboxMessage message) {
        try {
            circuit.execute(() -> {
                delegate.publish(message);
                return null;
            });
        } catch (CallNotPermittedException e) {
            throw new EventPublisherUnavailableException(
                    "The broker circuit is open: did not try to publish %s".formatted(message.id()), e);
        }
    }
}
