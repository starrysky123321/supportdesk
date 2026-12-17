package com.enterprisesupport.knowledge.domain.ticket.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.enterprisesupport.knowledge.domain.ticket.model.RagSuggestionStatus;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketCaseFeedbackEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketCommentEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketPriority;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketTransitionEntity;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketCaseFeedbackMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.ExperienceOutbox;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketCommentMapper;
import com.enterprisesupport.knowledge.domain.ticket.port.TicketTransitionMapper;
import com.enterprisesupport.knowledge.infrastructure.cache.MultiLevelCacheService;
import com.enterprisesupport.knowledge.infrastructure.lock.RedisDistributedLock;
import com.enterprisesupport.knowledge.infrastructure.web.BusinessException;
import com.enterprisesupport.knowledge.infrastructure.web.ErrorCode;
import com.enterprisesupport.knowledge.infrastructure.web.TraceIdFilter;
import com.enterprisesupport.knowledge.rag.port.ExperienceRankGateway;
import com.enterprisesupport.knowledge.rag.port.ExperienceSearchGateway;
import com.enterprisesupport.knowledge.rag.port.RagGateway;
import com.enterprisesupport.knowledge.rag.port.RagSuggestionResult;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class TicketService {
    public record CaseFeedbackSummary(Long sourceTicketId, int helpfulCount, int unhelpfulCount, String myFeedback) {}

    private final SupportTicketMapper tickets;
    private final TicketCommentMapper comments;
    private final TicketTransitionMapper transitions;
    private final RagGateway rag;
    private final RedisDistributedLock lock;
    private final MultiLevelCacheService cache;
    private final Executor executor;
    private final TransactionTemplate transactions;
    private final TicketCaseFeedbackMapper caseFeedbacks;
    private final ExperienceRankGateway experienceRank;
    private final double experienceMinScore;
    private final ExperienceOutbox experienceOutbox;
    private final ExperienceSearchGateway experienceSearch;
    private final MeterRegistry metrics;
    private final boolean experienceIndexEnabled;
    private final int experienceSearchTopK;
    private boolean slotAwareClarify = true;
    private boolean allowCannotSupplement = true;

    public TicketService(
            SupportTicketMapper tickets,
            TicketCommentMapper comments,
            TicketTransitionMapper transitions,
            RagGateway rag,
            RedisDistributedLock lock,
            MultiLevelCacheService cache,
            @Qualifier("ragAsyncExecutor") Executor executor,
            PlatformTransactionManager manager) {
        this(tickets, comments, transitions, rag, lock, cache, executor, manager,
                null, null, DiagnosisPolicy.DEFAULT_SEMANTIC_MIN_SCORE,
                null, null, null, false, 50);
    }

    public TicketService(
            SupportTicketMapper tickets,
            TicketCommentMapper comments,
            TicketTransitionMapper transitions,
            RagGateway rag,
            RedisDistributedLock lock,
            MultiLevelCacheService cache,
            @Qualifier("ragAsyncExecutor") Executor executor,
            PlatformTransactionManager manager,
            TicketCaseFeedbackMapper caseFeedbacks,
            ExperienceRankGateway experienceRank,
            double experienceMinScore) {
        this(tickets, comments, transitions, rag, lock, cache, executor, manager,
                caseFeedbacks, experienceRank, experienceMinScore,
                null, null, null, false, 50);
    }

    @Autowired
    public TicketService(
            SupportTicketMapper tickets,
            TicketCommentMapper comments,
            TicketTransitionMapper transitions,
            RagGateway rag,
            RedisDistributedLock lock,
            MultiLevelCacheService cache,
            @Qualifier("ragAsyncExecutor") Executor executor,
            PlatformTransactionManager manager,
            TicketCaseFeedbackMapper caseFeedbacks,
            ExperienceRankGateway experienceRank,
            @Value("${knowledge.rag.experience-min-score:0.50}") double experienceMinScore,
            @Autowired(required = false) ExperienceOutbox experienceOutbox,
            @Autowired(required = false) ExperienceSearchGateway experienceSearch,
            @Autowired(required = false) MeterRegistry metrics,
            @Value("${knowledge.rag.experience-index-enabled:true}") boolean experienceIndexEnabled,
            @Value("${knowledge.rag.experience-search-top-k:50}") int experienceSearchTopK) {
        this.tickets = tickets;
        this.comments = comments;
        this.transitions = transitions;
        this.rag = rag;
        this.lock = lock;
        this.cache = cache;
        this.executor = executor;
        this.transactions = new TransactionTemplate(manager);
        this.transactions.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.caseFeedbacks = caseFeedbacks;
        this.experienceRank = experienceRank;
        this.experienceMinScore = experienceMinScore;
        this.experienceOutbox = experienceOutbox;
        this.experienceSearch = experienceSearch;
        this.metrics = metrics;
        this.experienceIndexEnabled = experienceIndexEnabled;
        this.experienceSearchTopK = Math.max(3, Math.min(200, experienceSearchTopK));
    }

    @Autowired(required = false)
    void configureDiagnosisDecision(
            @Value("${knowledge.diagnosis.slot-aware-clarify:true}") boolean slotAwareClarify,
            @Value("${knowledge.diagnosis.allow-cannot-supplement:true}") boolean allowCannotSupplement) {
        this.slotAwareClarify = slotAwareClarify;
        this.allowCannotSupplement = allowCannotSupplement;
    }

    @Transactional
    public SupportTicketEntity createTicket(
            String workspaceId,
            String title,
            String description,
            TicketPriority priority,
            UUID reporterId,
            String operatorName,
            String traceId) {
        return createTicket(workspaceId, title, description, priority, reporterId, operatorName, traceId, null, null);
    }

    @Transactional
    public SupportTicketEntity createTicket(String workspaceId, String title, String description,
            TicketPriority priority, UUID reporterId, String operatorName, String traceId,
            String product, String productVersion) {
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var ticket = new SupportTicketEntity();
        ticket.setTicketNo(
                "TK-"
                        + now.format(DateTimeFormatter.BASIC_ISO_DATE)
                        + "-"
                        + UUID.randomUUID().toString().replace("-", ""));
        ticket.setWorkspaceId(workspaceId);
        ticket.setTitle(title);
        ticket.setDescription(description);
        ticket.setProduct(clean(product));
        ticket.setProductVersion(clean(productVersion));
        ticket.setPriority(priority);
        ticket.setStatus(TicketStatus.OPEN);
        ticket.setReporterAccountId(reporterId);
        ticket.setRagStatus(RagSuggestionStatus.PENDING);
        ticket.setSlaDueAt(now.plusHours(priority.slaHours()));
        ticket.setSlaBreached(false);
        ticket.setVersion(0);
        ticket.setCreatedAt(now);
        ticket.setUpdatedAt(now);
        tickets.insert(ticket);
        recordTransition(ticket.getId(), null, TicketStatus.OPEN, reporterId, operatorName, null);
        scheduleRag(ticket, traceId);
        return ticket;
    }

    private void scheduleRag(SupportTicketEntity ticket, String traceId) {
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            executor.execute(() -> refreshRag(ticket.getId(), traceId));
                        } catch (RuntimeException rejected) {
                            markDegraded(ticket.getId(), ticket.getClarificationRounds());
                        }
                    }
                });
    }

    public DiagnosisPolicy.Diagnosis diagnosis(Long id) {
        return diagnosis(id, null, null);
    }

    public DiagnosisPolicy.Diagnosis diagnosis(Long id, UUID actorId, String traceId) {
        var ticket = require(id);
        var question = DiagnosisPolicy.question(ticket, slotAwareClarify);
        boolean manual = DiagnosisPolicy.requiresManual(ticket, question);
        var cases = List.<DiagnosisPolicy.Related>of();
        if (ticket.getProduct() != null && ticket.getProductVersion() != null) {
            boolean usedVectorIndex = false;
            if (experienceIndexEnabled && experienceSearch != null) {
                var searchResult = experienceSearch.search(
                        ticket.getWorkspaceId(),
                        ticket.getProduct(),
                        ticket.getProductVersion(),
                        id,
                        DiagnosisPolicy.rankText(ticket),
                        experienceSearchTopK,
                        traceId);
                if (searchResult.available() && searchResult.hits() != null && !searchResult.hits().isEmpty()) {
                    List<Long> hitIds = searchResult.hits().stream()
                            .map(ExperienceSearchGateway.SearchHit::ticketId)
                            .toList();
                    List<SupportTicketEntity> fetched = tickets.selectList(new LambdaQueryWrapper<SupportTicketEntity>()
                            .eq(SupportTicketEntity::getWorkspaceId, ticket.getWorkspaceId())
                            .eq(SupportTicketEntity::getProduct, ticket.getProduct())
                            .eq(SupportTicketEntity::getProductVersion, ticket.getProductVersion())
                            .eq(SupportTicketEntity::getFeedback, "EFFECTIVE")
                            .in(SupportTicketEntity::getStatus, TicketStatus.RESOLVED, TicketStatus.CLOSED)
                            .ne(SupportTicketEntity::getId, id)
                            .in(SupportTicketEntity::getId, hitIds));
                    Map<Long, SupportTicketEntity> byId = new HashMap<>();
                    if (fetched != null) {
                        for (SupportTicketEntity row : fetched) {
                            byId.put(row.getId(), row);
                        }
                    }
                    List<SupportTicketEntity> verified = new ArrayList<>();
                    Map<String, Double> semanticScores = new HashMap<>();
                    for (var hit : searchResult.hits()) {
                        SupportTicketEntity row = byId.get(hit.ticketId());
                        if (row == null || !DiagnosisPolicy.eligibleHistoricalSource(ticket, row)) {
                            continue;
                        }
                        int dbRev = row.getSolutionRevision();
                        if (hit.solutionRevision() != dbRev) {
                            continue;
                        }
                        verified.add(row);
                        semanticScores.put(String.valueOf(row.getId()), hit.similarity());
                    }
                    if (!verified.isEmpty()) {
                        Map<Long, DiagnosisPolicy.FeedbackStats> feedbackStats = loadCaseFeedbackStats(
                                id, actorId, verified.stream().map(SupportTicketEntity::getId).toList());
                        List<DiagnosisPolicy.Related> vectorCases = DiagnosisPolicy.related(
                                ticket, verified, semanticScores, experienceMinScore, feedbackStats);
                        boolean catchingUp = vectorCases.isEmpty()
                                && experienceOutbox != null
                                && experienceOutbox.hasPendingUpsertsForScope(
                                        ticket.getWorkspaceId(), ticket.getProduct(), ticket.getProductVersion());
                        if (!catchingUp) {
                            cases = vectorCases;
                            usedVectorIndex = true;
                            recordDiagnosisPath("vector");
                        }
                    }
                }
            }
            if (!usedVectorIndex) {
                recordDiagnosisPath("fallback");
                var query = new LambdaQueryWrapper<SupportTicketEntity>()
                        .eq(SupportTicketEntity::getWorkspaceId, ticket.getWorkspaceId())
                        .eq(SupportTicketEntity::getProduct, ticket.getProduct())
                        .eq(SupportTicketEntity::getProductVersion, ticket.getProductVersion())
                        .eq(SupportTicketEntity::getFeedback, "EFFECTIVE")
                        .in(SupportTicketEntity::getStatus, TicketStatus.RESOLVED, TicketStatus.CLOSED)
                        .ne(SupportTicketEntity::getId, id)
                        .orderByDesc(SupportTicketEntity::getUpdatedAt).last("LIMIT 100");
                List<SupportTicketEntity> candidates = tickets.selectList(query);
                if (candidates != null && !candidates.isEmpty()) {
                    List<Long> candidateIds = candidates.stream().map(SupportTicketEntity::getId).toList();
                    Map<Long, DiagnosisPolicy.FeedbackStats> feedbackStats = loadCaseFeedbackStats(id, actorId, candidateIds);
                    Map<String, Double> semanticScores = Map.of();
                    if (experienceRank != null) {
                        var rankCandidates = candidates.stream()
                                .filter(c -> DiagnosisPolicy.eligibleHistoricalSource(ticket, c))
                                .limit(100)
                                .map(c -> new ExperienceRankGateway.Candidate(
                                        String.valueOf(c.getId()), DiagnosisPolicy.rankText(c)))
                                .toList();
                        if (!rankCandidates.isEmpty()) {
                            semanticScores = experienceRank.rank(
                                    DiagnosisPolicy.rankText(ticket), rankCandidates, traceId);
                        }
                    }
                    cases = DiagnosisPolicy.related(
                            ticket, candidates, semanticScores, experienceMinScore, feedbackStats);
                }
            }
        }
        String decisionStatus = DiagnosisPolicy.decisionStatus(ticket, question);
        return new DiagnosisPolicy.Diagnosis(
                question,
                manual,
                ticket.getFeedback(),
                cases,
                decisionStatus,
                ticket.getEscalationReason(),
                ticket.getRagFailureReason(),
                ticket.getRagStatus() == RagSuggestionStatus.CONFLICT,
                ticket.getClarificationRounds(),
                DiagnosisPolicy.MAX_CLARIFICATION_ROUNDS);
    }

    private Map<Long, DiagnosisPolicy.FeedbackStats> loadCaseFeedbackStats(
            Long targetTicketId, UUID actorId, List<Long> sourceIds) {
        if (caseFeedbacks == null || sourceIds == null || sourceIds.isEmpty()) {
            return Map.of();
        }
        var rows = caseFeedbacks.selectList(new LambdaQueryWrapper<TicketCaseFeedbackEntity>()
                .in(TicketCaseFeedbackEntity::getSourceTicketId, sourceIds)
                .apply("EXISTS (SELECT 1 FROM knowledge_backend.support_tickets src "
                        + "WHERE src.id = ticket_case_feedback.source_ticket_id "
                        + "AND src.solution_revision = ticket_case_feedback.solution_revision)")
                .orderByDesc(TicketCaseFeedbackEntity::getUpdatedAt)
                .orderByDesc(TicketCaseFeedbackEntity::getId));
        if (rows == null || rows.isEmpty()) {
            return Map.of();
        }
        Map<Long, Set<UUID>> seenActorsBySource = new HashMap<>();
        Map<Long, Integer> helpfulMap = new HashMap<>();
        Map<Long, Integer> unhelpfulMap = new HashMap<>();
        Map<Long, String> myFeedbackMap = new HashMap<>();

        for (TicketCaseFeedbackEntity row : rows) {
            if (row.getSourceTicketId() == null || row.getAccountId() == null
                    || row.getSourceTicketId().equals(row.getTargetTicketId())) {
                continue;
            }
            Long sourceId = row.getSourceTicketId();
            if (actorId != null && targetTicketId != null
                    && targetTicketId.equals(row.getTargetTicketId())
                    && actorId.equals(row.getAccountId())
                    && !myFeedbackMap.containsKey(sourceId)) {
                myFeedbackMap.put(sourceId, Boolean.TRUE.equals(row.getHelpful()) ? "HELPFUL" : "UNHELPFUL");
            }
            // Deduplicate source reputation per distinct engineer account so creating extra tickets cannot farm votes.
            if (seenActorsBySource.computeIfAbsent(sourceId, k -> new HashSet<>()).add(row.getAccountId())) {
                if (Boolean.TRUE.equals(row.getHelpful())) {
                    helpfulMap.merge(sourceId, 1, Integer::sum);
                } else {
                    unhelpfulMap.merge(sourceId, 1, Integer::sum);
                }
            }
        }

        Map<Long, DiagnosisPolicy.FeedbackStats> stats = new HashMap<>();
        for (Long sourceId : sourceIds) {
            int helpful = helpfulMap.getOrDefault(sourceId, 0);
            int unhelpful = unhelpfulMap.getOrDefault(sourceId, 0);
            String mine = myFeedbackMap.get(sourceId);
            if (helpful > 0 || unhelpful > 0 || mine != null) {
                stats.put(sourceId, new DiagnosisPolicy.FeedbackStats(helpful, unhelpful, mine));
            }
        }
        return stats;
    }

    private static String clean(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    private static String fill(String current, String supplied) {
        String next = clean(supplied);
        if (current != null && next != null && !current.equals(next)) {
            throw new BusinessException(ErrorCode.CONFLICT);
        }
        return current == null ? next : current;
    }

    private static LambdaUpdateWrapper<SupportTicketEntity> change(SupportTicketEntity t, int version) {
        if (version != t.getVersion()) throw new BusinessException(ErrorCode.CONFLICT);
        return new LambdaUpdateWrapper<SupportTicketEntity>()
                .eq(SupportTicketEntity::getId, t.getId())
                .eq(SupportTicketEntity::getVersion, version)
                .set(SupportTicketEntity::getVersion, version + 1)
                .set(SupportTicketEntity::getUpdatedAt, OffsetDateTime.now(ZoneOffset.UTC));
    }

    @Transactional
    public SupportTicketEntity feedback(Long id, int version, DiagnosisPolicy.Outcome outcome,
            String solution, UUID actor, String name) {
        return feedback(id, version, outcome, solution, null, actor, name);
    }

    @Transactional
    public SupportTicketEntity feedback(Long id, int version, DiagnosisPolicy.Outcome outcome,
            String solution, String rootCause, UUID actor, String name) {
        var t = require(id);
        if (actor == null) throw new BusinessException(ErrorCode.FORBIDDEN);
        String summary = null;
        String cleanRootCause = null;
        if (outcome == DiagnosisPolicy.Outcome.EFFECTIVE) {
            summary = clean(solution);
            cleanRootCause = clean(rootCause);
            if (summary == null || t.getProduct() == null || t.getProductVersion() == null
                    || t.getStatus() != TicketStatus.RESOLVED) {
                throw new BusinessException(ErrorCode.BAD_REQUEST);
            }
        }
        if (outcome.name().equals(t.getFeedback())
                || (outcome == DiagnosisPolicy.Outcome.TRIED && DiagnosisPolicy.finished(t))) {
            throw new BusinessException(ErrorCode.CONFLICT);
        }
        String previousFeedback = t.getFeedback();
        int previousRevision = t.getSolutionRevision();
        var update = change(t, version)
                .set(SupportTicketEntity::getFeedback, outcome.name())
                .set(SupportTicketEntity::getSolution, summary)
                .set(SupportTicketEntity::getRootCause, cleanRootCause);
        if (outcome == DiagnosisPolicy.Outcome.EFFECTIVE) {
            update.set(SupportTicketEntity::getSolutionRevision, version + 1);
        }
        if (tickets.update(null, update) != 1) throw new BusinessException(ErrorCode.CONFLICT);
        if (experienceOutbox != null) {
            if (outcome == DiagnosisPolicy.Outcome.EFFECTIVE) {
                experienceOutbox.enqueueUpsert(id, version + 1, version + 1, currentTraceId());
            } else if ("EFFECTIVE".equals(previousFeedback)) {
                experienceOutbox.enqueueDelete(id, version + 1, previousRevision, currentTraceId());
            }
        }
        String commentText = summary == null
                ? outcome.name()
                : (cleanRootCause == null ? summary : "根因：" + cleanRootCause + "\n步骤：" + summary);
        addComment(id, actor, name, commentText, "FIX_" + outcome.name());
        evictAfterCommit(id);
        return require(id);
    }

    @Transactional
    public CaseFeedbackSummary rateRelatedCase(
            Long targetTicketId, Long sourceTicketId, boolean helpful, Integer revision, UUID actorId, String actorName) {
        if (actorId == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        if (caseFeedbacks == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        if (targetTicketId == null || sourceTicketId == null || targetTicketId.equals(sourceTicketId)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST);
        }
        var target = require(targetTicketId);
        var source = require(sourceTicketId);
        if (!target.getWorkspaceId().equals(source.getWorkspaceId())) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        if ((revision != null && revision != source.getSolutionRevision())
                || !DiagnosisPolicy.eligibleHistoricalSource(target, source)) {
            throw new BusinessException(ErrorCode.CONFLICT);
        }

        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        var existing = caseFeedbacks.selectOne(new LambdaQueryWrapper<TicketCaseFeedbackEntity>()
                .eq(TicketCaseFeedbackEntity::getTargetTicketId, targetTicketId)
                .eq(TicketCaseFeedbackEntity::getSourceTicketId, sourceTicketId)
                .eq(TicketCaseFeedbackEntity::getAccountId, actorId)
                .eq(TicketCaseFeedbackEntity::getSolutionRevision, source.getSolutionRevision()));
        if (existing != null) {
            if (Boolean.valueOf(helpful).equals(existing.getHelpful())) {
                throw new BusinessException(ErrorCode.CONFLICT);
            }
            var upd = new LambdaUpdateWrapper<TicketCaseFeedbackEntity>()
                    .eq(TicketCaseFeedbackEntity::getId, existing.getId())
                    .eq(TicketCaseFeedbackEntity::getHelpful, existing.getHelpful())
                    .set(TicketCaseFeedbackEntity::getHelpful, helpful)
                    .set(TicketCaseFeedbackEntity::getUpdatedAt, now);
            if (caseFeedbacks.update(null, upd) != 1) {
                throw new BusinessException(ErrorCode.CONFLICT);
            }
        } else {
            var row = new TicketCaseFeedbackEntity();
            row.setTargetTicketId(targetTicketId);
            row.setSolutionRevision(source.getSolutionRevision());
            row.setSourceTicketId(sourceTicketId);
            row.setAccountId(actorId);
            row.setHelpful(helpful);
            row.setCreatedAt(now);
            row.setUpdatedAt(now);
            try {
                caseFeedbacks.insert(row);
            } catch (DataIntegrityViolationException ex) {
                throw new BusinessException(ErrorCode.CONFLICT);
            }
        }

        addComment(
                targetTicketId,
                actorId,
                actorName,
                "复用案例 " + source.getTicketNo() + (helpful ? " 反馈：有效" : " 反馈：无效"),
                helpful ? "FIX_CASE_HELPFUL" : "FIX_CASE_UNHELPFUL");

        DiagnosisPolicy.FeedbackStats stats = loadCaseFeedbackStats(
                targetTicketId, actorId, List.of(sourceTicketId))
                .getOrDefault(sourceTicketId, DiagnosisPolicy.FeedbackStats.EMPTY);
        return new CaseFeedbackSummary(
                sourceTicketId, stats.helpfulCount(), stats.unhelpfulCount(), helpful ? "HELPFUL" : "UNHELPFUL");
    }

    @Transactional
    public SupportTicketEntity clarify(Long id, int version, String product, String productVersion,
            String detail, UUID actor, String name, String traceId) {
        return clarify(id, version, product, productVersion, detail, false, actor, name, traceId);
    }

    @Transactional
    public SupportTicketEntity clarify(Long id, int version, String product, String productVersion,
            String detail, boolean cannotSupplement, UUID actor, String name, String traceId) {
        var t = require(id);
        if (actor == null || (!actor.equals(t.getReporterAccountId()) && !actor.equals(t.getAssigneeAccountId()))) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        String question = DiagnosisPolicy.question(t, slotAwareClarify);
        if (question == null) {
            throw new BusinessException(ErrorCode.CONFLICT);
        }
        if (cannotSupplement) {
            if (!allowCannotSupplement) {
                throw new BusinessException(ErrorCode.BAD_REQUEST);
            }
            String p = fill(t.getProduct(), product);
            String v = fill(t.getProductVersion(), productVersion);
            String note = clean(detail);
            String nextDesc = note != null && !t.getDescription().contains(note)
                    ? "无法补充信息：" + note + "\n" + t.getDescription()
                    : t.getDescription();
            var escalate = change(t, version)
                    .eq(SupportTicketEntity::getRagStatus, t.getRagStatus())
                    .eq(SupportTicketEntity::isManualEscalated, false)
                    .set(SupportTicketEntity::getProduct, p)
                    .set(SupportTicketEntity::getProductVersion, v)
                    .set(SupportTicketEntity::getDescription, nextDesc)
                    .set(SupportTicketEntity::isManualEscalated, true)
                    .set(SupportTicketEntity::getEscalationReason, "USER_CANNOT_SUPPLEMENT");
            if (tickets.update(null, escalate) != 1) throw new BusinessException(ErrorCode.CONFLICT);
            addComment(id, actor, name, question + "\n[用户无法提供补充信息，已直接转人工排查]"
                    + (note != null ? " " + note : ""), "CLARIFICATION");
            evictAfterCommit(id);
            return require(id);
        }
        if (clean(detail) == null || t.getDescription().contains(detail.strip())) {
            throw new BusinessException(ErrorCode.CONFLICT);
        }
        String p = fill(t.getProduct(), product);
        String v = fill(t.getProductVersion(), productVersion);
        if (p == null || v == null) throw new BusinessException(ErrorCode.BAD_REQUEST);
        var update = change(t, version)
                .eq(SupportTicketEntity::getRagStatus, t.getRagStatus())
                .eq(SupportTicketEntity::isManualEscalated, false)
                .set(SupportTicketEntity::getProduct, p)
                .set(SupportTicketEntity::getProductVersion, v)
                .set(SupportTicketEntity::getDescription, "补充：" + detail.strip() + "\n" + t.getDescription())
                .set(SupportTicketEntity::getClarificationRounds, t.getClarificationRounds()+1)
                .set(SupportTicketEntity::getRagStatus, RagSuggestionStatus.PENDING)
                .set(SupportTicketEntity::getRagSuggestion, null)
                .set(SupportTicketEntity::getRagCitationsJson, null)
                .set(SupportTicketEntity::getRagFailureReason, null);
        if (tickets.update(null, update) != 1) throw new BusinessException(ErrorCode.CONFLICT);
        addComment(id, actor, name, question + "\n" + detail.strip(), "CLARIFICATION");
        evictAfterCommit(id);
        var updated = require(id);
        scheduleRag(updated, traceId);
        return updated;
    }

    public SupportTicketEntity getTicketDetail(Long id) {
        SupportTicketEntity ticket = cache.getOrLoad(
                "ticket",
                id.toString(),
                SupportTicketEntity.class,
                Duration.ofMinutes(5),
                () -> tickets.selectById(id));
        if (ticket == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return ticket;
    }

    public Page<SupportTicketEntity> listTickets(
            String workspaceId,
            TicketStatus status,
            UUID assigneeId,
            long page,
            long size) {
        var query = new LambdaQueryWrapper<SupportTicketEntity>()
                .eq(SupportTicketEntity::getWorkspaceId, workspaceId)
                .eq(status != null, SupportTicketEntity::getStatus, status)
                .eq(assigneeId != null, SupportTicketEntity::getAssigneeAccountId, assigneeId)
                .orderByDesc(SupportTicketEntity::getCreatedAt);
        return tickets.selectPage(new Page<>(page, size), query);
    }

    public SupportTicketEntity claimTicket(Long id, UUID operatorId, String operatorName) {
        if (operatorId == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        return lock.executeWithLock(
                "lock:ticket:claim:" + id,
                Duration.ofSeconds(30),
                () -> transactions.execute(status -> {
                    SupportTicketEntity ticket = require(id);
                    if ((ticket.getStatus() != TicketStatus.OPEN
                                    && ticket.getStatus() != TicketStatus.REOPENED)
                            || ticket.getAssigneeAccountId() != null) {
                        throw new BusinessException(ErrorCode.CONFLICT);
                    }
                    TicketStatus from = ticket.getStatus();
                    OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
                    Integer currentVersion = ticket.getVersion();
                    int nextVersion = (currentVersion == null ? 0 : currentVersion) + 1;

                    var update = new LambdaUpdateWrapper<SupportTicketEntity>()
                            .eq(SupportTicketEntity::getId, id)
                            .eq(SupportTicketEntity::getVersion, currentVersion)
                            .in(SupportTicketEntity::getStatus, TicketStatus.OPEN, TicketStatus.REOPENED)
                            .isNull(SupportTicketEntity::getAssigneeAccountId)
                            .set(SupportTicketEntity::getAssigneeAccountId, operatorId)
                            .set(SupportTicketEntity::getStatus, TicketStatus.ASSIGNED)
                            .set(SupportTicketEntity::getVersion, nextVersion)
                            .set(SupportTicketEntity::getUpdatedAt, now);
                    if (tickets.update(null, update) == 0) {
                        throw new BusinessException(ErrorCode.CONFLICT);
                    }

                    ticket.setAssigneeAccountId(operatorId);
                    ticket.setStatus(TicketStatus.ASSIGNED);
                    ticket.setVersion(nextVersion);
                    ticket.setUpdatedAt(now);
                    recordTransition(id, from, TicketStatus.ASSIGNED, operatorId, operatorName, null);
                    evictAfterCommit(id);
                    return ticket;
                }));
    }

    @Transactional
    public SupportTicketEntity transitionStatus(
            Long id,
            TicketStatus target,
            UUID operatorId,
            String operatorName,
            String reason) {
        SupportTicketEntity ticket = require(id);
        TicketStatus from = ticket.getStatus();
        if (!from.canTransitionTo(target)) {
            throw new BusinessException(ErrorCode.INVALID_STATE_TRANSITION);
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Integer currentVersion = ticket.getVersion();
        int nextVersion = (currentVersion == null ? 0 : currentVersion) + 1;
        String previousFeedback = ticket.getFeedback();
        Integer previousRevision = ticket.getSolutionRevision();
        boolean clearAssignee = target == TicketStatus.REOPENED || target == TicketStatus.OPEN;

        var update = new LambdaUpdateWrapper<SupportTicketEntity>()
                .eq(SupportTicketEntity::getId, id)
                .eq(SupportTicketEntity::getVersion, currentVersion)
                .eq(SupportTicketEntity::getStatus, from)
                .set(SupportTicketEntity::getStatus, target)
                .set(SupportTicketEntity::getVersion, nextVersion)
                .set(SupportTicketEntity::getUpdatedAt, now);
        if (target == TicketStatus.RESOLVED) {
            update.set(SupportTicketEntity::getResolvedAt, now);
        }
        if (target == TicketStatus.CLOSED) {
            update.set(SupportTicketEntity::getClosedAt, now);
        }
        if (target == TicketStatus.REOPENED) {
            update.set(SupportTicketEntity::getFeedback, null)
                    .set(SupportTicketEntity::getSolution, null)
                    .set(SupportTicketEntity::getRootCause, null)
                    .set(SupportTicketEntity::getResolvedAt, null)
                    .set(SupportTicketEntity::getClosedAt, null);
            ticket.setFeedback(null);
            ticket.setSolution(null);
            ticket.setRootCause(null);
            ticket.setResolvedAt(null);
            ticket.setClosedAt(null);
        }
        if (clearAssignee) {
            update.set(SupportTicketEntity::getAssigneeAccountId, null);
        }
        if (tickets.update(null, update) == 0) {
            throw new BusinessException(ErrorCode.CONFLICT);
        }
        if (target == TicketStatus.REOPENED && experienceOutbox != null
                && ("EFFECTIVE".equals(previousFeedback)
                        || (previousRevision != null && previousRevision > 0))) {
            experienceOutbox.enqueueDelete(
                    id, nextVersion, previousRevision == null ? 0 : previousRevision, currentTraceId());
        }

        ticket.setStatus(target);
        ticket.setVersion(nextVersion);
        ticket.setUpdatedAt(now);
        if (target == TicketStatus.RESOLVED) {
            ticket.setResolvedAt(now);
        }
        if (target == TicketStatus.CLOSED) {
            ticket.setClosedAt(now);
        }
        if (clearAssignee) {
            ticket.setAssigneeAccountId(null);
        }
        recordTransition(id, from, target, operatorId, operatorName, reason);
        evictAfterCommit(id);
        return ticket;
    }

    @Transactional
    public TicketCommentEntity addComment(
            Long id,
            UUID authorId,
            String authorName,
            String content,
            String type) {
        require(id);
        var comment = new TicketCommentEntity();
        comment.setTicketId(id);
        comment.setAuthorAccountId(authorId);
        comment.setAuthorName(name(authorName));
        comment.setContent(content);
        comment.setCommentType(type == null || type.isBlank() ? "COMMENT" : type);
        comment.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
        comments.insert(comment);
        evictAfterCommit(id);
        return comment;
    }

    @Transactional
    public SupportTicketEntity adoptRagSuggestion(Long id, UUID operatorId, String operatorName) {
        SupportTicketEntity ticket = require(id);
        if (ticket.getRagStatus() != RagSuggestionStatus.READY
                || ticket.getRagSuggestion() == null
                || ticket.getRagSuggestion().isBlank()) {
            throw new BusinessException(ErrorCode.CONFLICT);
        }
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);
        Integer currentVersion = ticket.getVersion();
        int nextVersion = (currentVersion == null ? 0 : currentVersion) + 1;

        var update = new LambdaUpdateWrapper<SupportTicketEntity>()
                .eq(SupportTicketEntity::getId, id)
                .eq(SupportTicketEntity::getVersion, currentVersion)
                .eq(SupportTicketEntity::getRagStatus, RagSuggestionStatus.READY)
                .set(SupportTicketEntity::getRagStatus, RagSuggestionStatus.ADOPTED)
                .set(SupportTicketEntity::getVersion, nextVersion)
                .set(SupportTicketEntity::getUpdatedAt, now);
        if (tickets.update(null, update) == 0) {
            throw new BusinessException(ErrorCode.CONFLICT);
        }

        ticket.setRagStatus(RagSuggestionStatus.ADOPTED);
        ticket.setVersion(nextVersion);
        ticket.setUpdatedAt(now);
        addComment(id, operatorId, operatorName, ticket.getRagSuggestion(), "RAG_ADOPTED");
        evictAfterCommit(id);
        return ticket;
    }

    public void refreshRag(Long id, String traceId) {
        SupportTicketEntity original = tickets.selectById(id);
        if (original == null
                || DiagnosisPolicy.finished(original)
                || original.isManualEscalated()
                || (original.getRagStatus() != RagSuggestionStatus.PENDING
                        && original.getRagStatus() != RagSuggestionStatus.DEGRADED)) {
            return;
        }
        RagSuggestionResult result;
        try {
            result = original.getProduct() != null || original.getProductVersion() != null
                    ? rag.suggestScoped(original.getWorkspaceId(), original.getTitle(), original.getDescription(),
                            traceId, original.getProduct(), original.getProductVersion())
                    : rag.suggestForTicket(
                    original.getWorkspaceId(),
                    original.getTitle(),
                    original.getDescription(),
                    traceId);
        } catch (RuntimeException e) {
            result = RagSuggestionResult.degraded("Gateway failure", 0);
        }
        final RagSuggestionResult value = result;
        transactions.executeWithoutResult(status -> {
            var update = new LambdaUpdateWrapper<SupportTicketEntity>()
                    .eq(SupportTicketEntity::getId, id)
                    .eq(SupportTicketEntity::getClarificationRounds, original.getClarificationRounds())
                    .eq(SupportTicketEntity::isManualEscalated, false)
                    .notIn(SupportTicketEntity::getStatus, TicketStatus.RESOLVED, TicketStatus.CLOSED)
                    .in(
                            SupportTicketEntity::getRagStatus,
                            RagSuggestionStatus.PENDING,
                            RagSuggestionStatus.DEGRADED)
                    .set(
                            SupportTicketEntity::getRagStatus,
                            RagSuggestionStatus.valueOf(value.status().name()))
                    .set(SupportTicketEntity::getRagSuggestion, value.answer())
                    .set(SupportTicketEntity::getRagCitationsJson, value.citationsJson())
                    .set(SupportTicketEntity::getRagFailureReason, value.failureReason())
                    .set(SupportTicketEntity::getUpdatedAt, OffsetDateTime.now(ZoneOffset.UTC));
            if (tickets.update(null, update) > 0) {
                evictAfterCommit(id);
            }
        });
    }

    private void markDegraded(Long id, int rounds) {
        transactions.executeWithoutResult(status -> {
            var update = new LambdaUpdateWrapper<SupportTicketEntity>()
                    .eq(SupportTicketEntity::getId, id)
                    .eq(SupportTicketEntity::getClarificationRounds, rounds)
                    .eq(SupportTicketEntity::isManualEscalated, false)
                    .eq(SupportTicketEntity::getRagStatus, RagSuggestionStatus.PENDING)
                    .set(SupportTicketEntity::getRagStatus, RagSuggestionStatus.DEGRADED)
                    .set(SupportTicketEntity::getUpdatedAt, OffsetDateTime.now(ZoneOffset.UTC));
            if (tickets.update(null, update) > 0) {
                evictAfterCommit(id);
            }
        });
    }

    private SupportTicketEntity require(Long id) {
        SupportTicketEntity ticket = tickets.selectById(id);
        if (ticket == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return ticket;
    }

    private void recordTransition(
            Long id,
            TicketStatus from,
            TicketStatus to,
            UUID operator,
            String operatorName,
            String reason) {
        var transition = new TicketTransitionEntity();
        transition.setTicketId(id);
        transition.setFromStatus(from);
        transition.setToStatus(to);
        transition.setOperatorAccountId(operator);
        transition.setOperatorName(name(operatorName));
        transition.setReason(reason);
        transition.setCreatedAt(OffsetDateTime.now(ZoneOffset.UTC));
        transitions.insert(transition);
    }

    private void recordDiagnosisPath(String path) {
        if (metrics != null) {
            metrics.counter("knowledge.experience.diagnosis", "path", path).increment();
        }
    }

    private static String currentTraceId() {
        return MDC.get(TraceIdFilter.MDC_KEY);
    }

    private static String name(String name) {
        return name == null || name.isBlank() ? "system" : name;
    }

    private void evictAfterCommit(Long id) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            cache.evict("ticket", id.toString());
                        }
                    });
        } else {
            cache.evict("ticket", id.toString());
        }
    }
}
