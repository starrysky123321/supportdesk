package com.enterprisesupport.knowledge.domain.ticket.service;

import com.enterprisesupport.knowledge.domain.ticket.port.ExperienceOutbox;
import com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties;
import com.enterprisesupport.knowledge.rag.port.ExperienceSearchGateway;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Non-Kafka outbox polling worker when knowledge.kafka-enabled=false.
 * Shares the exact same ExperienceSyncService and retry/dead-letter semantics.
 */
@Component
@ConditionalOnProperty(name = "knowledge.worker-enabled", havingValue = "true", matchIfMissing = true)
public final class ExperienceIndexWorker {
    private static final Logger LOG = LoggerFactory.getLogger(ExperienceIndexWorker.class);

    private final ExperienceOutbox outbox;
    private final ExperienceSyncService syncService;
    private final KnowledgeProperties properties;
    private final MeterRegistry metrics;
    private final boolean schedulerEnabled;
    private final int maxAttempts;

    public ExperienceIndexWorker(
            ExperienceOutbox outbox,
            ExperienceSyncService syncService,
            KnowledgeProperties properties,
            MeterRegistry metrics,
            @Value("${knowledge.scheduler.enabled:true}") boolean schedulerEnabled,
            @Value("${knowledge.experience.max-attempts:3}") int maxAttempts) {
        this.outbox = outbox;
        this.syncService = syncService;
        this.properties = properties;
        this.metrics = metrics;
        this.schedulerEnabled = schedulerEnabled;
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    @Scheduled(fixedDelayString = "${knowledge.experience.outbox-poll-ms:250}")
    public void scheduledPoll() {
        if (!properties.kafkaEnabled() && schedulerEnabled) {
            pollOnce(32);
        }
    }

    public int pollOnce(int batchSize) {
        int processed = 0;
        for (var message : outbox.claimBatch(batchSize)) {
            processed++;
            var event = new ExperienceIndexEvent(
                    message.id(),
                    message.ticketId(),
                    message.businessVersion(),
                    message.solutionRevision(),
                    message.operation(),
                    message.traceId());
            try {
                syncService.sync(event);
                outbox.acknowledge(message);
                metrics.counter("knowledge.experience.worker", "result", "ok").increment();
            } catch (ExperienceSearchGateway.SyncException ex) {
                if (ex.retryable() && message.dispatchAttempt() < maxAttempts) {
                    outbox.defer(message, ex.getMessage());
                    metrics.counter("knowledge.experience.worker", "result", "retry").increment();
                } else {
                    outbox.markDeadLetter(message, ex.getMessage());
                    metrics.counter("knowledge.experience.worker", "result", "dlt").increment();
                }
                LOG.warn("Experience outbox worker failed ticketId={} attempt={}: {}",
                        message.ticketId(), message.dispatchAttempt(), ex.getMessage());
            } catch (RuntimeException ex) {
                if (message.dispatchAttempt() < maxAttempts) {
                    outbox.defer(message, ex.getMessage());
                    metrics.counter("knowledge.experience.worker", "result", "retry").increment();
                } else {
                    outbox.markDeadLetter(message, ex.getMessage());
                    metrics.counter("knowledge.experience.worker", "result", "dlt").increment();
                }
                LOG.warn("Experience outbox worker unexpected error ticketId={} attempt={}: {}",
                        message.ticketId(), message.dispatchAttempt(), ex.getMessage());
            }
        }
        return processed;
    }
}
