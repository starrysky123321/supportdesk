package com.enterprisesupport.knowledge.domain.knowledge.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.enterprisesupport.knowledge.domain.knowledge.port.IndexOutbox;
import com.enterprisesupport.knowledge.domain.knowledge.port.VersionCatalog;
import com.enterprisesupport.knowledge.infrastructure.config.KnowledgeProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest
@TestPropertySource(properties = {
        "knowledge.scheduler.enabled=false",
        "knowledge.worker-enabled=false",
        "knowledge.kafka-enabled=false",
        "knowledge.api-enabled=true"
})
class AsyncIndexingConsistencyIT {

    @Autowired JdbcClient jdbcClient;
    @Autowired JdbcTemplate jdbc;
    @Autowired IndexOutbox outbox;
    @Autowired PdfBlobStore blobStore;
    @Autowired KnowledgeProperties baseProperties;
    @Autowired ObjectMapper objectMapper;

    private static final String WS_A = "ws-stage08-a";
    private static final String WS_B = "ws-stage08-b";

    @BeforeEach
    void setup() {
        jdbc.update("INSERT INTO knowledge_backend.workspaces (id) VALUES (?) ON CONFLICT (id) DO NOTHING", WS_A);
        jdbc.update("INSERT INTO knowledge_backend.workspaces (id) VALUES (?) ON CONFLICT (id) DO NOTHING", WS_B);
    }

    private VersionCatalog newCatalog(boolean kafkaEnabled) {
        KnowledgeProperties props = new KnowledgeProperties(
                baseProperties.apiToken(),
                baseProperties.indexToken(),
                baseProperties.indexUrl(),
                baseProperties.workerConcurrency(),
                3,
                kafkaEnabled,
                baseProperties.kafkaPartitions(),
                baseProperties.kafkaReplicas(),
                baseProperties.searchConcurrency(),
                baseProperties.askConcurrency(),
                baseProperties.pdfUploadConcurrency(),
                baseProperties.pdfStorage(),
                baseProperties.searchCache(),
                baseProperties.rateLimit());
        return new VersionCatalog(jdbcClient, outbox, blobStore, props);
    }

    private KnowledgeProperties propsWith(boolean kafkaEnabled, int maxAttempts) {
        return new KnowledgeProperties(
                baseProperties.apiToken(),
                baseProperties.indexToken(),
                baseProperties.indexUrl(),
                2,
                maxAttempts,
                kafkaEnabled,
                baseProperties.kafkaPartitions(),
                baseProperties.kafkaReplicas(),
                baseProperties.searchConcurrency(),
                baseProperties.askConcurrency(),
                baseProperties.pdfUploadConcurrency(),
                baseProperties.pdfStorage(),
                baseProperties.searchCache(),
                baseProperties.rateLimit());
    }

