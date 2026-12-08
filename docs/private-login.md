# 私有工作台登录

私有模式使用 Spring Security 管理一个管理员账号。浏览器打开工作台时先登录，登录后可使用原有的上传、问答、报告和导出功能。所有业务接口都检查会话，提交任务和退出还需要页面提供的 CSRF 令牌。会话空闲 30 分钟失效，退出会立即使服务器端会话失效。

## 用 Docker Compose 启用

首次在项目根目录按当前终端选择一条命令。已有 `deploy/.env.private` 时直接编辑原文件。

Windows 命令提示符（CMD）

```bat
if not exist deploy\.env.private copy deploy\compose.private.env.example deploy\.env.private
```

PowerShell

```powershell
if (-not (Test-Path -LiteralPath 'deploy/.env.private')) { Copy-Item -LiteralPath 'deploy/compose.private.env.example' -Destination 'deploy/.env.private' }
```

打开 `deploy/.env.private`，将 `PAPERTRACE_ADMIN_PASSWORD` 设为密码管理器生成的独立密码，至少 16 个字符、至多 72 个 UTF-8 字节。推荐使用 24 个以上的随机 ASCII 字符，用单引号包住配置值以保留 `$` 等字面字符。用户名默认为 `admin`，可用 `PAPERTRACE_ADMIN_USERNAME` 修改，只接受字母、数字、点、下划线和连字符。此文件被 Git 忽略，项目根目录的 `.env` 继续提供模型密钥。

在项目根目录检查配置并构建镜像。构建成功后，等正在运行的上传和报告任务结束，再执行 `down` 和 `up`。

```powershell
docker compose --env-file deploy/.env.private config --quiet
docker compose --env-file deploy/.env.private build
docker compose --env-file deploy/.env.private down
docker compose --env-file deploy/.env.private up -d --no-build --pull never --wait --wait-timeout 180
```

`down` 保留原论文卷。打开 [本地工作台](http://127.0.0.1:18080/) 并用刚设置的账号登录。新建实例时可省略 `down`。本机 HTTP 使用示例中的 `PAPERTRACE_SESSION_COOKIE_SECURE=false`。接入 HTTPS 后，将该设置改为 `true`，使浏览器仅通过 HTTPS 发送会话 Cookie。

如果 Docker Hub 连接超时，并且本机已有当前版本的 `papertrace-local-java` 和 `papertrace-local-python` 镜像，可直接用本地镜像启动。

```powershell
docker compose --env-file deploy/.env.private up -d --no-build --pull never --wait --wait-timeout 180
```

从 IDEA 或 JAR 直接启动时，在 Java 进程环境里设置同名变量。默认启动方式继续用于本机开发，显式设置 `PAPERTRACE_AUTH_ENABLED=true` 才会打开登录。开启后密码留空或不满足要求会使 Java 启动失败。修改管理员配置后重新启动 Java 生效，内存会话会随重启失效。

## 验收

用无痕窗口打开首页，应跳转到登录。直接打开 `/api/documents`、`/api/uploads` 或 `/api/reports` 应收到 `401`。登录后能读目录和历史、提交任务和导出已完成的报告。点击右上角「退出登录」后，刷新首页应再次出现登录表单。匿名的 `/healthz` 只返回 Java 探活状态。

私有模式保留一个管理员。启用 PostgreSQL 后，管理员可以创建受邀成员，每个账号只访问自己的论文、上传状态与报告。远程试用时应在 Compose 回环端口前配置 HTTPS 入口，并限制登录频率。[成员工作台](member-workspaces.md)

如需在数据库保存管理员账号和上传任务，按[PostgreSQL 启用说明](postgres.md)启动。

通过浏览器验证本机 HTTPS 和 Secure Cookie，见[本机 HTTPS 试用](local-https.md)。
