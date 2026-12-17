# 企业技术支持与智能故障诊断系统

[![Java](https://img.shields.io/badge/Java-17-orange.svg)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.5-brightgreen.svg)](https://spring.io/projects/spring-boot)
[![MyBatis-Plus](https://img.shields.io/badge/MyBatis--Plus-3.5-blue.svg)](https://baomidou.com/)
[![Vue 3](https://img.shields.io/badge/Vue-3.5-42b883.svg)](https://vuejs.org/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

当工程师收到一张连接超时工单，工作台会分别展示技术文档中的处理依据，以及同一工作区、产品和版本下已验证的历史方案。工程师可以追问、接管工单或反馈方案是否有效。已确认的经验可供后续诊断检索，撤销后从有效索引中移除。

**本仓库**提供 Spring Boot 工单服务和 Vue 工作台。[Python RAG 服务](https://github.com/starrysky123321/enterprise-rag-service) 负责检索、生成与向量索引。

[快速启动](#快速启动) · [实测指标](#实测指标) · [诊断策略](docs/diagnosis.md) · [TechQA 逐题核算](https://github.com/starrysky123321/enterprise-rag-service/tree/main/eval/techqa)

## 工单工作台

在合成的 Nebula Gateway 3.2 案例中，工程师可以对照官方文档与历史工单，查看来源、根因和处理步骤，并对复用效果投票。

![连接超时工单的文档建议、历史经验和反馈操作](docs/images/ticket-desk.png)

## 系统架构

```mermaid
flowchart TD
  UI["Vue 工作台"] --> API["Spring Boot 工单与诊断服务"]
  API --> Cache["Caffeine + Redis"]
  API -->|业务数据与本地消息同事务写入| DB["PostgreSQL"]
  DB --> Relay["Outbox 投递器"]
  Relay --> MQ["Kafka"]
  MQ --> Worker["文档与经验索引 Worker"]
  Worker -->|更新或撤销| RAG["FastAPI 检索与索引服务"]
  API -->|同步检索与诊断| RAG
  RAG --> Search["PostgreSQL 全文检索 + pgvector"]
```

## 诊断流程

```mermaid
flowchart LR
  T["提交故障"] --> Q{"信息齐全？"}
  Q -->|否| Ask["追问产品、版本或错误信息"]
  Ask --> Q
  Q -->|是| S["检索技术文档与历史工单"]
  S --> E{"检查证据"}
  E -->|不足且可重试| R["改写查询"]
  R --> S
  E -->|冲突或重试耗尽| H["人工接管"]
  E -->|充分| A["展示建议与引用"]
  A --> F["工程师验证与反馈"]
  H --> F
  F -->|确认有效| I["异步更新经验索引"]
```

## 核心特性

- **工单状态机、鉴权与并发防护**：MyBatis-Plus + Flyway 管理工单全生命周期与 SLA；JWT 双 Token 轮换 + RBAC 鉴权、AOP + 自定义线程池异步审计；Redis Lua `@Idempotent` 防重、分布式锁抢单与 `@Version` 乐观锁防超抢/脏写。
- **多级缓存与高并发读治理**：Caffeine L1 + Redis L2 多级缓存，配合 SingleFlight 防击穿、空值防穿透、目录版本号键与 **Redis Pub/Sub 跨副本 L1 失效**；Redis Lua 令牌桶按工作区跨副本限流。
- **异步索引与数据一致性**：64KB 流式分块外置存储防 OOM；Transactional Outbox + Kafka 异步建索引；固定加锁顺序防死锁，墓碑表 + 事务级锁拦截文档删除后的迟到写入。
- **下游服务容错与可插拔检索接入**：`ResilientExternalRagGateway` 提供 CLOSED/OPEN/HALF_OPEN 三态熔断、退避重试与定时降级补偿，不强耦合下游 AI 服务；独立检索与评测服务见 [enterprise-rag-service](https://github.com/starrysky123321/enterprise-rag-service)。

## 实测指标

| 验证项 | 测试条件 | 结果 |
| --- | --- | --- |
| 文档召回 | TechQA 离线评测，488 道有目标文档的问题 | BM25 → 加权 RRF + BGE 精排，Recall@5 **57.99% → 70.90%** |
| 回答质量 | TechQA 486 道有参考答案的问题，含部分正确 | BM25 → 混合精排 → 加入模拟工单，**59.88% → 70.37% → 74.69%** |
| 故障诊断 | 14 个模拟场景，其中 8 个可解 | 仅文档 → 完整策略，可解场景解决数 **3/8 → 8/8** |
| 异步反馈写入 | 10 并发，3 轮共 600 次请求 | 接口 P95 **18.67 ms**，不含后台向量化耗时 |
| Kafka 一致性 | 2,000 张工单、8,000 条唯一事件、2,000 次重复投递 | 积压清零后，业务状态与索引 **2,000/2,000** 一致 |
| 缓存击穿 | 3 轮各 50 个请求同时读取一个冷键，仅切换 SingleFlight | 回源 **150 → 3** 次，P95 **26.86 → 2.58 ms** |

[测试条件与代码入口](docs/benchmarks.md) · [检索评测与局限](https://github.com/starrysky123321/enterprise-rag-service/tree/main/eval/techqa)

<details>
<summary>其他独立测试与高可用演练</summary>

| 维度 | 场景 | 结果 |
| --- | --- | --- |
| **Java 阶梯压测** | 双副本 50→200 并发 | **90,000+ 请求 0.0% 错误率**；50 并发幂等建单与抢单 **1 胜 49 拒、0 脏写**；热点读 **1,059 req/s**，混合读写 **901 req/s** |
| **缓存与检索延迟** | 开启目录版本号缓存对比 | 搜索 P95 **37.19 ms → 19.18 ms** |
| **混合检索 & 拒答** | 281 题检索 + 357 题拒答 + 48 题验证集 | Hybrid Recall@5 **89.0%**（+9.25 pp）；正确拒答 **20.3% → 100%**，验证集误拒 **0%** |
| **高可用演练** | Patroni PG · 3 节点 Kafka · Redis Sentinel | PG 切主 **30.3s** 恢复、Kafka 停 1 Broker **13.5s**、Redis 切主搜索全程成功 |
| **经验向量与决策流** | 125 工单池 + 14 合成多轮消融 | `>100` 历史经验 Hit@3 **100% (10/10 vs 原窗口 5/10)**；全启用可答解决率 **100% (8/8 vs 基线 3/8)** |
| **端到端生成 (`qwen3:1.7b`)** | IBM TechQA 120 分层抽样（80 可答 / 40 无解） | +Decision Gate/Retry 使误放过 `72.5% / 75.0% → 57.5%`，通过回答 Token F1 `0.157 → 0.179` |
| **跨实例缓存与 UI 验收** | Redis Epoch CAS + 真实 Chromium 全栈链路 | SingleFlight 击穿 **150→3** 次加载（P95 `26.9→2.58ms`）；Playwright 9/9 核心交互通过 |

</details>

## 快速启动

在全新的本地环境中使用 Docker、Docker Compose v2、OpenSSL 和 curl。首次启动时生成凭据，后续启动沿用同一组值。

```bash
git clone https://github.com/starrysky123321/enterprise-support-agent-v2.git
cd enterprise-support-agent-v2

export KNOWLEDGE_DATABASE_PASSWORD="$(openssl rand -hex 24)"
export KNOWLEDGE_API_TOKEN="$(openssl rand -hex 32)"
export KNOWLEDGE_INDEX_TOKEN="$(openssl rand -hex 32)"
export KNOWLEDGE_SEARCH_DATABASE_PASSWORD="$(openssl rand -hex 32)"

# 启动主平台及工作台（内置 RagGateway 熔断降级）
docker compose -f knowledge-compose.yml up -d --build --wait
curl -fsS http://127.0.0.1:8081/health/ready

```

如需联调检索服务，留在同一终端和主仓库根目录，执行以下命令。默认使用本地哈希向量，关闭精排。离线评测另行配置模型。详见 [.env.knowledge.example](.env.knowledge.example)，自定义配置可通过 `KNOWLEDGE_PYTHON_ENV_FILE` 指向本地文件。

```bash
git clone https://github.com/starrysky123321/enterprise-rag-service.git ../enterprise-rag-service
docker compose -f knowledge-compose.yml --profile with-rag up -d --build --wait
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
