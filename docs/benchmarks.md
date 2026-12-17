# 如何核对工单系统的实验结果

以下各项来自独立实验。接口响应耗时、索引完成耗时和缓存读取耗时分别计量。

## 诊断策略

[诊断消融测试](../knowledge-backend/src/test/java/com/enterprisesupport/knowledge/domain/ticket/service/DiagnosisDecisionAblationTest.java) 使用 14 个模拟场景，比较文档、经验与追问对决策的影响。8 个可解场景中，文档基线解决 3 个，完整策略解决 8 个。该测试不衡量线上工单解决率。

在主仓库根目录使用 JDK 17 和 Maven 运行：

```bash
mvn -f knowledge-backend/pom.xml -Dtest=DiagnosisDecisionAblationTest test
```

[TechQA 评测](https://github.com/starrysky123321/enterprise-rag-service/tree/main/eval/techqa) 另行统计检索命中、答案质量和不可答题上的作答风险。

## 工单经验同步

[经验同步服务](../knowledge-backend/src/main/java/com/enterprisesupport/knowledge/domain/ticket/service/ExperienceSyncService.java) 在消费更新事件时读取最新业务状态，索引写入端根据版本和删除标记拦截过期写入。

- 写入测试在单机 CPU 环境下进行。10 并发，3 轮各 200 次请求，接口全部成功，P95 为 18.67 ms。异步完成索引的有效吞吐约 4.24 条/秒，持续流量超过处理能力时仍会积压。
- 重放测试先持久化 2,000 张工单的最终状态，每张工单选取 4 次变更，再额外重复投递 2,000 次。Kafka 消费者共处理 10,000 条消息，其中 3,861 条唯一事件乱序到达。274.91 秒后积压清零。
- 全量对账检查 1,000 张有效工单的向量与版本，同时检查另 1,000 张已撤销工单无有效向量残留。全部一致。该实验验证重放后的最终状态，不覆盖实时并发写入中的所有中间状态。

## 热点缓存

[缓存集成测试](../knowledge-backend/src/test/java/com/enterprisesupport/knowledge/infrastructure/cache/MultiLevelCacheStaleBackfillRecheckIT.java) 使用 Caffeine、Redis 与 PostgreSQL。两组均以 50 并发访问同一个冷键，共 3 轮，仅切换 SingleFlight。数据库加载次数由 150 次降到 3 次，读取 P95 由 26.861 ms 降到 2.575 ms。同一测试类也覆盖跨实例缓存失效后的旧值回填。

这些数据来自历史测试。仓库提供实现与测试入口，未附完整的压测环境和 Kafka 重放数据。

## 其他独立测试

| 维度 | 场景 | 结果 |
| --- | --- | --- |
| **Java 阶梯压测** | 双副本 50→200 并发 | **90,000+ 请求 0.0% 错误率**；50 并发幂等建单与抢单 **1 胜 49 拒、0 脏写**；热点读 **1,059 req/s**，混合读写 **901 req/s** |
| **缓存与检索延迟** | 开启目录版本号缓存对比 | 搜索 P95 **37.19 ms → 19.18 ms** |
| **混合检索 & 拒答** | 281 题检索 + 357 题拒答 + 48 题验证集 | Hybrid Recall@5 **89.0%**（+9.25 pp）；正确拒答 **20.3% → 100%**，验证集误拒 **0%** |
| **高可用演练** | Patroni PG · 3 节点 Kafka · Redis Sentinel | PG 切主 **30.3s** 恢复、Kafka 停 1 Broker **13.5s**、Redis 切主搜索全程成功 |
| **经验向量与决策流** | 125 工单池 + 14 合成多轮消融 | `>100` 历史经验 Hit@3 **100% (10/10 vs 原窗口 5/10)**；全启用可答解决率 **100% (8/8 vs 基线 3/8)** |
| **端到端生成 (`qwen3:1.7b`)** | IBM TechQA 120 分层抽样（80 可答 / 40 无解） | +Decision Gate/Retry 使误放过 `72.5% / 75.0% → 57.5%`，通过回答 Token F1 `0.157 → 0.179` |
| **跨实例缓存与 UI 验收** | Redis Epoch CAS + 真实 Chromium 全栈链路 | SingleFlight 击穿 **150→3** 次加载（P95 `26.9→2.58ms`）；Playwright 9/9 核心交互通过 |
