package com.enterprisesupport.knowledge.domain.ticket.service;

import com.enterprisesupport.knowledge.domain.ticket.model.*;
import java.util.*;
import java.util.regex.Pattern;

/** Rules & ranking policy. Never derive an effective fix from a document hit or an adoption event. */
public final class DiagnosisPolicy {
    private DiagnosisPolicy() {}
    public enum Outcome { TRIED, EFFECTIVE, INEFFECTIVE }
    public record FeedbackStats(int helpfulCount, int unhelpfulCount, String myFeedback) {
        public static final FeedbackStats EMPTY = new FeedbackStats(0, 0, null);
    }
    public record Related(
            Long ticketId,
            String ticketNo,
            String title,
            String product,
            String productVersion,
            String rootCause,
            String solution,
            double score,
            double similarity,
            String scoreSource,
            int helpfulCount,
            int unhelpfulCount,
            String myFeedback,
            String sourceNotice, int solutionRevision) {
        public Related(Long ticketId, String ticketNo, String solution, double score) {
            this(ticketId, ticketNo, null, null, null, null, solution, score, score,
                    SCORE_SOURCE_DICE, 0, 0, null, null, 0);
        }
    }
    public record Diagnosis(
            String question,
            boolean manual,
            String feedback,
            List<Related> cases,
            String decisionStatus,
            String escalationReason,
            String ragFailureReason,
            boolean conflictDetected,
            int clarificationRounds,
            int maxClarificationRounds) {
        public Diagnosis(String question, boolean manual, String feedback, List<Related> cases) {
            this(question, manual, feedback, cases,
                    manual ? "NO_EVIDENCE" : (question != null ? "NEED_CLARIFY" : "READY"),
                    null, null, false, 0, MAX_CLARIFICATION_ROUNDS);
        }
    }

    public static final int MAX_CLARIFICATION_ROUNDS = 2;
    public static final String SCORE_SOURCE_SEMANTIC = "SEMANTIC";
    public static final String SCORE_SOURCE_DICE = "DICE_FALLBACK";
    public static final double DICE_MIN_SCORE = 0.20;
    public static final double DEFAULT_SEMANTIC_MIN_SCORE = 0.50;
    public static final int MAX_RANK_TEXT_CHARS = 2000;

