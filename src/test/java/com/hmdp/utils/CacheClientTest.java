package com.hmdp.utils;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CacheClientTest {
    private static final String PREFIX = "cache:example:";
    private static final String KEY = PREFIX + 1;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final CacheClient cache = new CacheClient(redis, jsonMapper);

    @BeforeEach
    void setUp() {
        when(redis.opsForValue()).thenReturn(values);
    }

    @AfterEach
    void stopBackgroundWorkers() {
        cache.shutdown();
    }

    @Test
    void writesScalarJsonWithRedisTtl() {
        cache.set(KEY, "a string", 5L, TimeUnit.MINUTES);

        verify(values).set(KEY, "\"a string\"", 5L, TimeUnit.MINUTES);
    }

    @Test
    void writesLogicalExpiryAndAnArrayWithoutRedisTtl() {
        cache.setWithLogicalExpire(KEY, new int[] {1, 2}, 1500L, TimeUnit.MILLISECONDS);

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(KEY), json.capture());
        JsonNode cached = jsonMapper.readTree(json.getValue());
        assertThat(cached.get("data").toString()).isEqualTo("[1,2]");
        assertThat(jsonMapper.treeToValue(cached.get("expireTime"), LocalDateTime.class))
                .isAfter(LocalDateTime.now());
    }

    @Test
    void readsAScalarCacheHitWithoutLoadingTheDatabase() {
        when(values.get(KEY)).thenReturn("42");

        assertThat(cache.queryWithPassThrough(PREFIX, 1, Integer.class, id -> {
            throw new AssertionError("The database loader should not run on a cache hit");
        }, 5L, TimeUnit.MINUTES)).isEqualTo(42);
    }

    @Test
    void cachesAMissingValueAndDoesNotReloadItUntilTheMarkerExpires() {
        when(values.get(KEY)).thenReturn(null, "");
        AtomicInteger loads = new AtomicInteger();

        for (int request = 0; request < 2; request++) {
            assertThat(cache.queryWithPassThrough(PREFIX, 1, String.class, id -> {
                loads.incrementAndGet();
                return null;
            }, 5L, TimeUnit.MINUTES)).isNull();
        }

        assertThat(loads.get()).isEqualTo(1);
        verify(values).set(KEY, "", 2L, TimeUnit.MINUTES);
    }

    @Test
    void mutexLoadsTheMissingValueAndWritesItWithRedisTtl() {
        String lockKey = "lock:cache:" + KEY;
        when(values.setIfAbsent(eq(lockKey), anyString(), any(Duration.class))).thenReturn(true);

        assertThat(cache.queryWithMutex(PREFIX, 1, Integer.class, id -> id * 10, 5L, TimeUnit.MINUTES))
                .isEqualTo(10);

        verify(values).set(KEY, "10", 5L, TimeUnit.MINUTES);
        verify(redis).execute(any(), eq(List.of(lockKey)), anyString());
    }

    @Test
    void mutexUsesAValueFilledBeforeLockAcquisitionWithoutLoadingTheDatabase() {
        String lockKey = "lock:cache:" + KEY;
        when(values.get(KEY)).thenReturn(null, "42");
        when(values.setIfAbsent(eq(lockKey), anyString(), any(Duration.class))).thenReturn(true);

        assertThat(cache.queryWithMutex(PREFIX, 1, Integer.class, id -> {
            throw new AssertionError("The cache was already rebuilt before the lock was acquired");
        }, 5L, TimeUnit.MINUTES)).isEqualTo(42);

        verify(redis).execute(any(), eq(List.of(lockKey)), anyString());
    }

    @Test
    void readsUnexpiredLegacyLogicalCacheAsAnArray() {
        long expiresAt = System.currentTimeMillis() + 60_000L;
        when(values.get(KEY)).thenReturn("{\"expireTime\":" + expiresAt + ",\"data\":[1,2]}");

        assertThat(cache.queryWithLogicalExpire(PREFIX, 1, int[].class, id -> {
            throw new AssertionError("The database loader should not run before logical expiry");
        }, 5L, TimeUnit.MINUTES)).containsExactly(1, 2);
    }

    @Test
    void returnsTheOldValueAndRebuildsAnExpiredLogicalEntry() {
        when(values.get(KEY)).thenReturn("{\"expireTime\":\"2000-01-01T00:00:00\",\"data\":\"old\"}");
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        assertThat(cache.queryWithLogicalExpire(PREFIX, 1, String.class, id -> "new", 5L, TimeUnit.MINUTES))
                .isEqualTo("old");

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(values, timeout(2000)).set(eq(KEY), json.capture());
        assertThat(jsonMapper.readTree(json.getValue()).get("data").asString()).isEqualTo("new");
    }

    @Test
    void returnsTheOldValueWhenAnotherRequestHoldsTheRefreshLock() {
        when(values.get(KEY)).thenReturn("{\"expireTime\":\"2000-01-01T00:00:00\",\"data\":\"old\"}");

        assertThat(cache.queryWithLogicalExpire(PREFIX, 1, String.class, id -> {
            throw new AssertionError("Only the lock holder should rebuild the cache");
        }, 5L, TimeUnit.MINUTES)).isEqualTo("old");
    }

    @Test
    void loadsAndInitializesLogicalCacheWhenTheKeyIsMissing() {
        when(values.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);

        assertThat(cache.queryWithLogicalExpire(PREFIX, 1, Integer.class, id -> id * 10, 5L, TimeUnit.MINUTES))
                .isEqualTo(10);

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(values).set(eq(KEY), json.capture());
        assertThat(jsonMapper.readTree(json.getValue()).get("data").asInt()).isEqualTo(10);
    }
}
