package com.twa.reservations.application.port.in;

/**
 * Inbound port: apply a reservation fact received through messaging.
 *
 * <p>It is a use case of its own, triggered by the system and not by a user,
 * and it exists so that the broker consumer has no logic: the inbound adapter
 * parses, delegates here and decides what to do with the message based on the
 * result. Changing the transport (another broker, a webhook, a recovery job)
 * does not touch this logic or its tests.
 */
public interface ProcessReservationEventUseCase {

    /**
     * Applies the fact if it was not applied yet.
     *
     * <p>Idempotent by contract: invoking it twice with the same
     * {@code messageId} leaves exactly the same state and produces a single
     * effect.
     *
     * @throws com.twa.reservations.application.exception.UnprocessableEventException
     *         if the message cannot be applied and retrying it will not change that
     */
    EventProcessingOutcome process(InboundEvent event);
}
