# 达梦数据库迁移指南

## 方案说明

- SQLite 仍是默认数据库，现有部署不受影响。
- 达梦依赖位于 Maven `dm` profile 中，使用达梦时通过 `-Pdm` 打包。
- 达梦运行配置位于 `config/application-dm.yml`，设置 `ENV_FILE=dm` 后加载。
- 生产环境默认使用 `spring.jpa.hibernate.ddl-auto=validate`，禁止自动修改表结构。

## 动态多数据源模式

`config/application-multi.yml` 提供 SQLite 主库、达梦镜像库示例。系统所有业务读取和写入都使用 `spring.datasource` 主库，镜像库不参与业务读取。

```powershell
$env:ENV_FILE = "multi"
$env:DM_MIRROR_URL = "jdbc:dm://127.0.0.1:5236"
$env:DM_MIRROR_USERNAME = "FILE_MANAGER_MIRROR"
$env:DM_MIRROR_PASSWORD = "replace-me"
java -jar server/target/file-manager-server-2.0-beta-build162.jar
```

主库事务提交后，系统会防抖触发镜像同步；同时每隔一段时间执行全量校准。同步时先按外键反向顺序清理镜像，再按正向顺序复制主库数据，并在单个镜像事务中一次提交。因此发生差异时始终以主库为准。

镜像不可用不会阻止主库启动或回滚已经提交的主库事务，失败状态可通过以下接口查看和重试：

```text
GET  /api/admin/database-mirrors/status
POST /api/admin/database-mirrors/sync
```

接口仅允许超级管理员访问。高写入量环境建议增大 `minimum-interval-ms` 和 `reconcile-interval-ms`，或者进一步接入数据库 CDC，而不是持续执行全表镜像。

## 构建达梦版本

当前发布版本为 `2.0-beta-build162`；服务端使用 Java 17。

```powershell
mvn -Pdm clean package
```

`-Pdm` 只把达梦驱动与方言装入 `server/target/file-manager-server-2.0-beta-build162.jar`；同批生成的 `agent/target/file-manager-agent-2.0-beta-build162.jar` 仍独立部署，不直接访问数据库。

如果部署环境不能访问 Maven Central，可从达梦安装目录获取对应 JDBC 驱动，并将驱动和 Hibernate 6.4 方言安装到内部 Maven 仓库。

## 准备测试 Schema

必须使用独立的达梦用户和 Schema，不要在生产 Schema 上执行 `create` 或 `create-drop`。

```powershell
$env:ENV_FILE = "dm"
$env:DM_URL = "jdbc:dm://127.0.0.1:5236"
$env:DM_USERNAME = "FILE_MANAGER_TEST"
$env:DM_PASSWORD = "replace-me"
$env:DM_DDL_AUTO = "create"
java -jar server/target/file-manager-server-2.0-beta-build162.jar
```

确认表结构创建成功后停止应用，将 `DM_DDL_AUTO` 改回 `validate`。

### 已有本地存储 Schema 升级

如果达梦环境已有阶段 2 的 `storage_object` 表，先备份数据库，再由管理员在应用 Schema 中补齐以下缺失的列和索引，然后以 `validate` 启动。新建 Schema 会自动创建这些对象，无需重复执行。

```sql
ALTER TABLE storage_object ADD trash_batch_id VARCHAR(64);
CREATE INDEX idx_storage_object_trash_batch ON storage_object (trash_batch_id, bucket_name, status);
CREATE INDEX idx_storage_object_trash_bucket ON storage_object (status, bucket_name, deleted_at);
```

`trash_batch_id` 可为空，旧回收条目无需回填。无法确定历史目录和子项是否属于同一次删除时，旧条目按单项处理，避免误清理。

使用本地存储时，数据库和 `storage.local.root-dir` 必须成对备份与恢复，并由单个应用实例写入。`staging/gc/` 保存待回收 blob 的清理意图；重启后的定时任务会重新核对引用计数，无需手动删除这些标记。

### 存储数据源与文件区 Schema 升级

已有达梦部署需要在以 `validate` 启动前补齐以下两张表，即使仍使用默认 MinIO。先备份数据库并在独立测试 Schema 验证脚本，然后只为缺少这些对象的应用 Schema 执行相应 DDL。新建 Schema 会由 Hibernate 创建这些对象，无需重复执行。阶段 1 不需要手工写入初始数据。

