# Repository Guidelines（仓库指南）

本指南面向贡献者，说明如何在基于 Spring Boot 3.2.5 / Java 17 的文件管理服务上开发。请保持修改小步快跑、可测试、可回溯。

## 项目结构与模块
- `storage-core/src/main/java/`：纯 Java 共享存储接口、RawFS、直连票据与私有文件工具。禁止依赖 Spring、SQLite、Tomcat、MinIO 或其他服务器组件。
- `server/src/main/java/com/lan4jn/file/`：Spring Boot 业务后端及本机控制面（`control`）。`server/src/main/resources/` 保留业务 Web `static/`、版本说明 `version-notes/` 和构建生成的版本信息。
- `agent/src/main/java/com/lan4jn/file/agent/`：独立 Agent 的在线控制面代理、数据面和轻量配置，不包含数据库、业务 Web 或网页资源。
- 根目录 `config/`：外部基础配置 `application.yml` 及环境配置 `application-<env>.yml`，运行时通过 `ENV_FILE` 选择环境。Agent 也可从同目录读取 `agent.yml`。
- `console-win/`：Windows 原生 WinForms 存储控制台及测试。
- `console-linux/`：Linux 存储控制台（CLI、TUI、GUI）及测试。
- 运行产物：`data/`（默认 SQLite `file-manager.db`）、`logs/`（Log4j2 输出），构建产物在各模块的 `target/`。`share/` 为前端压缩包，非必要勿改。

## 构建、运行与测试
- `mvn clean package`：生成 `server/target/file-manager-server-2.0-beta-build162.jar` 和 `agent/target/file-manager-agent-2.0-beta-build162.jar`。
- 在部署工作目录执行 `java -jar <Server JAR 路径>` 启动主服务；可设置 `ENV_FILE=dev|prod`。请先准备外部配置和 TLS 密钥库，只有使用 MinIO 的部署需要相应凭据。
- 在部署工作目录执行 `java -jar <Agent JAR 路径>` 启动独立 Agent（兼容参数 `--mode=agent`），默认监听 `https://127.0.0.1:19091/`。管理 API 依赖同机主服务，不能对外暴露本机控制端口。
- Linux 主机可用 [`scripts/install-agent.sh`](scripts/install-agent.sh) 安装、升级、卸载；Windows 和 Linux 管理端均支持 SSH 安装与可选回填。脚本的 HTTP 安装不等于 JAR 的默认监听配置；非回环 HTTP 仅限显式配置的隔离可信内网，部署时请限制监听地址与访问来源。详见[部署指南](docs/deployment.md#5-linux-安装脚本与-ssh-部署)。
- `mvn test`：运行 Java 单元／集成测试（JUnit 5）；`node --test 'server/src/test/js/*.test.js'`：运行前端回归；`node server/src/test/browser/workspace-smoke.cjs`：运行 Chrome 烟测。
- Linux 控制台：进入 `console-linux/`，使用 Go 1.26，设置 `GOPROXY=off` 和 `CGO_ENABLED=0` 后运行 `go vet ./...`、`go test ./...`。按 [Linux 控制台说明](console-linux/README.md) 交叉构建 `console-linux/dist/fmctl-linux-amd64` 和 `console-linux/dist/fmctl-linux-arm64`。
- Windows 控制台：`dotnet build console-win/FileManagerStorageConsole.sln -c Release`，再运行 `console-win/tests/FileManagerStorageConsole.Tests/bin/Release/net48/FileManagerStorageConsole.Tests.exe`。完成 Maven 打包后，在 PowerShell 7 中运行 `console-win/tests/Invoke-AgentE2E.ps1` 和 `console-win/tests/Invoke-DistributedFailoverE2E.ps1`，以隔离目录启动独立 Server、Agent JAR。

## 代码风格与命名
- Java 17，4 空格缩进，UTF-8。优先构造器注入（如 `FileService`），避免字段注入。
- 控制器统一返回 `Result`；接口保持资源化命名（如 `/api/files`、`/api/shares`）。
- 日志使用 Log4j2 参数化写法：`log.info("Uploaded {}", key)`；避免通配符导入。
- 类名 PascalCase，方法/字段 camelCase，常量 UPPER_SNAKE；DTO、实体各归其包，请显式声明请求/响应字段。

## 测试指南
- 测试放在 `src/test/java`，路径镜像主代码；文件名用 `*Test`（如 `FileServiceTest`）。
- HTTP 流程优先 `@SpringBootTest` + `MockMvc`；仓储层用 `@DataJpaTest`（SQLite 配置）；MinIO 调用用测试桶或 mock 隔离。
- 覆盖关键路径：认证、上传/下载、分享生成、桶操作；修复缺陷时加回归测试。
- 提交前跑 `mvn test`，若跳过需注明原因。

## 提交与 PR 规范
- 参考历史提交，保持简短祈使句、单一职责（如 “修复下载问题”）。
- PR 需说明变更摘要、执行的测试命令、配置/DB 影响（ENV_FILE 或 schema 变更）、API 或权限改动；前端改动附截图并关联 Issue。

## 安全与配置提示
- 禁止提交真实 MinIO 密钥、JWT Secret、Agent Token 或本机控制面发现文件。生产密钥由部署环境或受权限保护的文件提供。
- 默认管理员账户 `admin/admin123`，首次运行后请立即修改。
- 默认 SQLite 文件位于工作目录的 `data/file-manager.db`；日志写入运行目录的 `logs/`，均勿提交。做破坏性 Schema 变更前备份数据库。

## 版本号维护（强制）
- 每批包含代码改动的交付，必须以当前工作树版本为起点，将 build 号递增 1；同一批修改不按文件或测试重跑重复递增。
- 发布版本按用户要求维护；当前发布版本为 `2.0-beta-build162`，完整版本格式为 `2.0-beta-build<N>`。
- 同步更新 `pom.xml`、Windows 应用 `csproj`、对应版本说明、`index.html` / `share.html` 缓存参数及版本回归测试；保留历史版本说明，检查运行文档与构建产物版本一致。