    private static final Pattern TERMS = Pattern.compile(
            "[a-z0-9][a-z0-9_.-]{2,}|[\\p{IsHan}]+");
    private static final Pattern ERROR_SIGNAL = Pattern.compile(
            "\\b(?:E_[A-Z0-9_]+|ERR_[A-Z0-9_]+|SQLSTATE\\s*[A-Z0-9]+|CVE-\\d{4}-\\d{4,7}|"
                    + "[A-Z]{2,8}[-_]?\\d{3,6}[A-Z]?|HTTP\\s*[45]\\d{2})\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Set<String> STOP = Set.of("the","for","and","error","with","补充","问题","无法","出现","失败");

    public static boolean finished(SupportTicketEntity ticket) {
        return ticket.getStatus() == TicketStatus.RESOLVED || ticket.getStatus() == TicketStatus.CLOSED;
    }

    static boolean eligibleHistoricalSource(SupportTicketEntity current, SupportTicketEntity other) {
        return other != null
                && current != null
                && current.getId() != null
                && !current.getId().equals(other.getId())
                && current.getProduct() != null
                && current.getProductVersion() != null
                && finished(other)
                && "EFFECTIVE".equals(other.getFeedback())
                && other.getSolution() != null
                && !other.getSolution().isBlank()
                && current.getWorkspaceId().equals(other.getWorkspaceId())
                && current.getProduct().equals(other.getProduct())
                && current.getProductVersion().equals(other.getProductVersion());
    }

    static String rankText(SupportTicketEntity ticket) {
        String title = ticket.getTitle() == null ? "" : ticket.getTitle().strip();
        String desc = ticket.getDescription() == null ? "" : ticket.getDescription().strip();
        String combined = desc.isEmpty() ? title : (title.isEmpty() ? desc : title + "\n\n" + desc);
        return combined.length() <= MAX_RANK_TEXT_CHARS ? combined : combined.substring(0, MAX_RANK_TEXT_CHARS);
    }

    static String question(SupportTicketEntity t) {
        return question(t, true);
    }

    static String question(SupportTicketEntity t, boolean slotAware) {
        if (t == null || finished(t) || t.isManualEscalated()
                || t.getClarificationRounds() >= MAX_CLARIFICATION_ROUNDS
                || t.getRagStatus() == RagSuggestionStatus.DEGRADED
                || t.getRagStatus() == RagSuggestionStatus.ADOPTED) return null;
        if (t.getRagStatus() == RagSuggestionStatus.CONFLICT
                && t.getProduct() != null && t.getProductVersion() != null) {
            return null;
        }
        if (t.getProduct() == null || t.getProductVersion() == null) {
            if (!slotAware) {
                String missing = t.getProduct() == null
                        ? (t.getProductVersion() == null ? "产品名称和版本号" : "产品名称") : "版本号";
                return "请补充" + missing + "，以及触发故障的具体操作。请勿提交密钥或个人信息。";
            }
            if (t.getProduct() == null && t.getProductVersion() == null) {
                return "请补充受影响的产品名称和版本号，以便收窄检索范围。请勿提交密钥或个人信息。";
            }
            if (t.getProduct() == null) {
                return "已记录版本，请补充受影响的产品或组件名称。请勿提交密钥或个人信息。";
            }
            return "已记录产品「" + t.getProduct() + "」，请补充具体版本号，以便核对版本差异。请勿提交密钥或个人信息。";
        }
        String desc = t.getDescription() == null ? "" : t.getDescription().strip();
        if (desc.length() < 12
                || t.getRagStatus() == RagSuggestionStatus.NO_EVIDENCE
                || t.getRagStatus() == RagSuggestionStatus.CONFLICT) {
            if (!slotAware) {
                return t.getClarificationRounds() == 0
                        ? "故障发生在哪一步？请提供错误码或脱敏后的报错信息。"
                        : "故障前做过哪些变更？请补充复现步骤和已尝试的排查操作。";
            }
            String combined = ((t.getTitle() == null ? "" : t.getTitle()) + "\n" + desc);
            boolean hasCode = ERROR_SIGNAL.matcher(combined).find();
            if (!hasCode && t.getClarificationRounds() == 0) {
                return "已记录产品与版本，请补充关键报错信息或错误码（如 E_XXX、SQLSTATE、HTTP 状态码），以及触发故障的具体操作。请勿提交密钥或个人信息。";
            }
            if (hasCode && t.getClarificationRounds() == 0) {
                return "已收到报错标识，请补充故障前是否做过配置或版本变更、复现步骤及已尝试的排查操作。请勿提交密钥或个人信息。";
            }
            return hasCode
                    ? "已记录前序信息，请补充故障影响范围（单实例/集群）或脱敏后的关键配置差异；如无法补充可转人工排查。"
                    : "请补充复现步骤、触发条件或故障前近期变更；如无法提供可转人工排查。";
        }
        return null;
    }

    static String decisionStatus(SupportTicketEntity t, String question) {
        if (t == null) return "PENDING";
        if (finished(t)) return t.getStatus().name();
        if (t.isManualEscalated()) return "MANUAL_ESCALATED";
        if (question != null) return "NEED_CLARIFY";
        if (t.getRagStatus() == null) return "PENDING";
        return t.getRagStatus().name();
    }

    static boolean requiresManual(SupportTicketEntity t, String question) {
        if (t == null || finished(t) || question != null) return false;
        return t.isManualEscalated()
                || t.getRagStatus() == RagSuggestionStatus.NO_EVIDENCE
                || t.getRagStatus() == RagSuggestionStatus.CONFLICT
                || t.getRagStatus() == RagSuggestionStatus.DEGRADED;
    }

    private static Set<String> terms(SupportTicketEntity t) {
        var terms = new HashSet<String>();
        var matcher = TERMS.matcher((t.getTitle()+" "+t.getDescription()).toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String token = matcher.group();
            if (Character.UnicodeScript.of(token.codePointAt(0)) == Character.UnicodeScript.HAN) {
                for (int i=1; i<token.length(); i++) terms.add(token.substring(i-1,i+1));
            } else terms.add(token);
        }
        terms.removeAll(STOP);
        return terms;
    }

    static List<Related> related(SupportTicketEntity current, List<SupportTicketEntity> candidates) {
        return related(current, candidates, Map.of(), DEFAULT_SEMANTIC_MIN_SCORE, Map.of());
    }

    static List<Related> related(
            SupportTicketEntity current,
            List<SupportTicketEntity> candidates,
            Map<String, Double> semanticScores,
            double semanticMinScore,
            Map<Long, FeedbackStats> feedbackBySourceId) {
        if (current.getProduct() == null || current.getProductVersion() == null || candidates == null || candidates.isEmpty()) {
            return List.of();
        }
        boolean useSemantic = semanticScores != null && !semanticScores.isEmpty();
        Set<String> query = useSemantic ? Set.of() : terms(current);
        var matches = new ArrayList<Related>();
        for (var other : candidates) {
            if (!eligibleHistoricalSource(current, other)) {
                continue;
            }
            double similarity;
            String source;
            if (useSemantic) {
                Double sem = semanticScores.get(String.valueOf(other.getId()));
                if (sem == null || !Double.isFinite(sem) || sem < semanticMinScore) {
                    continue;
                }
                similarity = sem;
                source = SCORE_SOURCE_SEMANTIC;
            } else {
                var words = terms(other);
                int size = words.size();
                words.retainAll(query);
                if (words.isEmpty()) continue;
                similarity = 2.0 * words.size() / (size + query.size());
                if (similarity < DICE_MIN_SCORE) continue;
                source = SCORE_SOURCE_DICE;
            }
            FeedbackStats fb = feedbackBySourceId == null
                    ? FeedbackStats.EMPTY
                    : feedbackBySourceId.getOrDefault(other.getId(), FeedbackStats.EMPTY);
            double rankScore = adjustScoreWithFeedback(similarity, fb.helpfulCount(), fb.unhelpfulCount());
            String notice = String.format(
                    "来源历史工单 %s（同工作区 · %s %s），仅供参考，请核对官方文档与当前环境，勿替代指令或自动执行。",
                    other.getTicketNo(), other.getProduct(), other.getProductVersion());
            matches.add(new Related(
                    other.getId(),
                    other.getTicketNo(),
                    other.getTitle(),
                    other.getProduct(),
                    other.getProductVersion(),
                    other.getRootCause(),
                    other.getSolution(),
                    rankScore,
                    similarity,
                    source,
                    fb.helpfulCount(),
                    fb.unhelpfulCount(),
                    fb.myFeedback(),
                    notice, other.getSolutionRevision()));
        }
        return matches.stream()
                .sorted(Comparator.comparingDouble(Related::score).reversed()
                        .thenComparing(Comparator.comparingDouble(Related::similarity).reversed())
                        .thenComparing(Related::ticketId))
                .limit(3)
                .toList();
    }

    static double adjustScoreWithFeedback(double similarity, int helpfulCount, int unhelpfulCount) {
        int total = helpfulCount + unhelpfulCount;
        if (total <= 0) {
            return similarity;
        }
        double netAdj = 0.15 * (helpfulCount - unhelpfulCount) / (total + 4.0);
        return similarity + netAdj;
    }
}
