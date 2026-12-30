package com.twa.reservations.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.exception.InvalidItineraryException;
import com.twa.reservations.support.TestFixtures;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Itinerary")
class ItineraryTest {

    @Test
    @DisplayName("exposes origin, destination, and departure of the whole trip")
    void exposesTripEndpoints() {
        Itinerary itinerary = TestFixtures.connectingItinerary();

        assertThat(itinerary.origin()).isEqualTo(TestFixtures.EZE);
        assertThat(itinerary.destination()).isEqualTo(TestFixtures.MAD);
        assertThat(itinerary.firstDeparture()).isEqualTo(TestFixtures.DEPARTURE);
        assertThat(itinerary.segments()).hasSize(2);
    }

    @Test
    @DisplayName("returns every airport it touches, including connections")
    void listsEveryAirport() {
        assertThat(TestFixtures.connectingItinerary().airports())
                .containsExactlyInAnyOrder(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.MAD);
    }

    @Test
    @DisplayName("the summary for notifications reflects the trip")
    void buildsSummary() {
        ItinerarySummary summary = TestFixtures.connectingItinerary().summary();

        assertThat(summary.origin()).isEqualTo(TestFixtures.EZE);
        assertThat(summary.destination()).isEqualTo(TestFixtures.MAD);
        assertThat(summary.firstDeparture()).isEqualTo(TestFixtures.DEPARTURE);
        assertThat(summary.segmentCount()).isEqualTo(2);
        assertThat(summary.price()).isEqualTo(TestFixtures.price());
        assertThat(summary.hasConnections()).isTrue();
        assertThat(TestFixtures.newItinerary().summary().hasConnections()).isFalse();
    }

    @Test
    @DisplayName("rejects an itinerary without segments")
    void rejectsEmptyItinerary() {
        assertThatThrownBy(() -> Itinerary.newItinerary(TestFixtures.price(), List.of()))
                .isInstanceOf(InvalidItineraryException.class)
                .hasMessageContaining("at least one segment");
    }

    @Test
    @DisplayName("rejects segments that do not chain")
    void rejectsUnchainedSegments() {
        assertThatThrownBy(() -> Itinerary.newItinerary(
                        TestFixtures.price(),
                        List.of(
                                TestFixtures.newSegment(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.DEPARTURE),
                                TestFixtures.newSegment(
                                        TestFixtures.GRU, TestFixtures.MAD, TestFixtures.CONNECTION_DEPARTURE))))
                .isInstanceOf(InvalidItineraryException.class)
                .hasMessageContaining("do not chain");
    }

    @Test
    @DisplayName("accepts a round trip, which also chains")
    void acceptsRoundTrip() {
        Itinerary roundTrip = Itinerary.newItinerary(
                TestFixtures.price(),
                List.of(
                        TestFixtures.newSegment(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.DEPARTURE),
                        TestFixtures.newSegment(
                                TestFixtures.SCL, TestFixtures.EZE, TestFixtures.DEPARTURE.plus(Duration.ofDays(7)))));

        assertThat(roundTrip.origin()).isEqualTo(TestFixtures.EZE);
        assertThat(roundTrip.destination()).isEqualTo(TestFixtures.EZE);
    }

    @Test
    @DisplayName("rejects segments out of chronological order")
    void rejectsSegmentsOutOfChronologicalOrder() {
        assertThatThrownBy(() -> Itinerary.newItinerary(
                        TestFixtures.price(),
                        List.of(
                                TestFixtures.newSegment(
                                        TestFixtures.EZE, TestFixtures.SCL, TestFixtures.CONNECTION_DEPARTURE),
                                TestFixtures.newSegment(TestFixtures.SCL, TestFixtures.MAD, TestFixtures.DEPARTURE))))
                .isInstanceOf(InvalidItineraryException.class)
                .hasMessageContaining("chronological order");
    }

    @Test
    @DisplayName("rejects the same segment repeated")
    void rejectsDuplicateSegments() {
        assertThatThrownBy(() -> Itinerary.newItinerary(
                        TestFixtures.price(), List.of(TestFixtures.directSegment(), TestFixtures.directSegment())))
                .isInstanceOf(InvalidItineraryException.class)
                .hasMessageContaining("more than once");
    }

    @Test
    @DisplayName("requires price, segments, and an explicit id")
    void rejectsNulls() {
        assertThatNullPointerException()
                .isThrownBy(() -> Itinerary.newItinerary(null, List.of(TestFixtures.directSegment())));
        assertThatNullPointerException().isThrownBy(() -> Itinerary.newItinerary(TestFixtures.price(), null));
        assertThatNullPointerException()
                .isThrownBy(() -> new Itinerary(null, TestFixtures.price(), List.of(TestFixtures.directSegment())));
    }

    @Test
    @DisplayName("hasDeparted looks at the first leg")
    void departureLooksAtTheFirstSegment() {
        Itinerary itinerary = TestFixtures.connectingItinerary();

        assertThat(itinerary.hasDeparted(TestFixtures.NOW)).isFalse();
        assertThat(itinerary.hasDeparted(TestFixtures.DEPARTURE)).isTrue();
        // The first leg has already departed even though the connection is still pending.
        assertThat(itinerary.hasDeparted(TestFixtures.CONNECTION_DEPARTURE.minusSeconds(1)))
                .isTrue();
    }

    @Test
    @DisplayName("the list of segments is immutable from the outside")
    void segmentsAreImmutable() {
        Itinerary itinerary = TestFixtures.newItinerary();

        assertThatThrownBy(() -> itinerary.segments().clear()).isInstanceOf(UnsupportedOperationException.class);
    }
}
