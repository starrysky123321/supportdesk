package com.enterprisesupport.knowledge.domain.ticket.service;

import com.enterprisesupport.knowledge.domain.ticket.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosisPolicyTest {
    private static SupportTicketEntity ticket(long id,String product,String version,String text) {
        var t=new SupportTicketEntity();
        t.setId(id);
        t.setTitle(text);
        t.setDescription(text);
        t.setTicketNo("TK-"+id);
        t.setWorkspaceId("shared");
        t.setProduct(product);
        t.setProductVersion(version);
        t.setStatus(TicketStatus.OPEN);
        t.setRagStatus(RagSuggestionStatus.NO_EVIDENCE);
        return t;
    }

    private static SupportTicketEntity verified(long id,String product,String version,String text) {
        var t=ticket(id,product,version,text);
        t.setStatus(TicketStatus.RESOLVED);
        t.setFeedback("EFFECTIVE");
        t.setRootCause("root cause " + id);
        t.setSolution("sanitized steps " + id);
        return t;
    }

    @Test void neverSuggestUnverifiedOrWrongScope() {
        var now=ticket(1,"pg","16","连接池耗尽");
        var other=verified(2,"pg","16","连接池耗尽");
        other.setWorkspaceId("private");
        var stale=verified(3,"pg","16","连接池耗尽");
        stale.setStatus(TicketStatus.REOPENED);
        var ineffective=verified(4,"pg","16","连接池耗尽");
        ineffective.setFeedback("INEFFECTIVE");
        var tried=verified(5,"pg","16","连接池耗尽");
        tried.setFeedback("TRIED");
        var unrelated=verified(6,"pg","16","磁盘写入空间不足");
        var denied=List.of(other,stale,ineffective,tried,unrelated,
                verified(7,"pg","15","连接池耗尽"),verified(8,"db","16","连接池耗尽"));
        assertTrue(DiagnosisPolicy.related(now,denied).isEmpty());
        now.setRagStatus(RagSuggestionStatus.DEGRADED);
        assertNull(DiagnosisPolicy.question(now));
    }

    @Test void slotAwareNonRepeatingAndDecisionStates() {
        var missingAll = ticket(10, null, null, "连接超时");
        String q1 = DiagnosisPolicy.question(missingAll);
        assertNotNull(q1);
        assertTrue(q1.contains("产品") && q1.contains("版本"));

        var missingVer = ticket(11, "Gateway", null, "连接超时");
        String q2 = DiagnosisPolicy.question(missingVer);
        assertNotNull(q2);
        assertTrue(q2.contains("版本") && !q2.contains("请补充受影响的产品名称和版本号"));

        var hasCode = ticket(12, "Gateway", "3.2", "出现 E_CONN_TIMEOUT 告警");
        hasCode.setRagStatus(RagSuggestionStatus.NO_EVIDENCE);
        String q3 = DiagnosisPolicy.question(hasCode);
        assertNotNull(q3);
        assertFalse(q3.contains("错误码"), "Should not re-ask for error code when E_CONN_TIMEOUT is already present: " + q3);
        assertTrue(q3.contains("变更") || q3.contains("复现"));

        hasCode.setClarificationRounds(1);
        String q4 = DiagnosisPolicy.question(hasCode);
        assertNotNull(q4);
        assertNotEquals(q3, q4);

        hasCode.setClarificationRounds(2);
        assertNull(DiagnosisPolicy.question(hasCode));
        assertTrue(DiagnosisPolicy.requiresManual(hasCode, null));

        var readyTicket = ticket(13, "Gateway", "3.2", "出现 E_CONN_TIMEOUT 报错，已提供完整复现步骤");
        readyTicket.setRagStatus(RagSuggestionStatus.READY);
        assertNull(DiagnosisPolicy.question(readyTicket));
        assertEquals("READY", DiagnosisPolicy.decisionStatus(readyTicket, null));

        var conflictTicket = ticket(14, "Gateway", "3.2", "默认超时是多少");
        conflictTicket.setRagStatus(RagSuggestionStatus.CONFLICT);
        assertNull(DiagnosisPolicy.question(conflictTicket));
        assertTrue(DiagnosisPolicy.requiresManual(conflictTicket, null));
        assertEquals("CONFLICT", DiagnosisPolicy.decisionStatus(conflictTicket, null));

        var degradedTicket = ticket(15, "Gateway", "3.2", "短描述");
        degradedTicket.setRagStatus(RagSuggestionStatus.DEGRADED);
        assertNull(DiagnosisPolicy.question(degradedTicket));
        assertTrue(DiagnosisPolicy.requiresManual(degradedTicket, null));
        assertEquals("DEGRADED", DiagnosisPolicy.decisionStatus(degradedTicket, null));

        var userEscalated = ticket(16, null, null, "短描述");
        userEscalated.setManualEscalated(true);
        userEscalated.setEscalationReason("USER_CANNOT_SUPPLEMENT");
        assertNull(DiagnosisPolicy.question(userEscalated));
        assertTrue(DiagnosisPolicy.requiresManual(userEscalated, null));
        assertEquals("MANUAL_ESCALATED", DiagnosisPolicy.decisionStatus(userEscalated, null));

        // Rollback toggle preserves legacy wording
        assertTrue(DiagnosisPolicy.question(hasCode.getClarificationRounds() == 2 ? ticket(17, null, null, "err") : hasCode, false).contains("产品"));
    }

    @Test void semanticCutoffFallbackAndFeedbackReordering() {
        var now = ticket(1, "Pg", "16", "Hikari pool exhausted");
        var cLow = verified(2, "Pg", "16", "unrelated css layout bug");
        var cHelpful = verified(3, "Pg", "16", "connection leak");
        var cNeutral = verified(4, "Pg", "16", "connection timeout");
        var cUnhelpful = verified(5, "Pg", "16", "connection wait");

        Map<String, Double> semantic = Map.of("2", 0.45, "3", 0.70, "4", 0.70, "5", 0.70);
        Map<Long, DiagnosisPolicy.FeedbackStats> fb = Map.of(
                2L, new DiagnosisPolicy.FeedbackStats(10, 0, null), // low similarity (<0.50) must still be suppressed
                3L, new DiagnosisPolicy.FeedbackStats(2, 0, "HELPFUL"),
                5L, new DiagnosisPolicy.FeedbackStats(0, 2, null));

        var ranked = DiagnosisPolicy.related(
                now, List.of(cLow, cUnhelpful, cNeutral, cHelpful), semantic, DiagnosisPolicy.DEFAULT_SEMANTIC_MIN_SCORE, fb);
        assertEquals(0.50, DiagnosisPolicy.DEFAULT_SEMANTIC_MIN_SCORE, 1e-9);
        assertEquals(List.of(3L, 4L, 5L), ranked.stream().map(DiagnosisPolicy.Related::ticketId).toList());
        assertEquals(DiagnosisPolicy.SCORE_SOURCE_SEMANTIC, ranked.get(0).scoreSource());
        assertEquals("root cause 3", ranked.get(0).rootCause());
        assertEquals(2, ranked.get(0).helpfulCount());
        assertTrue(ranked.get(0).sourceNotice().contains("TK-3"));

        // Empty semantic scores triggers Dice fallback cleanly
        var fallback = DiagnosisPolicy.related(
                now, List.of(verified(9, "Pg", "16", "Hikari pool exhausted")), Map.of(), DiagnosisPolicy.DEFAULT_SEMANTIC_MIN_SCORE, Map.of());
        assertEquals(1, fallback.size());
        assertEquals(DiagnosisPolicy.SCORE_SOURCE_DICE, fallback.get(0).scoreSource());
    }

    @Test void pairedFeatureAblationOnScriptedScenarios() {
        // Six synthetic episodes, each with a fully specified and an underspecified request.
        // Count sources surfaced, not correctness or adoption of a generated answer.
        String[][] scenarios={
            {"Pg","16","连接池耗尽","高峰期出现连接池耗尽"},
            {"Redis","7","缓存写入超时","缓存写入超时重试"},
            {"Kafka","3","消费积压","客户端消费积压"},
            {"Tomcat","10","HTTP 503 overload","HTTP 503 after overload"},
            {"Search","8","index refresh timeout","timeout on index refresh"},
            {"Gateway","2","SSO token expired","expired SSO token"}
        };
        for(boolean history:new boolean[]{false,true}) for(boolean clarify:new boolean[]{false,true}) {
            int found=0,followups=0;
            for(String[] s:scenarios) for(boolean missing:new boolean[]{false,true}) {
                var t=ticket(1,s[0],missing?null:s[1],s[3]);
                if(clarify && DiagnosisPolicy.question(t)!=null && missing) {
                    followups++;
                    t.setProductVersion(s[1]); // scripted user reply
                    t.setClarificationRounds(1);
                }
                var candidates=List.of(verified(2,s[0],s[1],s[2]),verified(3,s[0],"other",s[3]));
                if(history) {
                    var related=DiagnosisPolicy.related(t,candidates);
                    if(!related.isEmpty()){
                        assertEquals(List.of(2L),related.stream().map(DiagnosisPolicy.Related::ticketId).toList());
                        found++;
                    }
                }
            }
            System.out.printf("scripted history=%b clarify=%b verified_sources=%d/12 supplied_versions=%d%n",
                    history,clarify,found,followups);
            assertEquals(history?(clarify?12:6):0,found);
        }
    }
}
