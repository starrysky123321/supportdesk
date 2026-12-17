package com.enterprisesupport.knowledge.infrastructure.cache;

import static org.junit.jupiter.api.Assertions.*;

import com.enterprisesupport.knowledge.domain.iam.service.RbacPermissionService;
import com.enterprisesupport.knowledge.domain.ticket.model.RagSuggestionStatus;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketPriority;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.domain.ticket.service.TicketService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@TestPropertySource(properties = {
        "knowledge.scheduler.enabled=false",
        "knowledge.kafka-enabled=false",
        "knowledge.api-enabled=true",
        "spring.datasource.hikari.maximum-pool-size=32"
})
class MultiLevelCacheAndSingleFlightIT {

    @Autowired MultiLevelCacheService cacheService;
    @Autowired SupportTicketMapper ticketMapper;
    @Autowired TicketService ticketService;
    @Autowired RbacPermissionService rbacService;
    @Autowired StringRedisTemplate redis;
    @Autowired RedisConnectionFactory redisConnectionFactory;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ObjectMapper objectMapper;

    private static final String WS_ID = "ws-stage07";

    @BeforeEach
    void setup() {
        jdbc.update("INSERT INTO knowledge_backend.workspaces (id) VALUES (?) ON CONFLICT (id) DO NOTHING", WS_ID);
    }

    private Long insertTicket(String suffix) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var t = new SupportTicketEntity();
        t.setTicketNo("TK-S07-" + suffix + "-" + UUID.randomUUID().toString().substring(0, 8));
        t.setWorkspaceId(WS_ID);
        t.setTitle("Stage07 Ticket " + suffix);
        t.setDescription("Cache benchmark ticket payload for real PG+Redis measurement");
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

