package com.enterprisesupport.knowledge.domain.ticket.service;

import com.enterprisesupport.knowledge.domain.ticket.model.RagSuggestionStatus;

import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.infrastructure.cache.MultiLevelCacheService;
import com.enterprisesupport.knowledge.rag.adapter.RagCircuitBreaker;
import com.enterprisesupport.knowledge.infrastructure.lock.RedisDistributedLock;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.*;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
@Component
@ConditionalOnProperty(name="knowledge.scheduler.enabled", havingValue="true", matchIfMissing=true)
public class TicketSlaAndRagCompensationJob {
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(TicketSlaAndRagCompensationJob.class);
    private final SupportTicketMapper tickets; private final TicketService service; private final RagCircuitBreaker breaker; private final MultiLevelCacheService cache; private final MeterRegistry meters; private final RedisDistributedLock locks;
    public TicketSlaAndRagCompensationJob(SupportTicketMapper tickets, TicketService service, RagCircuitBreaker breaker, MultiLevelCacheService cache, MeterRegistry meters, RedisDistributedLock locks) { this.tickets=tickets; this.service=service; this.breaker=breaker; this.cache=cache; this.meters=meters; this.locks=locks; }
    @Scheduled(fixedDelayString="${knowledge.scheduler.sla-delay-ms:60000}")
    public void scanSlaBreaches() {
        withLock("lock:scheduler:sla-scan", () -> {
        var query=new LambdaQueryWrapper<SupportTicketEntity>().eq(SupportTicketEntity::getSlaBreached,false).lt(SupportTicketEntity::getSlaDueAt,OffsetDateTime.now(ZoneOffset.UTC)).notIn(SupportTicketEntity::getStatus,TicketStatus.RESOLVED,TicketStatus.CLOSED).last("LIMIT 200");
        for (var t : tickets.selectList(query)) {
            var update = new LambdaUpdateWrapper<SupportTicketEntity>()
                    .eq(SupportTicketEntity::getId, t.getId())
                    .eq(SupportTicketEntity::getSlaBreached, false)
                    .set(SupportTicketEntity::getSlaBreached, true)
                    .set(SupportTicketEntity::getUpdatedAt, OffsetDateTime.now(ZoneOffset.UTC));
            if (tickets.update(null, update) > 0) {
                cache.evict("ticket", t.getId().toString());
                meters.counter("support_tickets_sla_breached_total").increment();
                LOG.warn("SLA breached for ticket {}", t.getTicketNo());
            }
        }
        });
    }
    @Scheduled(fixedDelayString="${knowledge.scheduler.rag-delay-ms:60000}")
    public void compensateDegradedRagSuggestions() {
        withLock("lock:scheduler:rag-comp", () -> {
        if (breaker.isOpen()) return;
        var query=new LambdaQueryWrapper<SupportTicketEntity>().and(q -> q.eq(SupportTicketEntity::getRagStatus,RagSuggestionStatus.DEGRADED).or(p -> p.eq(SupportTicketEntity::getRagStatus,RagSuggestionStatus.PENDING).lt(SupportTicketEntity::getCreatedAt,OffsetDateTime.now(ZoneOffset.UTC).minusMinutes(2)))).orderByAsc(SupportTicketEntity::getCreatedAt).last("LIMIT 20");
        for (var t:tickets.selectList(query)) { if (breaker.isOpen()) break; try { service.refreshRag(t.getId(), null); } catch (RuntimeException e) { LOG.warn("RAG compensation failed for ticket {}",t.getId(),e); } }
        });
    }
    private void withLock(String key, Runnable action) {
        locks.tryLock(key, Duration.ofSeconds(50)).ifPresent(token -> {
            try { action.run(); } finally { locks.unlock(key, token); }
        });
    }
}
