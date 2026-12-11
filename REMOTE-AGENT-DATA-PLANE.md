# 远端存储 Agent 部署说明

从仓库根目录执行 `mvn clean package` 后，分别部署 `server/target/file-manager-server-2.0-beta-build162.jar` 与 `agent/target/file-manager-agent-2.0-beta-build162.jar`。管理 Agent 运行在主服务同机；数据 Agent 可以远端独立部署，不需要 SQLite 或主服务实例。管理端连接独立 Agent API，不依赖 Agent 内嵌页面；分别参见 [Windows 构建说明](console-win/README.md) 和 [Linux 构建说明](console-linux/README.md)。

1. 在远端存储节点可使用 [Linux 安装脚本](docs/deployment.md#5-linux-安装脚本与-ssh-部署)的 `--mode data`，或从部署工作目录手动执行 `java -jar file-manager-agent-2.0-beta-build162.jar`，设置 `agent.data.enabled: true` 并将 `agent.data.root-dir` 设为专用绝对目录。只让该 Agent 写入这个根目录；不要在其中存放数据库、证书或令牌。手动启动默认使用 HTTPS；安装脚本默认使用 HTTP，可用 `--tls --keystore` 改为 HTTPS。仅在隔离可信内网使用明文 HTTP：手动启动需显式设置 `agent.ssl.enabled=false`；无论采用哪种安装方式，都应绑定专用内网地址并用防火墙限制访问来源。非回环明文监听启动时会输出警告。
2. 在主服务的**控制面**中新建 `REMOTE_AGENT` 数据源（例如在连接主服务的独立管理 Agent 上调用 `POST /agent/api/datasources`，不要向业务端口发送此请求）。`config.endpoint` 填主服务可达的 `http://主机:端口` 或 `https://主机:端口`，不要附加 `/agent/data/v1`、凭据、查询或片段。使用 `https://` 时（包括回环地址），必须通过可信渠道核对并录入 `config.certSha256`（Agent 叶证书的 SHA-256 指纹）；使用 `http://` 时，指纹留空。两种方式均必须提供独立的 `config.dataToken`，可以使用 `env:` 或 `file:` 引用；这里的文件引用在主服务所在主机解析。不要使用 Agent Admin Token 作为数据源凭据，也不要在多个 Agent 节点复用同一个 Data Token。修改 `endpoint` 时必须重新提供 Data Token。旧配置若使用 HTTPS 回环端点却未填写指纹，请在升级前补齐。保存后通过控制面探测连接并扫描、导入已有目录。Windows 和 Linux 管理端的 SSH 安装可选自动创建数据源并探测；如果探测未通过，先核对已创建的数据源和网络，不要重复创建或安装。
3. 未配置 `config.publicUrl` 时，客户端经主服务传输（模式 A）；主服务按 `config.endpoint` 的协议向远端数据面发送 Data Token，HTTP 不加密凭据或文件内容。内网脚本也可用 `Authorization: Bearer <Data Token>` 直接访问 `/agent/data/v1/` 下的普通数据端点（模式 C）。`GET /agent/data/v1/health` 可用于验证连通性。
4. 启用浏览器直连（模式 B）时，将 `config.publicUrl` 设为浏览器可达的 HTTP(S) 基础地址，并在 Agent 的 `agent.data.cors-allowed-origins` 中配置主服务页面的精确 Origin。HTTPS 直连地址的证书必须受浏览器信任；HTTPS 页面访问 HTTP 直连地址可能被浏览器作为混合内容拦截，此时应使用 HTTPS 直连地址或通过主服务代理传输。配置主服务传输优先级为 `DIRECT` 后接应用上传或代理下载。浏览器取得的票据限定方法、物理区及对象键，最长 900 秒，应用签发的上传票据还限制请求大小。主服务与 Agent 应同步时钟；浏览器既不需要也不应配置 Data Token。为防止并发的上传会话覆盖彼此，浏览器直传只创建新对象，目标已存在时返回冲突；普通 Data Token PUT 仍可更新对象。

数据面路径和主服务业务端口的管理 API 彼此独立。生产中请限制 Agent 的网络可达范围；如由反向代理提供 `publicUrl`，只转发直连 `direct` 路径，保留 `Range` 和 CORS 头，不要记录含票据的查询串，也不要转发 `/agent/api/` 控制面或 Data Token 端点。下载票据在有效期内可重复用于同一对象（例如断点下载）；同一个上传票据在当前 Agent 进程中成功写入后不能再次使用。不要持久记录票据或将其共享给第三方。

## 分布式容灾 E2E

Server 的 Maven 集成测试覆盖远端 Agent、复制、故障切备及回迁。[Windows 控制台](console-win/README.md#真实-agent-端到端回归)另提供 `console-win/tests/Invoke-DistributedFailoverE2E.ps1`，用独立 Server JAR 和三个独立 Agent 进程验证完整的数据复制、读切备及空盘回迁。
