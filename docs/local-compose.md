# Docker Compose 本地统一启动

本方案将Java业务服务和Python论文服务统一构建、启动，沿用原问答、上传和报告协议。只面向本机单用户，不是公网部署或多租户方案。原有[直接启动方式](pdf-upload.md#启动)仍保留。

## 准备

安装并启动Docker Desktop，切换到Linux容器，使用支持`docker compose`的版本。首次构建需要下载基础镜像、Python依赖和Maven依赖。Java构建与运行使用21，Python使用3.12；镜像标签和依赖版本范围尚未锁定到摘要，不保证跨日期字节级复现。

项目根目录必须已有本地`.env`，填写`SILICONFLOW_API_KEY`和`DEEPSEEK_API_KEY`；没有时可参考`.env.example`创建，已有文件不要覆盖。只读挂载给Python，Java和浏览器不接收根.env中的默认密钥；[网页自填生成密钥](user-generation-api.md)是单独的请求级转发。不要把密钥写到Compose文件或命令行，也不要分享配置文件。

模型密钥文件与Compose插值配置分开：下列命令显式使用仅含非敏感端口设置的`deploy/compose.env.example`，不把根目录`.env`当作Compose插值来源。端口默认18080，避开IDE里的8080；可在当前终端设置`PAPERTRACE_HTTP_PORT`覆盖。不要同时让本地进程与容器使用同一个论文库。

## 启动、检查和停止

在项目根目录执行：

```powershell
docker compose --env-file deploy/compose.env.example config --quiet
docker compose --env-file deploy/compose.env.example up --build -d --wait --wait-timeout 180
docker compose --env-file deploy/compose.env.example ps
```

打开 `http://127.0.0.1:18080/`。首次为全新空库，可上传 PDF 后使用问答和报告。Java 和 Python 分别通过各自的 `/healthz` 探活。上传、提问和生成报告会按现有规则调用模型 API。需要管理员登录时，使用[私有工作台启动步骤](private-login.md)配置并启动。

查看运行日志：

```powershell
docker compose --env-file deploy/compose.env.example logs --tail 80 python java
```

停止服务并保留论文库：

```powershell
docker compose --env-file deploy/compose.env.example down
```

不要添加`--volumes`或`-v`，这些参数会删除保存数据的卷。停止或重建前，先确认没有上传或报告任务执行中；重启不会自动续跑，已经发送的请求可能仍计费。服务不配置自动重启，异常退出需先检查原因，不进行自动计费重跑。健康检查失败仅标记状态，并不自动重启或修复。

更新代码后再次执行`up --build`，但应先停止两项服务，避免重建共享网络空间期间出现不一致：先`down`，再`up --build -d --wait --wait-timeout 180`。启动等待超时不保证所有进程已停止，先查看`ps`和日志，不要重新提交生成任务。

## 网络、密钥与持久化

若使用本机代理，Docker Desktop后台代理和执行构建的CLI可能需要分别配置；后台显示内部`http.docker.internal:3128`并不代表错误，它可能是正常转发地址。2026-11-23在后台显式设置本机代理后，仅后台设置仍出现认证超时；为构建终端同时设置`HTTP_PROXY/HTTPS_PROXY`后，成功进入镜像下载及依赖安装。端口必须以本机代理实际监听端口为准，不能套用固定端口。终端代理仅用于此次构建并在结束后恢复，不将宿主回环地址写入Compose业务容器或Dockerfile。代理凭据不要写进仓库、构建参数或日志。

Maven不保证使用终端的代理环境变量。若容器构建在Maven Central下载依赖时失败，可在Git忽略的artifacts内准备自己的Maven settings.xml（代理地址从容器访问宿主时使用`host.docker.internal`，不是容器的`127.0.0.1`），通过BuildKit临时secret挂载：

```powershell
docker build --secret 'id=maven_settings,src=artifacts/maven-settings.xml' -f deploy/java.Dockerfile -t papertrace-local-java .
docker compose --env-file deploy/compose.env.example up -d --no-build --wait --wait-timeout 180
```

上述启动命令要求Python镜像也已构建成功；没有时先单独`docker compose --env-file deploy/compose.env.example build python`。代理配置文件不复制入镜像，也不纳入构建上下文；构建过程中只读挂载，Maven依赖缓存独立保留。不要关闭TLS证书校验或用HTTP镜像源规避错误。secret内容变化不会自动使构建层失效；更换配置需重新下载验证时，可对Java构建使用`--no-cache-filter build`，既有Maven缓存仍保留。

- Java与Python共享容器网络空间。Python仍只监听`127.0.0.1:8765`，Java客户端仍只接受回环地址；不修改原内部服务地址白名单。
- Java仅在容器网络空间内监听`0.0.0.0:8080`，宿主端口明确绑定`127.0.0.1:18080`；没有发布Python端口，不应改为公网绑定。
- 两项服务均以UID/GID 10001非root运行，只读根文件系统，移除Linux capabilities并禁止提权；临时写入仅限`/tmp`，论文库挂载可写。这不构成PDF解析沙箱或CPU/内存硬限额。
- 两边共享命名卷`papertrace-local_library`，路径一致为`/var/lib/papertrace`，保存PDF、任务、分块、向量、缓存和报告。`down`保留该卷；改变Compose项目名会选择另一份卷。
- 默认不挂载已有`artifacts/local-library`，不会迁移、删除或改写本机论文和历史报告。如需迁移，应停止两套服务、备份完整库后另行处理，不手动拼接单个任务文件。
- Docker构建上下文采用白名单，仅包含运行源码、依赖清单、Java构建文件和Dockerfile；`.env`、artifacts、PDF、IDE配置、测试及本机构建输出均不进入镜像。模型密钥仍可被有Docker权限的本机管理者读取，不能宣称对宿主隔离。

## 验证范围

已进行Compose配置解析及7项部署约束测试，Python全量1145项、Java68项和Node38项通过，空白检查通过；检查过程不加载真实密钥或调用模型。Java本轮测试进程使用JDK26.0.1、编译目标21，不等于已完成容器JDK21运行验证。

2026-11-20启动Linux引擎后尝试实际构建，失败于Docker Hub基础镜像元数据/匿名认证令牌获取：`auth.docker.io:443`连接超时，尚未进入依赖安装及项目编译，未创建项目容器或命名卷。宿主对认证和镜像仓库地址的有限连接检查也超时；Docker报告已配置HTTP/HTTPS代理，但代理是否可用、DNS是否正确尚未确认。未改系统DNS、代理或镜像源，也未切换第三方镜像仓库。

### 2026-11-23实际容器验证

为Docker Desktop配置本机HTTP/HTTPS代理，并为构建CLI临时设置代理后，三项基础镜像成功下载。初次Maven依赖下载发生TLS握手中断，使用BuildKit临时Maven settings代理挂载后构建成功；没有关闭TLS校验或切换第三方仓库。Python与Java最终镜像均成功构建，Java在容器内使用Temurin21.0.13.1。镜像构建跳过测试，测试结果来自独立测试运行，不把构建成功当作测试通过。

Compose两项服务均healthy，`http://127.0.0.1:18080/`返回200；Java目录、上传任务和报告只读接口均返回空库。两服务实际UID为10001、根文件系统只读，卷属主10001；Python镜像没有.env、tests或artifacts，Java运行容器没有.env。Python镜像另以无外部网络模式启动，健康接口返回200。

在共享卷创建无业务意义的唯一测试标记，Java可读取；执行不带卷删除参数的down并重新up后标记仍保持，随后仅删除该自建测试标记。此检查证明共享写入和容器重建后标记保留，不代表真实论文/任务故障恢复全面验收。原8080服务仍返回200，旧本机论文库未迁移或修改。

新增Maven构建约束测试后Python全量1146项（部署约束8项）通过；Java68项、Node38项为上一实现轮结果，本轮无对应业务逻辑改动，未重复运行。未上传论文、读取密钥正文或调用真实模型；容器上传、问答、生成报告及浏览器视觉仍未实测。代理文件只留在Git忽略的本地artifacts，Docker设置备份保留在用户Docker配置目录。

现有直接启动服务未停止或替换，既有本机数据未迁移。当前版本支持本地自填生成密钥，以及可配置的单管理员登录。[私有工作台登录](private-login.md)
