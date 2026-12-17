package com.enterprisesupport.knowledge.infrastructure.cache;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

@Service
public class MultiLevelCacheService {

    public static final String INVALIDATION_CHANNEL = "knowledge:cache:invalidate";
    static final String EPOCH_PREFIX = "cache:epoch:";
    private static final long EPOCH_TTL_MS = Duration.ofMinutes(30).toMillis();
    private static final String NULL = "__NULL__";
    private static final Object EMPTY = new Object();

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> READ_WITH_EPOCH_SCRIPT = new DefaultRedisScript<>(
            "local val = redis.call('GET', KEYS[1])\n"
                    + "local epoch = redis.call('GET', KEYS[2])\n"
                    + "if not epoch then epoch = '0' end\n"
                    + "if val then return {'1', val, epoch} else return {'0', '', epoch} end",
            List.class);

    private static final DefaultRedisScript<Long> CAS_WRITE_SCRIPT = new DefaultRedisScript<>(
            "local cur = redis.call('GET', KEYS[2])\n"
                    + "if not cur then cur = '0' end\n"
                    + "if cur ~= ARGV[1] then return 0 end\n"
                    + "redis.call('PSETEX', KEYS[1], tonumber(ARGV[3]), ARGV[2])\n"
                    + "return 1",
            Long.class);

    private static final DefaultRedisScript<Long> EVICT_WITH_EPOCH_SCRIPT = new DefaultRedisScript<>(
            "local epoch = redis.call('INCR', KEYS[2])\n"
                    + "redis.call('PEXPIRE', KEYS[2], tonumber(ARGV[1]))\n"
                    + "redis.call('DEL', KEYS[1])\n"
                    + "redis.call('PUBLISH', ARGV[2], ARGV[3])\n"
                    + "return epoch",
            Long.class);

    private final Cache<String, Object> l1 = Caffeine.newBuilder()
            .maximumSize(2000)
            .expireAfterWrite(Duration.ofSeconds(15))
            .recordStats()
            .build();
    private final ConcurrentHashMap<String, CompletableFuture<Object>> flights = new ConcurrentHashMap<>();
    private final Object[] locks = IntStream.range(0, 256).mapToObj(i -> new Object()).toArray();
    private final AtomicLong[] localGenerations = IntStream.range(0, 256)
            .mapToObj(i -> new AtomicLong())
            .toArray(AtomicLong[]::new);

    private final StringRedisTemplate redis;
    private final ObjectMapper json;
    private final boolean singleFlightEnabled;

    @Autowired
    public MultiLevelCacheService(StringRedisTemplate redis, ObjectMapper json) {
        this(redis, json, true);
    }

    MultiLevelCacheService(StringRedisTemplate redis, ObjectMapper json, boolean singleFlightEnabled) {
        this.redis = redis;
        this.json = json;
        this.singleFlightEnabled = singleFlightEnabled;
    }

    private int stripe(String key) {
        return (key.hashCode() & 0x7fffffff) % locks.length;
    }

    private Object lock(String key) {
        return locks[stripe(key)];
    }

    private AtomicLong localGen(String key) {
        return localGenerations[stripe(key)];
    }

    private boolean useAtomicRedis() {
        return redis != null && redis.getConnectionFactory() != null;
    }

