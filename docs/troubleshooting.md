# SupportDesk 故障排查

以下命令在主仓库根目录运行。首次部署请先按[快速开始](../README.md#快速开始)创建本地凭据。

## Compose 提示缺少环境变量

快速开始中的脚本只在 `.env` 不存在时创建文件。如果已有其他配置，请保留原文件，检查下列变量是否存在且非空。可用 `openssl rand -hex 32` 为新环境分别生成缺少的值。已有数据库请沿用初始化时的密码。

- `KNOWLEDGE_DATABASE_PASSWORD` 和 `KNOWLEDGE_SEARCH_DATABASE_PASSWORD` 分别用于业务库和检索账号。
- `KNOWLEDGE_API_TOKEN` 和 `KNOWLEDGE_INDEX_TOKEN` 分别用于管理访问和内部请求。

## 工作台无法打开

```bash
docker compose -f knowledge-compose.yml --profile with-rag config --quiet
docker compose -f knowledge-compose.yml --profile with-rag ps -a
docker compose -f knowledge-compose.yml logs --tail=80 gateway api api-secondary
curl -fsS "http://127.0.0.1:${KNOWLEDGE_PORT:-8081}/health/ready"
```

网关依赖两个 API 实例通过健康检查。若 API 启动失败，检查 PostgreSQL 和 Kafka 的状态，以及 API 日志中的连接或数据库迁移错误。若修改了端口，请以 `ps` 显示的宿主机映射为准。

## 工作台可用，但诊断显示降级

完整部署需要同级目录下的 [enterprise-rag-service](https://github.com/starrysky123321/enterprise-rag-service)。目录不同时，设置 `RAG_SERVICE_DIR` 指向检索仓库根目录。仅启动工单平台时，Compose 不会启动 `index`。

```bash
docker compose -f knowledge-compose.yml --profile with-rag up -d --build --wait
docker compose -f knowledge-compose.yml --profile with-rag logs --tail=80 index api api-secondary
```

若内部请求返回 401，核对 API、Worker 与检索服务的 `KNOWLEDGE_INDEX_TOKEN` 是否一致。工作台登录使用单独的 `KNOWLEDGE_API_TOKEN`。

## 新文档一直不可查

```bash
docker compose -f knowledge-compose.yml --profile with-rag logs --tail=100 worker kafka index
```

按文档版本和提交时间对照日志。先确认 Worker 已消费文档索引事件，再检查检索服务是否完成写入。文档已发布但没有引用时，检查当前工作区、产品、版本和所选文档范围。

## 历史方案未出现

检查来源工单是否已解决或关闭、方案是否标记为有效，以及产品和版本是否与当前工单一致。重开工单会撤销方案。符合条件的方案还需通过[相似度与修订号校验](diagnosis.md)。
