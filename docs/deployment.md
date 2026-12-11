# 部署文档

本文档说明 `file-manager` 的两种常见部署方式：

- Jar 部署
- Docker 部署

本文基于当前版本 `2.0-beta-build162`，Server 与 Agent 分别运行，均需 Java 17+。

## 一、部署前准备

### 1. 依赖项

- JDK 17+
- Maven 3.8+
- 使用 MinIO 的部署需提供可访问的 MinIO 服务
- 可写目录：
  - `config/`
  - `data/`
  - `logs/`

### 2. 关键目录说明

项目运行时默认依赖以下目录：

- `config/`：外部 YAML 配置与 TLS 密钥库
- `data/`：SQLite 数据库文件
- `logs/`：应用日志

数据与审计注意事项：

- 站内信与审计日志数据同样落在 SQLite 中，无需额外挂载新目录
- 链接分享默认会生成 4 位提取码，分享页访问链接可带 `password` 查询参数
- 审计日志默认保留 30 天，建议结合数据库备份策略一并规划

建议部署目录示例：

```text
/opt/file-manager/
├── file-manager-server-2.0-beta-build162.jar
├── file-manager-agent-2.0-beta-build162.jar
├── config/
│   ├── application.yml
│   ├── application-prod.yml
│   └── ssl/
│       └── keystore.p12
├── data/
└── logs/
```

### 3. 配置加载规则

请从部署根目录启动；Server 从部署目录读取外部配置：

1. `config/application.yml`
2. `config/application-${ENV_FILE}.yml`

独立 Agent 还会在上述两层之后读取 `config/agent.yml`（安装脚本会生成此文件），再应用环境变量和 `--key=value` 命令行覆盖。

例如：

```bash
ENV_FILE=prod
```

则会依次加载：

- `config/application.yml`
- `config/application-prod.yml`

## 二、配置示例

### 1. 基础配置 `config/application.yml`

```yaml
server:
  port: 19080
  forward-headers-strategy: framework
  ssl:
    enabled: true
    key-store: file:./config/ssl/keystore.p12
    key-store-password: changeit
    key-store-type: PKCS12
    key-alias: file-manager

spring:
  servlet:
    multipart:
      enabled: true
      max-file-size: 10GB
      max-request-size: 10GB
  datasource:
    driver-class-name: org.sqlite.JDBC
    url: jdbc:sqlite:./data/file-manager.db
  jpa:
    database-platform: com.lan4jn.file.config.StorageSqliteDialect
    hibernate:
      ddl-auto: update
    show-sql: false

minio:
  endpoint: http://127.0.0.1:9000
  access-key: replace-me
  secret-key: replace-me
  default-bucket: file-manager
  public-url: https://127.0.0.1:9000

jwt:
  secret: replace-with-a-strong-jwt-secret-at-least-32-characters-long
  expiration: 86400000

```

### 2. 生产覆盖配置 `config/application-prod.yml`

```yaml
server:
  port: 19080
  forward-headers-strategy: framework

spring:
  datasource:
    url: jdbc:sqlite:./data/file-manager.db

minio:
  endpoint: http://minio.internal:9000
  access-key: your-access-key
  secret-key: your-secret-key
  default-bucket: file-manager
  public-url: https://files.example.com

jwt:
  secret: change-this-to-a-strong-production-secret
  expiration: 86400000

app:
  security:
    force-https: true
```

说明：

- `minio.endpoint` 必须是后端服务实际可访问的 MinIO API 地址
- `minio.public-url` 是对外访问、分享页展示使用的地址
- `jwt.secret` 请使用至少 32 字符的高强度密钥
- 如果需要展示完整版审计日志菜单，请确保管理员角色已初始化 `MENU_AUDIT_LOG` 与 `API_AUDIT_LOG_READ`

## 三、Jar 部署

### 1. 打包

在项目根目录执行：

```bash
mvn clean package
```

产物位于：

```text
server/target/file-manager-server-2.0-beta-build162.jar
agent/target/file-manager-agent-2.0-beta-build162.jar
```

### 2. 复制部署文件

将以下内容复制到目标服务器：

- `server/target/file-manager-server-2.0-beta-build162.jar`
- `agent/target/file-manager-agent-2.0-beta-build162.jar`（需要管理或数据面时部署）
- `config/`

如果目标机器还没有对应目录，请提前创建：

```bash
mkdir -p /opt/file-manager
mkdir -p /opt/file-manager/config/ssl
mkdir -p /opt/file-manager/data
mkdir -p /opt/file-manager/logs
```

### 3. 启动命令

```bash
cd /opt/file-manager
ENV_FILE=prod java -jar file-manager-server-2.0-beta-build162.jar
```

后台运行示例：

```bash
cd /opt/file-manager
nohup env ENV_FILE=prod java -jar file-manager-server-2.0-beta-build162.jar > logs/stdout.log 2>&1 &
```

