# 本机 HTTPS 试用

本机 HTTPS 模式通过 Caddy 在 `127.0.0.1:18443` 代理 PaperTrace 工作台。此模式启用登录和 Secure 会话 Cookie。Java 与 Python 继续通过回环通信，PostgreSQL 留在内部网络。

## 启动

沿用 [PostgreSQL 模式](postgres.md) 的 `deploy/.env.private` 和模型配置。安装支持 `!reset` 的 Docker Compose 2.24.4 或更高版本。在项目根目录执行：

```powershell
docker pull caddy:2-alpine
docker compose --env-file deploy/.env.private -f compose.yaml -f compose.postgres.yaml -f compose.https.local.yaml config --quiet
docker compose --env-file deploy/.env.private -f compose.yaml -f compose.postgres.yaml -f compose.https.local.yaml up -d --no-build --pull never --wait
```

现有上传和报告任务结束后再切换。已有的 Java、Python 和 PostgreSQL 镜像可直接复用。Compose 会沿用原论文卷与数据库卷。

## 信任本机证书

Caddy 使用本机测试专用的证书颁发机构。使用 PowerShell 导出其公开根证书，然后通过当前 Windows 用户的证书存储添加信任。每套这样的本机实例都有自己的根证书，使用当前实例导出的文件。

```powershell
New-Item -ItemType Directory -Path artifacts -Force | Out-Null
docker compose --env-file deploy/.env.private -f compose.yaml -f compose.postgres.yaml -f compose.https.local.yaml cp caddy:/data/caddy/pki/authorities/local/root.crt artifacts/papertrace-local-ca.crt
certutil.exe -user -addstore Root artifacts\papertrace-local-ca.crt
```

确认 Windows 的证书导入提示后，用 Edge 或 Chrome 打开 [PaperTrace 本机 HTTPS](https://localhost:18443/)。用管理员账号确认旧论文和报告可见，然后用独立的无痕窗口登录成员账号，检查其论文、上传和报告列表，以及退出后能否重新登录。

## 登录频率

默认从同一来源首次提交登录表单起计时 60 秒。同一来源对同一账号最多提交 5 次，同一来源所有账号合计最多提交 30 次。通过表单安全检查后，成功和失败的登录提交都计数。达到上限后，登录请求返回 429，页面显示剩余等待秒数。

Caddy 会用它看到的连接来源覆盖转发标记，Java 只在连接来自配置的 Caddy 容器时采用该标记。来自同一地址的访客共享来源额度。本机 Docker 转发也可能把访客归为同一地址。计数保存在当前 Java 实例的内存中，重启会清空。

## 切回本机 HTTP

在任务空闲时用标准数据库版 Compose 恢复 `127.0.0.1:18080`。`--remove-orphans` 会移除本项目的 Caddy 容器，已有数据卷会保留。

```powershell
docker compose --env-file deploy/.env.private -f compose.yaml -f compose.postgres.yaml up -d --no-build --pull never --remove-orphans --wait
```

结束 HTTPS 试用后，可在 Windows 当前用户的「受信任的根证书颁发机构」中，按导入时显示的指纹移除此测试 CA。
