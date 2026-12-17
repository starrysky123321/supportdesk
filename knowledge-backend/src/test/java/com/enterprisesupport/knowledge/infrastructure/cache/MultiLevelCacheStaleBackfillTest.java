package com.enterprisesupport.knowledge.infrastructure.cache;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class MultiLevelCacheStaleBackfillTest {

    @Test
    @SuppressWarnings("unchecked")
    void localEvictionDuringInFlightLoadDetachesStaleFlightAndSkipsL1Backfill() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var cache = new MultiLevelCacheService(redis, new ObjectMapper());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<String> dbVal = new AtomicReference<>("ADMIN");

        try {
            Future<String> stale = pool.submit(() -> cache.getOrLoad("rbac", "u1", String.class, Duration.ofMinutes(5), () -> {
                String snap = dbVal.get();
                entered.countDown();
                try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                return snap;
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            // Simulate cross-instance revoke + Pub/Sub evictLocal while stale loader is still blocked
            dbVal.set("USER");
            cache.evictLocal("rbac:u1");

            // New request must NOT wait on stale flight and must immediately see USER
            Future<String> fresh = pool.submit(() -> cache.getOrLoad("rbac", "u1", String.class, Duration.ofMinutes(5), dbVal::get));
            assertEquals("USER", fresh.get(2, TimeUnit.SECONDS));

            // Now let stale loader finish; it must NOT overwrite L1 with ADMIN
            release.countDown();
            assertEquals("ADMIN", stale.get(5, TimeUnit.SECONDS));
            assertEquals("USER", cache.getOrLoad("rbac", "u1", String.class, Duration.ofMinutes(5), () -> "UNEXPECTED"));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void exceptionInSingleFlightReleasesWaitingCallersAndAllowsRecovery() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        when(redis.opsForValue()).thenThrow(new RuntimeException("redis down"));
        var cache = new MultiLevelCacheService(redis, new ObjectMapper());

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            var futures = new java.util.ArrayList<Future<String>>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> cache.getOrLoad("ns", "k", String.class, Duration.ofMinutes(1), () -> {
                    entered.countDown();
                    try { release.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    throw new IllegalStateException("db error");
                })));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            release.countDown();
            for (var f : futures) {
                assertThrows(ExecutionException.class, () -> f.get(5, TimeUnit.SECONDS));
            }
            assertEquals("ok", cache.getOrLoad("ns", "k", String.class, Duration.ofMinutes(1), () -> "ok"));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }
}