```sql
CREATE TABLE storage_datasource (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    name VARCHAR(128) NOT NULL,
    type VARCHAR(32) NOT NULL,
    config_json VARCHAR(4000) NOT NULL,
    read_only BIT NOT NULL,
    enabled BIT NOT NULL,
    is_default BIT NOT NULL,
    description VARCHAR(500),
    create_time BIGINT,
    update_time BIGINT,
    CONSTRAINT uk_storage_datasource_name UNIQUE (name)
);

CREATE TABLE storage_zone (
    id VARCHAR(128) NOT NULL PRIMARY KEY,
    datasource_id VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    physical_name VARCHAR(255) NOT NULL,
    description VARCHAR(500),
    read_only BIT NOT NULL,
    status VARCHAR(32) NOT NULL,
    create_time BIGINT,
    update_time BIGINT,
    CONSTRAINT uk_storage_zone_ds_physical UNIQUE (datasource_id, physical_name),
    CONSTRAINT uk_storage_zone_ds_name UNIQUE (datasource_id, name)
);

CREATE INDEX idx_storage_zone_datasource ON storage_zone (datasource_id, status);
```

阶段 2 还需要为 `storage_bucket` 添加两个可空列，用于隔离多个应用层加密数据源的物理桶。旧记录继续使用原来的桶键，这两列保持为 `NULL`，**无需回填**。对已存在的表只执行尚未应用的语句，完成后仍使用 `validate`。

```sql
ALTER TABLE storage_bucket ADD datasource_id VARCHAR(64);
ALTER TABLE storage_bucket ADD physical_name VARCHAR(128);
```

动态存储路由默认启用。首次加载空的 `storage_datasource` 时，应用从现有 `storage.type` 与连接配置引导默认数据源，并以原桶名登记已有文件区。新增目录数据源前应先挂载并创建根目录；不要给两个数据源配置重叠目录，也不要用不同端点别名重复注册同一 MinIO 服务。跨源移动不是分布式事务：先确认目标写完，再删除源；迁移期间请暂停外部进程对同一对象的写入。

### 文件区副本与复制任务 Schema 升级

已有达梦部署以 `validate` 启动前，须先在独立测试 Schema 验证并补齐以下两张表和索引，即使未配置任何文件区副本。新建 Schema 由 Hibernate 创建；不需要为已有文件区补写副本或任务行。

```sql
CREATE TABLE storage_zone_replica (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    zone_id VARCHAR(128) NOT NULL,
    replica_datasource_id VARCHAR(64) NOT NULL,
    replica_physical_name VARCHAR(255) NOT NULL,
    sync_mode VARCHAR(16) NOT NULL,
    priority INT DEFAULT 100 NOT NULL,
    enabled BIT DEFAULT 1 NOT NULL,
    recovery_incomplete BIT DEFAULT 0 NOT NULL,
    last_synced_at BIGINT,
    last_verified_at BIGINT,
    last_error VARCHAR(500),
    create_time BIGINT,
    update_time BIGINT,
    CONSTRAINT uk_zone_replica_ds UNIQUE (zone_id, replica_datasource_id)
);

CREATE INDEX idx_zone_replica_zone ON storage_zone_replica (zone_id, enabled, priority);

CREATE TABLE storage_replication_task (
    id VARCHAR(64) NOT NULL PRIMARY KEY,
    zone_id VARCHAR(128) NOT NULL,
    replica_id VARCHAR(64) NOT NULL,
    operation VARCHAR(16) NOT NULL,
    object_key VARCHAR(1000) NOT NULL,
    target_key VARCHAR(1000),
    expected_size BIGINT,
    expected_sha256 VARCHAR(64),
    status VARCHAR(16) NOT NULL,
    retry_count INT DEFAULT 0 NOT NULL,
    max_retries INT DEFAULT 8 NOT NULL,
    next_retry_at BIGINT,
    last_error VARCHAR(500),
    create_time BIGINT,
    update_time BIGINT
);

CREATE INDEX idx_repl_task_dispatch ON storage_replication_task (status, next_retry_at, create_time);
CREATE INDEX idx_repl_task_zone_key ON storage_replication_task (zone_id, object_key, status);
CREATE INDEX idx_repl_task_replica ON storage_replication_task (replica_id, status);
```

两个 `id` 都是应用生成的 UUID 字符串，不是 `IDENTITY`。`sync_mode`、`operation` 和 `status` 按枚举名称存储。启用标志使用 DM8 `BIT DEFAULT 1`；`recovery_incomplete` 使用 `BIT DEFAULT 0`，用于在进程重启后保留主盘尚未完成回迁的状态。其余默认值用整数常量。