如需管理存储，在同一部署目录以同一服务账户另启 Agent（先配置其 TLS，再让管理端连接 Agent API）：

```bash
cd /opt/file-manager
ENV_FILE=prod java -jar file-manager-agent-2.0-beta-build162.jar
```

主服务在线时提供存储管理；远端数据面可独立部署，参见 [远端 Agent](../REMOTE-AGENT-DATA-PLANE.md)。管理控制台的独立构建见 [Windows](../console-win/README.md) 与 [Linux](../console-linux/README.md)。

首次启动后建议立即验证：

- 管理员可看到“审计日志”菜单
- 创建链接分享时会自动生成 4 位提取码
- 目标用户可在“我的分享 > 收件箱”中收到站内分享

### 4. systemd 示例

`/etc/systemd/system/file-manager.service`

```ini
[Unit]
Description=File Manager
After=network.target

[Service]
Type=simple
WorkingDirectory=/opt/file-manager
Environment=ENV_FILE=prod
ExecStart=/usr/bin/java -jar /opt/file-manager/file-manager-server-2.0-beta-build162.jar
Restart=always
RestartSec=5
User=www-data
Group=www-data

[Install]
WantedBy=multi-user.target
```

启用：

```bash
sudo systemctl daemon-reload
sudo systemctl enable file-manager
sudo systemctl start file-manager
sudo systemctl status file-manager
```

### 5. Linux 安装脚本与 SSH 部署

在目标机准备 Bash、Java 17+、可信来源的 [`install-agent.sh`](../scripts/install-agent.sh) 和 Agent JAR。脚本默认安装并启用 systemd 服务 `file-manager-agent`，需要 root；用 `--no-systemd` 时以实际服务账户运行，并选择该账户可写的安装目录（通过 `data/agent.pid` 管理后台进程）。脚本优先使用 `--jar`，其次 `--url`（由目标机下载），否则查找脚本同目录下唯一的 `file-manager-agent-*.jar`。可用 `--sha256` 校验 JAR；通过 HTTP 下载时应从独立可信渠道取得摘要。

| 模式 | 安装目录、监听与用途 |
| --- | --- |
| `data`（脚本默认） | `/opt/file-manager-agent`，默认 `0.0.0.0:19091`；业务根目录默认 `/srv/file-manager/agent-storage`，必须是与安装目录不重叠的绝对路径。仅在隔离可信内网使用 HTTP，显式绑定专用内网 IP 并用防火墙限制来源。 |
| `control` | `/opt/file-manager`，默认 `127.0.0.1:19091`，只允许监听回环。与主服务使用同一服务账户；`--control-token-file` 指向主服务实际的 `storage.control.token-file`（脚本默认 `data/local-control.token`，相对安装目录），不要把该发现文件当作管理 Token。远程管理可用 SSH 本地端口转发。 |

下面仅示范**隔离可信内网**的 HTTP 数据节点；将 `10.20.30.40` 换成目标机专用内网 IP，并先配置防火墙、创建 `fm-agent` 服务账户及授予所需的业务目录权限：

```bash
sudo bash ./install-agent.sh --mode data --jar ./file-manager-agent-2.0-beta-build162.jar \
  --user fm-agent --bind 10.20.30.40 --root-dir /srv/file-manager/agent-storage
```

脚本安装默认 HTTP；直接运行 JAR 默认仍是 `https://127.0.0.1:19091/`，手动启用 HTTP 需显式设置 `agent.ssl.enabled=false`。需要 HTTPS 时，直接运行安装脚本，使用 `--tls --keystore` 指定服务账户可读的密钥库，按需传入 `--keystore-password`、`--keystore-type` 和 `--key-alias`；或按上文手动部署 JAR。Agent 的 TLS 由 `agent.ssl.*` 控制，不能用 `server.ssl.enabled` 切换。`--endpoint-host` 仅指定返回地址的主机名或 IP（不含协议、端口和路径），不改变监听；多网卡时请明确选用主服务可达的地址。

脚本缺省由 Agent 生成凭据：`data/agent.token` 用于登录 Agent 管理 API；数据模式另有 `data/agent-data.token` 用于 `REMOTE_AGENT` 数据源。保护文件权限，不要传播 `--json-result` 的结果行，其中含令牌。使用 `--upgrade` 保留配置和令牌并备份旧 JAR；`--uninstall` 默认保留 Agent 配置和凭据，加 `--purge` 也不会删除业务根目录。升级和卸载时用 `--mode control` 选择默认的 control 安装目录；若安装时用了自定义目录，则用 `--install-dir` 指定原目录。完整参数见 `bash ./install-agent.sh --help`。

