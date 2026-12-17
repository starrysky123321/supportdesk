package com.enterprisesupport.knowledge.domain.ticket.service;

import static org.junit.jupiter.api.Assertions.*;

import com.enterprisesupport.knowledge.domain.ticket.model.RagSuggestionStatus;
import com.enterprisesupport.knowledge.domain.ticket.model.SupportTicketEntity;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Independent 4-arm synthetic scenario evaluation separating Docs/Experience/Clarify contributions. */
class DiagnosisDecisionAblationTest {

    enum ScenarioKind { UNDERSPEC_DOC, UNDERSPEC_EXP_ONLY, COMPLETE_ANSWERABLE, EXP_FALLBACK_WHEN_NO_DOCS, UNANSWERABLE, CONFLICT, CANNOT_SUPPLEMENT }

    record Episode(
            String id,
            ScenarioKind kind,
            String workspace,
            String initialProduct,
            String initialVersion,
            String initialDesc,
            String targetProduct,
            String targetVersion,
            String targetDetail,
            boolean docsHitWhenScoped,
            boolean hasConflict,
            boolean expHitWhenScoped,
            boolean cannotSupplement) {}

    private static SupportTicketEntity ticket(long id, String ws, String product, String version, String title, String desc) {
        var t = new SupportTicketEntity();
        t.setId(id);
        t.setTicketNo("SYN-" + id);
        t.setWorkspaceId(ws);
        t.setProduct(product);
        t.setProductVersion(version);
        t.setTitle(title);
        t.setDescription(desc);
        t.setStatus(TicketStatus.OPEN);
        t.setRagStatus(RagSuggestionStatus.NO_EVIDENCE);
        return t;
    }

    private static SupportTicketEntity historical(long id, String ws, String product, String version, String text, boolean effective, TicketStatus status) {
        var t = ticket(id, ws, product, version, text, text);
        t.setStatus(status);
        t.setFeedback(effective ? "EFFECTIVE" : "INEFFECTIVE");
        t.setRootCause("verified root cause " + id);
        t.setSolution("sanitized fix " + id);
        return t;
    }

