# fmctl · Linux 存储管理控制台

`fmctl` 2.0-beta-build162 是文件管理系统的独立管理端。CLI、SSH 终端控制台和本地桌面窗口共用同一个 Agent 客户端。在管理端不需要 Java、Node.js 或本地数据库；仅 GUI 需要本机浏览器。

## 构建与测试

使用本机 Go 1.26。没有第三方 Go 模块，也不需要 C 编译器。以下离线命令在 `console-linux/` 运行；测试使用本机平台，不设置 `GOOS` 和 `GOARCH`：

```sh
export GOTOOLCHAIN=local GOPROXY=off CGO_ENABLED=0
go vet ./...
go test -count=1 ./...
go build -trimpath -o fmctl ./cmd/fmctl
mkdir -p dist
GOOS=linux GOARCH=amd64 go build -trimpath -o dist/fmctl-linux-amd64 ./cmd/fmctl
GOOS=linux GOARCH=arm64 go build -trimpath -o dist/fmctl-linux-arm64 ./cmd/fmctl
```

在 PowerShell 中，用 `$env:GOTOOLCHAIN='local'; $env:GOPROXY='off'; $env:CGO_ENABLED='0'` 设置离线环境，交叉构建时设置 `$env:GOOS='linux'` 和对应的 `$env:GOARCH`。在本机执行测试或构建前清除 `GOOS` 和 `GOARCH` 覆盖；Windows 本机构建输出使用 `fmctl.exe`。

`dist/` 已被 Git 忽略。如果装有 `readelf`，可分别对两个产物运行 `readelf -h -l -d`，核对 ELF 架构并确认没有 `INTERP` 段和动态依赖；在 Linux 上可用 `wc -c dist/fmctl-linux-*` 查看精确字节数。

## 接入 Agent

在仓库根目录执行 `mvn clean package` 后，控制台连接由 `agent/target/file-manager-agent-2.0-beta-build162.jar` 启动的独立 Agent；在线管理由与该 Agent 同机运行的 `server/target/file-manager-server-2.0-beta-build162.jar` 提供。运行 Linux 控制台的机器不需要安装 Java。部署说明见 [远端存储 Agent](../REMOTE-AGENT-DATA-PLANE.md)。

```sh
# 从受保护文件读取单行 Token，避免把值放进命令行参数或历史记录。
fmctl profile add --name lab --url https://127.0.0.1:19091 --token-stdin < /path/to/agent-admin.token
fmctl --profile lab profile trust-pin --json
# 上一步会拒绝连接并报告实际指纹。通过服务器证书或管理员提供的可信渠道核对后：
fmctl --profile lab profile trust-pin --pin 'AA:BB:…'  # 替换为完整 SHA-256 指纹
fmctl --profile lab status --json
```

主机档案保存在 `$XDG_CONFIG_HOME/file-manager-console/profiles.json`；未设置时用 `~/.config/file-manager-console/profiles.json`。`--config` 可覆盖路径，`--profile` 指定档案（未指定时使用第一个档案）。Linux 默认档案目录权限为 `0700`，档案为 `0600`，使用同目录临时文件原子替换。自定义路径的既有通用父目录不会被自动改权；请将档案和备份当作机密处理。

使用 HTTPS 时，首次未固定指纹或指纹变化都会在发送 HTTP 请求和 Bearer Token 之前中止。仅在确认 Agent 已换证后运行 `profile reset-pin`，再通过可信渠道核对并固定新指纹。客户端不使用系统代理，也不跟随重定向。

隔离可信内网可显式配置 `http://agent.intranet:19091`，无需证书或指纹；管理令牌与数据未经加密。请优先使用 HTTPS，不要将 HTTP Agent 暴露到公网或不可信网络。`REMOTE_AGENT` 数据源的 `endpoint`、`publicUrl` 均可选择 HTTP；`endpoint` 是 HTTPS 时必须配置证书 SHA-256 指纹，数据令牌始终必填。

## CLI：脚本与运维

| 命令组 | 常用子命令 |
| --- | --- |
| `profile` | `list`、`add`、`remove`、`trust-pin`、`reset-pin` |
| `status` | 节点身份、控制模式、证书指纹及存储健康 |
| `datasource` | `list`、`get`、`create`、`update`、`delete`、`test`、`scan`、`toggle`、`default` |
| `zone` | `list`、`create`、`update`、`delete`、`import` |
| `fs` | `browse` |
| `replica` | `overview`、`list`、`bind`、`update`、`unbind`、`tasks`、`retry-dead`、`reconcile`、`recover` |
| `agent` | `install` 通过 SSH 安装；`install-cmd` 生成目标机手动命令 |
| `version` | 查看 `fmctl` 版本 |

同一个本地版本也显示在 TUI 顶部和 GUI 标题栏；连接节点后看到的 `Agent` 版本是远端版本。

```sh
fmctl --profile lab datasource list
fmctl --profile lab fs browse --path /srv/storage --json
fmctl --profile lab zone update --id zone-1 --file zone-update.json
fmctl --profile lab replica tasks --zone-id zone-1 --page 0 --size 20 --json
```