[Windows 管理端](../console-win/README.md#3-windows-管理端远程安装-agent)和 [Linux 管理端](../console-linux/README.md#安装独立-agent)均支持使用本机 OpenSSH，验证目标机已知主机密钥并通过 SSH/SCP 安装；缺少 OpenSSH 时可生成手动命令。内置安装流程使用 HTTP，JAR 下载地址的 HTTPS 不会给 Agent 启用 TLS。可选回填按模式区分：`control` 在管理端保存主机档案（回环地址仍需转发）；`data` 通过在线主节点新建 `REMOTE_AGENT` 数据源并测试连通性。回填或测试失败不表示安装被撤销；先检查目标服务、已有数据源和网络再手动补录或重测。

## 四、Docker 部署

下例仅构建业务 Server 镜像，不把 Agent 打入同一镜像。当前仓库没有内置 `Dockerfile`。

### 1. 准备 Dockerfile

在项目根目录新建 `Dockerfile`：

```dockerfile
FROM eclipse-temurin:17-jre

WORKDIR /app

COPY server/target/file-manager-server-2.0-beta-build162.jar /app/file-manager.jar

EXPOSE 19080

ENV ENV_FILE=prod

ENTRYPOINT ["java", "-jar", "/app/file-manager.jar"]
```

### 2. 构建镜像

```bash
mvn clean package
docker build -t file-manager-server:2.0-beta-build162 .
```

### 3. 运行容器

```bash
docker run -d \
  --name file-manager \
  -p 127.0.0.1:19080:19080 \
  -v /opt/file-manager/config:/app/config \
  -v /opt/file-manager/data:/app/data \
  -v /opt/file-manager/logs:/app/logs \
  -e ENV_FILE=prod \
  file-manager-server:2.0-beta-build162
```

说明：

- `/app/config`：挂载外部配置目录
- `/app/data`：挂载 SQLite 数据目录，对应 `./data/file-manager.db`
- `/app/logs`：挂载日志目录，默认使用 JAR 内的 Log4j2 配置
- `ENV_FILE=prod`：启用生产配置覆盖

### 4. docker compose 示例

如果使用 Docker Compose，可参考：

```yaml
services:
  file-manager:
    image: file-manager-server:2.0-beta-build162
    container_name: file-manager
    restart: always
    ports:
      - "127.0.0.1:19080:19080"
    environment:
      ENV_FILE: prod
    volumes:
      - /opt/file-manager/config:/app/config
      - /opt/file-manager/data:/app/data
      - /opt/file-manager/logs:/app/logs
```

启动：

```bash
docker compose up -d
```

## 五、反向代理建议

示例在 Nginx 对外提供 HTTPS，并通过 `https://127.0.0.1:19080` 连接业务 Server，保留后端 TLS。为后端证书配置匹配的 DNS 名称和受信任的 CA；下例采用 `files.example.com`。不要转发本机控制端口。

示例（置于 Nginx 的 `http` 配置上下文）：

```nginx
map $http_upgrade $connection_upgrade {
    default upgrade;
    ''      close;
}

server {
    listen 443 ssl http2;
    server_name files.example.com;

    ssl_certificate     /etc/nginx/ssl/fullchain.pem;
    ssl_certificate_key /etc/nginx/ssl/privkey.pem;

    location / {
        proxy_pass https://127.0.0.1:19080;
        proxy_ssl_server_name on;
        proxy_ssl_name files.example.com;
        proxy_ssl_trusted_certificate /etc/nginx/ssl/backend-ca.pem;
        proxy_ssl_verify on;
        proxy_http_version 1.1;
        proxy_set_header Upgrade $http_upgrade;
        proxy_set_header Connection $connection_upgrade;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto https;
        proxy_set_header X-Forwarded-Host $host;
    }
}
```

## 六、升级与备份建议

升级前建议备份：

- `data/file-manager.db`
- `config/`
- `logs/`

升级流程建议：

1. 备份数据库与配置
2. 停止旧服务
3. 替换 Jar 或镜像
4. 检查 `config/application*.yml`
5. 启动服务并验证登录、文件列表、上传、分享

## 七、常见问题

### 1. 启动时报 SQLite 方言错误

确认 `spring.jpa.database-platform` 使用的是：

```yaml
com.lan4jn.file.config.StorageSqliteDialect
```

### 2. MinIO 报 502 或 Non-XML response

通常是 `minio.endpoint` 配置错误，应填写后端可访问的 MinIO API 地址，而不是错误的代理地址或控制台地址。

### 3. 分享或预览访问异常

请检查：

- `minio.public-url` 是否正确
- 反向代理是否透传了 `X-Forwarded-*` 头
- HTTPS 证书是否有效

### 4. 旧版 MinIO 某些桶不可操作

如果桶名不符合 Amazon S3 规范，系统会将其标记为不兼容并禁用访问。建议后续迁移为合规桶名。