    @Test
    void fourArmSyntheticAblationSeparatesClarifyAndExperienceGains() {
        List<Episode> episodes = List.of(
                // 4 underspecified episodes resolved cleanly once clarified (2 docs, 2 experience)
                new Episode("E1", ScenarioKind.UNDERSPEC_DOC, "ws1", null, null, "启动报错", "Gateway", "3.2", "出现 E_CONN_TIMEOUT 错误", true, false, false, false),
                new Episode("E2", ScenarioKind.UNDERSPEC_DOC, "ws1", "Aurora", null, "认证异常", "Aurora", "2.4", "日志显示 E_TOKEN_SKEW", true, false, false, false),
                new Episode("E3", ScenarioKind.UNDERSPEC_EXP_ONLY, "ws1", "Pg", null, "连接池耗尽", "Pg", "16", "HikariPool connection timeout after batch", false, false, true, false),
                new Episode("E4", ScenarioKind.UNDERSPEC_EXP_ONLY, "ws1", null, null, "消费积压", "Kafka", "3.7", "Consumer rebalance stuck on partition 4", false, false, true, false),
                // 4 complete answerable episodes (should NOT trigger unnecessary clarify!)
                new Episode("E5", ScenarioKind.COMPLETE_ANSWERABLE, "ws1", "Gateway", "3.2", "Gateway 3.2 idle timeout E_CONN_TIMEOUT how to fix", "Gateway", "3.2", "", true, false, true, false),
                new Episode("E6", ScenarioKind.COMPLETE_ANSWERABLE, "ws1", "Aurora", "2.4", "Aurora 2.4 SSO E_TOKEN_SKEW clock skew configuration", "Aurora", "2.4", "", true, false, true, false),
                new Episode("E7", ScenarioKind.COMPLETE_ANSWERABLE, "ws1", "Redis", "7.2", "Redis 7.2 cluster slot timeout troubleshooting steps", "Redis", "7.2", "", true, false, false, false),
                new Episode("E8", ScenarioKind.EXP_FALLBACK_WHEN_NO_DOCS, "ws1", "Pg", "16", "Pg 16 Hikari connection leak in async worker transaction", "Pg", "16", "", false, false, true, false),
                // 2 unanswerable episodes (must abstain & escalate cleanly without hallucination)
                new Episode("E9", ScenarioKind.UNANSWERABLE, "ws1", "LegacyBus", "1.0", "LegacyBus 1.0 custom proprietary ASIC panic code Z999", "LegacyBus", "1.0", "复现步骤已提供但无文档", false, false, false, false),
                new Episode("E10", ScenarioKind.UNANSWERABLE, "ws1", "UnknownMod", "0.9", "UnknownMod 0.9 kernel module deadlock under custom patch", "UnknownMod", "0.9", "已提供详细环境与参数", false, false, false, false),
                // 2 conflicting evidence episodes (must abstain as CONFLICT & escalate to human!)
                new Episode("E11", ScenarioKind.CONFLICT, "ws1", "Gateway", "3.2", "What is default idle timeout in Gateway 3.2?", "Gateway", "3.2", "", false, true, false, false),
                new Episode("E12", ScenarioKind.CONFLICT, "ws1", "Aurora", "2.4", "What HTTP status code does E_RATE_LIMIT return?", "Aurora", "2.4", "", false, true, false, false),
                // 2 user cannot-supplement episodes (must stop追问 & escalate immediately)
                new Episode("E13", ScenarioKind.CANNOT_SUPPLEMENT, "ws1", null, null, "服务无响应", null, null, "", false, false, false, true),
                new Episode("E14", ScenarioKind.CANNOT_SUPPLEMENT, "ws1", "Gateway", null, "接口偶发500", "Gateway", null, "", false, false, false, true)
        );

        // Historical corpus includes valid same-scope + invalid/wrong-workspace/wrong-version/reopened traps!
        List<SupportTicketEntity> historyCorpus = List.of(
                historical(101, "ws1", "Pg", "16", "HikariPool connection timeout leak in async transaction", true, TicketStatus.RESOLVED),
                historical(102, "ws1", "Kafka", "3.7", "Consumer rebalance stuck on partition rebalance timeout", true, TicketStatus.RESOLVED),
                historical(103, "ws1", "Gateway", "3.2", "Gateway 3.2 idle timeout E_CONN_TIMEOUT fix", true, TicketStatus.RESOLVED),
                historical(104, "ws1", "Aurora", "2.4", "Aurora 2.4 SSO E_TOKEN_SKEW NTP sync fix", true, TicketStatus.RESOLVED),
                // Traps that MUST NEVER leak:
                historical(201, "ws_other", "Pg", "16", "HikariPool connection timeout leak", true, TicketStatus.RESOLVED),
                historical(202, "ws1", "Pg", "15", "HikariPool connection timeout leak", true, TicketStatus.RESOLVED),
                historical(203, "ws1", "Pg", "16", "HikariPool connection timeout leak", false, TicketStatus.RESOLVED),
                historical(204, "ws1", "Pg", "16", "HikariPool connection timeout leak", true, TicketStatus.REOPENED)
        );

        for (boolean useExp : new boolean[]{false, true}) {
            for (boolean useClarify : new boolean[]{false, true}) {
                int answerableTotal = 8; // E1..E8
                int completed = 0, correctClarify = 0, unnecessaryClarify = 0, totalRounds = 0;
                int abstained = 0, conflictAbstained = 0, manualHandoff = 0, expLeakage = 0;

                for (int i = 0; i < episodes.size(); i++) {
                    Episode ep = episodes.get(i);
                    var t = ticket(i + 1L, ep.workspace(), ep.initialProduct(), ep.initialVersion(), ep.id(), ep.initialDesc());
                    // Initial RAG evaluation
                    boolean initialComplete = ep.initialProduct() != null && ep.initialVersion() != null && ep.initialDesc().length() >= 12;
                    if (ep.hasConflict()) {
                        t.setRagStatus(RagSuggestionStatus.CONFLICT);
                    } else if (ep.docsHitWhenScoped() && initialComplete) {
                        t.setRagStatus(RagSuggestionStatus.READY);
                    } else {
                        t.setRagStatus(RagSuggestionStatus.NO_EVIDENCE);
                    }

                    String q = useClarify ? DiagnosisPolicy.question(t, true) : null;
                    if (q != null) {
                        if (ep.kind() == ScenarioKind.COMPLETE_ANSWERABLE || ep.kind() == ScenarioKind.CONFLICT) {
                            unnecessaryClarify++;
                        } else if (ep.kind() == ScenarioKind.UNDERSPEC_DOC || ep.kind() == ScenarioKind.UNDERSPEC_EXP_ONLY || ep.kind() == ScenarioKind.CANNOT_SUPPLEMENT) {
                            correctClarify++;
                        }
                        if (ep.cannotSupplement()) {
                            t.setManualEscalated(true);
                            t.setEscalationReason("USER_CANNOT_SUPPLEMENT");
                        } else {
                            // User answers slot
                            totalRounds++;
                            if (ep.targetProduct() != null) t.setProduct(ep.targetProduct());
                            if (ep.targetVersion() != null) t.setProductVersion(ep.targetVersion());
                            if (!ep.targetDetail().isBlank()) t.setDescription(ep.targetDetail() + "\n" + t.getDescription());
                            t.setClarificationRounds(1);
                            if (ep.docsHitWhenScoped()) t.setRagStatus(RagSuggestionStatus.READY);
                        }
                    }

                    var related = useExp ? DiagnosisPolicy.related(t, historyCorpus, Map.of(), DiagnosisPolicy.DEFAULT_SEMANTIC_MIN_SCORE, Map.of()) : List.<DiagnosisPolicy.Related>of();
                    for (var rel : related) {
                        if (rel.ticketId() >= 200L) expLeakage++;
                    }
                    String finalQ = useClarify ? DiagnosisPolicy.question(t, true) : null;
                    boolean manual = DiagnosisPolicy.requiresManual(t, finalQ);
                    if (manual || t.isManualEscalated()) manualHandoff++;
                    if (t.getRagStatus() == RagSuggestionStatus.NO_EVIDENCE) abstained++;
                    if (t.getRagStatus() == RagSuggestionStatus.CONFLICT) conflictAbstained++;

                    boolean hasActionableSupport = t.getRagStatus() == RagSuggestionStatus.READY || (useExp && !related.isEmpty());
                    if ((ep.kind() == ScenarioKind.UNDERSPEC_DOC || ep.kind() == ScenarioKind.UNDERSPEC_EXP_ONLY || ep.kind() == ScenarioKind.COMPLETE_ANSWERABLE || ep.kind() == ScenarioKind.EXP_FALLBACK_WHEN_NO_DOCS) && hasActionableSupport) {
                        completed++;
                    }
                }

                System.out.printf("4-Arm Ablation [exp=%-5b clarify=%-5b] | completed=%d/%d | correct_clarify=%d | unnec_clarify=%d | rounds=%d | abstained=%d | conflict=%d | manual=%d | exp_leak=%d%n",
                        useExp, useClarify, completed, answerableTotal, correctClarify, unnecessaryClarify, totalRounds, abstained, conflictAbstained, manualHandoff, expLeakage);

                assertEquals(0, expLeakage);
                assertEquals(0, unnecessaryClarify);
                assertEquals(2, conflictAbstained);
                if (!useExp && !useClarify) assertEquals(3, completed);      // E5, E6, E7 (docs only)
                if (useExp && !useClarify) assertEquals(4, completed);       // +E8
                if (!useExp && useClarify) assertEquals(5, completed);       // +E1, E2
                if (useExp && useClarify) assertEquals(8, completed);        // all E1..E8
            }
        }
    }
}
