package com.twa.reservations.domain.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.twa.reservations.domain.exception.InvalidSegmentException;
import com.twa.reservations.support.TestFixtures;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;

@DisplayName("Segment")
class SegmentTest {

    @Test
    @DisplayName("a new segment has no id")
    void newSegmentHasNoId() {
        assertThat(TestFixtures.directSegment().id()).isEmpty();
    }

    @Test
    @DisplayName("a persisted segment keeps its id")
    void existingSegmentKeepsId() {
        Segment segment = TestFixtures.existingSegment(7L, TestFixtures.EZE, TestFixtures.SCL, TestFixtures.DEPARTURE);

        assertThat(segment.id()).contains(SegmentId.of(7L));
    }

    @Test
    @DisplayName("normalizes the airline to uppercase without extra spaces")
    void normalizesAirline() {
        Segment segment = Segment.newSegment(TestFixtures.EZE, TestFixtures.SCL, "  latam  ", TestFixtures.DEPARTURE);

        assertThat(segment.airline()).isEqualTo("LATAM");
    }

    @Test
    @DisplayName("rejects equal origin and destination")
    void rejectsSameOriginAndDestination() {
        assertThatThrownBy(() -> Segment.newSegment(
                        TestFixtures.EZE, TestFixtures.EZE, TestFixtures.AIRLINE, TestFixtures.DEPARTURE))
                .isInstanceOf(InvalidSegmentException.class)
                .hasMessageContaining("same airport");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @DisplayName("requires an airline")
    void rejectsMissingAirline(String airline) {
        assertThatThrownBy(
                        () -> Segment.newSegment(TestFixtures.EZE, TestFixtures.SCL, airline, TestFixtures.DEPARTURE))
                .isInstanceOf(InvalidSegmentException.class)
                .hasMessageContaining("airline is required");
    }

    @Test
    @DisplayName("rejects an airline longer than the column")
    void rejectsTooLongAirline() {
        assertThatThrownBy(() ->
                        Segment.newSegment(TestFixtures.EZE, TestFixtures.SCL, "A".repeat(51), TestFixtures.DEPARTURE))
                .isInstanceOf(InvalidSegmentException.class)
                .hasMessageContaining("50 characters");
    }

    @Test
    @DisplayName("requires origin, destination, date, and an explicit id")
    void rejectsNulls() {
        assertThatNullPointerException()
                .isThrownBy(
                        () -> Segment.newSegment(null, TestFixtures.SCL, TestFixtures.AIRLINE, TestFixtures.DEPARTURE));
        assertThatNullPointerException()
                .isThrownBy(
                        () -> Segment.newSegment(TestFixtures.EZE, null, TestFixtures.AIRLINE, TestFixtures.DEPARTURE));
        assertThatNullPointerException()
                .isThrownBy(() -> Segment.newSegment(TestFixtures.EZE, TestFixtures.SCL, TestFixtures.AIRLINE, null));
        assertThatNullPointerException()
                .isThrownBy(() -> new Segment(
                        null, TestFixtures.EZE, TestFixtures.SCL, TestFixtures.AIRLINE, TestFixtures.DEPARTURE));
    }

    @Test
    @DisplayName("the natural key is the same as the UNIQUE in the data model")
    void naturalKeyIgnoresId() {
        Segment fresh = TestFixtures.directSegment();
        Segment persisted =
                TestFixtures.existingSegment(7L, TestFixtures.EZE, TestFixtures.SCL, TestFixtures.DEPARTURE);

        assertThat(fresh.naturalKey()).isEqualTo(persisted.naturalKey());
        assertThat(fresh.naturalKey()).contains("EZE", "SCL", TestFixtures.AIRLINE, TestFixtures.DEPARTURE.toString());
    }

    @Test
    @DisplayName("hasDeparted is true from the exact instant of departure")
    void detectsDeparture() {
        Segment segment = TestFixtures.directSegment();

        assertThat(segment.hasDeparted(TestFixtures.NOW)).isFalse();
        assertThat(segment.hasDeparted(TestFixtures.DEPARTURE.minusSeconds(1))).isFalse();
        assertThat(segment.hasDeparted(TestFixtures.DEPARTURE)).isTrue();
        assertThat(segment.hasDeparted(TestFixtures.DEPARTURE.plusSeconds(1))).isTrue();
    }

    @Test
    @DisplayName("two segments with the same data are equal")
    void hasValueEquality() {
        assertThat(TestFixtures.directSegment())
                .isEqualTo(Segment.newSegment(
                        TestFixtures.EZE, TestFixtures.SCL, TestFixtures.AIRLINE, TestFixtures.DEPARTURE));
        assertThat(TestFixtures.directSegment().id()).isEqualTo(Optional.empty());
    }
}
