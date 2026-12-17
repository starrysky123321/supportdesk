package com.enterprisesupport.knowledge.domain.ticket.service;

import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.enterprisesupport.knowledge.infrastructure.cache.MultiLevelCacheService;
import com.enterprisesupport.knowledge.infrastructure.web.BusinessException;
import com.enterprisesupport.knowledge.infrastructure.web.ErrorCode;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.infrastructure.lock.RedisDistributedLock;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketCommentMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketTransitionMapper;
import com.enterprisesupport.knowledge.rag.port.RagGateway;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
class TicketStateMachineAndServiceTest extends TicketMapperTestSupport {
    @Test void stateMachineAndOptimisticConflict() {
        assertTrue(TicketStatus.OPEN.canTransitionTo(TicketStatus.ASSIGNED)); assertFalse(TicketStatus.OPEN.canTransitionTo(TicketStatus.RESOLVED)); assertTrue(TicketStatus.CLOSED.canTransitionTo(TicketStatus.REOPENED));
        var tickets=mock(SupportTicketMapper.class); var t=new SupportTicketEntity(); t.setId(1L); t.setStatus(TicketStatus.OPEN); when(tickets.selectById(1L)).thenReturn(t);
        var service=new TicketService(tickets,mock(TicketCommentMapper.class),mock(TicketTransitionMapper.class),mock(RagGateway.class),mock(RedisDistributedLock.class),mock(MultiLevelCacheService.class),Runnable::run,mock(PlatformTransactionManager.class));
        var invalid=assertThrows(BusinessException.class,()->service.transitionStatus(1L,TicketStatus.RESOLVED,UUID.randomUUID(),"agent",null)); assertEquals(ErrorCode.INVALID_STATE_TRANSITION,invalid.getErrorCode());
        var conflict=assertThrows(BusinessException.class,()->service.transitionStatus(1L,TicketStatus.ASSIGNED,UUID.randomUUID(),"agent",null)); assertEquals(ErrorCode.CONFLICT,conflict.getErrorCode());
    }
}
