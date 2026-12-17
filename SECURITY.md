# Security Policy

## Reporting a vulnerability

Please use GitHub's private security-advisory feature for this repository. Do not include credentials, private documents, access tokens, or exploit details in a public issue. If private reporting is unavailable, contact the repository maintainer through their GitHub profile before disclosing details publicly.

Include the affected revision, deployment mode, reproduction steps, impact, and any proposed mitigation. Maintainers should acknowledge a report within seven days and coordinate disclosure after a fix is available.

## Local deployment

- Keep the credentials generated during [setup](README.md#快速开始) out of version control. Set a private `KNOWLEDGE_JWT_SECRET` before deploying outside a local development environment.
- Use `KNOWLEDGE_API_TOKEN` for administrative access and `KNOWLEDGE_INDEX_TOKEN` for service-to-service requests. Keep the index service, PostgreSQL, Redis and Kafka on a private network.
- Remove credentials, cookies, ticket content and document excerpts from logs before sharing them.
