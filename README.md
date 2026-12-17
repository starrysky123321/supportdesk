# 技术支持工单与知识库系统

[![Java](https://img.shields.io/badge/Java-17-orange.svg)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![MyBatis-Plus](https://img.shields.io/badge/MyBatis--Plus-3.5-blue.svg)](https://baomidou.com/)
[![Vue 3](https://img.shields.io/badge/Vue-3.5-42b883.svg)](https://vuejs.org/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

面向技术支持团队的工单与知识库系统（`knowledge-backend/`），基于 **Spring Boot 3.5 + MyBatis-Plus** 实现工作区权限隔离、工单状态机、并发抢单、多级缓存与 Kafka 异步文档索引，并通过可插拔熔断网关（`RagGateway`）外接独立的 Python RAG 检索服务（[enterprise-rag-service](https://github.com/starrysky123321/enterprise-rag-service)）。

## 系统架构

```mermaid
flowchart LR
  C["Vue 3 前端工作台<br/>TicketDesk · DiagnosisView · DocumentsView"] --> N["Nginx 反向代理 / 限流"]
  N --> J["Java Spring Boot 3 主平台 (Flyway V1–V15)<br/>JWT/RBAC · 工单决策状态机 · Caffeine+Redis Epoch CAS<br/>Resilient RagGateway & ExperienceSearchGateway"]
  J -->|"Transactional Outbox → Kafka 4.2.2<br/>knowledge.index.requested.v1 / knowledge.experience.index.v1 (+DLT)"| W["Java Index / Experience Worker"]
  J -->|"HTTP/1.1 同步诊断 / 语义经验检索 (三态熔断 + Dice 降级)"| P["独立 FastAPI RAG 服务 (enterprise-rag-service)<br/>pgvector HNSW (Qwen3-0.6B) · ts_rank_cd · LangGraph RRF 门控/改写/冲突检测"]
  W -->|"HTTP Upsert / Delete / Purge (单调版本 + 墓碑锁)"| P
  J --> DB[("PG16 主库<br/>knowledge_backend")]
  P --> VDB[("PG16 向量与全文库<br/>knowledge_search")]
```

## 核心特性

- **工单状态机、鉴权与并发防护**：MyBatis-Plus + Flyway 管理工单全生命周期与 SLA；JWT 双 Token 轮换 + RBAC 鉴权、AOP + 自定义线程池异步审计；Redis Lua `@Idempotent` 防重、分布式锁抢单与 `@Version` 乐观锁防超抢/脏写。
- **多级缓存与高并发读治理**：Caffeine L1 + Redis L2 多级缓存，配合 SingleFlight 防击穿、空值防穿透、目录版本号键与 **Redis Pub/Sub 跨副本 L1 失效**；Redis Lua 令牌桶按工作区跨副本限流。
- **异步索引与数据一致性**：64KB 流式分块外置存储防 OOM；Transactional Outbox + Kafka 异步建索引；固定加锁顺序防死锁，墓碑表 + 事务级锁拦截文档删除后的迟到写入。
- **下游服务容错与可插拔检索接入**：`ResilientExternalRagGateway` 提供 CLOSED/OPEN/HALF_OPEN 三态熔断、退避重试与定时降级补偿，不强耦合下游 AI 服务；独立检索与评测服务见 [enterprise-rag-service](https://github.com/starrysky123321/enterprise-rag-service)。

## 实测指标

| 维度 | 场景 | 结果 |
| --- | --- | --- |
| **Java 阶梯压测** | 双副本 50→200 并发 | **90,000+ 请求 0.0% 错误率**；50 并发幂等建单与抢单 **1 胜 49 拒、0 脏写**；热点读 **1,059 req/s**，混合读写 **901 req/s** |
| **缓存与检索延迟** | 开启目录版本号缓存对比 | 搜索 P95 **37.19 ms → 19.18 ms** |
| **混合检索 & 拒答** | 281 题检索 + 357 题拒答 + 48 题验证集 | Hybrid Recall@5 **89.0%**（+9.25 pp）；正确拒答 **20.3% → 100%**，验证集误拒 **0%** |
| **高可用演练** | Patroni PG · 3 节点 Kafka · Redis Sentinel | PG 切主 **30.3s** 恢复、Kafka 停 1 Broker **13.5s**、Redis 切主搜索全程成功 |
| **经验向量与决策流** | 125 工单池 + 14 合成多轮消融 | `>100` 历史经验 Hit@3 **100% (10/10 vs 原窗口 5/10)**；全启用可答解决率 **100% (8/8 vs 基线 3/8)** |
| **端到端生成 (`qwen3:1.7b`)** | IBM TechQA 120 分层抽样（80 可答 / 40 无解） | +Decision Gate/Retry 使误放过 `72.5% / 75.0% → 57.5%`，通过回答 Token F1 `0.157 → 0.179` |
| **跨实例缓存与 UI 验收** | Redis Epoch CAS + 真实 Chromium 全栈链路 | SingleFlight 击穿 **150→3** 次加载（P95 `26.9→2.58ms`）；Playwright 9/9 核心交互通过 |

## 快速启动

依赖：Docker、Docker Compose。

```bash
git clone https://github.com/starrysky123321/enterprise-support-agent-v2.git
cd enterprise-support-agent-v2

export KNOWLEDGE_DATABASE_PASSWORD="ChangeMe_DB_Password_123!"
export KNOWLEDGE_API_TOKEN="$(openssl rand -hex 32)"
export KNOWLEDGE_INDEX_TOKEN="$(openssl rand -hex 32)"
export KNOWLEDGE_SEARCH_DATABASE_PASSWORD="$(openssl rand -hex 32)"

# 仅启动 Java 主平台（内置 RagGateway 熔断降级）
docker compose -f knowledge-compose.yml up -d --build --wait
curl -fsS http://127.0.0.1:8081/health/ready

# 如需联调独立 Python RAG 服务（将副仓 clone 到同级目录）
# docker compose -f knowledge-compose.yml --profile with-rag up -d --build --wait
```

- **Web 工作台**：`http://127.0.0.1:8081/`
- **Java v2 OpenAPI**：`http://127.0.0.1:8081/swagger-ui.html`
- **高可用集群叠加**：`docker compose -f knowledge-compose.yml -f knowledge-ha-compose.yml up -d --build --wait`

## 项目结构

```text
enterprise-support-agent-v2/
├── knowledge-backend/       # Spring Boot 3 主系统（Clean Architecture 整洁架构）
│   └── src/main/java/com/enterprisesupport/knowledge/
│       ├── domain/          # 核心业务域（ticket / knowledge / iam，各自 model·port·service·api）
│       ├── rag/             # 外接 RAG 依赖倒置边界（port 接口 + adapter 熔断重试实现）
│       └── infrastructure/  # 横切基础设施（cache / lock / audit / idempotency / config / web）
├── knowledge-frontend/      # Vue 3 + Element Plus 前端工作台
├── docs/                    # 架构说明、压测与评测文档
├── knowledge-compose.yml    # 标准多副本编排（支持 --profile with-rag 接入副仓）
└── knowledge-ha-compose.yml # Patroni + Kafka KRaft + Redis Sentinel 高可用编排
```

## 测试与文档

```bash
mvn -f knowledge-backend/pom.xml test
```

- 独立 RAG 检索与评测服务：[enterprise-rag-service](https://github.com/starrysky123321/enterprise-rag-service)
- 详细文档：[系统架构说明](docs/architecture.md) · [工单诊断与决策流](docs/diagnosis.md) · [诊断演示](docs/support-demo.md) · [评测与复现](docs/evaluation.md) · [故障排查](docs/troubleshooting.md) · [安全策略](SECURITY.md)
- 脱敏演示约定：所有对外演示工单、经验摘要与评测脚本禁止包含真实主机名、内网 IP、账号口令或业务令牌，仅使用占位服务名（如 `Nebula Gateway 3.2` / `e2e-ops`）。
- 开源协议：[MIT License](LICENSE)（上游与第三方声明见 [NOTICE](NOTICE)）
