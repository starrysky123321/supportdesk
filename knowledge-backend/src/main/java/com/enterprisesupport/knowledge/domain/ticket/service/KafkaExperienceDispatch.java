package com.enterprisesupport.knowledge.domain.ticket.service;

import com.enterprisesupport.knowledge.domain.ticket.port.ExperienceOutbox;
import com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties;
import com.enterprisesupport.knowledge.rag.port.ExperienceSearchGateway;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.util.backoff.FixedBackOff;

/**
 * Dedicated Kafka outbox relay and isolated listener container/DLT configuration for experience vectors.
 * Strictly separated from document knowledge.index.requested.v1 and its DLT.
 */
@Component
@ConditionalOnProperty(name = "knowledge.kafka-enabled", havingValue = "true")
public final class KafkaExperienceDispatch {
    public static final String TOPIC = "knowledge.experience.index.v1";
    public static final String DEAD_LETTER_TOPIC = TOPIC + ".DLT";
    public static final String GROUP = "knowledge-experience-workers-v1";
    public static final String LISTENER_FACTORY = "experienceKafkaListenerContainerFactory";

    private final ExperienceOutbox outbox;
    private final KafkaTemplate<String, String> kafka;
    private final ObjectMapper mapper;
    private final MeterRegistry metrics;
    private final boolean schedulerEnabled;

    public KafkaExperienceDispatch(
            ExperienceOutbox outbox,
            KafkaTemplate<String, String> kafka,
            ObjectMapper mapper,
            MeterRegistry metrics,
            @Value("${knowledge.scheduler.enabled:true}") boolean schedulerEnabled) {
        this.outbox = outbox;
        this.kafka = kafka;
        this.mapper = mapper;
        this.metrics = metrics;
        this.schedulerEnabled = schedulerEnabled;
    }

    @Scheduled(fixedDelayString = "${knowledge.experience.outbox-poll-ms:150}")
    public void scheduledRelay() {
        if (schedulerEnabled) {
            relay();
        }
    }

    public int relay() {
        int sent = 0;
        boolean unavailable = false;
        for (var message : outbox.claimBatch(32)) {
            String errorMessage = null;
            if (!unavailable) {
                String key = String.valueOf(message.ticketId());
                String payload = serialize(message);
                try {
                    kafka.send(TOPIC, key, payload).get(5, TimeUnit.SECONDS);
                    sent++;
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return sent;
                } catch (KafkaException | ExecutionException | TimeoutException failure) {
                    unavailable = true;
                    errorMessage = failure.getMessage();
                }
            } else {
                errorMessage = "Kafka broker unavailable during batch";
            }
            if (unavailable) {
                outbox.defer(message, errorMessage);
            } else {
                outbox.acknowledge(message);
            }
            metrics.counter("knowledge.experience.dispatch", "result", unavailable ? "deferred" : "sent").increment();
        }
        return sent;
    }

    private String serialize(ExperienceOutbox.Message message) {
        try {
            return mapper.writeValueAsString(new ExperienceIndexEvent(
                    message.id(),
                    message.ticketId(),
                    message.businessVersion(),
                    message.solutionRevision(),
                    message.operation(),
                    message.traceId()));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize experience index event", ex);
        }
    }

    @Bean
    public static NewTopic experienceIndexTopic(KnowledgeProperties config) {
        return TopicBuilder.name(TOPIC)
                .partitions(config.kafkaPartitions())
                .replicas(config.kafkaReplicas())
                .build();
    }

    @Bean
    public static NewTopic experienceIndexDeadLetters(KnowledgeProperties config) {
        return TopicBuilder.name(DEAD_LETTER_TOPIC)
                .partitions(config.kafkaPartitions())
                .replicas(config.kafkaReplicas())
                .build();
    }

    @Bean(name = LISTENER_FACTORY)
    public static ConcurrentKafkaListenerContainerFactory<String, String> experienceKafkaListenerContainerFactory(
            ConsumerFactory<String, String> consumerFactory,
            @Qualifier("experienceEventErrorHandler") DefaultErrorHandler errorHandler) {
        var factory = new ConcurrentKafkaListenerContainerFactory<String, String>();
        factory.setConsumerFactory(consumerFactory);
        factory.setCommonErrorHandler(errorHandler);
        return factory;
    }

    @Bean(name = "experienceEventErrorHandler")
    public static DefaultErrorHandler experienceEventErrorHandler(
            KafkaTemplate<String, String> kafka,
            MeterRegistry metrics,
            @Value("${knowledge.experience.kafka-retry-backoff-ms:500}") long backoffMs,
            @Value("${knowledge.experience.kafka-max-retries:2}") long maxRetries) {
        var recoverer = new DeadLetterPublishingRecoverer(kafka,
                (record, error) -> {
                    metrics.counter("knowledge.experience.consume", "result", "dlt").increment();
                    return new TopicPartition(DEAD_LETTER_TOPIC, record.partition());
                });
        recoverer.setFailIfSendResultIsError(true);
        var handler = new DefaultErrorHandler(recoverer, new FixedBackOff(backoffMs, maxRetries));
        handler.addNotRetryableExceptions(
                IllegalArgumentException.class,
                ExperienceSearchGateway.NonRetryableSyncException.class);
        return handler;
    }
}
