package com.enterprisesupport.knowledge.domain.ticket.service;

import com.enterprisesupport.knowledge.domain.ticket.port.ExperienceOutbox;
import com.enterprisesupport.knowledge.rag.port.ExperienceSearchGateway;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;

/**
 * Repeatable, concurrency-safe backfill for pre-existing EFFECTIVE tickets.
 * Enqueues missing (ticket_id, business_version) rows into experience_index_outbox
 * and can optionally sync immediately when invoked as a one-shot CLI or admin action.
 */
@Service
public class ExperienceBackfillService {
    private static final Logger LOG = LoggerFactory.getLogger(ExperienceBackfillService.class);

    public record BackfillReport(int enqueued, int synced, int failed, long pendingOutbox, long deadLetteredOutbox) {
    }

    private final ExperienceOutbox outbox;
    private final ExperienceSyncService syncService;
    private final Optional<KafkaExperienceDispatch> kafkaDispatch;

    public ExperienceBackfillService(
            ExperienceOutbox outbox,
            ExperienceSyncService syncService,
            Optional<KafkaExperienceDispatch> kafkaDispatch) {
        this.outbox = outbox;
        this.syncService = syncService;
        this.kafkaDispatch = kafkaDispatch == null ? Optional.empty() : kafkaDispatch;
    }

    public int enqueueMissingEffectiveCases(String traceId) {
        int enqueued = outbox.backfillEffectiveCases(traceId);
        LOG.info("Experience index backfill enqueued {} effective cases", enqueued);
        return enqueued;
    }

    /**
     * Repeatable backfill:
     * 1) Enqueue any EFFECTIVE ticket not yet queued at its current version.
     * 2) If syncImmediately=true, drain via Kafka dispatch (if Kafka active) or sync directly to Python pgvector.
     */
    public BackfillReport runBackfill(boolean syncImmediately, String traceId) {
        int enqueued = enqueueMissingEffectiveCases(traceId);
        int synced = 0;
        int failed = 0;
        if (syncImmediately) {
            if (kafkaDispatch.isPresent()) {
                int batch;
                do {
                    batch = kafkaDispatch.get().relay();
                    synced += batch;
                } while (batch > 0);
            } else {
                while (true) {
                    var claimed = outbox.claimBatch(64);
                    if (claimed.isEmpty()) {
                        break;
                    }
                    for (var message : claimed) {
                        var event = new ExperienceIndexEvent(
                                message.id(),
                                message.ticketId(),
                                message.businessVersion(),
                                message.solutionRevision(),
                                message.operation(),
                                message.traceId());
                        boolean done = false;
                        for (int retry = 0; retry < 4 && !done; retry++) {
                            try {
                                syncService.sync(event);
                                outbox.acknowledge(message);
                                synced++;
                                done = true;
                            } catch (ExperienceSearchGateway.SyncException ex) {
                                if (ex.retryable() && retry < 3) {
                                    try {
                                        Thread.sleep(150L * (retry + 1));
                                    } catch (InterruptedException ie) {
                                        Thread.currentThread().interrupt();
                                        outbox.defer(message, ex.getMessage());
                                        failed++;
                                        break;
                                    }
                                    continue;
                                }
                                failed++;
                                if (ex.retryable()) {
                                    outbox.defer(message, ex.getMessage());
                                } else {
                                    outbox.markDeadLetter(message, ex.getMessage());
                                }
                                break;
                            } catch (RuntimeException ex) {
                                failed++;
                                outbox.defer(message, ex.getMessage());
                                break;
                            }
                        }
                    }
                    if (failed > 0) {
                        break;
                    }
                }
            }
        }
        var stats = outbox.stats();
        return new BackfillReport(enqueued, synced, failed, stats.pending(), stats.deadLettered());
    }

    @Component
    @ConditionalOnProperty(name = "knowledge.experience.backfill-once", havingValue = "true")
    static class OneShotBackfillRunner implements ApplicationRunner {
        private final ExperienceBackfillService backfill;
        private final ConfigurableApplicationContext context;
        private final boolean syncDirect;
        private final boolean exitAfter;

        OneShotBackfillRunner(
                ExperienceBackfillService backfill,
                ConfigurableApplicationContext context,
                @Value("${knowledge.experience.backfill-sync-immediately:true}") boolean syncDirect,
                @Value("${knowledge.experience.backfill-exit:true}") boolean exitAfter) {
            this.backfill = backfill;
            this.context = context;
            this.syncDirect = syncDirect;
            this.exitAfter = exitAfter;
        }

        @Override
        public void run(ApplicationArguments args) {
            BackfillReport report = backfill.runBackfill(syncDirect, "cli-backfill");
            LOG.info("One-shot experience backfill finished: enqueued={} synced={} failed={} pending={} dlt={}",
                    report.enqueued(), report.synced(), report.failed(),
                    report.pendingOutbox(), report.deadLetteredOutbox());
            if (exitAfter) {
                int code = SpringApplication.exit(context, () -> report.failed() > 0 ? 1 : 0);
                System.exit(code);
            }
        }
    }
}
