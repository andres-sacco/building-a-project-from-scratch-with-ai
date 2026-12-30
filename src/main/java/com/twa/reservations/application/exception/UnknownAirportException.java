package com.twa.reservations.application.exception;

import com.twa.reservations.domain.model.AirportCode;
import java.util.List;
import java.util.stream.Collectors;

/**
 * One or more cities in the itinerary do not exist in the catalog.
 *
 * <p>It reports all the unknown codes together: if the client got both the
 * origin and the destination wrong, it learns about both in a single response
 * instead of fixing them one at a time.
 *
 * <p>The name of the class (and the {@code UNKNOWN_AIRPORT} code of the
 * contract) date from when the master data was about airports. What is
 * validated today is cities; renaming them is a breaking API change and is
 * decided separately.
 */
public class UnknownAirportException extends ApplicationException {

    private final List<AirportCode> unknownCodes;

    public UnknownAirportException(List<AirportCode> unknownCodes) {
        super("The following cities do not exist in the catalog: %s"
                .formatted(unknownCodes.stream().map(AirportCode::value).collect(Collectors.joining(", "))));
        this.unknownCodes = List.copyOf(unknownCodes);
    }

    public List<AirportCode> unknownCodes() {
        return unknownCodes;
    }
}
