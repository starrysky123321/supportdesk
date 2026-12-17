package com.enterprisesupport.knowledge.domain.ticket.service;

import static org.junit.jupiter.api.Assertions.*;

import com.enterprisesupport.knowledge.domain.iam.service.AccessGrant;
import com.enterprisesupport.knowledge.domain.ticket.model.RagSuggestionStatus;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketPriority;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketTransitionEntity;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketTransitionMapper;
import com.enterprisesupport.knowledge.infrastructure.idempotency.Idempotent;
import com.enterprisesupport.knowledge.infrastructure.idempotency.IdempotentAspect;
import com.enterprisesupport.knowledge.infrastructure.web.BusinessException;
import com.enterprisesupport.knowledge.infrastructure.web.ErrorCode;
import com.enterprisesupport.knowledge.rag.port.RagGateway;
import com.enterprisesupport.knowledge.rag.port.RagSuggestionResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

@SpringBootTest
@TestPropertySource(properties = {
        "knowledge.scheduler.enabled=false",
        "knowledge.kafka-enabled=false",
        "knowledge.api-enabled=true",
        "spring.datasource.hikari.maximum-pool-size=32"
})
class TicketConcurrencyAndIdempotencyIT {

    @TestConfiguration
    static class StubRagConfig {
        @Bean
        @Primary
        RagGateway stubRagGateway() {
            return new RagGateway() {
                @Override
                public RagSuggestionResult suggestForTicket(
                        String workspaceId, String title, String description, String traceId) {
                    return new RagSuggestionResult(
                            com.enterprisesupport.knowledge.rag.port.RagSuggestionResult.Status.READY,
                            "Suggested fix for " + title,
                            "[{\"doc\":\"doc-1\"}]",
                            5L,
                            null);
                }

                @Override
                public com.enterprisesupport.knowledge.rag.port.RagHealthStatus health() {
                    return new com.enterprisesupport.knowledge.rag.port.RagHealthStatus(true, null);
                }
            };
        }
    }

    @Autowired TicketService ticketService;
    @Autowired SupportTicketMapper ticketMapper;
    @Autowired TicketTransitionMapper transitionMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired PlatformTransactionManager txManager;
    @Autowired IdempotentAspect idempotentAspect;
    @Autowired ObjectMapper objectMapper;

    private static final String WS_ID = "ws-stage06";
    private TransactionTemplate requiresNewTx;

    @BeforeEach
    void setupWorkspace() {
        requiresNewTx = new TransactionTemplate(txManager);
        requiresNewTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        jdbc.update(
                "INSERT INTO knowledge_backend.workspaces (id) VALUES (?) ON CONFLICT (id) DO NOTHING",
                WS_ID);
    }

