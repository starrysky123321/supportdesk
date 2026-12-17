package com.enterprisesupport.knowledge.domain.ticket.service;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.enterprisesupport.knowledge.domain.ticket.model.*;
import com.enterprisesupport.knowledge.domain.ticket.port.SupportTicketMapper;
import com.enterprisesupport.knowledge.domain.ticket.service.DiagnosisPolicy.Outcome;
import com.enterprisesupport.knowledge.infrastructure.web.BusinessException;
import com.enterprisesupport.knowledge.rag.port.*;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;

@org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
@SpringBootTest(properties={"knowledge.scheduler.enabled=false","knowledge.kafka-enabled=false","knowledge.api-enabled=true"})
class TicketDiagnosisIT {
    static final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);
    static final AtomicReference<Map<String, Double>> semanticOverride = new AtomicReference<>(Map.of());

    @TestConfiguration
    static class Config {
        @Bean @Primary RagGateway gateway() {
            return new RagGateway() {
                public RagHealthStatus health() { return new RagHealthStatus(true, null); }
                public RagSuggestionResult suggestForTicket(String w,String title,String text,String trace) {
                    if ("race".equals(title)) {
                        entered.countDown();
                        try { release.await(15,TimeUnit.SECONDS); }
                        catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                    }
                    return new RagSuggestionResult(RagSuggestionResult.Status.READY,"old","[]",1,null);
                }
                public RagSuggestionResult suggestScoped(String w,String title,String text,String trace,String p,String v) {
                    if (title.equals("unknown")) return new RagSuggestionResult(RagSuggestionResult.Status.NO_EVIDENCE,null,null,1,null);
                    if (title.equals("conflict")) return RagSuggestionResult.conflict("文档结论存在冲突","conflicting_evidence",2,text,1);
                    return new RagSuggestionResult(RagSuggestionResult.Status.READY,p+" "+v+" "+text,"[]",1,null);
                }
            };
        }

        @Bean @Primary ExperienceRankGateway experienceRankGateway() {
            return (query, candidates, traceId) -> semanticOverride.get();
        }
    }

    @Autowired TicketService service;
    @Autowired SupportTicketMapper tickets;
    @Autowired JdbcTemplate jdbc;
    final UUID user = UUID.randomUUID();
    final String ws = "it-"+UUID.randomUUID();

    @BeforeEach void setup() {
        semanticOverride.set(Map.of());
        jdbc.update("INSERT INTO knowledge_backend.workspaces(id) VALUES (?), (?)",ws,ws+"b");
    }

    SupportTicketEntity make(String workspace,String title,String product,String version) {
        return service.createTicket(workspace,title,"连接池耗尽",TicketPriority.P2_MEDIUM,user,"test","trace",product,version);
    }

    SupportTicketEntity await(Long id,RagSuggestionStatus status) throws Exception {
        for(int i=0;i<120;i++){
            var t=tickets.selectById(id);
            if(t.getRagStatus()==status) return t;
            Thread.sleep(40);
        }
        throw new AssertionError("expected "+status+" got "+tickets.selectById(id).getRagStatus());
    }

    @Test void verifiedOnlySameScopeReopenAndReclose() throws Exception {
        var source=make(ws,"Hikari timeout","PG","16");
        var current=make(ws,"Hikari timeout","PG","16");
        Long id=source.getId();
        await(id,RagSuggestionStatus.READY);
        var adopted=service.adoptRagSuggestion(id,user,"dev");
        assertTrue(service.diagnosis(current.getId()).cases().isEmpty());
        var tried=service.feedback(id,adopted.getVersion(),Outcome.TRIED,null,user,"dev");
        assertTrue(service.diagnosis(current.getId()).cases().isEmpty());
        assertThrows(BusinessException.class,()->service.feedback(id,tried.getVersion(),Outcome.EFFECTIVE,"fix",user,"dev"));
        service.transitionStatus(id,TicketStatus.IN_PROGRESS,user,"dev","investigate");
        var resolved=service.transitionStatus(id,TicketStatus.RESOLVED,user,"dev","done");
        service.feedback(id,resolved.getVersion(),Outcome.EFFECTIVE,"检查连接释放",user,"dev");
        assertThrows(BusinessException.class,()->service.feedback(id,resolved.getVersion(),Outcome.INEFFECTIVE,null,user,"dev"));
        assertEquals(id,service.diagnosis(current.getId()).cases().get(0).ticketId());
        assertTrue(service.diagnosis(make(ws+"b","Hikari timeout","PG","16").getId()).cases().isEmpty());
        assertTrue(service.diagnosis(make(ws,"Hikari timeout","PG","15").getId()).cases().isEmpty());
        assertTrue(service.diagnosis(make(ws,"Hikari timeout","PG",null).getId()).cases().isEmpty());
        var reopened=service.transitionStatus(id,TicketStatus.REOPENED,user,"dev","reopen");
        assertNull(reopened.getRootCause());
        assertTrue(service.diagnosis(current.getId()).cases().isEmpty());
        service.transitionStatus(id,TicketStatus.RESOLVED,user,"dev","again");
        assertTrue(service.diagnosis(current.getId()).cases().isEmpty());
    }

    @Test void staleSuggestionCannotOverwriteClarification() throws Exception {
        Long id=make(ws,"race",null,null).getId();
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            assertNotNull(service.diagnosis(id).question());
            assertThrows(BusinessException.class,()->service.clarify(id,0,"PG","16","28000",UUID.randomUUID(),"other","tr"));
            service.clarify(id,0,"PG","16","连接时提示 SQLSTATE 28000",user,"me","tr");
            assertThrows(BusinessException.class,()->service.clarify(id,0,"PG","16","second",user,"me","tr"));
        } finally { release.countDown(); }
        var result=await(id,RagSuggestionStatus.READY);
        assertTrue(result.getRagSuggestion().contains("PG 16 补充：连接时提示 SQLSTATE 28000"));
        assertEquals(1,result.getClarificationRounds());
        assertNull(service.diagnosis(id).question());
    }

    @Test void twoUnansweredRoundsEscalate() throws Exception {
        Long id=make(ws,"unknown","PG","16").getId();
        for(int i=0;i<2;i++){
            await(id,RagSuggestionStatus.NO_EVIDENCE);
            assertNotNull(service.diagnosis(id).question());
            service.clarify(id,i,"PG","16","observed "+i,user,"me","tr");
        }
        await(id,RagSuggestionStatus.NO_EVIDENCE);
        assertNull(service.diagnosis(id).question());
        assertTrue(service.diagnosis(id).manual());
        assertThrows(BusinessException.class,()->service.clarify(id,2,"PG","16","again",user,"me","tr"));
    }

    @Autowired org.springframework.test.web.servlet.MockMvc mvc;
    @Autowired com.enterprisesupport.knowledge.domain.iam.service.JwtTokenService jwt;

    private String login(String role, String workspace) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO knowledge_backend.accounts(id,email,password_hash) VALUES (?,?,?)",
                id, id+"@example.test","unused");
        jdbc.update("INSERT INTO knowledge_backend.workspace_members(workspace_id,account_id,role) VALUES (?,?,?)",
                workspace,id,"EDITOR");
        jdbc.update("INSERT INTO knowledge_backend.account_roles SELECT ?,id FROM knowledge_backend.roles WHERE code=?",id,role);
        return "Bearer "+jwt.generateAccessToken(id,"tester",java.util.List.of(role));
    }

    @Test void scopeAndPermissionsThroughHttp() throws Exception {
        String reporter=login("USER",ws);
        String agent=login("SUPPORT_AGENT",ws);
        String stranger=login("SUPPORT_AGENT",ws+"b");
        String root="/api/knowledge/v2/tickets";
        String body=mvc.perform(post(root).header("Authorization",reporter)
                .header("X-Idempotency-Key",UUID.randomUUID().toString())
                .contentType("application/json").content("""
                    {"workspaceId":"%s","title":"DB","description":"timeout","priority":"P2_MEDIUM"}
                    """.formatted(ws)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long id=new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).at("/data/id").asLong();
        await(id,RagSuggestionStatus.READY);
        String path=root+"/"+id;
        mvc.perform(get(path+"/diagnosis").header("Authorization",stranger)).andExpect(status().isForbidden());
        mvc.perform(get(path+"/diagnosis").header("Authorization",reporter))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.question").isNotEmpty());
        mvc.perform(post(path+"/clarify").header("Authorization",reporter)
                .contentType("application/json").content("""
                    {"version":0,"product":"PG","productVersion":"16","detail":"Login SQLSTATE 28000"}
                    """)).andExpect(status().isOk());
        await(id,RagSuggestionStatus.READY);
        for(String actor: new String[]{reporter,stranger,agent}) {
            mvc.perform(post(path+"/feedback").header("Authorization",actor)
                    .contentType("application/json").content("""
                        {"version":1,"outcome":"TRIED"}
                        """)).andExpect(actor.equals(agent)?status().isOk():status().isForbidden());
        }
    }

    @Test void experienceReuseSemanticFeedbackAntiSpamAndRevoke() throws Exception {
        String reporter = login("USER", ws);
        String agent1 = login("SUPPORT_AGENT", ws);
        String agent2 = login("SUPPORT_AGENT", ws);
        String stranger = login("SUPPORT_AGENT", ws + "b");
        String root = "/api/knowledge/v2/tickets";

        var srcA = make(ws, "Hikari pool spike", "PG", "16");
        var srcB = make(ws, "Hikari leak spike", "PG", "16");
        await(srcA.getId(), RagSuggestionStatus.READY);
        await(srcB.getId(), RagSuggestionStatus.READY);

        service.transitionStatus(srcA.getId(), TicketStatus.IN_PROGRESS, user, "eng1", "investigate A");
        var resA = service.transitionStatus(srcA.getId(), TicketStatus.RESOLVED, user, "eng1", "fixed A");
        service.feedback(srcA.getId(), resA.getVersion(), Outcome.EFFECTIVE, "调大 idleTimeout 并回收泄露连接", "未关闭事务连接", user, "eng1");
        service.transitionStatus(srcB.getId(), TicketStatus.IN_PROGRESS, user, "eng2", "investigate B");
        var resB = service.transitionStatus(srcB.getId(), TicketStatus.RESOLVED, user, "eng2", "fixed B");
        service.feedback(srcB.getId(), resB.getVersion(), Outcome.EFFECTIVE, "升级驱动并检查验证查询", "驱动死锁", user, "eng2");

        var cur1 = make(ws, "Hikari pool exhaustion", "PG", "16");
        var cur2 = make(ws, "Hikari connection wait", "PG", "16");
        await(cur1.getId(), RagSuggestionStatus.READY);
        await(cur2.getId(), RagSuggestionStatus.READY);
        String docAnswerBefore = tickets.selectById(cur1.getId()).getRagSuggestion();

        // 1. Semantic scores applied; low relevance (<0.35) filtered; document suggestion stays independent
        semanticOverride.set(Map.of(
                String.valueOf(srcA.getId()), 0.80,
                String.valueOf(srcB.getId()), 0.80));
        mvc.perform(get(root + "/" + cur1.getId() + "/diagnosis").header("Authorization", agent1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cases.length()").value(2))
                .andExpect(jsonPath("$.data.cases[0].scoreSource").value("SEMANTIC"))
                .andExpect(jsonPath("$.data.cases[0].rootCause").isNotEmpty())
                .andExpect(jsonPath("$.data.cases[0].sourceNotice").isNotEmpty());
        assertEquals(docAnswerBefore, tickets.selectById(cur1.getId()).getRagSuggestion());

        // 2. RBAC & workspace guards on case feedback
        String voteA = root + "/" + cur1.getId() + "/cases/" + srcA.getId() + "/feedback";
        mvc.perform(post(voteA).header("Authorization", reporter)
                .contentType("application/json").content("{\"helpful\":true}")).andExpect(status().isForbidden());
        mvc.perform(post(voteA).header("Authorization", stranger)
                .contentType("application/json").content("{\"helpful\":true}")).andExpect(status().isForbidden());

        // 3. Anti-spam: agent1 votes helpful on cur1 for srcA -> repeat rejected 409; voting same srcA on cur2 does not double-count reputation
        mvc.perform(post(voteA).header("Authorization", agent1)
                .contentType("application/json").content("{\"helpful\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.helpfulCount").value(1))
                .andExpect(jsonPath("$.data.myFeedback").value("HELPFUL"));
        mvc.perform(post(voteA).header("Authorization", agent1)
                .contentType("application/json").content("{\"helpful\":true}")).andExpect(status().isConflict());
        mvc.perform(post(root + "/" + cur2.getId() + "/cases/" + srcA.getId() + "/feedback").header("Authorization", agent1)
                .contentType("application/json").content("{\"helpful\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.helpfulCount").value(1));

        // 4. Subsequent ranking responds to distinct feedback: agent1 marks B helpful, agent2 flips priority over A when A gets unhelpful
        mvc.perform(post(root + "/" + cur1.getId() + "/cases/" + srcB.getId() + "/feedback").header("Authorization", agent1)
                .contentType("application/json").content("{\"helpful\":true}")).andExpect(status().isOk());
        mvc.perform(post(root + "/" + cur1.getId() + "/cases/" + srcB.getId() + "/feedback").header("Authorization", agent2)
                .contentType("application/json").content("{\"helpful\":true}")).andExpect(status().isOk());
        mvc.perform(get(root + "/" + cur1.getId() + "/diagnosis").header("Authorization", agent1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cases[0].ticketId").value(srcB.getId()))
                .andExpect(jsonPath("$.data.cases[0].helpfulCount").value(2));

        // 5. Fallback to Dice when semantic rank returns empty (e.g. 503 / unavailable)
        semanticOverride.set(Map.of());
        mvc.perform(get(root + "/" + cur1.getId() + "/diagnosis").header("Authorization", agent1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cases[0].scoreSource").value("DICE_FALLBACK"));

        // 6. Marking INEFFECTIVE immediately revokes recommendation & blocks case voting
        var srcBNow = tickets.selectById(srcB.getId());
        service.feedback(srcB.getId(), srcBNow.getVersion(), Outcome.INEFFECTIVE, null, user, "eng2");
        mvc.perform(get(root + "/" + cur1.getId() + "/diagnosis").header("Authorization", agent1))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cases.length()").value(1))
                .andExpect(jsonPath("$.data.cases[0].ticketId").value(srcA.getId()));
        mvc.perform(post(root + "/" + cur2.getId() + "/cases/" + srcB.getId() + "/feedback").header("Authorization", agent2)
                .contentType("application/json").content("{\"helpful\":true}")).andExpect(status().isConflict());

        // A corrected solution starts with no votes. A stale browser cannot rate it.
        var invalid = tickets.selectById(srcB.getId());
        service.feedback(srcB.getId(), invalid.getVersion(), Outcome.EFFECTIVE, "修复连接泄漏", user, "eng2");
        semanticOverride.set(Map.of(String.valueOf(srcB.getId()), 0.80));
        var revised = service.diagnosis(cur1.getId()).cases().get(0);
        assertEquals(srcB.getId(), revised.ticketId());
        assertEquals(0, revised.helpfulCount());
        assertEquals(0, revised.unhelpfulCount());
        assertNotEquals(srcBNow.getSolutionRevision(), revised.solutionRevision());
        String endpoint = root + "/" + cur1.getId() + "/cases/" + srcB.getId() + "/feedback";
        mvc.perform(post(endpoint).header("Authorization", agent1).contentType("application/json")
                .content("{\"helpful\":true,\"solutionRevision\":" + srcBNow.getSolutionRevision() + "}"))
                .andExpect(status().isConflict());
        mvc.perform(post(endpoint).header("Authorization", agent1).contentType("application/json")
                .content("{\"helpful\":true,\"solutionRevision\":" + revised.solutionRevision() + "}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.helpfulCount").value(1));
    }

    @Test void cannotSupplementEscalatesAndConflictAbstainsInPgRedis() throws Exception {
        String reporter = login("USER", ws);
        String root = "/api/knowledge/v2/tickets";

        // 1. User clicks "无法提供信息，转人工排查" with empty product/version/detail -> 200 OK (no 400!), stops clarifying, escalates
        String body = mvc.perform(post(root).header("Authorization", reporter)
                        .header("X-Idempotency-Key", UUID.randomUUID().toString())
                        .contentType("application/json").content("""
                            {"workspaceId":"%s","title":"unclear","description":"short","priority":"P2_MEDIUM"}
                            """.formatted(ws)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        long escId = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body).at("/data/id").asLong();
        await(escId, RagSuggestionStatus.READY);

        mvc.perform(post(root + "/" + escId + "/clarify").header("Authorization", reporter)
                        .contentType("application/json").content("""
                            {"version":0,"cannotSupplement":true}
                            """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.manualEscalated").value(true))
                .andExpect(jsonPath("$.data.escalationReason").value("USER_CANNOT_SUPPLEMENT"));

        mvc.perform(get(root + "/" + escId + "/diagnosis").header("Authorization", reporter))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.question").isEmpty())
                .andExpect(jsonPath("$.data.manual").value(true))
                .andExpect(jsonPath("$.data.decisionStatus").value("MANUAL_ESCALATED"));

        // Further clarify after user escalation must return 409 CONFLICT
        mvc.perform(post(root + "/" + escId + "/clarify").header("Authorization", reporter)
                        .contentType("application/json").content("""
                            {"version":1,"product":"PG","productVersion":"16","detail":"late update"}
                            """))
                .andExpect(status().isConflict());

        // 2. Conflicting RAG result persists CONFLICT status and escalates to manual adjudication without追问
        var conflictTicket = make(ws, "conflict", "PG", "16");
        await(conflictTicket.getId(), RagSuggestionStatus.CONFLICT);
        mvc.perform(get(root + "/" + conflictTicket.getId() + "/diagnosis").header("Authorization", reporter))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.question").isEmpty())
                .andExpect(jsonPath("$.data.manual").value(true))
                .andExpect(jsonPath("$.data.conflictDetected").value(true))
                .andExpect(jsonPath("$.data.decisionStatus").value("CONFLICT"))
                .andExpect(jsonPath("$.data.ragFailureReason").value("conflicting_evidence"));
    }
}
