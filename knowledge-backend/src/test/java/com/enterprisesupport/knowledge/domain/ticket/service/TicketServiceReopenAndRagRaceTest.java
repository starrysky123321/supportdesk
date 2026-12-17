package com.enterprisesupport.knowledge.domain.ticket.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.enterprisesupport.knowledge.domain.ticket.model.RagSuggestionStatus;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketCommentMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketTransitionMapper;
import com.enterprisesupport.knowledge.infrastructure.cache.MultiLevelCacheService;
import com.enterprisesupport.knowledge.infrastructure.lock.RedisDistributedLock;
import com.enterprisesupport.knowledge.rag.port.RagGateway;
import com.enterprisesupport.knowledge.rag.port.RagSuggestionResult;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

class TicketServiceReopenAndRagRaceTest extends TicketMapperTestSupport {

    @Test
    void transitionToReopenedAndOpenClearsAssigneeAccountId() {
        var tickets = mock(SupportTicketMapper.class);
        var transitions = mock(TicketTransitionMapper.class);
        var cache = mock(MultiLevelCacheService.class);
        var t = new SupportTicketEntity();
        t.setId(42L);
        t.setStatus(TicketStatus.RESOLVED);
        t.setAssigneeAccountId(UUID.randomUUID());
        t.setVersion(1);
        when(tickets.selectById(42L)).thenReturn(t);
        when(tickets.update(isNull(), any(LambdaUpdateWrapper.class))).thenReturn(1);

        var service = new TicketService(
                tickets,
                mock(TicketCommentMapper.class),
                transitions,
                mock(RagGateway.class),
                mock(RedisDistributedLock.class),
                cache,
                Runnable::run,
                mock(PlatformTransactionManager.class));

        SupportTicketEntity reopened = service.transitionStatus(
                42L, TicketStatus.REOPENED, UUID.randomUUID(), "agent", "need rework");
        assertEquals(TicketStatus.REOPENED, reopened.getStatus());
        assertNull(reopened.getAssigneeAccountId());
    }

    @Test
    void refreshRagUsesTargetedConditionalUpdateWithoutFullEntityUpdateById() {
        var tickets = mock(SupportTicketMapper.class);
        var cache = mock(MultiLevelCacheService.class);
        var rag = mock(RagGateway.class);
        var txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenReturn(new SimpleTransactionStatus());

        var t = new SupportTicketEntity();
        t.setId(7L);
        t.setWorkspaceId("ws-1");
        t.setTitle("Login error");
        t.setDescription("500 on SSO");
        t.setRagStatus(RagSuggestionStatus.PENDING);
        t.setVersion(0);
        when(tickets.selectById(7L)).thenReturn(t);
        when(rag.suggestForTicket("ws-1", "Login error", "500 on SSO", "tr-1"))
                .thenReturn(new RagSuggestionResult(
                        RagSuggestionResult.Status.READY, "Reset token", "[]", 5L, null));
        when(tickets.update(isNull(), any(LambdaUpdateWrapper.class))).thenReturn(1);

        var service = new TicketService(
                tickets,
                mock(TicketCommentMapper.class),
                mock(TicketTransitionMapper.class),
                rag,
                mock(RedisDistributedLock.class),
                cache,
                Runnable::run,
                txManager);

        service.refreshRag(7L, "tr-1");

        verify(tickets, never()).updateById(any(SupportTicketEntity.class));
        verify(tickets, times(1)).update(isNull(), any(LambdaUpdateWrapper.class));
        verify(cache, times(1)).evict("ticket", "7");
    }
}
