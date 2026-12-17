package com.enterprisesupport.knowledge.rag.port;
public interface RagGateway {
    RagSuggestionResult suggestForTicket(String workspaceId, String title, String description, String traceId);
    default RagSuggestionResult suggestScoped(String workspaceId, String title, String description,
            String traceId, String product, String productVersion) {
        return RagSuggestionResult.degraded("Scoped suggestions unavailable", 0);
    }
    RagHealthStatus health();
}
