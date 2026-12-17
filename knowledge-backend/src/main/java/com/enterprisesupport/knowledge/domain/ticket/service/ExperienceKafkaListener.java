package com.enterprisesupport.knowledge.domain.ticket.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * Kafka consumer for knowledge.experience.index.v1 when Kafka and worker mode are active.
 */
@Component
@ConditionalOnProperty(name = {"knowledge.kafka-enabled", "knowledge.worker-enabled"}, havingValue = "true")
public final class ExperienceKafkaListener {
    private static final Logger LOG = LoggerFactory.getLogger(ExperienceKafkaListener.class);

    private final ExperienceSyncService syncService;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;

    public ExperienceKafkaListener(
            ExperienceSyncService syncService,
            ObjectMapper mapper,
            MeterRegistry metrics) {
        this.syncService = syncService;
        this.mapper = mapper;
        this.metrics = metrics;
    }

    @KafkaListener(
            topics = KafkaExperienceDispatch.TOPIC,
            groupId = KafkaExperienceDispatch.GROUP,
            containerFactory = KafkaExperienceDispatch.LISTENER_FACTORY,
            concurrency = "${knowledge.experience.worker-concurrency:2}")
    public void onEvent(String payload) {
        ExperienceIndexEvent event;
        try {
            event = mapper.readValue(payload, ExperienceIndexEvent.class);
        } catch (JsonProcessingException ex) {
            metrics.counter("knowledge.experience.consume", "result", "malformed").increment();
            throw new IllegalArgumentException("Malformed experience index event", ex);
        }
        try {
            syncService.sync(event);
            metrics.counter("knowledge.experience.consume", "result", "ok").increment();
        } catch (RuntimeException ex) {
            metrics.counter("knowledge.experience.consume", "result", "error").increment();
            LOG.warn("Experience index consume failed ticketId={} op={} bv={}: {}",
                    event.ticketId(), event.operation(), event.businessVersion(), ex.getMessage());
            throw ex;
        }
    }
}
