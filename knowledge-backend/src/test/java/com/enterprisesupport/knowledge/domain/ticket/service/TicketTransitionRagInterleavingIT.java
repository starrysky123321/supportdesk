package com.enterprisesupport.knowledge.domain.ticket.service;

import static org.junit.jupiter.api.Assertions.*;

import com.enterprisesupport.knowledge.domain.ticket.model.RagSuggestionStatus;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketPriority;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.rag.port.RagGateway;
import com.enterprisesupport.knowledge.rag.port.RagHealthStatus;
import com.enterprisesupport.knowledge.rag.port.RagSuggestionResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest
@TestPropertySource(properties = {
        "knowledge.scheduler.enabled=false",
        "knowledge.kafka-enabled=false",
        "knowledge.api-enabled=true"
})
class TicketTransitionRagInterleavingIT {

    static final AtomicBoolean INTERLEAVE_ARMED = new AtomicBoolean(false);
    static volatile Long ARMED_TICKET_ID = null;
    static volatile String ARMED_THREAD_NAME = null;
    static volatile CountDownLatch AFTER_STALE_READ = new CountDownLatch(1);
    static volatile CountDownLatch ALLOW_SAVE_PROCEED = new CountDownLatch(1);

    @TestConfiguration
    static class InterleavingConfig {
        @Bean
        @Primary
        RagGateway stubRag() {
            return new RagGateway() {
                @Override
                public RagSuggestionResult suggestForTicket(
                        String workspaceId, String title, String description, String traceId) {
                    return new RagSuggestionResult(
                            RagSuggestionResult.Status.READY,
                            "Deterministic RAG suggestion for " + title,
                            "[{\"doc\":\"kb-42\",\"chunk\":\"c-1\"}]",
                            3L,
                            null);
                }

                @Override
                public RagHealthStatus health() {
                    return new RagHealthStatus(true, null);
                }
            };
        }

