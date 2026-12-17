package com.enterprisesupport.knowledge.domain.ticket.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import com.enterprisesupport.knowledge.domain.ticket.port.ExperienceOutbox;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketCaseFeedbackMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketCommentMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketTransitionMapper;
import com.enterprisesupport.knowledge.infrastructure.cache.MultiLevelCacheService;
import com.enterprisesupport.knowledge.infrastructure.lock.RedisDistributedLock;
import com.enterprisesupport.knowledge.rag.port.ExperienceRankGateway;
import com.enterprisesupport.knowledge.rag.port.ExperienceSearchGateway;
import com.enterprisesupport.knowledge.rag.port.RagGateway;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class ExperienceOutboxAndFallbackTest extends TicketMapperTestSupport {

    private SupportTicketEntity ticket(long id, String ws, TicketStatus status, String feedback, int version, int rev) {
        var t = new SupportTicketEntity();
        t.setId(id);
        t.setTicketNo("TK-" + id);
        t.setWorkspaceId(ws);
        t.setTitle("HikariPool connection timeout " + id);
        t.setDescription("Connection is not available, request timed out after 30000ms");
        t.setProduct("PostgreSQL");
        t.setProductVersion("16");
        t.setStatus(status);
        t.setFeedback(feedback);
        t.setSolution(feedback != null ? "Increase pool max size and fix connection leak" : null);
        t.setRootCause("Unclosed connections");
        t.setVersion(version);
        t.setSolutionRevision(rev);
        t.setUpdatedAt(OffsetDateTime.now(ZoneOffset.UTC));
        return t;
    }

    @Test
    void feedbackAndReopenEmitTransactionalOutboxEvents() {
        var tickets = mock(SupportTicketMapper.class);
        var comments = mock(TicketCommentMapper.class);
        var transitions = mock(TicketTransitionMapper.class);
        var outbox = mock(ExperienceOutbox.class);
        var service = new TicketService(
                tickets, comments, transitions, mock(RagGateway.class), mock(RedisDistributedLock.class),
                mock(MultiLevelCacheService.class), Runnable::run, mock(PlatformTransactionManager.class),
                mock(TicketCaseFeedbackMapper.class), null, 0.50,
                outbox, null, new SimpleMeterRegistry(), true, 50);

        UUID actor = UUID.randomUUID();
        var t1 = ticket(11L, "ws-1", TicketStatus.RESOLVED, null, 3, 0);
        when(tickets.selectById(11L)).thenReturn(t1);
        when(tickets.update(any(), any())).thenReturn(1);

        service.feedback(11L, 3, DiagnosisPolicy.Outcome.EFFECTIVE, "Close ResultSet cleanly", "Leak", actor, "eng");
        verify(outbox).enqueueUpsert(11L, 4, 4, null);

        var tEffective = ticket(11L, "ws-1", TicketStatus.RESOLVED, "EFFECTIVE", 4, 4);
        when(tickets.selectById(11L)).thenReturn(tEffective);
        service.feedback(11L, 4, DiagnosisPolicy.Outcome.INEFFECTIVE, null, null, actor, "eng");
        verify(outbox).enqueueDelete(11L, 5, 4, null);

        var tClosed = ticket(12L, "ws-1", TicketStatus.CLOSED, "EFFECTIVE", 7, 6);
        when(tickets.selectById(12L)).thenReturn(tClosed);
        service.transitionStatus(12L, TicketStatus.REOPENED, actor, "eng", "reoccurred");
        verify(outbox).enqueueDelete(12L, 8, 6, null);
    }

    @Test
    void diagnosisUsesVectorSearchAndRejectsStaleRevisionBeforeFeedbackRanking() {
        var tickets = mock(SupportTicketMapper.class);
        var outbox = mock(ExperienceOutbox.class);
        var search = mock(ExperienceSearchGateway.class);
        var rank = mock(ExperienceRankGateway.class);
        var registry = new SimpleMeterRegistry();
        var service = new TicketService(
                tickets, mock(TicketCommentMapper.class), mock(TicketTransitionMapper.class),
                mock(RagGateway.class), mock(RedisDistributedLock.class), mock(MultiLevelCacheService.class),
                Runnable::run, mock(PlatformTransactionManager.class),
                null, rank, 0.50, outbox, search, registry, true, 50);

        var current = ticket(200L, "ws-1", TicketStatus.OPEN, null, 0, 0);
        var earlyValid = ticket(1L, "ws-1", TicketStatus.CLOSED, "EFFECTIVE", 5, 5);
        var staleRevision = ticket(2L, "ws-1", TicketStatus.CLOSED, "EFFECTIVE", 9, 9);
        var revokedTicket = ticket(3L, "ws-1", TicketStatus.REOPENED, null, 6, 4);

        when(tickets.selectById(200L)).thenReturn(current);
        when(search.search(eq("ws-1"), eq("PostgreSQL"), eq("16"), eq(200L), anyString(), eq(50), any()))
                .thenReturn(new ExperienceSearchGateway.SearchResult(true, "qwen_local:Qwen3-Embedding-0.6B", List.of(
                        new ExperienceSearchGateway.SearchHit(1L, 5, 0.88),
                        new ExperienceSearchGateway.SearchHit(2L, 4, 0.95), // indexed rev 4 != DB rev 9
                        new ExperienceSearchGateway.SearchHit(3L, 4, 0.99)  // revoked in DB
                )));
        when(tickets.selectList(any())).thenReturn(List.of(earlyValid, staleRevision));

        var diag = service.diagnosis(200L, UUID.randomUUID(), "t-1");
        assertEquals(1, diag.cases().size());
        assertEquals(1L, diag.cases().get(0).ticketId());
        assertEquals(5, diag.cases().get(0).solutionRevision());
        assertEquals(DiagnosisPolicy.SCORE_SOURCE_SEMANTIC, diag.cases().get(0).scoreSource());
        verifyNoInteractions(rank);
        assertEquals(1.0, registry.get("knowledge.experience.diagnosis").tag("path", "vector").counter().count());
    }

    @Test
    void diagnosisDegradesCleanlyWhenVectorIndexUnavailable() {
        var tickets = mock(SupportTicketMapper.class);
        var outbox = mock(ExperienceOutbox.class);
        var search = mock(ExperienceSearchGateway.class);
        var rank = mock(ExperienceRankGateway.class);
        var registry = new SimpleMeterRegistry();
        var service = new TicketService(
                tickets, mock(TicketCommentMapper.class), mock(TicketTransitionMapper.class),
                mock(RagGateway.class), mock(RedisDistributedLock.class), mock(MultiLevelCacheService.class),
                Runnable::run, mock(PlatformTransactionManager.class),
                null, rank, 0.50, outbox, search, registry, true, 50);

        var current = ticket(300L, "ws-1", TicketStatus.OPEN, null, 0, 0);
        var hist = ticket(50L, "ws-1", TicketStatus.RESOLVED, "EFFECTIVE", 4, 4);
        when(tickets.selectById(300L)).thenReturn(current);
        when(search.search(anyString(), anyString(), anyString(), anyLong(), anyString(), anyInt(), any()))
                .thenReturn(ExperienceSearchGateway.SearchResult.unavailable());
        when(tickets.selectList(any())).thenReturn(List.of(hist));
        when(rank.rank(anyString(), any(), any())).thenReturn(Map.of("50", 0.82));

        var diag = service.diagnosis(300L, UUID.randomUUID(), "t-2");
        assertEquals(1, diag.cases().size());
        assertEquals(50L, diag.cases().get(0).ticketId());
        assertEquals(1.0, registry.get("knowledge.experience.diagnosis").tag("path", "fallback").counter().count());
    }

    @Test
    void syncServiceNeverPassesSolutionOrRootCauseAndConvertsRevokedToDelete() {
        var tickets = mock(SupportTicketMapper.class);
        var gateway = mock(ExperienceSearchGateway.class);
        var sync = new ExperienceSyncService(tickets, gateway, new SimpleMeterRegistry());

        var valid = ticket(41L, "ws-1", TicketStatus.RESOLVED, "EFFECTIVE", 4, 4);
        valid.setSolution("SECRET_SOLUTION_TEXT_MUST_NOT_APPEAR");
        valid.setRootCause("SECRET_ROOT_CAUSE_TEXT");
        when(tickets.selectById(41L)).thenReturn(valid);
        when(gateway.index(any(), any())).thenReturn(new ExperienceSearchGateway.IndexResult("applied", true, 4, "m"));

        sync.sync(new ExperienceIndexEvent(1L, 41L, 4, 4, "UPSERT", "tr-1"));
        var captor = org.mockito.ArgumentCaptor.forClass(ExperienceSearchGateway.IndexCommand.class);
        verify(gateway).index(captor.capture(), eq("tr-1"));
        assertEquals("UPSERT", captor.getValue().operation());
        assertFalse(captor.getValue().text().contains("SECRET_SOLUTION_TEXT"));
        assertFalse(captor.getValue().text().contains("SECRET_ROOT_CAUSE"));

        var reopened = ticket(42L, "ws-1", TicketStatus.REOPENED, null, 7, 4);
        when(tickets.selectById(42L)).thenReturn(reopened);
        sync.sync(new ExperienceIndexEvent(2L, 42L, 5, 4, "UPSERT", "tr-2"));
        verify(gateway, times(2)).index(captor.capture(), any());
        assertEquals("DELETE", captor.getValue().operation());
        assertNull(captor.getValue().text());
        assertEquals(7, captor.getValue().businessVersion());
    }

    @Test
    void nonKafkaWorkerHandlesAckRetryAndDeadLetter() {
        var outbox = mock(ExperienceOutbox.class);
        var tickets = mock(SupportTicketMapper.class);
        var gateway = mock(ExperienceSearchGateway.class);
        var registry = new SimpleMeterRegistry();
        var sync = new ExperienceSyncService(tickets, gateway, registry);
        var props = new com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties(
                "0123456789abcdef0123456789abcdef",
                "0123456789abcdef0123456789abcdef",
                java.net.URI.create("http://127.0.0.1:8011"),
                2, 3, false, 3, (short) 1, 8, 4, 2,
                new com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties.PdfStorage("database", "./blobs"),
                new com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties.SearchCache(false, 10, 10, "r1"),
                new com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties.RateLimit(
                        false,
                        new com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties.Budget(100, 10),
                        new com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties.Budget(100, 10)));
        var worker = new ExperienceIndexWorker(outbox, sync, props, registry, true, 3);

        var okMsg = new ExperienceOutbox.Message(1L, 10L, 4, 4, "UPSERT", "t1", 1);
        var retryMsg = new ExperienceOutbox.Message(2L, 11L, 4, 4, "UPSERT", "t2", 1);
        var fatalMsg = new ExperienceOutbox.Message(3L, 12L, 4, 4, "UPSERT", "t3", 3);
        when(outbox.claimBatch(32)).thenReturn(List.of(okMsg, retryMsg, fatalMsg));
        when(tickets.selectById(10L)).thenReturn(ticket(10L, "ws-1", TicketStatus.RESOLVED, "EFFECTIVE", 4, 4));
        when(tickets.selectById(11L)).thenReturn(ticket(11L, "ws-1", TicketStatus.RESOLVED, "EFFECTIVE", 4, 4));
        when(tickets.selectById(12L)).thenReturn(ticket(12L, "ws-1", TicketStatus.RESOLVED, "EFFECTIVE", 4, 4));

        when(gateway.index(any(), eq("t1"))).thenReturn(new ExperienceSearchGateway.IndexResult("applied", true, 4, "m"));
        when(gateway.index(any(), eq("t2"))).thenThrow(new ExperienceSearchGateway.SyncException("503", 503, true));
        when(gateway.index(any(), eq("t3"))).thenThrow(new ExperienceSearchGateway.SyncException("503", 503, true));

        assertEquals(3, worker.pollOnce(32));
        verify(outbox).acknowledge(okMsg);
        verify(outbox).defer(eq(retryMsg), anyString());
        verify(outbox).markDeadLetter(eq(fatalMsg), anyString());
    }
}
