package com.enterprisesupport.knowledge.domain.ticket.service;

import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.rag.port.ExperienceSearchGateway;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Reconciles an outbox/Kafka reference event against authoritative support_tickets state
 * and forwards safe upsert/delete commands (no solution text) to Python pgvector.
 */
@Service
public class ExperienceSyncService {
    private static final Logger LOG = LoggerFactory.getLogger(ExperienceSyncService.class);

    private final SupportTicketMapper tickets;
    private final ExperienceSearchGateway gateway;
    private final MeterRegistry metrics;

    public ExperienceSyncService(
            SupportTicketMapper tickets,
            ExperienceSearchGateway gateway,
            MeterRegistry metrics) {
        this.tickets = tickets;
        this.gateway = gateway;
        this.metrics = metrics;
    }

    public ExperienceSearchGateway.IndexResult sync(ExperienceIndexEvent event) {
        if (event == null || event.ticketId() == null) {
            throw new IllegalArgumentException("Missing ticketId in experience index event");
        }
        SupportTicketEntity ticket = tickets.selectById(event.ticketId());
        ExperienceSearchGateway.IndexCommand command;

        if ("DELETE".equalsIgnoreCase(event.operation())) {
            command = new ExperienceSearchGateway.IndexCommand(
                    event.ticketId(),
                    ticket == null ? null : ticket.getWorkspaceId(),
                    ticket == null ? null : ticket.getProduct(),
                    ticket == null ? null : ticket.getProductVersion(),
                    event.businessVersion(),
                    event.solutionRevision(),
                    "DELETE",
                    null);
        } else if (isIndexEligible(ticket)) {
            int version = Math.max(event.businessVersion(), ticket.getVersion() == null ? 0 : ticket.getVersion());
            int rev = ticket.getSolutionRevision();
            command = new ExperienceSearchGateway.IndexCommand(
                    ticket.getId(),
                    ticket.getWorkspaceId(),
                    ticket.getProduct(),
                    ticket.getProductVersion(),
                    version,
                    rev,
                    "UPSERT",
                    DiagnosisPolicy.rankText(ticket));
        } else {
            int version = ticket == null || ticket.getVersion() == null
                    ? event.businessVersion()
                    : Math.max(event.businessVersion(), ticket.getVersion());
            int rev = ticket == null ? event.solutionRevision() : ticket.getSolutionRevision();
            command = new ExperienceSearchGateway.IndexCommand(
                    event.ticketId(),
                    ticket == null ? null : ticket.getWorkspaceId(),
                    ticket == null ? null : ticket.getProduct(),
                    ticket == null ? null : ticket.getProductVersion(),
                    version,
                    rev,
                    "DELETE",
                    null);
        }

        ExperienceSearchGateway.IndexResult result = gateway.index(command, event.traceId());
        String statusTag = result.status() == null ? "unknown" : result.status();
        metrics.counter("knowledge.experience.sync", "operation", command.operation(), "result", statusTag).increment();
        LOG.debug("Experience index sync ticketId={} op={} bv={} rev={} result={}",
                command.ticketId(), command.operation(), command.businessVersion(),
                command.solutionRevision(), statusTag);
        return result;
    }

    static boolean isIndexEligible(SupportTicketEntity ticket) {
        return ticket != null
                && DiagnosisPolicy.finished(ticket)
                && "EFFECTIVE".equals(ticket.getFeedback())
                && ticket.getWorkspaceId() != null && !ticket.getWorkspaceId().isBlank()
                && ticket.getProduct() != null && !ticket.getProduct().isBlank()
                && ticket.getProductVersion() != null && !ticket.getProductVersion().isBlank()
                && ticket.getSolution() != null && !ticket.getSolution().isBlank()
                && !DiagnosisPolicy.rankText(ticket).isBlank();
    }
}
