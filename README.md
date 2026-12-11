# File Manager 文件管理系统

一个基于 Spring Boot 3、SQLite、MinIO 和 Vue 3 的文件管理系统，提供多用户、多存储桶、文件分享、站内投递、批量下载、角色授权、审计日志和在线预览能力。

## 版本信息

- 当前版本：`2.0-beta-build162`
- JDK：`17+`
- Spring Boot：`3.2.5`

## 主要功能

- 用户登录认证与 JWT 鉴权
- MinIO 多存储桶管理
- 文件上传、下载、删除、预览
- 文件夹创建与目录导航
- 单文件分享、目录分享、批量分享
- 分享到链接 / 分享到用户双模式
- 链接分享自动生成 4 位提取码
- 站内信收件箱与用户定向分享
- 分享页在线浏览与批量下载
- 文本预览按扩展名白名单控制
- 角色管理、菜单权限、接口权限、桶级权限
- 审计日志查询与审计权限隔离
- 文件上传大小、分享策略等系统配置
- 统一的文件管理工作台

## 技术栈

### 后端

- Spring Boot 3.2.5
- Spring Security
- Spring Data JPA
- SQLite
- MinIO Java SDK
- JJWT
- Log4j2

### 前端

- Vue 3
- Element Plus
- Axios

## 运行要求

- JDK 17 或更高版本
- Maven 3.8+
- MinIO 仅是可选存储后端；独立 Agent 使用本地文件系统，不依赖 MinIO 或数据库。

## 快速开始

### 1. 准备配置

项目从部署目录的 `config/` 读取外部 YAML 配置。先切换到包含 `config/`、`data/`、`logs/` 的工作目录，再运行 JAR；JAR 路径可为相对路径或绝对路径：

- `config/application.yml`
- `config/application-dev.yml`
- `config/application-prod.yml`

通过环境变量 `ENV_FILE` 选择环境配置：

```bash
ENV_FILE=dev
```

加载顺序：

1. `config/application.yml`
2. `config/application-${ENV_FILE}.yml`

后者会覆盖前者的同名配置。

### 2. 关键配置项

```yaml
server:
  port: 9081

spring:
  datasource:
    url: jdbc:sqlite:./data/file-manager-dev.db

minio:
  endpoint: http://127.0.0.1:9000
  access-key: replace-me
  secret-key: replace-me
  default-bucket: file-manager
  public-url: http://127.0.0.1:9000

jwt:
  secret: replace-with-a-strong-jwt-secret-at-least-32-characters-long
  expiration: 86400000

```

说明：

- `minio.endpoint` 是后端 SDK 直连 MinIO 的地址
- `minio.public-url` 是前端访问、分享展示使用的地址
- `jwt.secret` 生产环境必须替换成高强度密钥
- `ENV_FILE` 用于决定叠加哪份环境 YAML

### 3. 本地启动

```bash
mvn clean package
ENV_FILE=dev java -jar server/target/file-manager-server-2.0-beta-build162.jar
```

开发验证也建议使用上述 JAR 命令，以便使用和部署一致的工作目录。

### 4. 启动独立存储 Agent

```bash
ENV_FILE=dev java -jar agent/target/file-manager-agent-2.0-beta-build162.jar
```

与主服务联动时，为两个进程设置相同的 `ENV_FILE`。

Agent 默认监听 `https://127.0.0.1:19091/`，需要可用的 TLS 密钥库。依次读取工作目录下的 `config/application.yml`、`config/application-${ENV_FILE}.yml`、`config/agent.yml`；环境变量和 `--key=value` 可继续覆盖。旧参数 `--mode=agent` 可省略。手动启动时，可在隔离可信内网显式设置 `agent.ssl.enabled=false` 使用 HTTP；非回环监听应绑定专用内网 IP 并用防火墙限制来源。HTTP 不加密令牌或数据，也不会从 HTTPS 自动降级。

Linux 目标机也可通过 [`scripts/install-agent.sh`](scripts/install-agent.sh) 安装、升级或卸载；Windows 和 Linux 管理端支持 SSH 安装及可选回填。SSH 安装的内置流程使用 HTTP；需要 HTTPS 时，直接使用脚本的 `--tls --keystore` 选项或手动启动 JAR。参见[安装与 SSH 部署](docs/deployment.md#5-linux-安装脚本与-ssh-部署)及[远端数据面配置](REMOTE-AGENT-DATA-PLANE.md)。

管理请求通过 `Authorization: Bearer <Admin Token>` 鉴权，Agent 从 `storage.control.token-file`（可用 `agent.control-token-file` 覆盖）发现同机主服务。主服务未就绪时，通过鉴权的 `/agent/api/ping` 返回 `200` 和 `controlMode: "offline"`，依赖主服务的管理请求返回 `503`。Agent 不打开 SQLite；`/` 只返回 JSON 状态，不再提供内嵌管理网页。发现文件及其所在目录应由服务账户或受信任的系统管理员管理；请勿放在其他账户可写的目录。数据面可独立运行，启用后使用单独的 Data Token。

### 5. 默认账号

- 用户名：`admin`
- 密码：`admin123`

首次部署后请立即修改默认管理员密码。

## 项目结构

```text
file-manager/
├── storage-core/                     # 纯 Java 存储接口、RawFS 和直连票据
├── server/                           # Spring Boot 后端、业务 Web、版本说明和回归测试
├── agent/                            # 独立 Agent：控制面代理和数据面（默认 HTTPS）
├── console-win/                      # Windows 原生 WinForms 存储控制台和端到端测试
├── console-linux/                    # Linux CLI、TUI、GUI 存储控制台
├── config/                           # 部署配置与 TLS 密钥库
├── data/                             # 主服务 SQLite 与运行数据（不提交）
├── pom.xml                           # Maven 聚合父工程
└── README.md
```

## 构建与测试

```bash
# 编译并打包
mvn clean package

# 运行 Java 和主服务前端回归
mvn test
node --test 'server/src/test/js/*.test.js'
node server/src/test/browser/workspace-smoke.cjs

# 仅编译 Java 主源码
mvn -DskipTests compile
```

## 部署文档

部署说明见：

- [部署指南](docs/deployment.md)
- [Windows 管理端构建和双 JAR 联调](console-win/README.md)
- [Linux 管理端离线构建和交叉编译](console-linux/README.md)

其中包含：

- Jar 方式部署
- Docker 方式部署
- 配置目录挂载
- 数据目录与日志目录说明

## 安全提示

- 不要把真实的 MinIO 访问密钥、JWT 密钥提交到仓库
- 生产环境请使用独立的 `config/application-prod.yml`
- 建议通过 HTTPS 暴露系统
- SQLite 数据库和日志目录建议定期备份

## 版本说明

当前版本说明见：

- [v2.0-beta 版本说明](server/src/main/resources/version-notes/v2.0-beta.md)

## 许可证

本项目仅供学习、内部使用和二次开发参考。
