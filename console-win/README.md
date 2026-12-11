# File Manager 存储控制台（Windows）

`2.0-beta-build162` 的 Windows 客户端使用原生 WinForms，只连接独立存储 Agent（`/agent/api`），不访问主服务的业务端口、本机控制端口或数据库。客户端只依赖 Windows 上的 .NET Framework 4.8（或兼容的 4.8.1），无需安装 Java、WebView2 或第三方 NuGet 包。

## 运行环境

| Windows 桌面版本 | 前提 |
| --- | --- |
| Windows 7 SP1（x86/x64） | 安装 .NET Framework 4.8 离线运行时及其系统先决更新；确保 Schannel 启用了 TLS 1.2，且系统时间正确。|
| Windows 8.0（未升级至 8.1） | **不支持**。微软未提供适用于 Windows 8.0 的 .NET Framework 4.8 运行时，须升级至 Windows 8.1 或更新版本。 |
| Windows 8.1（x86/x64） | 安装 .NET Framework 4.8 离线运行时及其系统先决更新；需要启用 TLS 1.2。|
| Windows 10 / 11 | Windows 10 需为微软可安装或随附 4.8 的版本（1607 起），未预装时先安装运行时。Windows 11 随附 4.8 或 4.8.1；系统和 Agent 均允许时可协商 TLS 1.3。|

