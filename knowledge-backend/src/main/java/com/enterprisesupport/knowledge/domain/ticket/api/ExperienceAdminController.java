package com.enterprisesupport.knowledge.domain.ticket.api;

import static com.enterprisesupport.knowledge.domain.iam.service.AccessGrant.ATTRIBUTE;

import com.enterprisesupport.knowledge.domain.iam.service.AccessGrant;
import com.enterprisesupport.knowledge.domain.ticket.port.ExperienceOutbox;
import com.enterprisesupport.knowledge.domain.ticket.service.ExperienceBackfillService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Admin operations & observability for the experience vector index and outbox.
 */
@RestController
@ConditionalOnProperty(name = "knowledge.api-enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping("/api/knowledge/admin/experience")
public final class ExperienceAdminController {
    private final ExperienceBackfillService backfill;
    private final ExperienceOutbox outbox;
    private final MeterRegistry metrics;

    public ExperienceAdminController(
            ExperienceBackfillService backfill,
            ExperienceOutbox outbox,
            MeterRegistry metrics) {
        this.backfill = backfill;
        this.outbox = outbox;
        this.metrics = metrics;
    }

    @PostMapping("/backfill")
    public ExperienceBackfillService.BackfillReport triggerBackfill(
            @RequestAttribute(ATTRIBUTE) AccessGrant grant,
            @RequestParam(name = "sync", defaultValue = "false") boolean syncImmediately) {
        grant.requireAdmin();
        return backfill.runBackfill(syncImmediately, "admin-backfill");
    }

    @GetMapping("/status")
    public Map<String, Object> status(@RequestAttribute(ATTRIBUTE) AccessGrant grant) {
        grant.requireAdmin();
        var stats = outbox.stats();
        var body = new LinkedHashMap<String, Object>();
        body.put("outboxPending", stats.pending());
        body.put("outboxDeadLettered", stats.deadLettered());
        body.put("dispatchSent", counterSum("knowledge.experience.dispatch", "result", "sent"));
        body.put("dispatchDeferred", counterSum("knowledge.experience.dispatch", "result", "deferred"));
        body.put("consumeOk", counterSum("knowledge.experience.consume", "result", "ok"));
        body.put("consumeDlt", counterSum("knowledge.experience.consume", "result", "dlt"));
        body.put("consumeError", counterSum("knowledge.experience.consume", "result", "error"));
        body.put("searchDegraded", counterSum("knowledge.experience.diagnosis", "path", "fallback"));
        body.put("searchVector", counterSum("knowledge.experience.diagnosis", "path", "vector"));
        return body;
    }

    private long counterSum(String name, String key, String value) {
        return Math.round(metrics.find(name).tags(key, value).counters().stream()
                .mapToDouble(Counter::count)
                .sum());
    }
}
