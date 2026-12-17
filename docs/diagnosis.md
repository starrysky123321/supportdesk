# 支持任务中的追问、文档诊断和历史经验复用

在 PostgreSQL 16 数据库中启动 `knowledge-backend` 后由 Flyway 执行至 **V15**（`V11` 诊断基础字段、`V12` 经验复用与病例评价表、`V13` `solution_revision` 修订隔离、`V14` `experience_index_outbox` 全量经验向量同步、`V15` 证据冲突 `CONFLICT` / 决策状态 `decisionStatus` / `cannotSupplement` 人工转派）。旧任务的产品、版本和反馈为空，不能成为已验证案例。旧数据库和现有索引无需为测试而清空。工作台从「支持任务」进入，使用有相应 RBAC 权限和工作区成员资格的账号。

## 可重复的操作路径

1. 用户提交故障，缺少产品名称或版本时，任务详情会提示补充。报告人或受理人填写产品、版本和脱敏现象。服务端要求当前任务版本，已有产品和版本不能通过追问更改。补充内容前置，确保长问题截断时优先保留新信息。
2. 提交事务后异步重查。请求通过 HTTP/1.1 携带工作区已发布文档 ID 和非空产品、版本过滤字段调用 `/internal/ask`。旧轮次异步结果不能覆盖新轮次。文档不足和下游异常分别显示 NO_EVIDENCE 和 DEGRADED。追问由规则驱动，缺少产品或版本、描述过短、没有证据均可能触发。上限两轮。仍缺证据或服务降级时提示人工接手，不会自动指派工程师。
3. 工程师领取或点击开始处理。文档建议保持独立展示，采纳只记录采纳动作，尝试也不代表成功，不会自动执行任何步骤。任务处于 RESOLVED 时，有 `ticket:resolve` 权限的实名账号可以填写实际根因（`rootCause`）和不含隐私的脱敏解决步骤（`solution`）并确认有效（同时递增 `solutionRevision`）。操作人、时间、结果、根因与步骤写入任务评论。重开（`REOPENED`）和标记无效（`INEFFECTIVE`）都会即时清空失效或取消后续推荐资格；重开后再次解决需要重新确认，新修订方案不继承旧版本评价。
4. 同工作区、同产品和版本创建相似任务查看诊断建议时，服务端**读时融合**最近的 100 条同工作区、同产品、同版本且处于 RESOLVED/CLOSED + EFFECTIVE 的已授权非自身工单，通过同主机同鉴权（`Authorization: Bearer` + `X-Trace-Id` + `HTTP_1_1`）调用 `POST /internal/experience/rank`（最多 100 条、`query`/`text` 各截断至 2000 字符、短超时与独立熔断）。仅展示余弦相似度 `>= 0.50`（`knowledge.rag.experience-min-score`）的高相关经验；下游 503/超时/空结果/熔断时自动回退至英文词与中文双字集合的 Dice 相似度（门槛 `0.20`），最多返回 3 条。
5. 工程师可对推荐的历史经验提交「有效 / 无效」反馈（携带 `solutionRevision`），通过 `(target_ticket_id, source_ticket_id, solution_revision, account_id)` 唯一约束与按 `(source_ticket_id, account_id)` 去重计数防止刷票，防止过期页面误评价旧修订方案；社区净好评调整后续读时排序（受相似度门槛严格约束，低相关经验不会被反馈顶出）。前端明确区分文档来源与历史工单来源，附带适用性及非替代指令提示。

## API

既有 /api/v2 路由保留。工作台使用 /api/knowledge/v2 下的相同控制器以匹配既有会话 Cookie 路径。新建任务的 product、productVersion 可选。写操作仍须通过权限和工作区检查。