    private Long insertOpenTicket(String suffix) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var t = new SupportTicketEntity();
        t.setTicketNo("TK-S06-" + suffix + "-" + UUID.randomUUID().toString().substring(0, 8));
        t.setWorkspaceId(WS_ID);
        t.setTitle("Stage06 Ticket " + suffix);
        t.setDescription("Concurrency test ticket");
        t.setPriority(TicketPriority.P1_HIGH);
        t.setStatus(TicketStatus.OPEN);
        t.setReporterAccountId(UUID.randomUUID());
        t.setRagStatus(RagSuggestionStatus.PENDING);
        t.setSlaDueAt(now.plusHours(4));
        t.setSlaBreached(false);
        t.setVersion(0);
        t.setCreatedAt(now);
        t.setUpdatedAt(now);
        ticketMapper.insert(t);
        var tr = new TicketTransitionEntity();
        tr.setTicketId(t.getId());
        tr.setFromStatus(null);
        tr.setToStatus(TicketStatus.OPEN);
        tr.setOperatorAccountId(t.getReporterAccountId());
        tr.setOperatorName("reporter");
        tr.setCreatedAt(now);
        transitionMapper.insert(tr);
        return t.getId();
    }

    private SupportTicketEntity dbConditionalClaim(Long id, UUID operatorId, String operatorName) {
        return requiresNewTx.execute(status -> {
            int updated = jdbc.update(
                    "UPDATE knowledge_backend.support_tickets "
                            + "SET status = 'ASSIGNED', assignee_account_id = ?, version = version + 1, updated_at = NOW() "
                            + "WHERE id = ? AND status IN ('OPEN', 'REOPENED') AND assignee_account_id IS NULL",
                    operatorId, id);
            if (updated == 0) {
                throw new BusinessException(ErrorCode.CONFLICT);
            }
            var tr = new TicketTransitionEntity();
            tr.setTicketId(id);
            tr.setFromStatus(TicketStatus.OPEN);
            tr.setToStatus(TicketStatus.ASSIGNED);
            tr.setOperatorAccountId(operatorId);
            tr.setOperatorName(operatorName);
            tr.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
            transitionMapper.insert(tr);
            return ticketMapper.selectById(id);
        });
    }

    private static double percentile(List<Double> sortedMs, double p) {
        if (sortedMs.isEmpty()) return 0.0;
        int idx = Math.min(sortedMs.size() - 1, Math.max(0, (int) Math.ceil(p * sortedMs.size()) - 1));
        return Math.round(sortedMs.get(idx) * 1000.0) / 1000.0;
    }

    private Map<String, Object> runSameTicketBenchmark(String mode, int concurrency, int rounds) throws Exception {
        int totalWinners = 0;
        int totalConflicts = 0;
        int totalSystemErrors = 0;
        boolean allIntegrityOk = true;
        List<Double> allLatenciesMs = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(concurrency, 50));
        try {
            for (int r = 0; r < rounds; r++) {
                Long ticketId = insertOpenTicket(mode + "-c" + concurrency + "-r" + r);
                CyclicBarrier barrier = new CyclicBarrier(concurrency);
                List<UUID> winners = Collections.synchronizedList(new ArrayList<>());
                AtomicInteger conflicts = new AtomicInteger();
                AtomicInteger sysErrors = new AtomicInteger();
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < concurrency; i++) {
                    final int idx = i;
                    final UUID op = UUID.randomUUID();
                    futures.add(pool.submit(() -> {
                        try {
                            barrier.await(15, TimeUnit.SECONDS);
                            long t0 = System.nanoTime();
                            try {
                                if ("redis_lock_plus_version".equals(mode)) {
                                    ticketService.claimTicket(ticketId, op, "agent-" + idx);
                                } else {
                                    dbConditionalClaim(ticketId, op, "agent-" + idx);
                                }
                                winners.add(op);
                            } catch (BusinessException be) {
                                if (be.getErrorCode() == ErrorCode.CONFLICT) {
                                    conflicts.incrementAndGet();
                                } else {
                                    sysErrors.incrementAndGet();
                                }
                            } catch (Throwable t) {
                                sysErrors.incrementAndGet();
                            } finally {
                                double ms = (System.nanoTime() - t0) / 1_000_000.0;
                                synchronized (allLatenciesMs) {
                                    allLatenciesMs.add(ms);
                                }
                            }
                        } catch (Exception e) {
                            sysErrors.incrementAndGet();
                        }
                    }));
                }
                for (Future<?> f : futures) f.get(30, TimeUnit.SECONDS);

                SupportTicketEntity finalRow = ticketMapper.selectById(ticketId);
                Integer claimTransitions = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM knowledge_backend.ticket_transitions WHERE ticket_id = ? AND to_status = 'ASSIGNED'",
                        Integer.class, ticketId);
                boolean roundOk = winners.size() == 1
                        && conflicts.get() == concurrency - 1
                        && sysErrors.get() == 0
                        && finalRow.getStatus() == TicketStatus.ASSIGNED
                        && winners.get(0).equals(finalRow.getAssigneeAccountId())
                        && Integer.valueOf(1).equals(claimTransitions);
                allIntegrityOk = allIntegrityOk && roundOk;
                totalWinners += winners.size();
                totalConflicts += conflicts.get();
                totalSystemErrors += sysErrors.get();
            }
        } finally {
            pool.shutdownNow();
        }
        Collections.sort(allLatenciesMs);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", mode);
        out.put("concurrency", concurrency);
        out.put("rounds", rounds);
        out.put("total_requests", concurrency * rounds);
        out.put("total_winners", totalWinners);
        out.put("expected_winners", rounds);
        out.put("business_conflicts", totalConflicts);
        out.put("system_errors", totalSystemErrors);
        out.put("all_rounds_integrity_ok", allIntegrityOk);
        out.put("p50_ms", percentile(allLatenciesMs, 0.50));
        out.put("p95_ms", percentile(allLatenciesMs, 0.95));
        out.put("p99_ms", percentile(allLatenciesMs, 0.99));
        return out;
    }

    private Map<String, Object> runDistinctTicketsBenchmark(String mode, int count) throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < count; i++) ids.add(insertOpenTicket("distinct-" + mode + "-" + i));
        CyclicBarrier barrier = new CyclicBarrier(count);
        AtomicInteger winners = new AtomicInteger();
        AtomicInteger conflicts = new AtomicInteger();
        AtomicInteger sysErrors = new AtomicInteger();
        List<Double> latencies = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(count, 50));
        long wallStart = System.nanoTime();
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                final Long id = ids.get(i);
                final UUID op = UUID.randomUUID();
                futures.add(pool.submit(() -> {
                    try {
                        barrier.await(15, TimeUnit.SECONDS);
                        long t0 = System.nanoTime();
                        try {
                            if ("redis_lock_plus_version".equals(mode)) {
                                ticketService.claimTicket(id, op, "agent");
                            } else {
                                dbConditionalClaim(id, op, "agent");
                            }
                            winners.incrementAndGet();
                        } catch (BusinessException be) {
                            if (be.getErrorCode() == ErrorCode.CONFLICT) conflicts.incrementAndGet();
                            else sysErrors.incrementAndGet();
                        } catch (Throwable t) {
                            sysErrors.incrementAndGet();
                        } finally {
                            latencies.add((System.nanoTime() - t0) / 1_000_000.0);
                        }
                    } catch (Exception e) {
                        sysErrors.incrementAndGet();
                    }
                }));
            }
            for (Future<?> f : futures) f.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        double wallMs = Math.round(((System.nanoTime() - wallStart) / 1_000_000.0) * 1000.0) / 1000.0;
        List<Double> sorted = new ArrayList<>(latencies);
        Collections.sort(sorted);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", mode);
        out.put("distinct_tickets", count);
        out.put("winners", winners.get());
        out.put("business_conflicts", conflicts.get());
        out.put("system_errors", sysErrors.get());
        out.put("wall_ms", wallMs);
        out.put("p50_ms", percentile(sorted, 0.50));
        out.put("p95_ms", percentile(sorted, 0.95));
        out.put("p99_ms", percentile(sorted, 0.99));
        return out;
    }

    @Test
    void runStage06Suite() throws Exception {
        String phase = System.getProperty("stage06.phase", "post_fix");
        String outFile = System.getProperty("stage06.output", "");
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("phase", phase);

        // 1. Same-ticket concurrent claim comparison: 1, 10, 50 threads x 3 rounds
        List<Map<String, Object>> sameTicketResults = new ArrayList<>();
        for (String mode : List.of("redis_lock_plus_version", "db_conditional_update_only")) {
            for (int c : new int[]{1, 10, 50}) {
                sameTicketResults.add(runSameTicketBenchmark(mode, c, 3));
            }
        }
        report.put("same_ticket_benchmarks", sameTicketResults);

        // 2. Distinct tickets concurrent claim comparison: 10 & 50
        List<Map<String, Object>> distinctResults = new ArrayList<>();
        for (String mode : List.of("redis_lock_plus_version", "db_conditional_update_only")) {
            for (int c : new int[]{10, 50}) {
                distinctResults.add(runDistinctTicketsBenchmark(mode, c));
            }
        }
        report.put("distinct_ticket_benchmarks", distinctResults);

        // 3. Reopen & re-claim scenario
        Map<String, Object> reopenScenario = new LinkedHashMap<>();
        Long reopenId = insertOpenTicket("reopen");
        UUID opA = UUID.randomUUID();
        UUID opB = UUID.randomUUID();
        ticketService.claimTicket(reopenId, opA, "agent-A");
        ticketService.transitionStatus(reopenId, TicketStatus.RESOLVED, opA, "agent-A", "fixed");
        ticketService.transitionStatus(reopenId, TicketStatus.REOPENED, opA, "agent-A", "reopened");
        SupportTicketEntity afterReopen = ticketMapper.selectById(reopenId);
        reopenScenario.put("assignee_after_reopen", afterReopen.getAssigneeAccountId());
        try {
            SupportTicketEntity reclaimed = ticketService.claimTicket(reopenId, opB, "agent-B");
            reopenScenario.put("reclaim_succeeded", true);
            reopenScenario.put("final_assignee_matches_opB", opB.equals(reclaimed.getAssigneeAccountId()));
            reopenScenario.put("error", null);
        } catch (BusinessException ex) {
            reopenScenario.put("reclaim_succeeded", false);
            reopenScenario.put("final_assignee_matches_opB", false);
            reopenScenario.put("error", ex.getErrorCode().name());
        }
        report.put("reopen_reclaim_scenario", reopenScenario);

        // 4. Background refreshRag vs claimTicket race (repeated 20 times concurrently)
        int raceRounds = 20;
        int claimWins = 0;
        int claimFalseConflicts = 0;
        int ragReadyAfterRace = 0;
        ExecutorService racePool = Executors.newFixedThreadPool(2);
        try {
            for (int i = 0; i < raceRounds; i++) {
                final int roundIdx = i;
                Long raceId = insertOpenTicket("rag-race-" + roundIdx);
                UUID op = UUID.randomUUID();
                CyclicBarrier b = new CyclicBarrier(2);
                AtomicInteger claimResult = new AtomicInteger(0); // 1=ok, 2=conflict, -1=err
                Future<?> f1 = racePool.submit(() -> {
                    try {
                        b.await(10, TimeUnit.SECONDS);
                        ticketService.claimTicket(raceId, op, "agent-race");
                        claimResult.set(1);
                    } catch (BusinessException be) {
                        claimResult.set(be.getErrorCode() == ErrorCode.CONFLICT ? 2 : -1);
                    } catch (Throwable t) {
                        claimResult.set(-1);
                    }
                });
                Future<?> f2 = racePool.submit(() -> {
                    try {
                        b.await(10, TimeUnit.SECONDS);
                        ticketService.refreshRag(raceId, "trace-race-" + roundIdx);
                    } catch (Throwable ignored) {
                    }
                });
                f1.get(15, TimeUnit.SECONDS);
                f2.get(15, TimeUnit.SECONDS);
                if (claimResult.get() == 1) claimWins++;
                else if (claimResult.get() == 2) claimFalseConflicts++;
                SupportTicketEntity after = ticketMapper.selectById(raceId);
                if (after.getRagStatus() == RagSuggestionStatus.READY) ragReadyAfterRace++;
            }
        } finally {
            racePool.shutdownNow();
        }
        Map<String, Object> ragRace = new LinkedHashMap<>();
        ragRace.put("rounds", raceRounds);
        ragRace.put("claim_succeeded", claimWins);
        ragRace.put("claim_false_conflicts", claimFalseConflicts);
        ragRace.put("rag_ready_persisted", ragReadyAfterRace);
        ragRace.put("rag_silently_dropped", raceRounds - ragReadyAfterRace);
        report.put("background_rag_vs_claim_race", ragRace);

        // 5. Real Redis IdempotentAspect: 10 concurrent duplicate submissions + rollback release & retry
        String dupKey = "idem-dup-" + UUID.randomUUID();
        UUID accountId = UUID.randomUUID();
        CyclicBarrier idemBarrier = new CyclicBarrier(10);
        AtomicInteger idemSuccess = new AtomicInteger();
        AtomicInteger idemDup = new AtomicInteger();
        AtomicInteger idemErr = new AtomicInteger();
        ExecutorService idemPool = Executors.newFixedThreadPool(10);
        Idempotent annotation = DummyIdemTarget.class.getMethod("submit").getAnnotation(Idempotent.class);
        try {
            List<Future<?>> fs = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                fs.add(idemPool.submit(() -> {
                    MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/v2/tickets");
                    req.addHeader("X-Idempotency-Key", dupKey);
                    req.setAttribute(AccessGrant.ATTRIBUTE, new AccessGrant(WS_ID, AccessGrant.Role.ADMIN, accountId, UUID.randomUUID()));
                    RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req));
                    try {
                        idemBarrier.await(10, TimeUnit.SECONDS);
                        org.aspectj.lang.ProceedingJoinPoint pjp = org.mockito.Mockito.mock(org.aspectj.lang.ProceedingJoinPoint.class);
                        org.mockito.Mockito.when(pjp.proceed()).thenReturn("ok");
                        idempotentAspect.around(pjp, annotation);
                        idemSuccess.incrementAndGet();
                    } catch (BusinessException be) {
                        if (be.getErrorCode() == ErrorCode.DUPLICATE_REQUEST) idemDup.incrementAndGet();
                        else idemErr.incrementAndGet();
                    } catch (Throwable t) {
                        idemErr.incrementAndGet();
                    } finally {
                        RequestContextHolder.resetRequestAttributes();
                    }
                }));
            }
            for (Future<?> f : fs) f.get(15, TimeUnit.SECONDS);
        } finally {
            idemPool.shutdownNow();
        }
        // Rollback releases Redis key so retry succeeds
        String retryKey = "idem-retry-" + UUID.randomUUID();
        MockHttpServletRequest req1 = new MockHttpServletRequest("POST", "/api/v2/tickets");
        req1.addHeader("X-Idempotency-Key", retryKey);
        req1.setAttribute(AccessGrant.ATTRIBUTE, new AccessGrant(WS_ID, AccessGrant.Role.ADMIN, accountId, UUID.randomUUID()));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(req1));
        boolean rollbackReleasedAndRetryOk = false;
        try {
            org.aspectj.lang.ProceedingJoinPoint failPjp = org.mockito.Mockito.mock(org.aspectj.lang.ProceedingJoinPoint.class);
            org.mockito.Mockito.when(failPjp.proceed()).thenThrow(new RuntimeException("simulated db rollback"));
            assertThrows(RuntimeException.class, () -> idempotentAspect.around(failPjp, annotation));

            org.aspectj.lang.ProceedingJoinPoint okPjp = org.mockito.Mockito.mock(org.aspectj.lang.ProceedingJoinPoint.class);
            org.mockito.Mockito.when(okPjp.proceed()).thenReturn("retried-ok");
            Object retried = idempotentAspect.around(okPjp, annotation);
            rollbackReleasedAndRetryOk = "retried-ok".equals(retried);
        } catch (Throwable t) {
            throw new RuntimeException(t);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
        Map<String, Object> idemMap = new LinkedHashMap<>();
        idemMap.put("concurrent_requests", 10);
        idemMap.put("succeeded", idemSuccess.get());
        idemMap.put("duplicate_rejected", idemDup.get());
        idemMap.put("system_errors", idemErr.get());
        idemMap.put("rollback_releases_key_for_retry", rollbackReleasedAndRetryOk);
        report.put("redis_idempotency_scenario", idemMap);

        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(report);
        System.out.println("STAGE06_RESULT_BEGIN\n" + json + "\nSTAGE06_RESULT_END");
        if (!outFile.isBlank()) {
            Path p = Path.of(outFile);
            Files.createDirectories(p.getParent());
            Files.writeString(p, json + "\n");
        }

        // Strict assertions always run by default (unless explicitly overridden to baseline)
        assertEquals(1, idemSuccess.get());
        assertEquals(9, idemDup.get());
        assertEquals(0, idemErr.get());
        assertTrue(rollbackReleasedAndRetryOk);
        if (!"baseline".equals(phase)) {
            assertEquals(Boolean.TRUE, reopenScenario.get("reclaim_succeeded"));
            assertEquals(Boolean.TRUE, reopenScenario.get("final_assignee_matches_opB"));
            assertEquals(0, claimFalseConflicts);
            assertEquals(raceRounds, ragReadyAfterRace);
        }
    }

    static class DummyIdemTarget {
        @Idempotent(prefix = "ticket:create")
        public String submit() {
            return "ok";
        }
    }
}