参考微软的 [.NET Framework 系统要求](https://learn.microsoft.com/dotnet/framework/get-started/system-requirements)与 [TLS 最佳实践](https://learn.microsoft.com/dotnet/framework/network-programming/tls)。清单在 Windows 7 及更新版本上声明系统 DPI 感知；应用不会以 Win10+ 组件为启动前提，也不会降级到 TLS 1.0 / 1.1。旧版 Windows 已停止安全维护，不宜将其直接暴露在不受信任的网络中。

## 离线构建与测试

构建机需安装 Windows 版 .NET SDK（已选用 10.0.200）及 **.NET Framework 4.8 Targeting Pack / Developer Pack**。运行机只需要运行时，不需要 SDK。`NuGet.Config` 禁用了所有包源，缺少引用程序集时须先安装 Targeting Pack，而不是联网还原。

从仓库根目录执行：

```powershell
dotnet build console-win/FileManagerStorageConsole.sln -c Release
& .\console-win\tests\FileManagerStorageConsole.Tests\bin\Release\net48\FileManagerStorageConsole.Tests.exe
```

测试程序使用临时档案、回环 `HttpListener`、TLS 测试服务和本机非回环 IPv4 测试监听器，不需要真实 Agent、数据库、管理 Token 或信任根证书。测试失败以非零退出码返回。请在具有非回环 IPv4 地址且允许回环 HTTP.sys 监听的 Windows 测试环境运行。

发布文件是 `console-win/src/FileManagerStorageConsole/bin/Release/net48/FileManagerStorageConsole.exe`，复制该单个 EXE 即可运行；调试符号和测试产物无需分发。

### 真实 Agent 端到端回归

在 Windows 上使用 PowerShell 7.4 或更新版本，将 `JAVA_HOME` 指向 JDK 17 或更新版本。在仓库根目录完成 Maven 打包和 .NET Release 构建后运行：

```powershell
mvn clean package
dotnet build console-win/FileManagerStorageConsole.sln -c Release
pwsh -NoProfile -File console-win/tests/Invoke-AgentE2E.ps1
pwsh -NoProfile -File console-win/tests/Invoke-DistributedFailoverE2E.ps1
```

两份脚本均无参运行，从根 `pom.xml` 读取版本并定位 `server/target/file-manager-server-2.0-beta-build162.jar` 和 `agent/target/file-manager-agent-2.0-beta-build162.jar`，使用 `console-win/tests/FileManagerStorageConsole.Tests/bin/Release/net48/FileManagerStorageConsole.Tests.exe`。测试在隔离临时目录内使用回环地址、测试 TLS 证书和独立 Token；不需要预先启动生产 Agent 或手动配置 `AGENT_E2E_*` 变量。脚本结束后会终止所启动的进程并清理临时目录，不访问仓库默认数据库。

- `Invoke-AgentE2E.ps1` 在主服务未启动时验证 TLS 指纹固定、`info` / `ping` 的 `offline` 状态，以及管理接口返回 `503` 且未创建 SQLite 文件；随后启动主服务，验证同一个 Agent 切换为 `online`，再测试数据源、目录浏览、扫描导入、文件区更新和解除纳管，以及复制概览和副本列表。
- `Invoke-DistributedFailoverE2E.ps1` 启动主服务及三个 Agent：管理、远端主存储、远端备存储。它验证数据复制到备端、主端停机后的读切备、用空盘恢复主端并核对 SHA-256；最后停止备端再次读取，确认数据确实可从回迁后的主端读取。

## 部署与连接

### 1. 服务主机：启动主服务与 Agent

安装 Java 17 或更新版本。将 `server/target/file-manager-server-2.0-beta-build162.jar` 和 `agent/target/file-manager-agent-2.0-beta-build162.jar` 与配置目录 `config/` 放入同一部署目录，分别启动。先配置业务存储与 TLS 密钥库；生产环境须使用自己的证书和密码，并限制配置、密钥库和运行数据目录的访问权限。若使用外部环境配置，需要为两个进程设置相同的 `ENV_FILE`。

```sh
# 主服务终端：默认业务 HTTPS 端口为 19080
java -jar file-manager-server-2.0-beta-build162.jar

# 另一终端：同一服务账户、同一工作目录
java -jar file-manager-agent-2.0-beta-build162.jar --agent.bind=127.0.0.1 --agent.port=19091
```

- 主服务的本机控制面默认 `storage.control.enabled=true`，只监听 `127.0.0.1:19081`，不要把它转发或暴露给客户端。主服务将实际端口和内部令牌写入 `storage.control.token-file`（默认 `./data/local-control.token`）；Agent 默认沿用该路径，也可用 `agent.control-token-file` 指向同一个文件。该文件不是客户端登录 Token。
- Agent 默认在 `127.0.0.1:19091` 启用 HTTPS，默认沿用 `server.ssl` 的密钥库、密码及类型。可在配置中用 `agent.ssl.key-store`、`agent.ssl.key-store-password`、`agent.ssl.key-store-type`、`agent.ssl.key-alias` 覆盖。启动日志显示实际监听端口；启用 TLS 时也打印证书 SHA-256 指纹。远程连接可用 `agent.bind` 指定管理网地址，建议使用与访问主机名匹配的证书并在防火墙中限制来源。若须使用 HTTP，应在 Agent 端显式设置 `agent.ssl.enabled=false`（命令行参数 `--agent.ssl.enabled=false`），仅限可信内网；Windows 控制台不会自动降级。
- Agent 管理 Token 按 `FILE_MANAGER_AGENT_TOKEN`、`agent.token`、`agent.token-file` 的顺序读取；默认文件 `./data/agent.token` 不存在时会生成。自定义 Token 应使用随机值，长度为 32 至 4096 个不含空白的可见 ASCII 字符。只通过可信渠道交付 Token，不把它放入命令行、URL 或日志，也不要与主服务发现文件共用。
- 主服务在线时，Agent 通过发现文件与本机控制面执行业务存储管理；主服务停止后，节点信息和连接测试仍然可用（`controlMode: "offline"`），但依赖主服务的管理请求返回 `503`，Agent 不直接访问 SQLite。请启动主服务后刷新，不要删除发现文件或盲目重试结果未知的写操作。达梦部署同样需要在线主服务，参见 [达梦迁移](../DAMENG-MIGRATION.md)。

### 2. Windows 管理端：运行原生控制台

双击发布的 `FileManagerStorageConsole.exe`，或在仓库根目录启动刚构建的文件：

```powershell
& .\console-win\src\FileManagerStorageConsole\bin\Release\net48\FileManagerStorageConsole.exe
```

1. 新建主机档案，填写 Agent 实际监听的地址，例如同机的 `https://127.0.0.1:19091` 或管理网的 `https://agent-host:19091`；不填写 `/agent/api` 或其他路径。也可使用下面的 SSH 转发方式连接只监听回环的远端 Agent。如果目标已提供 HTTP，例如 `http://agent-host:19091`，控制台会标为「HTTP（无 TLS，仅限可信内网）」，不固定证书指纹，但仍以 Bearer 发送管理 Token。HTTP 不加密，也不验证对端身份；请优先使用 HTTPS。
2. 输入 Agent 管理 Token，可点「测试连接」。首次连接到系统未信任的证书时，请用独立渠道取得 Agent 启动时打印的 SHA-256 指纹，核对一致后才信任。已固定的指纹发生变更时客户端拒绝连接，确认合法换证后可在档案中手动重置，再重新核对。
3. 保存档案，选择对应主机后点「连接」。顶部显示 Agent 自报的主机、系统与控制模式，HTTPS 指纹取自实际握手。主服务下线时连接和节点信息仍可查看，管理区提示「主服务未运行（独立 Agent 仅支持在线控制模式，请先启动主服务）」；启动主服务后刷新即可恢复管理。客户端不会自动走系统代理或跟随重定向，认证只发送 `Authorization: Bearer`。
4. 在「数据源管理」创建、编辑、检查健康、测试连通性或扫描底层已有目录/桶。目录浏览发生在**管理 Agent 所在主机**；数据源的 `env:` / `file:` 凭据由同机主服务解析，不是在管理端或远端数据 Agent 上解析。编辑时留空凭据可保留原配置。文件区操作在「文件区管理」完成；删除默认只解除纳管，只有明确取消保留选项并再次确认才请求删除底层数据。网络超时后应先刷新核对状态，避免重复提交变更。

主机档案保存在 `%APPDATA%\FileManagerStorageConsole\profiles.json`，Token 以 Windows DPAPI `CurrentUser` 密文保存。复制文件到另一账户或机器通常无法解密，届时需重新录入 Token；不要提交档案文件到版本库。同一 Windows 用户只运行一个客户端实例，以免覆盖已保存的指纹；如果档案文件损坏无法读取，程序不会用空列表覆盖它，请先备份并修复该文件，再重启客户端。

### 3. Windows 管理端：远程安装 Agent

在主机菜单或顶部工具栏选择「远程安装 Agent」。输入 Linux 主机的 `user@host` 和 SSH 端口，选择本机 JAR（通过 SCP 上传）或目标机可访问的可信 JAR 下载地址（优先 HTTPS）。安装使用本机 OpenSSH `ssh.exe` / `scp.exe` 和已有 SSH 密钥或 `ssh-agent`；先通过可信渠道核对并登记目标主机密钥，未知或变更的密钥会被拒绝。可在启动前设置 `FM_SSH_EXE` / `FM_SCP_EXE` 为自装程序的绝对路径。勾选 sudo 时，目标账户须能非交互执行 sudo。内置安装使用 HTTP，不会因 JAR 下载地址是 HTTPS 而为 Agent 启用 TLS。

- `data`：「安装后自动回填」需要当前已连接且在线的主节点；它会向该节点新增 `REMOTE_AGENT` 数据源并测试连通性。仅在隔离可信内网使用，明确填写专用内网监听 IP 并限制来源；必要时在「对外主机」填写主节点可达的主机名或 IP（不带协议、端口或路径）。
- `control`：「安装后自动回填」按名称保存本机档案，覆盖同名档案前会请求确认。Agent 仅监听目标机回环；远程连接前须建立 SSH 端口转发，档案地址填写本地转发端口并使用 Agent 实际协议。若需指定同机主服务账户、非默认安装目录或发现文件，请直接使用[安装脚本](../docs/deployment.md#5-linux-安装脚本与-ssh-部署)。

缺少 OpenSSH 时，可选择「复制手动命令（离线）」或使用可信的 HTTPS 脚本地址生成在线命令，在 Linux 目标机执行。离线方式需先把脚本和本地来源的 JAR 放到目标机。若需校验 HTTP 下载的 JAR 或安装 HTTPS Agent，请直接使用脚本的 `--sha256` 或 `--tls --keystore` 选项。管理端进度日志不显示 Agent Token；未回填时，从目标机受保护的 `data/agent.token`（管理）或 `data/agent-data.token`（数据源）取得凭据。回填或连通性测试失败后，先检查现有数据源，再手动补录或重测，不必重装 Agent。

### 4. Linux 管理端：使用独立控制台

Linux 管理端使用 [Linux 存储控制台](../console-linux/README.md) 的 CLI、TUI 或 GUI；独立 Agent 不提供内嵌管理网页。若 Agent 只监听服务主机的回环地址，可在管理端使用 SSH 本地端口转发：

```sh
ssh -N -o ExitOnForwardFailure=yes -L 127.0.0.1:19091:127.0.0.1:19091 ops@storage-host
```

替换 SSH 账户和主机；如果本地端口已占用，调整第一个 `19091`。保持 SSH 会话开启，按远端 Agent 的实际协议填写档案地址：手动默认启动或已启用 TLS 时用 `https://127.0.0.1:19091` 并核对证书指纹；通过上述 SSH 安装时用 `http://127.0.0.1:19091`（按需替换本地端口）。SSH 转发不会改变 Agent 协议。

### 远端数据源与文件区容灾

Windows 和 Linux 控制台使用同一管理接口。在 Windows「数据源管理」选择 `REMOTE_AGENT`，填写远端数据面地址和独立 Data Token（不是登录控制台的管理 Token）。HTTPS 端点（包括回环地址）必填 Agent 启动时打印的证书 SHA-256 指纹；如果在可信内网显式使用 HTTP，请将指纹留空，此时请求与 Data Token 都不加密。可先测试连通性，再保存并扫描导入已有文件区。编辑时不填 Data Token 会保留原值；更换端点须重新填写。`publicUrl` 可用 HTTP 或 HTTPS、可带下载路径，但不可含用户信息、查询或片段；留空时由主服务代理传输。公开下载地址建议用 HTTPS，明文 HTTP 仅用于可信内网。

在「文件区管理 → 副本与容灾」配置备副本、查看复制队列、重试死信、对账或回迁。**对账以主端为准**，会排队修复差异并清理备端多出的对象。主端丢失或受损时，先核对并选定可信副本，再用「从备节点恢复主节点」，不要先做对账。副本管理及后台复制均要求主服务在线，回迁还要求 `storage.replication.enabled` 启用，以防并发业务写入；如果备副本位置在确认后发生变化，请刷新列表并重新确认。
