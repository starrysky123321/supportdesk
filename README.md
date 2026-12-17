<div align="center">

# SupportDesk

**企业技术支持与智能故障诊断系统**

可自托管的 AI 工单工作台 · 融合多轮故障诊断、历史经验复用与高可靠异步索引

<p align="center">
  <a href="https://github.com/starrysky123321/enterprise-support-agent-v2/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/starrysky123321/enterprise-support-agent-v2/ci.yml?branch=main&style=flat-square&label=CI" alt="CI" /></a>
  <img src="https://img.shields.io/badge/Java-17%20%7C%20Spring%20Boot-2563EB?style=flat-square" alt="Java" />
  <img src="https://img.shields.io/badge/Python-FastAPI%20%7C%20LangGraph-0F766E?style=flat-square" alt="Python" />
  <img src="https://img.shields.io/badge/Vue-3%20%7C%20Nginx-334155?style=flat-square" alt="Vue" />
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-MIT-475569?style=flat-square" alt="License: MIT" /></a>
</p>

[核心能力](#核心能力) · [模块组成](#模块组成) · [评测与压测](#评测与压测) · [快速开始](#快速开始) · [RAG 服务](https://github.com/starrysky123321/enterprise-rag-service)

<br />

<img src="docs/images/diagnosis.png" alt="SupportDesk 故障诊断界面：分别引用版本说明与操作手册，标明来源、版本和页码" width="100%" />

</div>

<details>
<summary>查看工单管理工作台界面</summary>
<br />
<img src="docs/images/ticket-desk.png" alt="SupportDesk 工单工作台界面" width="100%" />
</details>

---

## 核心能力

| 能力维度 | 设计亮点 |
| --- | --- |
| **混合检索与证据引用** | 基于加权 RRF 融合 BM25 与向量检索，结合 BGE Reranker 精排；每条诊断建议绑定来源文档、产品版本与页码原文，支持展开溯源。 |
| **可控的多轮故障诊断** | 基于 LangGraph 编排诊断状态流，支持缺失信息追问、查询改写、证据冲突检测，以及无依据时自动转交人工接管。 |
| **闭环的历史经验复用** | 按工作区权限与产品版本隔离检索历史方案，仅采纳工程师验证过的根因与步骤；工单重开自动撤销旧方案，防止错误经验传播。 |
| **高可靠后端与缓存** | 基于 Redis 幂等键、分布式锁与乐观锁保障工单并发安全；Caffeine + Redis 两级缓存结合 SingleFlight 防击穿与 Lua 版本校验防旧值回填；Kafka + 本地消息表保障索引最终一致。 |

---

## 模块组成

详细架构设计与数据流见 [系统架构设计](docs/architecture.md)。

| 模块 / 仓库 | 技术栈 | 核心职责 |
| --- | --- | --- |
| [`knowledge-backend/`](knowledge-backend/) | Java 17 · Spring Boot · MyBatis-Plus | 工单流转、多租户工作区权限、文档版本发布、多级缓存与 Outbox 异步同步 |
| [`knowledge-frontend/`](knowledge-frontend/) | Vue 3 · Nginx | 工单工作台、文档与版本管理、多轮故障诊断与证据高亮面板 |
| [`enterprise-rag-service`](https://github.com/starrysky123321/enterprise-rag-service) | Python · FastAPI · LangGraph · pgvector | 混合检索与重排序、LangGraph 诊断编排、历史经验索引与 TechQA 评测集 |

---

## 评测与压测

以下结果均来自独立可核对实验，完整方法、边界说明与复现命令见 [压测与实验记录](docs/benchmarks.md)。

| 验证维度 | 实验场景 | 核心结果 |
| --- | --- | --- |
| **混合检索** | TechQA 离线评测（vs 纯 BM25） | Recall@5 **57.99% → 70.90%**，回答正确率 **59.88% → 70.37%** |
| **经验复用** | TechQA 二次评测（接入历史经验库） | 回答正确率 **70.37% → 74.69%** |
| **多轮诊断编排** | 14 个模拟场景消融（含 8 个可解场景） | 可解场景解决率 **37.5% (3/8) → 100% (8/8)** |
| **Kafka 异步同步** | 10,000 条含乱序/重复消息重放 | 业务写入 P95 **18.67 ms**，全量对账最终一致率 **100%** |
| **并发控制与多级缓存** | 50~200 并发压测 & 冷缓存击穿验证 | **9 万+** 请求 **0%** 错误，峰值读 **1,059 QPS** / 混合读写 **901 QPS**；冷缓存 DB 回源 **150 → 3** 次，P95 **26.86 → 2.58 ms** |

---

## 快速开始

### 环境要求

- Docker & Docker Compose v2
- OpenSSL（用于首次生成随机凭据）

### 一键启动全栈服务

将主仓库与检索服务仓库放在同一父目录下：

```bash
git clone https://github.com/starrysky123321/enterprise-support-agent-v2.git
git clone https://github.com/starrysky123321/enterprise-rag-service.git
cd enterprise-support-agent-v2
```

生成本地 `.env` 凭据并启动（默认使用本地哈希向量与原文抽取，无需配置外部模型密钥；模型与环境变量配置见 [`.env.knowledge.example`](.env.knowledge.example)）：

```bash
if [ ! -e .env ]; then
  (umask 077
   for key in DATABASE_PASSWORD SEARCH_DATABASE_PASSWORD API_TOKEN INDEX_TOKEN; do
     printf 'KNOWLEDGE_%s=%s\n' "$key" "$(openssl rand -hex 32)"
   done > .env)
fi

docker compose -f knowledge-compose.yml --profile with-rag up -d --build --wait
```

> 如只需运行工单平台，可省略克隆第二个仓库与 `--profile with-rag` 参数。

启动后访问 [http://127.0.0.1:8081/](http://127.0.0.1:8081/)，选择「访问密钥」并输入 `.env` 中的 `KNOWLEDGE_API_TOKEN` 即可进入工作台。

<details>
<summary>3 分钟快速体验：试一次带版本对比的文档问答</summary>

1. 在「文档与版本」中新建文档，选择「纯文本」，粘贴 [`Nebula Gateway 3.2 版本说明`](docs/examples/nebula-3.2-release-notes.md) 的内容。
2. 等待状态变为「已发布可查」，进入「故障诊断」并选择「证据问答」。
3. 输入：`What is the default upstream connection pool idle timeout in version 3.2?`
4. 展开引用原文核对：3.2 版本将默认值从 **120 秒**调整为 **30 秒**，系统会同时给出带页码与版本号的精确引用。

</details>

---

## 本地开发与文档

```bash
# 运行后端单元测试（JDK 17 + Maven）
mvn -f knowledge-backend/pom.xml test

# 检查本地服务就绪状态
curl -fsS http://127.0.0.1:8081/health/ready
```

| 文档 / 入口 | 说明 |
| --- | --- |
| [系统架构设计](docs/architecture.md) | 整体拓扑、缓存一致性协议与异步同步设计 |
| [故障诊断策略](docs/diagnosis.md) | 多轮追问、证据冲突检测与人工接管状态机 |
| [压测与实验记录](docs/benchmarks.md) | 消融实验、Kafka 重放、阶梯压测与复现命令 |
| [TechQA 离线评测](https://github.com/starrysky123321/enterprise-rag-service/tree/main/eval/techqa) | 检索命中率、回答质量与拒答风险评测脚本 |
| [故障排查指南](docs/troubleshooting.md) | 本地部署与服务联调常见问题 |
| [Swagger API 文档](http://127.0.0.1:8081/swagger-ui.html) | 启动本地服务后查看完整 REST 接口定义 |

---

## License

基于 [MIT License](LICENSE) 开源 · 上游项目与第三方声明见 [NOTICE](NOTICE)。
