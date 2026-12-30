package com.twa.reservations.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.twa.reservations.application.exception.UnknownAirportException;
import com.twa.reservations.application.port.out.AirportCatalogPort;
import com.twa.reservations.domain.model.AirportCode;
import com.twa.reservations.support.TestFixtures;
import java.util.Collection;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

/**
 * The validator after the change in the port's signature.
 *
 * <p>The tests that checked "queries each airport only once" were rewritten:
 * with the port asking one code at a time, that was checked by counting
 * invocations; now it is checked by looking at the set that is sent, which is
 * a more direct assertion about the same thing. And the one that really
 * matters under the new scheme was added: that there is <strong>a
 * single</strong> call to the port per itinerary, which is what enables the
 * parallelism and the budget.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AirportExistenceValidator")
class AirportExistenceValidatorTest {

    @Mock
    private AirportCatalogPort airportCatalog;

    private AirportExistenceValidator validator;

    @BeforeEach
    void setUp() {
        validator = new AirportExistenceValidator(airportCatalog);
    }

    @Test
    @DisplayName("does nothing if every airport exists")
    void passesWhenEveryAirportExists() {
        when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of());

        assertThatCode(() -> validator.validate(TestFixtures.newItinerary())).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("also validates the connection airports, in a single query")
    void validatesConnectionAirportsInOneCall() {
        when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of());

        validator.validate(TestFixtures.connectingItinerary());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<AirportCode>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(airportCatalog, times(1)).unknown(captor.capture());
        assertThat(captor.getValue())
                .as("the whole itinerary goes in a single query: that is what allows resolving it in parallel")
                .containsExactlyInAnyOrder(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.MAD);
    }

    @Test
    @DisplayName("asks for each airport only once, even if it appears in two segments")
    void asksForEachAirportOnce() {
        when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of());

        validator.validate(TestFixtures.connectingItinerary());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Collection<AirportCode>> captor = ArgumentCaptor.forClass(Collection.class);
        verify(airportCatalog).unknown(captor.capture());
        // SCL is the destination of the first segment and the origin of the second.
        assertThat(captor.getValue()).hasSize(3);
    }

    @Test
    @DisplayName("reports the airport that does not exist")
    void reportsUnknownAirport() {
        when(airportCatalog.unknown(anyCollection())).thenReturn(Set.of(TestFixtures.SCL));

        assertThatThrownBy(() -> validator.validate(TestFixtures.newItinerary()))
                .isInstanceOf(UnknownAirportException.class)
                .hasMessageContaining("SCL");
    }

    @Test
    @DisplayName("reports all the unknown ones together, so they can be fixed in one go")
    void reportsEveryUnknownAirportAtOnce() {
        when(airportCatalog.unknown(anyCollection()))
                .thenReturn(Set.of(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.MAD));

        assertThatThrownBy(() -> validator.validate(TestFixtures.connectingItinerary()))
                .isInstanceOf(UnknownAirportException.class)
                .hasMessageContaining("EZE")
                .hasMessageContaining("SCL")
                .hasMessageContaining("MAD");
    }

    @Test
    @DisplayName("requires the master data port and the itinerary")
    void rejectsNulls() {
        assertThatNullPointerException().isThrownBy(() -> new AirportExistenceValidator(null));
        assertThatNullPointerException().isThrownBy(() -> validator.validate(null));
    }
}
