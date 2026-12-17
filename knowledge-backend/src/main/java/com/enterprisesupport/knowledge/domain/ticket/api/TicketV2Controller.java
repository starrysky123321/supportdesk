package com.enterprisesupport.knowledge.domain.ticket.api;

import com.enterprisesupport.knowledge.domain.ticket.service.TicketService;
import com.enterprisesupport.knowledge.domain.ticket.service.DiagnosisPolicy.Outcome;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketPriority;
import com.enterprisesupport.knowledge.domain.ticket.model.TicketStatus;
import com.enterprisesupport.knowledge.infrastructure.audit.AuditLog;
import com.enterprisesupport.knowledge.infrastructure.idempotency.Idempotent;
import com.enterprisesupport.knowledge.infrastructure.cache.MultiLevelCacheService;
import com.enterprisesupport.knowledge.infrastructure.web.ApiResponse;
import com.enterprisesupport.knowledge.infrastructure.web.BusinessException;
import com.enterprisesupport.knowledge.infrastructure.web.ErrorCode;
import com.enterprisesupport.knowledge.infrastructure.web.TraceIdFilter;
import com.enterprisesupport.knowledge.rag.adapter.RagCircuitBreaker;
import com.enterprisesupport.knowledge.domain.knowledge.port.WorkspaceCatalog;
import com.enterprisesupport.knowledge.domain.iam.service.AccessGrant;
import com.enterprisesupport.knowledge.domain.iam.api.RequirePermission;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.util.*;
import org.slf4j.MDC;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;
@RestController
@ConditionalOnProperty(name="knowledge.api-enabled", havingValue="true", matchIfMissing=true)
@RequestMapping({"/api/v2", "/api/knowledge/v2"})
public class TicketV2Controller {
    private final TicketService service; private final WorkspaceCatalog workspaces; private final RagCircuitBreaker breaker; private final MultiLevelCacheService cache;
    public TicketV2Controller(TicketService service, WorkspaceCatalog workspaces, RagCircuitBreaker breaker, MultiLevelCacheService cache) { this.service=service; this.workspaces=workspaces; this.breaker=breaker; this.cache=cache; }
    public record Create(@NotBlank @Size(max=64) String workspaceId, @NotBlank @Size(max=200) String title, @NotBlank @Size(max=3500) String description, @NotNull TicketPriority priority,
            @Size(max=80) String product, @Size(max=80) String productVersion) { }
    public record Transition(@NotNull TicketStatus targetStatus, String reason) { }
    public record Comment(@NotBlank String content, @Size(max=32) String commentType) { }
    private AccessGrant grant(HttpServletRequest request) { return (AccessGrant) request.getAttribute(AccessGrant.ATTRIBUTE); }
    private String name(HttpServletRequest request) { Object n=request.getAttribute("operatorName"); return n == null ? "system" : n.toString(); }
    private void access(Long id, HttpServletRequest request) { workspaces.requireAccess(grant(request), service.getTicketDetail(id).getWorkspaceId(), false); }
    @PostMapping("/tickets") @RequirePermission("ticket:write") @Idempotent(prefix="ticket:create") @AuditLog(action="TICKET_CREATE",resourceType="TICKET")
    public ApiResponse<?> create(@Valid @RequestBody Create body, HttpServletRequest request) { workspaces.requireAccess(grant(request),body.workspaceId(),false); var t=service.createTicket(body.workspaceId(),body.title(),body.description(),body.priority(),grant(request).accountId(),name(request),MDC.get(TraceIdFilter.MDC_KEY),body.product(),body.productVersion()); request.setAttribute("resourceId",t.getId().toString()); return ApiResponse.ok(t); }
    @GetMapping("/tickets") @RequirePermission("ticket:read")
    public ApiResponse<?> list(@RequestParam String workspaceId, @RequestParam(required=false) TicketStatus status, @RequestParam(required=false) UUID assigneeId, @RequestParam(defaultValue="1") long page, @RequestParam(defaultValue="20") long size, HttpServletRequest request) { if (page<1 || size<1 || size>100) throw new BusinessException(ErrorCode.BAD_REQUEST); workspaces.requireAccess(grant(request),workspaceId,false); return ApiResponse.ok(service.listTickets(workspaceId,status,assigneeId,page,size)); }
    @GetMapping("/tickets/{id}") @RequirePermission("ticket:read")
    public ApiResponse<?> detail(@PathVariable Long id, HttpServletRequest request) {
        var ticket = service.getTicketDetail(id);
        workspaces.requireAccess(grant(request), ticket.getWorkspaceId(), false);
        return ApiResponse.ok(ticket);
    }
    @PostMapping("/tickets/{id}/claim") @RequirePermission("ticket:assign") @AuditLog(action="TICKET_CLAIM",resourceType="TICKET")
    public ApiResponse<?> claim(@PathVariable Long id, HttpServletRequest request) { access(id,request); request.setAttribute("resourceId",id.toString()); return ApiResponse.ok(service.claimTicket(id,grant(request).accountId(),name(request))); }
    @PostMapping("/tickets/{id}/transition") @RequirePermission("ticket:resolve") @AuditLog(action="TICKET_TRANSITION",resourceType="TICKET")
    public ApiResponse<?> transition(@PathVariable Long id, @Valid @RequestBody Transition body, HttpServletRequest request) { access(id,request); request.setAttribute("resourceId",id.toString()); return ApiResponse.ok(service.transitionStatus(id,body.targetStatus(),grant(request).accountId(),name(request),body.reason())); }
    @PostMapping("/tickets/{id}/comments") @RequirePermission("ticket:write")
    public ApiResponse<?> comment(@PathVariable Long id, @Valid @RequestBody Comment body, HttpServletRequest request) { access(id,request); if (body.commentType()!=null && !body.commentType().equals("COMMENT")) throw new BusinessException(ErrorCode.BAD_REQUEST); return ApiResponse.ok(service.addComment(id,grant(request).accountId(),name(request),body.content(),body.commentType())); }
    @PostMapping("/tickets/{id}/adopt-rag") @RequirePermission("ticket:resolve") @AuditLog(action="TICKET_ADOPT_RAG",resourceType="TICKET")
    public ApiResponse<?> adopt(@PathVariable Long id, HttpServletRequest request) { access(id,request); request.setAttribute("resourceId",id.toString()); return ApiResponse.ok(service.adoptRagSuggestion(id,grant(request).accountId(),name(request))); }
    @GetMapping("/rag/status") @RequirePermission("ticket:read")
    public ApiResponse<?> status() { return ApiResponse.ok(Map.of("circuit",breaker.snapshot(),"cache",cache.stats())); }

