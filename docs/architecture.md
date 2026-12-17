# SupportDesk 系统架构

[工作台](../knowledge-frontend/) 由 Nginx 提供静态资源。网关将 API 请求转给两个 [Spring Boot 实例](../knowledge-backend/)，文档和工单的索引任务由单独的 Java Worker 处理。[检索服务](https://github.com/starrysky123321/enterprise-rag-service) 通过内部 HTTP 接口提供检索与索引能力。

```mermaid
flowchart TD
  UI["Vue 工作台"] --> N["Nginx"] --> API["Spring Boot 工单与诊断服务"]
  API --> Cache["Caffeine + Redis"]
  API -->|业务数据与本地消息同事务写入| DB["PostgreSQL"]
  DB --> Relay["Outbox 投递器"]
  Relay --> MQ["Kafka"]
  MQ --> Worker["文档与经验索引 Worker"]
  Worker -->|更新或撤销| RAG["FastAPI 检索与索引服务"]
  API -->|同步检索与诊断| RAG
  RAG --> Search["PostgreSQL 全文检索 + pgvector"]
```

## 工单诊断

提交工单后，服务端先检查产品、版本和故障描述。需要补充时，工作台展示追问。信息齐全后，Java 服务分别获取文档证据和历史工单方案。

- **文档证据**由 [RAG 网关](../knowledge-backend/src/main/java/com/enterprisesupport/knowledge/rag/adapter/ResilientExternalRagGateway.java) 将工作区已发布的索引 ID 和查询提交给 `/internal/ask`。连接错误或服务端 5xx 最多重试两次。服务不可用时标记为 `DEGRADED`，与证据不足、证据冲突分开处理。
- **历史方案**由 [工单服务](../knowledge-backend/src/main/java/com/enterprisesupport/knowledge/domain/ticket/service/TicketService.java) 查询经验索引，再回表核对工作区、产品、版本、解决状态和方案修订号。重开工单后，即使索引尚未更新，已失效方案也不能通过校验。

详见[诊断状态、回退策略和接口](diagnosis.md)。

## 文档与经验索引

业务变更和待发送的消息写入同一个 PostgreSQL 事务。提交成功后，投递器从 Outbox 向 Kafka 发送事件。Java Worker 消费事件并调用检索服务，因此业务提交成功与索引可查之间存在时间差。

| 事件 | Kafka 主题 | 消费端处理 |
| --- | --- | --- |
| 文档索引 | `knowledge.index.requested.v1` | 处理文档版本，更新可检索内容 |
| 工单经验 | `knowledge.experience.index.v1` | 根据工单最新状态写入或撤销方案 |

[经验同步服务](../knowledge-backend/src/main/java/com/enterprisesupport/knowledge/domain/ticket/service/ExperienceSyncService.java) 消费消息时重新读取工单。检索端根据业务版本与删除标记处理重复或迟到的写入，防止旧消息恢复已撤销的经验。

### 工单经验同步时序

```mermaid
sequenceDiagram
  participant API as 工单服务
  participant DB as PostgreSQL
  participant Relay as Outbox 投递器
  participant MQ as Kafka
  participant W as Java Worker
  participant R as 检索服务
  API->>DB: 同一事务更新工单并写入经验事件
  DB-->>API: 提交成功
  Relay->>DB: 读取待投递事件
  Relay->>MQ: 发布经验事件
  MQ->>W: 投递消息
  W->>DB: 查询当前工单和方案修订号
  alt 撤销事件或方案已失效
    W->>R: DELETE 命令与业务版本
  else 方案仍然有效
    W->>R: UPSERT 命令与业务版本
  end
  R->>R: 校验版本并更新经验索引
```

## 缓存一致性

[多级缓存](../knowledge-backend/src/main/java/com/enterprisesupport/knowledge/infrastructure/cache/MultiLevelCacheService.java) 依次读取进程内 Caffeine 和共享 Redis。同一实例上对同一个冷键的并发请求通过 SingleFlight 共用一次加载。

如果加载期间另一实例修改了数据，失效操作会推进 Redis 中的版本号。加载方回填前通过 Lua 脚本原子比较版本，版本变化时放弃写入。本地缓存还会检查进程内的失效计数，避免在失效后重新写入旧值。

## 部署与验证

- [Compose 配置](../knowledge-compose.yml) 中的 `with-rag` 启用检索服务。[默认配置](../.env.knowledge.example) 使用本地哈希向量，关闭重排。使用其他模型得到的实验结果需要对应的模型与参数。
- [实验记录](benchmarks.md) 包含消息重放、缓存并发与诊断消融的测试条件。
- [故障排查](troubleshooting.md) 介绍网关、Worker 和检索服务的检查方法。