    private Map<String, Object> benchmarkReads(
            String mode, List<Long> ticketIds, int threads, int totalRequests, int rounds, boolean warm) throws Exception {
        List<Double> allLatencies = new ArrayList<>(totalRequests * rounds);
        long totalWallNs = 0;
        AtomicInteger dbLoads = new AtomicInteger();

        for (int r = 0; r < rounds; r++) {
            MultiLevelCacheService localCache = new MultiLevelCacheService(redis, objectMapper);
            String ns = "bench07_" + mode + "_" + (warm ? "warm" : "cold") + "_r" + r;
            for (Long id : ticketIds) {
                redis.delete(ns + ":" + id);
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
                        } catch (Exception e) {
                            throw new RuntimeException(e);
                        }
                    }));
                }
                for (Future<?> f : fs) f.get(30, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            totalWallNs += (System.nanoTime() - startNs);
            allLatencies.addAll(roundLatencies);
        }

        Collections.sort(allLatencies);
        int totalSamples = totalRequests * rounds;
        double totalSec = totalWallNs / 1_000_000_000.0;
        double throughput = Math.round((totalSamples / Math.max(totalSec, 1e-6)) * 10.0) / 10.0;
        double hitRate = Math.round(((double) (totalSamples - dbLoads.get()) / totalSamples) * 10000.0) / 10000.0;

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("mode", mode);
        m.put("state", warm ? "warm" : "cold");
        m.put("keys", ticketIds.size());
        m.put("concurrency", threads);
        m.put("rounds", rounds);
        m.put("total_samples", totalSamples);
        m.put("actual_origin_loads", dbLoads.get());
        m.put("effective_hit_rate", hitRate);
        m.put("throughput_rps", throughput);
        m.put("p50_ms", pct(allLatencies, 0.50));
        m.put("p95_ms", pct(allLatencies, 0.95));
        m.put("p99_ms", pct(allLatencies, 0.99));
        return m;
    }

    @Test
    void runStage07Suite() throws Exception {
        String outFile = System.getProperty("stage07.output", "");
        Map<String, Object> report = new LinkedHashMap<>();

        // Seed fixed 20 tickets in real PG
        List<Long> ticketIds = new ArrayList<>();
        for (int i = 0; i < 20; i++) ticketIds.add(insertTicket("k" + i));

        // 1. Multi-round benchmark (20 keys, 20 threads, 1000 req/round x 3 rounds = 3000 samples each)
        List<Map<String, Object>> benchmarks = new ArrayList<>();
        benchmarks.add(benchmarkReads("no_cache", ticketIds, 20, 1000, 3, true));
        benchmarks.add(benchmarkReads("redis_only", ticketIds, 20, 1000, 3, false));
        benchmarks.add(benchmarkReads("redis_only", ticketIds, 20, 1000, 3, true));
        benchmarks.add(benchmarkReads("two_level_caffeine_redis", ticketIds, 20, 1000, 3, false));
        benchmarks.add(benchmarkReads("two_level_caffeine_redis", ticketIds, 20, 1000, 3, true));
        report.put("read_benchmarks", benchmarks);

        // 2. SingleFlight stampede comparison (50 concurrent threads on 1 cold key x 3 rounds)
        Long hotId = ticketIds.get(0);
        int sfThreads = 50;
        int sfRounds = 3;
        AtomicInteger sfOriginLoads = new AtomicInteger();
        AtomicInteger noSfOriginLoads = new AtomicInteger();
        List<Double> sfLat = new ArrayList<>();
        List<Double> noSfLat = new ArrayList<>();
        for (int r = 0; r < sfRounds; r++) {
            String ns1 = "sf_on_r" + r;
            String ns2 = "sf_off_r" + r;
            redis.delete(ns1 + ":" + hotId);
            redis.delete(ns2 + ":" + hotId);
            MultiLevelCacheService sfCache = new MultiLevelCacheService(redis, objectMapper);
            ExecutorService pool = Executors.newFixedThreadPool(sfThreads);
            try {
                CyclicBarrier b1 = new CyclicBarrier(sfThreads);
                List<Future<?>> f1s = new ArrayList<>();
                for (int i = 0; i < sfThreads; i++) {
                    f1s.add(pool.submit(() -> {
                        try {
                            b1.await(15, TimeUnit.SECONDS);
                            long t0 = System.nanoTime();
                            SupportTicketEntity e = sfCache.getOrLoad(
                                    ns1, hotId.toString(), SupportTicketEntity.class, Duration.ofMinutes(2),
                                    () -> {
                                        sfOriginLoads.incrementAndGet();
                                        return ticketMapper.selectById(hotId);
                                    });
                            assertNotNull(e);
                            synchronized (sfLat) { sfLat.add((System.nanoTime() - t0) / 1_000_000.0); }
                        } catch (Exception ex) { throw new RuntimeException(ex); }
                    }));
                }
                for (Future<?> f : f1s) f.get(20, TimeUnit.SECONDS);

                CyclicBarrier b2 = new CyclicBarrier(sfThreads);
                List<Future<?>> f2s = new ArrayList<>();
                for (int i = 0; i < sfThreads; i++) {
                    f2s.add(pool.submit(() -> {
                        try {
                            b2.await(15, TimeUnit.SECONDS);
                            long t0 = System.nanoTime();
                            String raw = redis.opsForValue().get(ns2 + ":" + hotId);
                            if (raw == null) {
                                noSfOriginLoads.incrementAndGet();
                                SupportTicketEntity e = ticketMapper.selectById(hotId);
                                redis.opsForValue().set(ns2 + ":" + hotId, objectMapper.writeValueAsString(e), Duration.ofMinutes(2));
                            }
                            synchronized (noSfLat) { noSfLat.add((System.nanoTime() - t0) / 1_000_000.0); }
                        } catch (Exception ex) { throw new RuntimeException(ex); }
                    }));
                }
                for (Future<?> f : f2s) f.get(20, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }
        Collections.sort(sfLat);
        Collections.sort(noSfLat);
        Map<String, Object> stampede = new LinkedHashMap<>();
        stampede.put("concurrency", sfThreads);
        stampede.put("rounds", sfRounds);
        stampede.put("total_requests", sfThreads * sfRounds);
        stampede.put("singleflight_origin_loads", sfOriginLoads.get());
        stampede.put("singleflight_p50_ms", pct(sfLat, 0.50));
        stampede.put("singleflight_p95_ms", pct(sfLat, 0.95));
        stampede.put("no_singleflight_origin_loads", noSfOriginLoads.get());
        stampede.put("no_singleflight_p50_ms", pct(noSfLat, 0.50));
        stampede.put("no_singleflight_p95_ms", pct(noSfLat, 0.95));
        report.put("singleflight_stampede", stampede);
        assertEquals(sfRounds, sfOriginLoads.get());
        assertTrue(noSfOriginLoads.get() > sfRounds);

        // 3. SingleFlight exception release & recovery
        MultiLevelCacheService exCache = new MultiLevelCacheService(redis, objectMapper);
        String exKey = "ex-" + UUID.randomUUID();
        AtomicInteger exLoads = new AtomicInteger();
        ExecutorService exPool = Executors.newFixedThreadPool(10);
        AtomicInteger exFailures = new AtomicInteger();
        try {
            CyclicBarrier eb = new CyclicBarrier(10);
            List<Future<?>> efs = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                efs.add(exPool.submit(() -> {
                    try {
                        eb.await(10, TimeUnit.SECONDS);
                        exCache.getOrLoad("exns", exKey, String.class, Duration.ofSeconds(30), () -> {
                            exLoads.incrementAndGet();
                            throw new IllegalStateException("origin down");
                        });
                    } catch (Throwable t) {
                        exFailures.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : efs) f.get(15, TimeUnit.SECONDS);
        } finally {
            exPool.shutdownNow();
        }
        String recovered = exCache.getOrLoad("exns", exKey, String.class, Duration.ofSeconds(30), () -> {
            exLoads.incrementAndGet();
            return "recovered-value";
        });
        assertEquals(10, exFailures.get());
        assertEquals("recovered-value", recovered);
        assertEquals(2, exLoads.get());

        // 4. Null-value caching (penetration protection)
        MultiLevelCacheService nullCache = new MultiLevelCacheService(redis, objectMapper);
        String missingKey = "missing-" + UUID.randomUUID();
        AtomicInteger nullLoads = new AtomicInteger();
        for (int i = 0; i < 20; i++) {
            assertNull(nullCache.getOrLoad("nullns", missingKey, String.class, Duration.ofSeconds(30), () -> {
                nullLoads.incrementAndGet();
                return null;
            }));
        }
        assertEquals(1, nullLoads.get());

        // 5. Cross-instance Redis Pub/Sub invalidation & permission revocation
        MultiLevelCacheService instA = new MultiLevelCacheService(redis, objectMapper);
        MultiLevelCacheService instB = new MultiLevelCacheService(redis, objectMapper);
        CountDownLatch invalidatedOnB = new CountDownLatch(1);
        var listenerContainer = new RedisMessageListenerContainer();
        listenerContainer.setConnectionFactory(redisConnectionFactory);
        listenerContainer.addMessageListener((msg, pat) -> {
            String fullKey = new String(msg.getBody(), StandardCharsets.UTF_8);
            instB.evictLocal(fullKey);
            if (fullKey.startsWith("rbac_test:")) invalidatedOnB.countDown();
        }, new ChannelTopic(MultiLevelCacheService.INVALIDATION_CHANNEL));
        listenerContainer.afterPropertiesSet();
        listenerContainer.start();
        Thread.sleep(150);

        boolean crossInstanceRevokeOk = false;
        boolean staleBackfillObserved = false;
        try {
            String permKey = UUID.randomUUID().toString();
            AtomicInteger permVersion = new AtomicInteger(1);
            String beforeA = instA.getOrLoad("rbac_test", permKey, String.class, Duration.ofMinutes(5), () -> "ADMIN_v" + permVersion.get());
            String beforeB = instB.getOrLoad("rbac_test", permKey, String.class, Duration.ofMinutes(5), () -> "ADMIN_v" + permVersion.get());
            assertEquals("ADMIN_v1", beforeA);
            assertEquals("ADMIN_v1", beforeB);

            // Revoke permission on Instance A and evict
            permVersion.set(2);
            instA.evict("rbac_test", permKey);
            assertTrue(invalidatedOnB.await(3, TimeUnit.SECONDS));
            String afterB = instB.getOrLoad("rbac_test", permKey, String.class, Duration.ofMinutes(5), () -> "USER_v" + permVersion.get());
            crossInstanceRevokeOk = "USER_v2".equals(afterB);
            assertTrue(crossInstanceRevokeOk);

            // 6. Stale-value backfill race probe: InstA in-flight read of old v1 finishes AFTER InstB commits v2 & evicts
            String raceKey = UUID.randomUUID().toString();
            CountDownLatch loaderEntered = new CountDownLatch(1);
            CountDownLatch allowLoaderReturn = new CountDownLatch(1);
            ExecutorService raceExec = Executors.newSingleThreadExecutor();
            Future<String> fOld = raceExec.submit(() -> instA.getOrLoad("stale_test", raceKey, String.class, Duration.ofMinutes(5), () -> {
                loaderEntered.countDown();
                try { allowLoaderReturn.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                return "STALE_V1";
            }));
            assertTrue(loaderEntered.await(5, TimeUnit.SECONDS));
            // InstB commits V2 and evicts while InstA is still loading V1
            instB.evict("stale_test", raceKey);
            allowLoaderReturn.countDown();
            assertEquals("STALE_V1", fOld.get(5, TimeUnit.SECONDS));
            raceExec.shutdownNow();
            // Check what Redis L2 holds right now
            String redisValAfterRace = redis.opsForValue().get("stale_test:" + raceKey);
            staleBackfillObserved = redisValAfterRace != null && redisValAfterRace.contains("STALE_V1");
        } finally {
            listenerContainer.stop();
            listenerContainer.destroy();
        }

        // 7. Transaction commit vs rollback eviction behavior on real TicketService
        Long txTicketId = insertTicket("tx-evict");
        SupportTicketEntity warmDetail = ticketService.getTicketDetail(txTicketId);
        assertEquals(TicketStatus.OPEN, warmDetail.getStatus());

        // Rollback inside outer tx should NOT leave dirty status in DB or cache
        TransactionTemplate tx = new TransactionTemplate(txManager);
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(status -> {
            ticketService.transitionStatus(txTicketId, TicketStatus.CLOSED, UUID.randomUUID(), "op", "rollback-test");
            throw new RuntimeException("force rollback");
        }));
        SupportTicketEntity afterRollback = ticketService.getTicketDetail(txTicketId);
        assertEquals(TicketStatus.OPEN, afterRollback.getStatus());

        // Committed transition evicts cache afterCommit -> next detail read sees CLOSED
        ticketService.transitionStatus(txTicketId, TicketStatus.CLOSED, UUID.randomUUID(), "op", "commit-test");
        SupportTicketEntity afterCommit = ticketService.getTicketDetail(txTicketId);
        assertEquals(TicketStatus.CLOSED, afterCommit.getStatus());

        Map<String, Object> correctness = new LinkedHashMap<>();
        correctness.put("singleflight_exception_release_ok", true);
        correctness.put("null_value_cache_origin_loads_for_20_reads", nullLoads.get());
        correctness.put("cross_instance_pubsub_invalidation_ok", crossInstanceRevokeOk);
        correctness.put("tx_rollback_preserves_open_status", afterRollback.getStatus() == TicketStatus.OPEN);
        correctness.put("tx_commit_after_commit_evicts_and_sees_closed", afterCommit.getStatus() == TicketStatus.CLOSED);
        correctness.put("cross_instance_stale_backfill_window_observed", staleBackfillObserved);
        report.put("correctness_checks", correctness);

        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(report);
        System.out.println("STAGE07_RESULT_BEGIN\n" + json + "\nSTAGE07_RESULT_END");
        if (!outFile.isBlank()) {
            Path p = Path.of(outFile);
            Files.createDirectories(p.getParent());
            Files.writeString(p, json + "\n");
        }
    }
}
