package com.lan4jn.file.tools;

import com.lan4jn.file.storage.MinioStorageProvider;
import com.lan4jn.file.storage.ObjectStorageProvider;
import com.lan4jn.file.storage.StorageProperties;
import com.lan4jn.file.storage.local.LocalEncryptedStorageProvider;
import com.lan4jn.file.storage.routing.ZoneRoutingStorageProvider;
import io.minio.MinioClient;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@ConditionalOnProperty(prefix = "app.storage-migration", name = "enabled", havingValue = "true")
public final class StorageMigrationRunner implements ApplicationRunner {
    private static final Logger LOG = LogManager.getLogger(StorageMigrationRunner.class);
    private static final String PREFIX = "app.storage-migration.";
    private static final String SOURCE_PREFIX = PREFIX + "source-minio.";

    private final ObjectStorageProvider target;
    private final StorageProperties storage;
    private final Environment environment;

    @Autowired
    public StorageMigrationRunner(ObjectStorageProvider target, StorageProperties storage, Environment environment,
                                  ObjectProvider<LocalEncryptedStorageProvider> legacyTarget) {
        this(target instanceof ZoneRoutingStorageProvider && "local".equalsIgnoreCase(storage.getType())
                ? legacyTarget.getIfAvailable() : target, storage, environment);
    }

    public StorageMigrationRunner(ObjectStorageProvider target, StorageProperties storage, Environment environment) {
        this.target = target;
        this.storage = storage;
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (target == null || !"local".equals(target.providerType())) {
            throw new IllegalStateException("MinIO 存储迁移要求当前存储类型为 storage.type=local");
        }
        if (!storage.getLocal().getEncryption().isEnabled()) {
            throw new IllegalStateException("MinIO 存储迁移要求 storage.local.encryption.enabled=true");
        }
        MigrationOptions options = options();
        MinioStorageProvider source = buildSource();
        String mode = options.dryRun() ? "预演（不写入）" : "正式迁移";
        LOG.info("开始 MinIO → 本地加密存储迁移：模式={}，桶={}，复制后校验={}，跳过已有={}",
                mode, options.includeBuckets().isEmpty() ? "全部" : options.includeBuckets().stream()
                        .map(StorageMigrationRunner::logName).toList(),
                options.verifyAfterCopy(), options.skipExisting());
        if (!options.dryRun()) {
            LOG.warn("正式迁移期间请暂停对目标存储的其他写入；若需修复已存在或中断的对象，请定向重跑并设置 skip-existing=false");
        }

        MigrationReport report = MinioToLocalStorageMigration.migrate(source, target, options);
        for (MigrationReport.Failure failure : report.failures()) {
            LOG.warn("存储迁移失败：桶={}，键={}，原因={}", logName(failure.bucket()), logName(failure.key()), failure.reason());
        }
        LOG.info("存储迁移结束：模式={}，扫描桶={}，新增桶={}，已复制={}（{} 字节），计划复制={}（{} 字节），已跳过={}，失败={}",
                mode, report.bucketsScanned(), report.bucketsCreated(), report.copied(), report.copiedBytes(),
                report.plannedCopies(), report.plannedBytes(), report.skipped(), report.failures().size());
    }

    MigrationOptions options() {
        List<String> buckets = Binder.get(environment).bind(PREFIX + "include-buckets", Bindable.listOf(String.class))
                .orElseGet(List::of);
        return new MigrationOptions(environment.getProperty(PREFIX + "dry-run", Boolean.class, true),
                environment.getProperty(PREFIX + "skip-existing", Boolean.class, true),
                environment.getProperty(PREFIX + "verify-after-copy", Boolean.class, true), buckets);
    }

    private MinioStorageProvider buildSource() {
        String endpoint = requiredSourceProperty("endpoint");
        String accessKey = requiredSourceProperty("access-key");
        String secretKey = requiredSourceProperty("secret-key");
        try {
            return MinioStorageProvider.wrap(MinioClient.builder().endpoint(endpoint)
                    .credentials(accessKey, secretKey).build());
        } catch (RuntimeException failure) {
            throw new IllegalStateException("MinIO 源配置无效，请检查 " + SOURCE_PREFIX + " 下的端点和凭据设置");
        }
    }

    private static String logName(String value) {
        return value == null ? "—" : value.replaceAll("\\R|\\p{Cntrl}", "?");
    }

    private String requiredSourceProperty(String name) {
        String key = SOURCE_PREFIX + name;
        String value = environment.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("启用存储迁移时必须配置 " + key);
        }
        return value;
    }
}