        @Bean
        static BeanPostProcessor supportTicketMapperInterleaver() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
                    if (bean instanceof SupportTicketMapper mapper && "supportTicketMapper".equals(beanName)) {
                        return Proxy.newProxyInstance(
                                SupportTicketMapper.class.getClassLoader(),
                                new Class<?>[]{SupportTicketMapper.class},
                                (proxy, method, args) -> {
                                    Object res = method.invoke(mapper, args);
                                    if ("selectById".equals(method.getName())
                                            && INTERLEAVE_ARMED.get()
                                            && args != null
                                            && args.length == 1
                                            && Objects.equals(args[0], ARMED_TICKET_ID)
                                            && Objects.equals(Thread.currentThread().getName(), ARMED_THREAD_NAME)) {
                                        INTERLEAVE_ARMED.set(false);
                                        AFTER_STALE_READ.countDown();
                                        ALLOW_SAVE_PROCEED.await(15, TimeUnit.SECONDS);
                                    }
                                    return res;
                                });
                    }
                    return bean;
                }
            };
        }
    }

    @Autowired TicketService ticketService;
    @Autowired SupportTicketMapper ticketMapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager txManager;
    @Autowired ObjectMapper objectMapper;

    private static final String WS_ID = "ws-recheck-06";

    @BeforeEach
    void setup() {
        jdbc.update("INSERT INTO knowledge_backend.workspaces (id) VALUES (?) ON CONFLICT (id) DO NOTHING", WS_ID);
    }

    private Long insertAssignedTicket(UUID assignee) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var t = new SupportTicketEntity();
        t.setTicketNo("TK-RC06-" + UUID.randomUUID().toString().substring(0, 8));
        t.setWorkspaceId(WS_ID);
        t.setTitle("Interleaving Ticket");
        t.setDescription("Deterministic RAG vs transitionStatus interleaving");
        t.setPriority(TicketPriority.P1_HIGH);
        t.setStatus(TicketStatus.ASSIGNED);
        t.setReporterAccountId(UUID.randomUUID());
        t.setAssigneeAccountId(assignee);
        t.setRagStatus(RagSuggestionStatus.PENDING);
        t.setSlaDueAt(now.plusHours(8));
        t.setSlaBreached(false);
        t.setVersion(1);
        t.setCreatedAt(now);
        t.setUpdatedAt(now);
        ticketMapper.insert(t);
        return t.getId();
    }

    @Test
    void deterministicInterleavingBetweenStaleReadRagCommitAndTransitionSave() throws Exception {
        String phase = System.getProperty("recheck06.phase", "post_fix");
        String outFile = System.getProperty("recheck06.output", "");
        UUID opA = UUID.randomUUID();
        UUID opB = UUID.randomUUID();
        Long ticketId = insertAssignedTicket(opA);

        AFTER_STALE_READ = new CountDownLatch(1);
        ALLOW_SAVE_PROCEED = new CountDownLatch(1);
        ARMED_TICKET_ID = ticketId;
        ARMED_THREAD_NAME = "transition-interleave-thread";
        INTERLEAVE_ARMED.set(true);

        ExecutorService pool = Executors.newSingleThreadExecutor(r -> new Thread(r, ARMED_THREAD_NAME));
        SupportTicketEntity returned;
        try {
            Future<SupportTicketEntity> transitionFuture = pool.submit(() ->
                    ticketService.transitionStatus(ticketId, TicketStatus.RESOLVED, opA, "agent-A", "fixed"));

            // Wait deterministically until transitionStatus has read the stale entity (rag_status=PENDING)
            assertTrue(AFTER_STALE_READ.await(10, TimeUnit.SECONDS), "transitionStatus did not hit selectById");

            // Now run background refreshRag to completion and commit READY + answer + citations to PostgreSQL
            ticketService.refreshRag(ticketId, "trace-interleave");
            SupportTicketEntity afterRag = ticketMapper.selectById(ticketId);
            assertEquals(RagSuggestionStatus.READY, afterRag.getRagStatus());

            // Release transitionStatus to execute its save against PostgreSQL
            ALLOW_SAVE_PROCEED.countDown();
            returned = transitionFuture.get(15, TimeUnit.SECONDS);
        } finally {
            INTERLEAVE_ARMED.set(false);
            pool.shutdownNow();
        }

        SupportTicketEntity dbAfter = ticketMapper.selectById(ticketId);
        Integer transitionRows = jdbc.queryForObject(
                "SELECT COUNT(*) FROM knowledge_backend.ticket_transitions WHERE ticket_id = ? AND to_status = 'RESOLVED'",
                Integer.class, ticketId);

        // Also test adoptRagSuggestion, reopen clearing assignee, reclaim by opB, and rollback
        boolean ragPreserved = dbAfter.getRagStatus() == RagSuggestionStatus.READY
                && dbAfter.getRagSuggestion() != null && dbAfter.getRagSuggestion().contains("Deterministic RAG suggestion")
                && dbAfter.getRagCitationsJson() != null && dbAfter.getRagCitationsJson().contains("kb-42");

        boolean adoptOk = false;
        boolean reopenAndReclaimOk = false;
        boolean rollbackOk = false;

        if (ragPreserved) {
            SupportTicketEntity adopted = ticketService.adoptRagSuggestion(ticketId, opA, "agent-A");
            SupportTicketEntity dbAdopted = ticketMapper.selectById(ticketId);
            Integer adoptComments = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM knowledge_backend.ticket_comments WHERE ticket_id = ? AND comment_type = 'RAG_ADOPTED'",
                    Integer.class, ticketId);
            adoptOk = adopted.getRagStatus() == RagSuggestionStatus.ADOPTED
                    && dbAdopted.getRagStatus() == RagSuggestionStatus.ADOPTED
                    && Integer.valueOf(1).equals(adoptComments)
                    && opA.equals(dbAdopted.getAssigneeAccountId());
        }

        SupportTicketEntity reopened = ticketService.transitionStatus(ticketId, TicketStatus.REOPENED, opA, "agent-A", "reopen");
        SupportTicketEntity dbReopened = ticketMapper.selectById(ticketId);
        if (dbReopened.getAssigneeAccountId() == null) {
            SupportTicketEntity reclaimed = ticketService.claimTicket(ticketId, opB, "agent-B");
            SupportTicketEntity dbReclaimed = ticketMapper.selectById(ticketId);
            reopenAndReclaimOk = reopened.getStatus() == TicketStatus.REOPENED
                    && reclaimed.getStatus() == TicketStatus.ASSIGNED
                    && opB.equals(dbReclaimed.getAssigneeAccountId());
        }

        // Rollback verification on a fresh ticket
        Long rbId = insertAssignedTicket(opA);
        TransactionTemplate tx = new TransactionTemplate(txManager);
        assertThrows(RuntimeException.class, () -> tx.executeWithoutResult(s -> {
            ticketService.transitionStatus(rbId, TicketStatus.RESOLVED, opA, "agent-A", "will-rollback");
            throw new RuntimeException("force rollback");
        }));
        SupportTicketEntity dbAfterRollback = ticketMapper.selectById(rbId);
        Integer rbTransitions = jdbc.queryForObject(
                "SELECT COUNT(*) FROM knowledge_backend.ticket_transitions WHERE ticket_id = ?",
                Integer.class, rbId);
        rollbackOk = dbAfterRollback.getStatus() == TicketStatus.ASSIGNED
                && opA.equals(dbAfterRollback.getAssigneeAccountId())
                && Integer.valueOf(0).equals(rbTransitions);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("phase", phase);
        result.put("db_status_after_interleave", dbAfter.getStatus().name());
        result.put("returned_status", returned.getStatus().name());
        result.put("db_rag_status_after_interleave", dbAfter.getRagStatus().name());
        result.put("db_rag_suggestion_preserved", dbAfter.getRagSuggestion() != null);
        result.put("db_rag_citations_preserved", dbAfter.getRagCitationsJson() != null);
        result.put("db_assignee_preserved_on_resolve", opA.equals(dbAfter.getAssigneeAccountId()));
        result.put("resolved_transition_rows", transitionRows);
        result.put("rag_preserved_across_interleave", ragPreserved);
        result.put("adopt_rag_ok", adoptOk);
        result.put("reopen_and_reclaim_ok", reopenAndReclaimOk);
        result.put("rollback_ok", rollbackOk);

        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(result);
        System.out.println("RECHECK06_RESULT_BEGIN\n" + json + "\nRECHECK06_RESULT_END");
        if (!outFile.isBlank()) {
            Path p = Path.of(outFile);
            Files.createDirectories(p.getParent());
            Files.writeString(p, json + "\n");
        }

        if (!"before_fix".equals(phase)) {
            assertEquals(TicketStatus.RESOLVED, dbAfter.getStatus());
            assertEquals(TicketStatus.RESOLVED, returned.getStatus());
            assertTrue(ragPreserved, "transitionStatus must NOT clobber READY rag_status/suggestion/citations");
            assertEquals(opA, dbAfter.getAssigneeAccountId());
            assertEquals(1, transitionRows);
            assertTrue(adoptOk);
            assertTrue(reopenAndReclaimOk);
            assertTrue(rollbackOk);
        }
    }
}
