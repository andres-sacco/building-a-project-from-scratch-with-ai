package com.twa.reservations.application.service;

import com.twa.reservations.application.port.in.ItineraryData;
import com.twa.reservations.application.port.in.PassengerData;
import com.twa.reservations.application.port.in.SegmentData;
import com.twa.reservations.domain.access.Actor;
import com.twa.reservations.domain.model.AirportCode;
import com.twa.reservations.domain.model.Itinerary;
import com.twa.reservations.domain.model.Money;
import com.twa.reservations.domain.model.Passenger;
import com.twa.reservations.domain.model.Segment;
import com.twa.reservations.domain.model.User;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Translates the input data of the use cases into domain value objects.
 *
 * <p>It is kept apart from the services because creation and modification
 * need exactly the same translation: it is the only place where it is decided
 * how an {@link ItineraryData} becomes an {@link Itinerary}, with all the
 * domain validations firing along the way.
 *
 * <p>The objects it produces have no id: they are candidates to persist. The
 * persistence adapter takes care of reusing the rows that already exist.
 */
@Component
public class ItineraryAssembler {

    public Itinerary toItinerary(ItineraryData data) {
        Objects.requireNonNull(data, "The itinerary data is required");

        List<Segment> segments =
                data.segments().stream().map(ItineraryAssembler::toSegment).toList();

        return Itinerary.newItinerary(new Money(data.price(), data.currency()), segments);
    }

    /**
     * User candidate, still without an id.
     *
     * <p>{@code registeredAt} is decided by the use case from the injected
     * clock, not by the client: it is system data. If the user already exists,
     * the outbound adapter keeps the one it had.
     */
    /**
     * Builds the user from the requester's identity.
     *
     * <p>It used to take a {@code UserData} from the request body. Now the only
     * possible source is the token: the email, the first name and the last name
     * are the ones the issuer asserted, not the ones the client wrote.
     */
    public User toUser(Actor actor, Instant now) {
        Objects.requireNonNull(actor, "The requester is required");
        return User.newUser(actor.email(), actor.firstName(), actor.lastName(), now);
    }

    public List<Passenger> toPassengers(List<PassengerData> data) {
        Objects.requireNonNull(data, "The passengers data is required");

        return data.stream().map(ItineraryAssembler::toPassenger).toList();
    }

    private static Segment toSegment(SegmentData data) {
        Objects.requireNonNull(data, "The segment data is required");
        return Segment.newSegment(
                AirportCode.of(data.originAirportCode()),
                AirportCode.of(data.destinationAirportCode()),
                data.airline(),
                data.departureAt());
    }

    private static Passenger toPassenger(PassengerData data) {
        Objects.requireNonNull(data, "The passenger data is required");
        return Passenger.newPassenger(data.firstName(), data.lastName(), data.birthDate(), data.documentNumber());
    }
}