`zone-update.json` 示例：`{"name":"归档区","description":"仅供审阅","readOnly":true}`。接受 JSON 请求体的命令可用 `--data` 或 `--file`，其中 `--file -` 从标准输入读取。若请求内含数据源密钥或令牌，请使用受保护文件或标准输入，不要使用会出现在进程参数和历史记录中的 `--data`。`zone delete` 默认保留物理数据；仅在确知要删除实际文件时使用 `--delete-data`。加 `--json` 时，成功结果写入 stdout，失败详情写入 stderr 且退出码非零，可用 `fmctl --help` 查看参数。

独立 Agent 的身份接口在主服务离线时仍可用，此时 `status --json` 显示 `controlMode: "offline"` 及存储健康的 `503`，不会把它误报成连接失败。实际存储管理命令收到 `503` 会以错误退出。目录浏览在 Agent 本机执行，输入的是远端节点路径。

## 安装独立 Agent

在发起安装的机器上准备 OpenSSH 的 `ssh` 和 `scp`，通过可信渠道核对目标机 SSH 主机密钥并登记到 `known_hosts`；安装不会接受未知或变更的主机密钥。使用已有 SSH 密钥或 `ssh-agent`；启用 `--sudo` 需要目标账户能非交互地执行 sudo。Windows 与 Linux 管理端均将内置脚本上传到 Linux 目标机并执行；本地 JAR 经 SCP 上传，`--url` 由目标机下载。Linux GUI 可在顶部工具栏打开「远程安装 Agent」或选择「生成手动命令」。

```sh
# 隔离可信内网示例：换成目标机专用内网 IP，事先限制防火墙来源。
# /srv 下的两个目录需位于目标机、由专用低权限 SSH 账户管理，且不可重叠。
fmctl --profile lab agent install --ssh fm-agent@storage.intranet --mode data --no-systemd \
  --jar ./file-manager-agent-2.0-beta-build162.jar --bind 10.20.30.40 \
  --install-dir /srv/fm-agent --root-dir /srv/fm-agent-storage \
  --auto-register --datasource-name archive

# 无 SSH 客户端时，可在目标机以同一低权限账户执行生成的命令；先放置脚本和 JAR。
fmctl agent install-cmd --mode data --no-systemd --jar ./file-manager-agent-2.0-beta-build162.jar \
  --bind 10.20.30.40 --install-dir /srv/fm-agent --root-dir /srv/fm-agent-storage
```

- `data`：`--auto-register` 需要 `--datasource-name`；以 `--profile` 选择在线主节点。返回地址须从主节点可达；必要时用 `--endpoint-host` 指定主机名或 IP（不带协议、端口或路径）。安装成功但回填失败时，CLI 返回非零退出码；若测试未通过，数据源可能已创建，请检查列表后补录或重测，不要重装。
- `control`：`--auto-register --profile-name <名称>` 保存或更新本机档案，请避免误用已有名称；GUI 更新同名档案前会请求确认。Agent 只监听目标机回环，远程连接前需建立 SSH 端口转发；档案应使用本地转发端口和 Agent 的实际协议。需要指定同机服务账户或自定义发现文件时直接运行[安装脚本](../docs/deployment.md#5-linux-安装脚本与-ssh-部署)。

内置安装使用 HTTP；`--url` 使用 HTTPS 只保护 JAR 下载。通过 HTTP 下载时请从可信渠道取得 `--sha256`；`install-cmd --script-url` 仅接受可信的 HTTPS 脚本地址。需要 HTTPS Agent 时，直接运行安装脚本并指定 `--tls --keystore`，或手动启动 JAR。未自动回填时可从目标机安装目录下受保护的 `data/agent.token` 与 `data/agent-data.token`（仅数据模式）取得对应凭据；管理端输出不包含它们。

## TUI：SSH 无头操作

`fmctl --profile lab tui` 需要交互式终端。数字键 `1`–`4` 切换数据源、文件区、副本与容灾、主机健康；方向键选择对象。状态栏列出当前视图的快捷键，包括刷新、测试数据源、切换文件区只读、对账、查看及重试死信、更换主机与退出。没有 TTY 时请使用 CLI 子命令。

## GUI：本地桌面窗口

`fmctl --profile lab gui` 在 `127.0.0.1` 的随机端口启动本地服务，优先用 Chromium、Chrome 或 Edge 的独立应用窗口打开；找不到时尝试系统默认浏览器。界面有主机对象树、节点与 TLS 摘要、数据源、文件区和容灾视图，支持浅色及深色主题。

`fmctl gui --no-open` 仅输出一次性入口 URL，不会启动浏览器。需要固定本地端口时可以用 `--bind 127.0.0.1 --port 17645`。通过 SSH 使用 GUI 时，可在工作站运行 `ssh -L 127.0.0.1:17645:127.0.0.1:17645 <主机>`，在远端以同一端口启动，再由工作站浏览器原样打开入口；不要将转发端口暴露给其他人或分享入口 URL。入口有效期为 5 分钟，兑换成功立即作废。浏览器的会话 Cookie、同源页面证明及写请求校验只用于本地控制台；远端 Agent 的 Token 保留在 Go 进程与本地档案中，不返回给浏览器。关闭浏览器不会结束服务；用 `Ctrl+C` 退出 `fmctl`。
