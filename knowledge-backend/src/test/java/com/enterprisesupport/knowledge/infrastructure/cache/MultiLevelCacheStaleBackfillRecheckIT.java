package com.enterprisesupport.knowledge.infrastructure.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.enterprisesupport.knowledge.domain.ticket.model.RagSuggestionStatus;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketPriority;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest
@TestPropertySource(properties = {
        "knowledge.scheduler.enabled=false",
        "knowledge.kafka-enabled=false",
        "knowledge.api-enabled=true",
        "spring.datasource.hikari.maximum-pool-size=32"
})
class MultiLevelCacheStaleBackfillRecheckIT {

    @Autowired SupportTicketMapper ticketMapper;
    @Autowired StringRedisTemplate redis;
    @Autowired RedisConnectionFactory redisConnectionFactory;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper objectMapper;

    private static final String WS_ID = "ws-recheck-cache";

    @BeforeEach
    void setup() {
        jdbc.update("INSERT INTO knowledge_backend.workspaces (id) VALUES (?) ON CONFLICT (id) DO NOTHING", WS_ID);
    }

    private Long insertTicket(String suffix) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var t = new SupportTicketEntity();
        t.setTicketNo("TK-RC-" + suffix + "-" + UUID.randomUUID().toString().substring(0, 8));
        t.setWorkspaceId(WS_ID);
        t.setTitle("Recheck Cache Ticket " + suffix);
        t.setDescription("Matched SingleFlight and stale backfill benchmark payload");
        t.setPriority(TicketPriority.P2_MEDIUM);
        t.setStatus(TicketStatus.OPEN);
        t.setReporterAccountId(UUID.randomUUID());
        t.setRagStatus(RagSuggestionStatus.PENDING);
        t.setSlaDueAt(now.plusHours(24));
        t.setSlaBreached(false);
        t.setVersion(0);
        t.setCreatedAt(now);
        t.setUpdatedAt(now);
        ticketMapper.insert(t);
        return t.getId();
    }

    private static double pct(List<Double> sortedMs, double p) {
        if (sortedMs.isEmpty()) return 0.0;
        int idx = Math.min(sortedMs.size() - 1, Math.max(0, (int) Math.ceil(p * sortedMs.size()) - 1));
        return Math.round(sortedMs.get(idx) * 1000.0) / 1000.0;
    }

    private MultiLevelCacheService newCacheInstance(boolean singleFlightEnabled) throws Exception {
        if (singleFlightEnabled) {
            return new MultiLevelCacheService(redis, objectMapper);
        }
        Constructor<MultiLevelCacheService> ctor = MultiLevelCacheService.class.getDeclaredConstructor(
                StringRedisTemplate.class, ObjectMapper.class, boolean.class);
        ctor.setAccessible(true);
        return ctor.newInstance(redis, objectMapper, false);
    }

    private Map<String, Object> runMatchedSingleFlightArm(
            Long ticketId, boolean singleFlightEnabled, int concurrency, int rounds) throws Exception {
        List<Double> latencies = new ArrayList<>(concurrency * rounds);
        AtomicInteger dbLoads = new AtomicInteger();
        long totalWallNs = 0;

        for (int r = 0; r < rounds; r++) {
            String ns = "matched_sf_" + (singleFlightEnabled ? "on" : "off") + "_r" + r;
            String key = ticketId.toString();
            redis.delete(ns + ":" + key);
            redis.delete("cache:epoch:" + ns + ":" + key);

            MultiLevelCacheService armCache = newCacheInstance(singleFlightEnabled);
            ExecutorService pool = Executors.newFixedThreadPool(concurrency);
            CyclicBarrier barrier = new CyclicBarrier(concurrency);
            List<Double> roundLat = Collections.synchronizedList(new ArrayList<>(concurrency));
            long tStart = System.nanoTime();
            try {
                List<Future<SupportTicketEntity>> futures = new ArrayList<>();
                for (int i = 0; i < concurrency; i++) {
                    futures.add(pool.submit(() -> {
                        barrier.await(15, TimeUnit.SECONDS);
                        long t0 = System.nanoTime();
                        SupportTicketEntity res = armCache.getOrLoad(
                                ns, key, SupportTicketEntity.class, Duration.ofMinutes(2),
                                () -> {
                                    dbLoads.incrementAndGet();
                                    return ticketMapper.selectById(ticketId);
                                });
                        roundLat.add((System.nanoTime() - t0) / 1_000_000.0);
                        return res;
                    }));
                }
                for (Future<SupportTicketEntity> f : futures) {
                    assertNotNull(f.get(30, TimeUnit.SECONDS));
                }
            } finally {
                totalWallNs += (System.nanoTime() - tStart);
                pool.shutdownNow();
            }
            latencies.addAll(roundLat);
        }
        Collections.sort(latencies);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("single_flight_enabled", singleFlightEnabled);
        m.put("cache_layers", "L1_Caffeine+L2_Redis");
        m.put("concurrency", concurrency);
        m.put("rounds", rounds);
        m.put("total_requests", concurrency * rounds);
        m.put("db_origin_loads", dbLoads.get());
        m.put("wall_ms", Math.round((totalWallNs / 1_000_000.0) * 1000.0) / 1000.0);
        m.put("p50_ms", pct(latencies, 0.50));
        m.put("p95_ms", pct(latencies, 0.95));
        m.put("p99_ms", pct(latencies, 0.99));
        return m;
    }

    private Map<String, Object> benchmarkReads(
            String mode, List<Long> ticketIds, int threads, int totalRequests, int rounds, boolean warm) throws Exception {
        List<Double> allLatencies = new ArrayList<>(totalRequests * rounds);
        long totalWallNs = 0;
        AtomicInteger dbLoads = new AtomicInteger();

        for (int r = 0; r < rounds; r++) {
            MultiLevelCacheService localCache = new MultiLevelCacheService(redis, objectMapper);
            String ns = "recheck_bench_" + mode + "_" + (warm ? "warm" : "cold") + "_r" + r;
            for (Long id : ticketIds) {
                redis.delete(ns + ":" + id);
                redis.delete("cache:epoch:" + ns + ":" + id);
            }
            if (warm) {
                for (Long id : ticketIds) {
                    if ("two_level_caffeine_redis".equals(mode)) {
                        localCache.getOrLoad(ns, id.toString(), SupportTicketEntity.class, Duration.ofMinutes(2),
                                () -> ticketMapper.selectById(id));
                    } else if ("redis_only".equals(mode)) {
                        SupportTicketEntity row = ticketMapper.selectById(id);
                        redis.opsForValue().set(ns + ":" + id, objectMapper.writeValueAsString(row), Duration.ofMinutes(2));
                    }
                }
            }

            ExecutorService pool = Executors.newFixedThreadPool(threads);
            AtomicInteger cursor = new AtomicInteger();
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Double> roundLatencies = Collections.synchronizedList(new ArrayList<>(totalRequests));
            long startNs = System.nanoTime();
            try {
                List<Future<?>> fs = new ArrayList<>();
                for (int t = 0; t < threads; t++) {
                    fs.add(pool.submit(() -> {
                        try {
                            barrier.await(15, TimeUnit.SECONDS);
                            while (true) {
                                int idx = cursor.getAndIncrement();
                                if (idx >= totalRequests) break;
                                Long id = ticketIds.get(idx % ticketIds.size());
                                long t0 = System.nanoTime();
                                if ("no_cache".equals(mode)) {
                                    dbLoads.incrementAndGet();
                                    SupportTicketEntity e = ticketMapper.selectById(id);
                                    assertNotNull(e);
                                } else if ("redis_only".equals(mode)) {
                                    String raw = redis.opsForValue().get(ns + ":" + id);
                                    if (raw != null) {
                                        SupportTicketEntity e = objectMapper.readValue(raw, SupportTicketEntity.class);
                                        assertNotNull(e);
                                    } else {
                                        dbLoads.incrementAndGet();
                                        SupportTicketEntity e = ticketMapper.selectById(id);
                                        redis.opsForValue().set(ns + ":" + id, objectMapper.writeValueAsString(e), Duration.ofMinutes(2));
                                    }
                                } else {
                                    SupportTicketEntity e = localCache.getOrLoad(
                                            ns, id.toString(), SupportTicketEntity.class, Duration.ofMinutes(2),
                                            () -> {
                                                dbLoads.incrementAndGet();
                                                return ticketMapper.selectById(id);
                                            });
                                    assertNotNull(e);
                                }
                                roundLatencies.add((System.nanoTime() - t0) / 1_000_000.0);
                            }
                        } catch (Exception ex) {
                            throw new RuntimeException(ex);
                        }
                    }));
                }
                for (Future<?> f : fs) f.get(60, TimeUnit.SECONDS);
            } finally {
                totalWallNs += (System.nanoTime() - startNs);
                pool.shutdownNow();
            }
            allLatencies.addAll(roundLatencies);
        }

        Collections.sort(allLatencies);
        double totalWallSec = totalWallNs / 1_000_000_000.0;
        double throughput = (totalRequests * rounds) / Math.max(0.001, totalWallSec);
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("mode", mode);
        res.put("state", warm ? "warm" : "cold");
        res.put("total_samples", allLatencies.size());
        res.put("db_origin_loads", dbLoads.get());
        res.put("throughput_rps", Math.round(throughput * 10.0) / 10.0);
        res.put("p50_ms", pct(allLatencies, 0.50));
        res.put("p95_ms", pct(allLatencies, 0.95));
        res.put("p99_ms", pct(allLatencies, 0.99));
        return res;
    }

    @Test
    void verifyStaleBackfillFixAndMatchedSingleFlight() throws Exception {
        String phase = System.getProperty("recheck.phase", "post_fix");
        String outFile = System.getProperty("recheck.output", "");
        boolean strict = !"before_fix".equals(phase);

        Map<String, Object> report = new LinkedHashMap<>();
        report.put("phase", phase);

        // === Scenario A: Dual-instance RBAC permission revocation stale backfill + in-flight reuse ===
        MultiLevelCacheService instA = new MultiLevelCacheService(redis, objectMapper);
        MultiLevelCacheService instB = new MultiLevelCacheService(redis, objectMapper);

        String acctKey = "acct-" + UUID.randomUUID();
        String fullRbacKey = "rbac:" + acctKey;
        redis.delete(fullRbacKey);
        redis.delete("cache:epoch:" + fullRbacKey);

        CountDownLatch pubsubDeliveredOnA = new CountDownLatch(1);
        RedisMessageListenerContainer listener = new RedisMessageListenerContainer();
        listener.setConnectionFactory(redisConnectionFactory);
        listener.addMessageListener((message, pattern) -> {
            String key = new String(message.getBody(), StandardCharsets.UTF_8);
            instA.evictLocal(key);
            if (fullRbacKey.equals(key)) {
                pubsubDeliveredOnA.countDown();
            }
        }, new ChannelTopic(MultiLevelCacheService.INVALIDATION_CHANNEL));
        listener.afterPropertiesSet();
        listener.start();
        Thread.sleep(150);

        Map<String, Object> scenarioA = new LinkedHashMap<>();
        ExecutorService exec = Executors.newFixedThreadPool(4);
        try {
            AtomicReference<String> dbRole = new AtomicReference<>("ADMIN");
            CountDownLatch staleLoaderEntered = new CountDownLatch(1);
            CountDownLatch allowStaleLoaderFinish = new CountDownLatch(1);

            // 1. Instance A starts loading stale ADMIN role and pauses inside loader
            Future<String> staleFuture = exec.submit(() -> instA.getOrLoad(
                    "rbac", acctKey, String.class, Duration.ofMinutes(5), () -> {
                        String snapshot = dbRole.get(); // reads "ADMIN"
                        staleLoaderEntered.countDown();
                        try {
                            allowStaleLoaderFinish.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException ignored) {
                            Thread.currentThread().interrupt();
                        }
                        return snapshot;
                    }));
            assertTrue(staleLoaderEntered.await(5, TimeUnit.SECONDS), "Stale loader must enter");

            // 2. Instance B revokes ADMIN -> USER in DB and evicts cache
            dbRole.set("USER");
            instB.evict("rbac", acctKey);

            // Wait briefly for Pub/Sub delivery to Instance A (note: in before_fix, evictLocal blocks on lock(cacheKey)!)
            boolean pubsubReceivedWhileLoading = pubsubDeliveredOnA.await(500, TimeUnit.MILLISECONDS);

            // 3. While stale loader is STILL paused, a new request arrives on Instance A
            Future<String> freshReqWhileStaleInFlight = exec.submit(() -> instA.getOrLoad(
                    "rbac", acctKey, String.class, Duration.ofMinutes(5), dbRole::get));

            String freshValWhileStalePaused = null;
            boolean freshReqCompletedWithoutWaitingStale = false;
            try {
                freshValWhileStalePaused = freshReqWhileStaleInFlight.get(500, TimeUnit.MILLISECONDS);
                freshReqCompletedWithoutWaitingStale = true;
            } catch (TimeoutException timeout) {
                // In before_fix, fresh request joins staleFuture and blocks until stale loader finishes!
                freshReqCompletedWithoutWaitingStale = false;
            }

            // 4. Release stale loader on Instance A
            allowStaleLoaderFinish.countDown();
            String staleReturned = staleFuture.get(5, TimeUnit.SECONDS);
            if (!freshReqCompletedWithoutWaitingStale) {
                freshValWhileStalePaused = freshReqWhileStaleInFlight.get(5, TimeUnit.SECONDS);
            }
            // Wait for any delayed pubsub handler
            pubsubDeliveredOnA.await(1, TimeUnit.SECONDS);

            // 5. Inspect Redis L2 directly
            String redisL2AfterRace = redis.opsForValue().get(fullRbacKey);
            boolean redisL2HasStaleAdmin = redisL2AfterRace != null && redisL2AfterRace.contains("ADMIN");

            // 6. Inspect Instance A Local L1 (pass a loader that returns "DB_FRESH_USER" so L1 hit would return ADMIN)
            AtomicBoolean instAUsedLoader = new AtomicBoolean(false);
            String instAAfterRace = instA.getOrLoad("rbac", acctKey, String.class, Duration.ofMinutes(5), () -> {
                instAUsedLoader.set(true);
                return dbRole.get();
            });
            boolean instAL1HasStaleAdmin = "ADMIN".equals(instAAfterRace);

            scenarioA.put("pubsub_delivered_while_loading", pubsubReceivedWhileLoading);
            scenarioA.put("fresh_req_completed_without_waiting_stale", freshReqCompletedWithoutWaitingStale);
            scenarioA.put("fresh_req_value", freshValWhileStalePaused);
            scenarioA.put("stale_req_returned", staleReturned);
            scenarioA.put("redis_l2_raw_after_race", redisL2AfterRace);
            scenarioA.put("redis_l2_has_stale_admin", redisL2HasStaleAdmin);
            scenarioA.put("instA_value_after_race", instAAfterRace);
            scenarioA.put("instA_l1_has_stale_admin", instAL1HasStaleAdmin);

            if (strict) {
                assertTrue(pubsubReceivedWhileLoading, "evictLocal must not block on slow loader");
                assertTrue(freshReqCompletedWithoutWaitingStale, "New request after evictLocal must not reuse stale in-flight future");
                assertEquals("USER", freshValWhileStalePaused, "New request must observe revoked USER permission");
                assertFalse(redisL2HasStaleAdmin, "Redis L2 must NOT be polluted with stale ADMIN");
                assertFalse(instAL1HasStaleAdmin, "Instance A L1 must NOT be polluted with stale ADMIN");
                assertEquals("USER", instAAfterRace);
            }

            // === Scenario B: Delayed/Lost Pub/Sub (NO listener on instA2) ===
            MultiLevelCacheService instA2 = new MultiLevelCacheService(redis, objectMapper);
            String noPubKey = "nopub-" + UUID.randomUUID();
            String fullNoPubKey = "rbac:" + noPubKey;
            redis.delete(fullNoPubKey);
            redis.delete("cache:epoch:" + fullNoPubKey);

            CountDownLatch enteredB = new CountDownLatch(1);
            CountDownLatch releaseB = new CountDownLatch(1);
            Future<String> staleNoPub = exec.submit(() -> instA2.getOrLoad(
                    "rbac", noPubKey, String.class, Duration.ofMinutes(5), () -> {
                        enteredB.countDown();
                        try { releaseB.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        return "STALE_ADMIN_NOPUB";
                    }));
            assertTrue(enteredB.await(5, TimeUnit.SECONDS));
            instB.evict("rbac", noPubKey);
            releaseB.countDown();
            assertEquals("STALE_ADMIN_NOPUB", staleNoPub.get(5, TimeUnit.SECONDS));

            String redisNoPub = redis.opsForValue().get(fullNoPubKey);
            String instA2After = instA2.getOrLoad("rbac", noPubKey, String.class, Duration.ofMinutes(5), () -> "FRESH_USER");
            Map<String, Object> scenarioB = new LinkedHashMap<>();
            scenarioB.put("redis_l2_raw_after_race", redisNoPub);
            scenarioB.put("redis_l2_has_stale", redisNoPub != null && redisNoPub.contains("STALE_ADMIN_NOPUB"));
            scenarioB.put("instA2_value_after_race", instA2After);
            scenarioB.put("instA2_l1_has_stale", "STALE_ADMIN_NOPUB".equals(instA2After));
            report.put("scenario_b_no_pubsub_epoch_cas", scenarioB);

            if (strict) {
                assertNull(redisNoPub, "Even without Pub/Sub, Redis Epoch CAS must reject stale L2 write");
                assertEquals("FRESH_USER", instA2After, "Even without Pub/Sub, failed Redis CAS must skip L1 backfill");
            }

            // === Scenario C: Null-value stale backfill race ===
            MultiLevelCacheService instA3 = new MultiLevelCacheService(redis, objectMapper);
            String nullKey = "null-" + UUID.randomUUID();
            String fullNullKey = "ticket:" + nullKey;
            redis.delete(fullNullKey);
            redis.delete("cache:epoch:" + fullNullKey);

            CountDownLatch enteredC = new CountDownLatch(1);
            CountDownLatch releaseC = new CountDownLatch(1);
            Future<String> staleNull = exec.submit(() -> instA3.getOrLoad(
                    "ticket", nullKey, String.class, Duration.ofMinutes(5), () -> {
                        enteredC.countDown();
                        try { releaseC.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                        return null;
                    }));
            assertTrue(enteredC.await(5, TimeUnit.SECONDS));
            instB.evict("ticket", nullKey);
            releaseC.countDown();
            assertNull(staleNull.get(5, TimeUnit.SECONDS));

            String redisNullAfter = redis.opsForValue().get(fullNullKey);
            String instA3After = instA3.getOrLoad("ticket", nullKey, String.class, Duration.ofMinutes(5), () -> "CREATED_V2");
            Map<String, Object> scenarioC = new LinkedHashMap<>();
            scenarioC.put("redis_l2_raw_after_race", redisNullAfter);
            scenarioC.put("redis_l2_has_stale_null", "__NULL__".equals(redisNullAfter));
            scenarioC.put("instA3_value_after_race", instA3After);
            report.put("scenario_c_null_stale_backfill", scenarioC);

            if (strict) {
                assertNull(redisNullAfter, "Stale null sentinel must NOT be written to Redis L2 after evict");
                assertEquals("CREATED_V2", instA3After, "Stale null must NOT pollute local L1 after evict");
            }

            // === Scenario D: SingleFlight exception release ===
            MultiLevelCacheService instD = new MultiLevelCacheService(redis, objectMapper);
            String errKey = "err-" + UUID.randomUUID();
            CountDownLatch errEntered = new CountDownLatch(1);
            CountDownLatch errRelease = new CountDownLatch(1);
            List<Future<String>> errFutures = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                errFutures.add(exec.submit(() -> instD.getOrLoad("err", errKey, String.class, Duration.ofMinutes(1), () -> {
                    errEntered.countDown();
                    try { errRelease.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    throw new IllegalStateException("boom");
                })));
            }
            assertTrue(errEntered.await(5, TimeUnit.SECONDS));
            errRelease.countDown();
            int exceptions = 0;
            for (Future<String> f : errFutures) {
                try { f.get(5, TimeUnit.SECONDS); } catch (ExecutionException ex) { exceptions++; }
            }
            String recovered = instD.getOrLoad("err", errKey, String.class, Duration.ofMinutes(1), () -> "RECOVERED");
            assertEquals(8, exceptions);
            assertEquals("RECOVERED", recovered);
            report.put("scenario_d_exception_release_ok", true);

        } finally {
            exec.shutdownNow();
            listener.stop();
            listener.destroy();
        }
        report.put("scenario_a_dual_instance_rbac_race", scenarioA);

        // === Scenario E & F (post_fix): Matched SingleFlight ON vs OFF + 3,000-sample Read Benchmark ===
        if (strict) {
            Long sfTicketId = insertTicket("matched-sf");
            Map<String, Object> sfOff = runMatchedSingleFlightArm(sfTicketId, false, 50, 3);
            Map<String, Object> sfOn = runMatchedSingleFlightArm(sfTicketId, true, 50, 3);
            assertEquals(3, ((Number) sfOn.get("db_origin_loads")).intValue(),
                    "SingleFlight ON must coalesce 50 concurrent cold misses to 1 DB load per round (3 total)");
            assertTrue(((Number) sfOff.get("db_origin_loads")).intValue() > ((Number) sfOn.get("db_origin_loads")).intValue(),
                    "Matched SingleFlight OFF must trigger substantially more DB loads than ON");
            report.put("matched_singleflight_experiment", Map.of("single_flight_off", sfOff, "single_flight_on", sfOn));

            List<Long> benchIds = new ArrayList<>();
            for (int i = 0; i < 10; i++) benchIds.add(insertTicket("bench-" + i));
            List<Map<String, Object>> readBench = new ArrayList<>();
            readBench.add(benchmarkReads("no_cache", benchIds, 10, 1000, 3, false));
            readBench.add(benchmarkReads("redis_only", benchIds, 10, 1000, 3, false));
            readBench.add(benchmarkReads("redis_only", benchIds, 10, 1000, 3, true));
            readBench.add(benchmarkReads("two_level_caffeine_redis", benchIds, 10, 1000, 3, false));
            readBench.add(benchmarkReads("two_level_caffeine_redis", benchIds, 10, 1000, 3, true));
            report.put("read_benchmarks_3000_samples", readBench);
        }

        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(report);
        System.out.println("CACHE_RECHECK_RESULT_BEGIN\n" + json + "\nCACHE_RECHECK_RESULT_END");
        if (!outFile.isBlank()) {
            Path p = Path.of(outFile);
            Files.createDirectories(p.getParent());
            Files.writeString(p, json + "\n");
        }
    }
}
