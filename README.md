# 企业技术支持与智能故障诊断系统

这个项目想解决一个很具体的问题。上周有人处理过同样的故障，这周换了个工程师接单，怎么让他尽快找到上次的处理办法，又能判断这次能不能用？

下面是一个模拟工单。Nebula Gateway 3.2 报了 `E_CONN_TIMEOUT`。工作台把文档里的超时配置和上次处理这类故障的记录放在一起。工程师可以点开来源，核对版本、根因和操作步骤，再反馈这次有没有用。

![工单详情中分别显示文档依据和历史处理记录](docs/images/ticket-desk.png)

## 一张工单怎么处理

1. 用户提交故障。缺少产品、版本或报错信息时，系统先追问。仍然查不到依据，或几条证据互相冲突时，交给工程师处理。
2. 工程师领取工单，核对文档和历史记录。历史方案只在同一工作区、同一产品和版本内检索，和文档引用分开展示。
3. 处理完毕后，工程师确认有效的方案会进入经验库。如果工单重新打开，旧方案需要撤销。即使更新消息晚到了，也不能让失效的方案重新出现在搜索结果里。

工单、权限和诊断决策在 [Spring Boot 后端](knowledge-backend/src/main/java/com/enterprisesupport/knowledge/domain/ticket)。[Vue 工作台](knowledge-frontend/src/components/TicketDesk.vue)负责展示结果。[Python 服务](https://github.com/starrysky123321/enterprise-rag-service)负责检索和问答。两个服务可以分开启动。

## 快速启动

在全新的本地环境中使用 Docker、Docker Compose v2、OpenSSL 和 curl。首次启动时生成凭据，后续启动沿用同一组值。

```bash
git clone https://github.com/starrysky123321/enterprise-support-agent-v2.git
cd enterprise-support-agent-v2

export KNOWLEDGE_DATABASE_PASSWORD="$(openssl rand -hex 24)"
export KNOWLEDGE_API_TOKEN="$(openssl rand -hex 32)"
export KNOWLEDGE_INDEX_TOKEN="$(openssl rand -hex 32)"
export KNOWLEDGE_SEARCH_DATABASE_PASSWORD="$(openssl rand -hex 32)"

# 启动主平台及工作台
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

## 两个容易出错的地方

**工单已经撤销，为什么还搜得到？** 业务库和向量索引之间有延迟。工单更新和待发送的消息在同一个事务里写入。Kafka 消费者处理更新时会核对当前状态，索引端还会检查版本。用 2,000 张工单重放 1 万条含重复和乱序的消息后，逐条对账没有发现撤销后仍能查到的方案。

**缓存刚好过期，50 个人同时查询怎么办？** 同一个实例里，SingleFlight 让相同查询共用一次数据库读取。连续做了 3 轮冷缓存测试，每轮 50 个并发请求，数据库一共读了 3 次，关闭合并时读了 150 次。

[压测方法和结果](docs/benchmarks.md) · [诊断策略](docs/diagnosis.md) · [检索与回答质量](https://github.com/starrysky123321/enterprise-rag-service/tree/main/eval/techqa)

## 开发与测试

使用 JDK 17 和 Maven 运行单元测试。

```bash
mvn -f knowledge-backend/pom.xml test
```

[系统架构](docs/architecture.md) · [诊断演示](docs/support-demo.md) · [常见问题](docs/troubleshooting.md) · [安全说明](SECURITY.md) · [许可证](LICENSE) · [上游项目与第三方声明](NOTICE)
