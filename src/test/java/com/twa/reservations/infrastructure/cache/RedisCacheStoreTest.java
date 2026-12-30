package com.twa.reservations.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

/**
 * The Redis store after its degradation policy was taken out.
 *
 * <p>The three tests that checked "degrades to a miss" flipped their sign, and
 * the change is the fix for a finding, not a regression. While this class
 * swallowed the errors, the circuit on top of it saw 100% of the calls as
 * successful: with a hard Redis outage (connection refused, which answers
 * fast) a call was neither a counted failure nor a slow call, so the circuit
 * stayed {@code CLOSED} forever while every operation kept paying for the
 * round trip.
 *
 * <p>Now this class rethrows and the degradation is applied by
 * {@link CircuitBreakingCacheStore}, which is the one that needs to see the
 * failure to count it. The "a cache outage does not take the service down"
 * contract was not lost: it moved, and {@code CircuitBreakingCacheStoreTest}
 * checks it there.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("RedisCacheStore")
class RedisCacheStoreTest {

    private static final Duration TTL = Duration.ofMinutes(1);

    @Mock
    private StringRedisTemplate redis;

    @Mock
    private ValueOperations<String, String> values;

    private RedisCacheStore store;

    @BeforeEach
    void setUp() {
        store = new RedisCacheStore(redis);
    }

    @Test
    @DisplayName("reads and writes with the requested TTL")
    void readsAndWrites() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("k")).thenReturn("v");

        assertThat(store.get("k")).contains("v");

        store.put("k", "v", TTL);
        verify(values).set("k", "v", TTL);
    }

    @Test
    @DisplayName("a missing key is a miss, not a null that breaks the caller")
    void missingKeyIsEmpty() {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get("k")).thenReturn(null);

        assertThat(store.get("k")).isEmpty();
    }

    @Test
    @DisplayName("reads several keys with a single MGET: eleven cities are one wait, not eleven")
    void readsManyKeysInOneRoundTrip() {
        when(redis.opsForValue()).thenReturn(values);
        List<String> keys = List.of("a", "b", "c");
        when(values.multiGet(keys)).thenReturn(Arrays.asList("1", null, "3"));

        assertThat(store.getAll(keys)).containsExactly(java.util.Map.entry("a", "1"), java.util.Map.entry("c", "3"));
        verify(values).multiGet(keys);
    }

    @Test
    @DisplayName("rethrows if Redis does not answer on read: the circuit above decides what to do")
    void rethrowsOnReadFailure() {
        when(redis.opsForValue()).thenThrow(new RedisConnectionFailureException("Redis down"));

        assertThatThrownBy(() -> store.get("k")).isInstanceOf(RedisConnectionFailureException.class);
    }

    @Test
    @DisplayName("rethrows if Redis does not answer on write")
    void rethrowsOnWriteFailure() {
        when(redis.opsForValue()).thenReturn(values);
        doThrow(new QueryTimeoutException("timeout")).when(values).set(anyString(), anyString(), any(Duration.class));

        assertThatThrownBy(() -> store.put("k", "v", TTL)).isInstanceOf(QueryTimeoutException.class);
    }

    @Test
    @DisplayName("rethrows if Redis does not answer on invalidation")
    void rethrowsOnEvictFailure() {
        when(redis.delete(anyString())).thenThrow(new RedisConnectionFailureException("Redis down"));

        assertThatThrownBy(() -> store.evict("k")).isInstanceOf(RedisConnectionFailureException.class);
    }

    @Test
    @DisplayName("does not store with a non-positive TTL: it would be an entry that never expires")
    void ignoresNonPositiveTtl() {
        store.put("k", "v", Duration.ZERO);
        store.put("k", "v", null);

        verify(redis, org.mockito.Mockito.never()).opsForValue();
    }

    @Test
    @DisplayName("does not report the size: a DBSIZE counts keys from every use")
    void doesNotReportSize() {
        assertThat(store.estimatedSize()).isEmpty();
    }
}
