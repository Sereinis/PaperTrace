# PostgreSQL 存储

数据库模式将单管理员账号和上传任务状态交给 PostgreSQL。Java 启动时用 Flyway 建表，从论文卷导入原有 `task.json`，再从数据库读取任务状态。PDF、分块、向量和报告仍放在论文卷。此模式使用一个 Java 实例处理任务，管理员共享现有论文库。

首次启动时，Java 使用 `PAPERTRACE_ADMIN_USERNAME` 与 `PAPERTRACE_ADMIN_PASSWORD` 创建管理员并保存 BCrypt 散列。数据库已有账号时，登录使用已保存的账号。修改环境文件中的管理员用户名或密码只影响空库初始化。数据库密码用于 PostgreSQL 连接，与登录密码分别设置。

## 用 Compose 启用

先按[私有登录说明](private-login.md)准备 `deploy/.env.private`，保留已有配置并添加 `PAPERTRACE_DB_PASSWORD`，填入独立的随机密码。PostgreSQL 通过容器内部网络连接，使用项目专属的 `postgres_data` 卷。数据库服务基于 `pgvector/pgvector:pg17` 镜像提供 PostgreSQL 17，这一阶段只使用普通关系表。

在项目根目录构建数据库版 Java 镜像。若当前环境访问 Docker Hub 较慢，可在构建成功后使用本机已存在的 Python 和 PostgreSQL 镜像。缺少 PostgreSQL 镜像时，先执行 `docker pull pgvector/pgvector:pg17`。

```powershell
docker compose --env-file deploy/.env.private -f compose.yaml -f compose.postgres.yaml config --quiet
docker compose --env-file deploy/.env.private -f compose.yaml -f compose.postgres.yaml build java
```

如果本机的 `papertrace-local-java:latest` 已经是验证过的数据库版镜像，可跳过 `build java`。

等现有上传和报告任务结束，再切换运行模式。`down` 保留卷。

```powershell
docker compose --env-file deploy/.env.private down
docker compose --env-file deploy/.env.private -f compose.yaml -f compose.postgres.yaml up -d --no-build --pull never --wait --wait-timeout 180
```

访问本地工作台，使用管理员账号登录并检查上传任务历史。重新提交内容相同的 PDF 会返回已有任务。启动时，已中断的任务标记为失败，用户可查看原状态记录。数据库模式中新增任务的状态只写入 PostgreSQL，切换到文件模式后，原 `task.json` 可读，数据库新增任务的状态仅在数据库模式可见。备份时应同时保存 PostgreSQL 数据和论文卷。[本地工作台](http://127.0.0.1:18080/)

IDEA 或 JAR 直接启动时，可通过环境变量启用 `PAPERTRACE_AUTH_ENABLED=true`、`PAPERTRACE_DB_ENABLED=true`，设置管理员凭据、`PAPERTRACE_DB_URL`（如 `jdbc:postgresql://127.0.0.1:5432/papertrace`）、`PAPERTRACE_DB_USERNAME`、`PAPERTRACE_DB_PASSWORD`，以及与 Python 相同的绝对路径 `PAPERTRACE_LIBRARY_DIR`。
