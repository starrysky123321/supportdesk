package com.enterprisesupport.knowledge.domain.ticket.service;

/**
 * Minimal reference-only event published to Kafka for experience index synchronization.
 * Deliberately excludes fault text and solution steps.
 */
public record ExperienceIndexEvent(
        long eventId,
        Long ticketId,
        int businessVersion,
        int solutionRevision,
        String operation,
        String traceId) {
}
