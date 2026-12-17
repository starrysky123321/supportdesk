# 参与 SupportDesk 开发

[快速开始](README.md#快速开始)介绍本地凭据和服务启动方式。后端使用 JDK 17 和 Maven，前端使用 Node.js 22 和 npm。检索服务位于独立的 [enterprise-rag-service](https://github.com/starrysky123321/enterprise-rag-service) 仓库。

## 提交前检查

在仓库根目录按改动范围运行检查。Compose 校验需要先按快速开始创建本地 `.env`。

```bash
mvn -B -f knowledge-backend/pom.xml test
(cd knowledge-frontend && npm ci && npm run build)
docker compose -f knowledge-compose.yml config --quiet
docker compose -f knowledge-compose.yml --profile with-rag config --quiet
```

行为变更请附测试。数据库变更请新增 Flyway 迁移，并在提交说明中注明升级步骤和兼容性影响。若变更内部检索接口，请说明两个仓库的版本要求。

测试和示例请使用合成数据或可再分发的材料。请勿提交密钥、会话、客户工单、私有文档或数据库副本。贡献的代码适用本仓库的 [MIT 许可证](LICENSE)。