    public <T> T getOrLoad(String namespace, String key, Class<T> type, Duration l2Ttl, Supplier<T> loader) {
        String cacheKey = namespace + ":" + key;
        Object cached = l1.getIfPresent(cacheKey);
        if (cached != null) {
            return unwrap(cached, type);
        }

        if (!singleFlightEnabled) {
            return unwrap(loadValue(cacheKey, type, l2Ttl, loader), type);
        }

        CompletableFuture<Object> mine = new CompletableFuture<>();
        CompletableFuture<Object> existing = flights.putIfAbsent(cacheKey, mine);
        if (existing != null) {
            return unwrap(existing.join(), type);
        }

        try {
            Object value = loadValue(cacheKey, type, l2Ttl, loader);
            mine.complete(value);
            return unwrap(value, type);
        } catch (Throwable ex) {
            mine.completeExceptionally(ex);
            if (ex instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (ex instanceof Error error) {
                throw error;
            }
            throw new CompletionException(ex);
        } finally {
            flights.remove(cacheKey, mine);
        }
    }

    private <T> Object loadValue(String cacheKey, Class<T> type, Duration l2Ttl, Supplier<T> loader) {
        long startLocalGen = localGen(cacheKey).get();
        Object cached = l1.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;
        }

        String epochKey = EPOCH_PREFIX + cacheKey;
        String expectedEpoch = "0";
        String raw = null;
        boolean redisAvailable = true;

        try {
            if (useAtomicRedis()) {
                List<?> res = redis.execute(READ_WITH_EPOCH_SCRIPT, List.of(cacheKey, epochKey));
                if (res != null && res.size() >= 3) {
                    if ("1".equals(String.valueOf(res.get(0)))) {
                        raw = String.valueOf(res.get(1));
                    }
                    expectedEpoch = String.valueOf(res.get(2));
                }
            } else if (redis != null) {
                raw = redis.opsForValue().get(cacheKey);
            }
        } catch (Exception ignored) {
            redisAvailable = false;
        }

        if (raw != null) {
            try {
                Object value = NULL.equals(raw) ? EMPTY : json.readValue(raw, type);
                putL1IfFresh(cacheKey, value, startLocalGen);
                return value;
            } catch (Exception ignored) {
                // Corrupt or incompatible L2 payload: fall through to origin loader.
            }
        }

        T loaded = loader.get();
        Object value = loaded == null ? EMPTY : loaded;

        boolean allowBackfill = localGen(cacheKey).get() == startLocalGen;
        if (allowBackfill && redisAvailable && redis != null) {
            try {
                Duration ttl = loaded == null
                        ? Duration.ofSeconds(5)
                        : Duration.ofMillis(Math.max(1L,
                                (long) (l2Ttl.toMillis() * ThreadLocalRandom.current().nextDouble(0.9, 1.1))));
                String payload = loaded == null ? NULL : json.writeValueAsString(loaded);
                if (useAtomicRedis()) {
                    Long written = redis.execute(
                            CAS_WRITE_SCRIPT,
                            List.of(cacheKey, epochKey),
                            expectedEpoch,
                            payload,
                            String.valueOf(ttl.toMillis()));
                    if (written == null || written == 0L) {
                        allowBackfill = false;
                    }
                } else {
                    redis.opsForValue().set(cacheKey, payload, ttl);
                }
            } catch (Exception ignored) {
                // Redis is optional; degrade gracefully without failing the read.
            }
        }

        if (allowBackfill) {
            putL1IfFresh(cacheKey, value, startLocalGen);
        }
        return value;
    }

    private void putL1IfFresh(String cacheKey, Object value, long startLocalGen) {
        synchronized (lock(cacheKey)) {
            if (localGen(cacheKey).get() == startLocalGen) {
                l1.put(cacheKey, value);
            }
        }
    }

    private <T> T unwrap(Object value, Class<T> type) {
        return value == EMPTY ? null : type.cast(value);
    }

    public void evictLocal(String fullKey) {
        synchronized (lock(fullKey)) {
            localGen(fullKey).incrementAndGet();
            l1.invalidate(fullKey);
            flights.remove(fullKey);
        }
    }

    public void evict(String namespace, String key) {
        String cacheKey = namespace + ":" + key;
        synchronized (lock(cacheKey)) {
            localGen(cacheKey).incrementAndGet();
            l1.invalidate(cacheKey);
            flights.remove(cacheKey);
        }
        if (redis == null) {
            return;
        }
        try {
            if (useAtomicRedis()) {
                redis.execute(
                        EVICT_WITH_EPOCH_SCRIPT,
                        List.of(cacheKey, EPOCH_PREFIX + cacheKey),
                        String.valueOf(EPOCH_TTL_MS),
                        INVALIDATION_CHANNEL,
                        cacheKey);
            } else {
                redis.delete(cacheKey);
                redis.convertAndSend(INVALIDATION_CHANNEL, cacheKey);
            }
        } catch (Exception ignored) {
            // Redis is optional.
        }
    }

    public Map<String, Number> stats() {
        var s = l1.stats();
        return Map.of(
                "hitRate", s.hitRate(),
                "hitCount", s.hitCount(),
                "missCount", s.missCount(),
                "evictionCount", s.evictionCount());
    }
}
