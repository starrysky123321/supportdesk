# SupportDesk — 企业技术支持与智能故障诊断系统

[![CI](https://github.com/starrysky123321/enterprise-support-agent-v2/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/starrysky123321/enterprise-support-agent-v2/actions/workflows/ci.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

SupportDesk 是一个可自托管的技术支持系统。工程师可以在工单里查阅产品文档、检索同版本的历史故障，并把验证过的处理方案留给下一次排障。

[本地部署](#本地部署) · [工单界面](docs/images/ticket-desk.png) · [系统架构](docs/architecture.md) · [RAG 服务](https://github.com/starrysky123321/enterprise-rag-service)

![故障诊断页面，两个答案分别引用版本说明和操作手册，标明来源、版本和页码](docs/images/diagnosis.png)

## 工单与知识库

工单详情页把两类信息分开显示。

- **文档引用**来自当前工作区已发布的 PDF 和纯文本文档。每条引用都能展开查看原文和版本。
- **历史方案**来自同一工作区、同一产品版本的已解决工单。只有工程师确认过的根因和处理步骤才会被推荐。重开工单会撤销旧方案。

产品或版本不明确时，系统会追问。补充信息后仍找不到依据，或文档之间存在冲突时，系统会提示人工接手。[查看诊断流程](docs/diagnosis.md)

## 本地部署

需要 Docker、Docker Compose v2 和 OpenSSL。以下命令启动工作台、工单服务及检索服务。两个仓库放在同一目录下。

```bash
git clone https://github.com/starrysky123321/enterprise-support-agent-v2.git
git clone https://github.com/starrysky123321/enterprise-rag-service.git
cd enterprise-support-agent-v2
```

首次启动时生成本地凭据。后续启动沿用同一份 `.env`。

```bash
if [ ! -e .env ]; then
  (umask 077
   for key in DATABASE_PASSWORD SEARCH_DATABASE_PASSWORD API_TOKEN INDEX_TOKEN; do
     printf 'KNOWLEDGE_%s=%s\n' "$key" "$(openssl rand -hex 32)"
   done > .env)
fi

docker compose -f knowledge-compose.yml --profile with-rag up -d --build --wait
```

打开 [SupportDesk](http://127.0.0.1:8081/)，选择「访问密钥」，输入 `.env` 中的 `KNOWLEDGE_API_TOKEN`。管理员可以创建工作区并为已注册账号分配权限。

默认使用本地哈希向量和原文抽取，无需模型密钥。配置见 [.env.knowledge.example](.env.knowledge.example)。只运行工单平台时，可以省略第二个仓库和 `--profile with-rag`。

### 试一次文档问答

1. 在「文档与版本」中新建文档，选择「纯文本」，粘贴 [Nebula Gateway 3.2 版本说明](docs/examples/nebula-3.2-release-notes.md) 的内容。
2. 等待文档显示「已发布可查」，进入「故障诊断」，选择「证据问答」。
3. 输入 `What is the default upstream connection pool idle timeout in version 3.2?`

核对引用中的原文。3.2 版本把默认值从 **120 秒**改为 **30 秒**。这两个数字出现在同一句话里，查看引用可以区分旧值和新值。

## 开发

[Spring Boot](knowledge-backend/) 管理工单、工作区权限和文档版本。[Vue 3 工作台](knowledge-frontend/) 通过 Nginx 访问后端。文档发布和工单方案变更通过 Kafka 异步同步到 [Python 检索服务](https://github.com/starrysky123321/enterprise-rag-service)。

```bash
# JDK 17、Maven
mvn -f knowledge-backend/pom.xml test

# 检查本地服务
curl -fsS http://127.0.0.1:8081/health/ready
```

[API 文档](http://127.0.0.1:8081/swagger-ui.html) · [诊断策略](docs/diagnosis.md) · [压测记录](docs/benchmarks.md) · [TechQA 评测](https://github.com/starrysky123321/enterprise-rag-service/tree/main/eval/techqa) · [故障排查](docs/troubleshooting.md)

## License

[MIT](LICENSE) · [上游项目与第三方声明](NOTICE)