    public record Clarify(@NotNull @PositiveOrZero Integer version, @Size(max=80) String product,
            @Size(max=80) String productVersion, @Size(max=800) String detail, Boolean cannotSupplement) {}
    public record Feedback(@NotNull @PositiveOrZero Integer version, @NotNull Outcome outcome,
            @Size(max=600) String solution, @Size(max=600) String rootCause) {}
    public record CaseFeedback(@NotNull Boolean helpful, Integer solutionRevision) {}

    @GetMapping("/tickets/{id}/diagnosis")
    @RequirePermission("ticket:read")
    public ApiResponse<?> diagnosis(@PathVariable Long id, HttpServletRequest request) {
        access(id, request);
        return ApiResponse.ok(service.diagnosis(id, grant(request).accountId(), MDC.get(TraceIdFilter.MDC_KEY)));
    }

    @PostMapping("/tickets/{id}/clarify")
    @RequirePermission("ticket:write")
    @AuditLog(action="TICKET_CLARIFY",resourceType="TICKET")
    public ApiResponse<?> clarify(@PathVariable Long id, @Valid @RequestBody Clarify body,
            HttpServletRequest request) {
        access(id, request);
        request.setAttribute("resourceId", id.toString());
        return ApiResponse.ok(service.clarify(id, body.version(), body.product(), body.productVersion(),
                body.detail(), Boolean.TRUE.equals(body.cannotSupplement()),
                grant(request).requireAccount(), name(request), MDC.get(TraceIdFilter.MDC_KEY)));
    }

    @PostMapping("/tickets/{id}/feedback")
    @RequirePermission("ticket:resolve")
    @AuditLog(action="TICKET_FEEDBACK",resourceType="TICKET")
    public ApiResponse<?> feedback(@PathVariable Long id, @Valid @RequestBody Feedback body,
            HttpServletRequest request) {
        access(id, request);
        request.setAttribute("resourceId", id.toString());
        return ApiResponse.ok(service.feedback(id, body.version(), body.outcome(), body.solution(),
                body.rootCause(), grant(request).requireAccount(), name(request)));
    }

    @PostMapping("/tickets/{id}/cases/{sourceTicketId}/feedback")
    @RequirePermission("ticket:resolve")
    @AuditLog(action="TICKET_CASE_FEEDBACK",resourceType="TICKET")
    public ApiResponse<?> rateCase(@PathVariable Long id, @PathVariable Long sourceTicketId,
            @Valid @RequestBody CaseFeedback body, HttpServletRequest request) {
        access(id, request);
        request.setAttribute("resourceId", id + ":" + sourceTicketId);
        return ApiResponse.ok(service.rateRelatedCase(id, sourceTicketId, body.helpful(), body.solutionRevision(),
                grant(request).requireAccount(), name(request)));
    }
}