    @Test
    void runStage08Suite() throws Exception {
        String outFile = System.getProperty("stage08.output", "");
        List<Map<String, Object>> scenarios = new ArrayList<>();
        VersionCatalog catalog = newCatalog(true);
        Map<UUID, AtomicInteger> indexCalls = new ConcurrentHashMap<>();
        Set<UUID> purgedIds = ConcurrentHashMap.newKeySet();
        Set<UUID> failOnceRetryable = ConcurrentHashMap.newKeySet();
        IndexClient indexClient = mock(IndexClient.class);
        doAnswer(inv -> {
            VersionCatalog.IndexJob job = inv.getArgument(0);
            indexCalls.computeIfAbsent(job.id(), k -> new AtomicInteger()).incrementAndGet();
            if (failOnceRetryable.remove(job.id())) {
                throw new IndexClient.Failure("Simulated transient 503 from RAG indexer", 503);
            }
            return null;
        }).when(indexClient).index(any(VersionCatalog.IndexJob.class));
        doAnswer(inv -> {
            UUID vid = inv.getArgument(0);
            purgedIds.add(vid);
            return null;
        }).when(indexClient).purge(any(UUID.class));
        PublicationWorker worker = new PublicationWorker(
                catalog, indexClient, blobStore, propsWith(true, 3), new SimpleMeterRegistry());

        try {
            // 1. Upload then delete while indexing is in-flight -> late publish must NOT resurrect
            {
                String doc = "doc-s08-del-" + UUID.randomUUID().toString().substring(0, 8);
                catalog.submit(WS_A, doc, "Body v1", VersionCatalog.Metadata.EMPTY);
                var claimed = catalog.claimNext(3).orElseThrow();
                catalog.deleteDocument(WS_A, doc);
                boolean latePublished = catalog.publish(claimed);
                var published = catalog.published(WS_A, doc);
                worker.purgeRetiredVersion();
                boolean passed = !latePublished && published.isEmpty();
                scenarios.add(Map.of(
                        "id", "idx-01-upload-then-delete-late-write",
                        "passed", passed,
                        "late_publish_returned", latePublished,
                        "published_present_after_delete", published.isPresent(),
                        "false_resurrection", published.isPresent()));
                assertTrue(passed);
            }

            // 2. Delete then recreate same doc with identical content -> late v1 cannot overwrite v2
            {
                String doc = "doc-s08-recreate-" + UUID.randomUUID().toString().substring(0, 8);
                catalog.submit(WS_A, doc, "Identical content", VersionCatalog.Metadata.EMPTY);
                var v1 = catalog.claimNext(3).orElseThrow();
                catalog.deleteDocument(WS_A, doc);
                var v2Status = catalog.submit(WS_A, doc, "Identical content", VersionCatalog.Metadata.EMPTY);
                var v2 = catalog.claimDispatched(
                        jdbc.queryForObject(
                                "SELECT id FROM knowledge_backend.document_versions WHERE workspace_id=? AND document_id=? AND version_number=?",
                                UUID.class, WS_A, doc, v2Status.versionNumber())).orElseThrow();
                assertTrue(catalog.publish(v2));
                boolean staleV1Published = catalog.publish(v1);
                var published = catalog.published(WS_A, doc).orElseThrow();
                boolean passed = !staleV1Published && published.versionNumber() == 2L;
                scenarios.add(Map.of(
                        "id", "idx-02-delete-recreate-stale-v1",
                        "passed", passed,
                        "stale_v1_publish_returned", staleV1Published,
                        "final_published_version", published.versionNumber(),
                        "false_resurrection", staleV1Published));
                assertTrue(passed);
            }

            // 3. Duplicate & out-of-order Kafka delivery (v2 before v1, then duplicate v2)
            {
                String doc = "doc-s08-ooo-" + UUID.randomUUID().toString().substring(0, 8);
                catalog.submit(WS_A, doc, "Content v1", VersionCatalog.Metadata.EMPTY);
                catalog.submit(WS_A, doc, "Content v2", VersionCatalog.Metadata.EMPTY);
                UUID v1Id = jdbc.queryForObject(
                        "SELECT id FROM knowledge_backend.document_versions WHERE workspace_id=? AND document_id=? AND version_number=1",
                        UUID.class, WS_A, doc);
                UUID v2Id = jdbc.queryForObject(
                        "SELECT id FROM knowledge_backend.document_versions WHERE workspace_id=? AND document_id=? AND version_number=2",
                        UUID.class, WS_A, doc);
                // Out-of-order: v2 consumed first, then duplicate v2, then late v1
                worker.consume(v2Id.toString());
                worker.consume(v2Id.toString()); // duplicate delivery
                worker.consume(v1Id.toString()); // out-of-order older version
                var published = catalog.published(WS_A, doc).orElseThrow();
                int v2Calls = indexCalls.getOrDefault(v2Id, new AtomicInteger()).get();
                boolean passed = published.versionNumber() == 2L && v2Calls == 1;
                scenarios.add(Map.of(
                        "id", "idx-03-duplicate-and-out-of-order-kafka",
                        "passed", passed,
                        "v2_index_calls", v2Calls,
                        "final_published_version", published.versionNumber(),
                        "duplicate_side_effect", v2Calls > 1));
                assertTrue(passed);
            }

            // 4. Failure retry & recovery via PublicationWorker + Outbox
            {
                String doc = "doc-s08-retry-" + UUID.randomUUID().toString().substring(0, 8);
                catalog.submit(WS_A, doc, "Retry content", VersionCatalog.Metadata.EMPTY);
                UUID v1Id = jdbc.queryForObject(
                        "SELECT id FROM knowledge_backend.document_versions WHERE workspace_id=? AND document_id=? AND version_number=1",
                        UUID.class, WS_A, doc);
                failOnceRetryable.add(v1Id);
                worker.consume(v1Id.toString()); // fails attempt 1, schedules retry
                var afterFail = catalog.status(WS_A, doc, 1).orElseThrow();
                // Make retry immediately available for deterministic test
                jdbc.update("UPDATE knowledge_backend.document_versions SET available_at = now() - interval '1 second' WHERE id = ?", v1Id);
                worker.consume(v1Id.toString()); // succeeds attempt 2
                var published = catalog.published(WS_A, doc).orElseThrow();
                int v1Calls = indexCalls.getOrDefault(v1Id, new AtomicInteger()).get();
                boolean passed = "PENDING".equals(afterFail.status())
                        && published.versionNumber() == 1L
                        && v1Calls == 2;
                scenarios.add(Map.of(
                        "id", "idx-04-failure-retry-and-recovery",
                        "passed", passed,
                        "status_after_transient_failure", afterFail.status(),
                        "total_index_attempts", v1Calls,
                        "final_published_version", published.versionNumber()));
                assertTrue(passed);
            }

            // 5. Outbox claim/defer/stale-ack guard
            {
                String doc = "doc-s08-outbox-" + UUID.randomUUID().toString().substring(0, 8);
                catalog.submit(WS_A, doc, "Outbox guard body", VersionCatalog.Metadata.EMPTY);
                UUID v1Id = jdbc.queryForObject(
                        "SELECT id FROM knowledge_backend.document_versions WHERE workspace_id=? AND document_id=? AND version_number=1",
                        UUID.class, WS_A, doc);
                // Claim batch and find our job
                jdbc.update("DELETE FROM knowledge_backend.index_outbox WHERE job_id <> ?", v1Id);
                var batch1 = outbox.claimBatch();
                assertEquals(1, batch1.size());
                var msg1 = batch1.get(0);
                outbox.defer(msg1);
                // Force available immediately so attempt 2 can claim
                jdbc.update("UPDATE knowledge_backend.index_outbox SET available_at = now() - interval '1 second' WHERE id = ?", msg1.id());
                var batch2 = outbox.claimBatch();
                assertEquals(1, batch2.size());
                var msg2 = batch2.get(0);
                assertEquals(2, msg2.dispatchAttempt());
                // Stale ack with msg1 (attempt=1) must NOT delete row owned by attempt=2
                outbox.acknowledge(msg1);
                Integer remainingAfterStaleAck = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM knowledge_backend.index_outbox WHERE id = ?", Integer.class, msg1.id());
                outbox.acknowledge(msg2);
                Integer remainingAfterValidAck = jdbc.queryForObject(
                        "SELECT COUNT(*) FROM knowledge_backend.index_outbox WHERE id = ?", Integer.class, msg2.id());
                boolean passed = Integer.valueOf(1).equals(remainingAfterStaleAck)
                        && Integer.valueOf(0).equals(remainingAfterValidAck);
                scenarios.add(Map.of(
                        "id", "idx-05-outbox-defer-and-stale-ack-guard",
                        "passed", passed,
                        "remaining_after_stale_ack", remainingAfterStaleAck,
                        "remaining_after_valid_ack", remainingAfterValidAck));
                assertTrue(passed);
            }

            // 6. Cross-workspace isolation
            {
                String sharedDoc = "doc-s08-shared-" + UUID.randomUUID().toString().substring(0, 8);
                catalog.submit(WS_A, sharedDoc, "WS A body", VersionCatalog.Metadata.EMPTY);
                catalog.submit(WS_B, sharedDoc, "WS B body", VersionCatalog.Metadata.EMPTY);
                UUID idA = jdbc.queryForObject(
                        "SELECT id FROM knowledge_backend.document_versions WHERE workspace_id=? AND document_id=? AND version_number=1",
                        UUID.class, WS_A, sharedDoc);
                UUID idB = jdbc.queryForObject(
                        "SELECT id FROM knowledge_backend.document_versions WHERE workspace_id=? AND document_id=? AND version_number=1",
                        UUID.class, WS_B, sharedDoc);
                worker.consume(idA.toString());
                worker.consume(idB.toString());
                catalog.deleteDocument(WS_A, sharedDoc);
                boolean passed = catalog.published(WS_A, sharedDoc).isEmpty()
                        && catalog.published(WS_B, sharedDoc).isPresent();
                scenarios.add(Map.of(
                        "id", "idx-06-cross-workspace-isolation",
                        "passed", passed,
                        "ws_a_published", catalog.published(WS_A, sharedDoc).isPresent(),
                        "ws_b_published", catalog.published(WS_B, sharedDoc).isPresent()));
                assertTrue(passed);
            }

            // 7. Expired worker lease recovery via reconcileDispatch
            {
                String doc = "doc-s08-lease-" + UUID.randomUUID().toString().substring(0, 8);
                catalog.submit(WS_A, doc, "Lease recovery body", VersionCatalog.Metadata.EMPTY);
                UUID v1Id = jdbc.queryForObject(
                        "SELECT id FROM knowledge_backend.document_versions WHERE workspace_id=? AND document_id=? AND version_number=1",
                        UUID.class, WS_A, doc);
                var claimed = catalog.claimDispatched(v1Id).orElseThrow();
                assertEquals(1, claimed.attempt());
                // Simulate worker crash & lease expiration
                jdbc.update("UPDATE knowledge_backend.document_versions SET lease_until = now() - interval '1 minute' WHERE id = ?", v1Id);
                catalog.reconcileDispatch(3);
                // Reclaimed by worker 2 -> attempt 2 succeeds; stale attempt 1 publish rejected
                worker.consume(v1Id.toString());
                boolean staleAttempt1Publish = catalog.publish(claimed);
                var published = catalog.published(WS_A, doc).orElseThrow();
                boolean passed = !staleAttempt1Publish && published.versionNumber() == 1L;
                scenarios.add(Map.of(
                        "id", "idx-07-expired-lease-reconcile-recovery",
                        "passed", passed,
                        "stale_attempt1_publish_returned", staleAttempt1Publish,
                        "final_published_version", published.versionNumber()));
                assertTrue(passed);
            }
        } finally {
            worker.shutdown();
        }

        long passedCount = scenarios.stream().filter(s -> Boolean.TRUE.equals(s.get("passed"))).count();
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("total_scenarios", scenarios.size());
        report.put("passed", passedCount);
        report.put("failed", scenarios.size() - passedCount);
        report.put("scenarios", scenarios);
        String json = objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(report);
        System.out.println("STAGE08_RESULT_BEGIN\n" + json + "\nSTAGE08_RESULT_END");
        if (!outFile.isBlank()) {
            Path p = Path.of(outFile);
            Files.createDirectories(p.getParent());
            Files.writeString(p, json + "\n");
        }
    }
}