| 方法与相对路径 | 请求或响应 |
| --- | --- |
| GET /tickets/{id}/diagnosis | question、manual、feedback、cases（含 `rootCause`、`solution`、`similarity`、`score`、`scoreSource`、`helpfulCount`、`unhelpfulCount`、`myFeedback`、`sourceNotice`、`solutionRevision`） |
| POST /tickets/{id}/clarify | version、product、productVersion、detail |
| POST /tickets/{id}/feedback | version、outcome、rootCause（可选）、solution。outcome 取 TRIED、EFFECTIVE、INEFFECTIVE |
| POST /tickets/{id}/cases/{sourceTicketId}/feedback | helpful、solutionRevision（可选）。需 `ticket:resolve` 权限与同工作区访问权；防重刷及版本不一致返回 409 |

单测 DiagnosisPolicyTest 与 ResilientExperienceRankGatewayTest 检验规则排序、Dice 回退、HTTP/1.1 协议契约、截断及熔断；TicketDiagnosisIT 使用隔离 PostgreSQL 17（Flyway 至 V13）与 Redis 7，覆盖 HTTP 权限、历史失效、旧结果晚到、追问上限、语义排序/回退、防刷与修订隔离。


## 工单诊断与决策状态流转（V15 Decision Pipeline）

```mermaid
flowchart TD
  S["提交工单 POST /api/v2/tickets"] --> SC{"槽位完整性检查<br/>product & productVersion & 非过短"}
  SC -- "缺失槽位 (轮次 < 2)" --> CL["decisionStatus = NEED_CLARIFY<br/>生成槽位追问问题"]
  CL -- "用户补充 POST /clarify" --> RAG["调用 POST /internal/ask<br/>携带已发布 docIds + 产品/版本过滤"]
  CL -- "用户点击无法补充<br/>cannotSupplement=true" --> ME["decisionStatus = MANUAL_ESCALATED<br/>USER_CANNOT_SUPPLEMENT 转人工"]
  SC -- "槽位完整" --> RAG
  RAG --> GATE{"RRF 共识门控 + 降噪改写重试<br/>(max_attempts <= 2) + 冲突检测"}
  GATE -- "同版本数值/结论矛盾" --> CF["ragStatus = CONFLICT<br/>拒绝自动生成建议 → 人工裁决"]
  GATE -- "证据不足 / 阈值未达" --> NE["ragStatus = NO_EVIDENCE<br/>结构化拒答 → 人工排查"]
  GATE -- "下游异常 / 熔断" --> DG["ragStatus = DEGRADED<br/>保留独立降级与定时补偿"]
  GATE -- "证据通过 + 引用核验" --> RD["ragStatus = READY<br/>前端展示文档建议与引用"]
  RD -- "POST /adopt-rag" --> AD["ragStatus = ADOPTED (人工确认非自动执行)"]
  AD --> RES["工单解决 + 确认有效 EFFECTIVE<br/>同事务写 experience_index_outbox"]
  RES --> EXP["Kafka → pgvector 向量化 (仅同工作区/产品/版本)<br/>新工单独立展示历史经验 + 有效/无效投票"]
```

## 关键设计取舍与脱敏联调验证

- **不以静态 TechQA `is_impossible` 代替工单追问**：`product/version` 槽位缺失触发 `NEED_CLARIFY`，而信息完整但知识库缺证据或同版本多文档数值冲突则明确区分返回 `NO_EVIDENCE` 或 `CONFLICT`，允许用户通过 `cannotSupplement=true` 主动终止追问并保留 `409` 防重复提交守卫。
- **可复现离线与全栈集成验证**：
  - 4 臂合成消融（[DiagnosisDecisionAblationTest.java](file:///usr/agent/enterprise-support-agent/knowledge-backend/src/test/java/com/enterprisesupport/knowledge/domain/ticket/service/DiagnosisDecisionAblationTest.java)）：`Docs+Exp+Clarify` 达成 **8/8 (100%)** 可答完成、0 不必要追问、2/2 冲突拦截、0 跨工作区泄漏。
  - PG16 + Redis + Kafka + Qwen3 + Nginx + Vue 全栈真实浏览器 E2E：完整通过账号登录、文档上传/升级/下架、检索/SSE 问答、工单补全->采纳->解决->沉淀经验->新工单复用点赞及 `cannotSupplement` 转人工共 9 个交互场景（0 JS 报错、0 5xx）。