`idx_repl_task_zone_key` 的声明长度合计为 1,144；`VARCHAR` 按字节计长时，键值最多 1,144 字节（未计索引记录开销）。历史实例若启用按字符计长，需按字符集估算实际字节数，例如 UTF-8 每字符最多 4 字节。用 `SELECT SF_GET_PAGE_SIZE();` 和 `SELECT PARA_VALUE FROM V$DM_INI WHERE PARA_NAME = 'MAX_SEC_INDEX_SIZE';` 检查目标实例的页大小及二级索引记录上限，参见 [DM8 系统管理员手册](https://en.dameng.com/upload/file/20251201/DM8%20System%20Administrator%20Manual.pdf)。推荐使用 32 KiB 页的测试实例验证建表、建索引及接近列上限的多字节对象键写入；不要只根据 `ddl-auto=validate` 判断索引兼容性，也不要为绕过索引长度错误截断对象键。

## 迁移 SQLite 数据

迁移工具要求目标 Schema 已存在表结构。默认目标表必须为空；如果是专用迁移 Schema，可显式开启清空目标表。

```powershell
$env:ENV_FILE = "dm"
$env:DM_URL = "jdbc:dm://127.0.0.1:5236"
$env:DM_USERNAME = "FILE_MANAGER_TEST"
$env:DM_PASSWORD = "replace-me"
$env:DM_DDL_AUTO = "validate"

java -jar server/target/file-manager-server-2.0-beta-build162.jar `
  --app.database-migration.enabled=true `
  --app.database-migration.sqlite-url=jdbc:sqlite:./data/file-manager.db `
  --app.database-migration.truncate-target=true `
  --app.database-migration.batch-size=500
```

迁移工具会按外键依赖顺序复制表数据，只对需要保留达梦自增列值的表使用 `SET IDENTITY_INSERT`，并在每张表完成后核对源端和目标端行数。

对于源库已有的本地存储元数据，工具先迁移 `storage_bucket`（桶元数据），再迁移 `storage_object`（对象索引、加密元数据与回收站状态）。数据源、文件区与复制状态按 `storage_datasource` → `storage_zone` → `storage_zone_replica` → `storage_replication_task` 的顺序迁移；替换模式按反向顺序清理。源库存在新表时目标 Schema 须预先创建对应表；旧源库没有新表时工具跳过。该工具只迁移数据库记录，不迁移 Raw 文件或 `storage.local.root-dir` 下的加密文件。

## 达梦集成测试

测试会执行 `create-drop`，只能连接专用测试 Schema。

```powershell
$env:DM_TEST_ENABLED = "true"
$env:DM_TEST_URL = "jdbc:dm://127.0.0.1:5236"
$env:DM_TEST_USERNAME = "FILE_MANAGER_TEST"
$env:DM_TEST_PASSWORD = "replace-me"
$env:DM_TEST_DDL_AUTO = "create-drop"
mvn -Pdm -pl server -am "-Dtest=DamengJpaCompatibilityTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

集成测试覆盖达梦连接、IDENTITY 主键、Boolean、LocalDateTime 和 CLOB 字段，以及回收站查询、blob 引用计数、存储数据源和文件区的表结构及索引。复制相关用例另检查两张新表、唯一键、四个二级索引、数据库默认值和接近 1,000 字节上限的 UTF-8 对象键读写。

## 与独立存储 Agent 一同部署

达梦环境请保持主服务运行，并在同一主机、以同一服务账户分别部署 Server JAR 与 Agent JAR。启用 `storage.control.enabled`，并让 `agent.control-token-file` 指向主服务的 `storage.control.token-file`（手动启动 JAR 且未指定时沿用）。发现文件和本机控制端口只供这两个进程使用，不应通过控制台或反向代理对外暴露。Agent 仅支持在线管理，不直接连接达梦，也不提供 SQLite 离线维护方式。

手动启动时两个进程均设置 `ENV_FILE=dm`。若用 [Linux 安装脚本](docs/deployment.md#5-linux-安装脚本与-ssh-部署)，同机管理选 `--mode control`，以 `--user` 指定主服务账户；发现文件不在安装目录的 `data/local-control.token` 时，必须通过 `--control-token-file` 显式指定实际路径。脚本以生成的 `config/agent.yml` 指定 Agent 设置，不依赖 `ENV_FILE=dm`。远端 `data` 模式与达梦连接配置无关，参见[远端数据面](REMOTE-AGENT-DATA-PLANE.md)。

## 分布式容灾 E2E

Server Maven 集成测试和 [Windows 控制台双 JAR 回归](console-win/README.md#真实-agent-端到端回归)使用隔离 SQLite 验证复制、故障切备及回迁，不替代上述达梦集成测试。

## 上线检查

计划更换主盘或迁移主盘数据前，先停止定时对账与复制 Worker，再从副本执行经校验的回迁；确认主盘内容完整后才恢复调度，避免将手工创建的空物理区当作权威数据源。多进程共享元数据时只运行一个复制协调器；SQLite 主服务不支持多进程共享写入。存储复制不等于历史备份，须另行保留可恢复的备份。

- 对比 SQLite 与达梦所有业务表行数。
- 验证管理员和普通用户登录、角色权限、桶权限。
- 验证分享、消息、审计日志、归档下载和工作台数据。
- 验证达梦备份恢复流程和数据库账号最小权限。
- 正式切换前备份 `data/file-manager.db`，保留 SQLite 回滚方案。
