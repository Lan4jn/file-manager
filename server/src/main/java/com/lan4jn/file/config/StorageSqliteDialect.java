package com.lan4jn.file.config;

import org.hibernate.boot.Metadata;
import org.hibernate.boot.model.relational.SqlStringGenerationContext;
import org.hibernate.community.dialect.SQLiteDialect;
import org.hibernate.dialect.unique.AlterTableUniqueDelegate;
import org.hibernate.dialect.unique.UniqueDelegate;
import org.hibernate.mapping.Column;
import org.hibernate.mapping.UniqueKey;

import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

public class StorageSqliteDialect extends SQLiteDialect {

    private static final Map<String, String> STORAGE_KEY_TABLES = Map.of(
            "uk_storage_object_bucket_key", "storage_object",
            "uk_storage_datasource_name", "storage_datasource",
            "uk_storage_zone_ds_physical", "storage_zone",
            "uk_storage_zone_ds_name", "storage_zone",
            "uk_zone_replica_ds", "storage_zone_replica");

    private final UniqueDelegate defaultUniqueDelegate = super.getUniqueDelegate();
    private final UniqueDelegate storageUniqueDelegate = new AlterTableUniqueDelegate(this) {
        @Override
        public String getColumnDefinitionUniquenessFragment(Column column, SqlStringGenerationContext context) {
            return defaultUniqueDelegate.getColumnDefinitionUniquenessFragment(column, context);
        }

        @Override
        public String getAlterTableToAddUniqueKeyCommand(UniqueKey key, Metadata metadata,
                                                         SqlStringGenerationContext context) {
            if (!isStorageKey(key)) {
                return defaultUniqueDelegate.getAlterTableToAddUniqueKeyCommand(key, metadata, context);
            }
            // SQLite does not support ALTER TABLE ADD CONSTRAINT; a unique index enforces the same key.
            String columns = key.getColumns().stream()
                    .map(column -> column.getQuotedName(dialect))
                    .collect(Collectors.joining(", "));
            return "create unique index if not exists " + key.getName().toLowerCase(Locale.ROOT) + " on "
                    + key.getTable().getQuotedName(dialect) + " (" + columns + ")";
        }

        @Override
        public String getAlterTableToDropUniqueKeyCommand(UniqueKey key, Metadata metadata,
                                                          SqlStringGenerationContext context) {
            // Do not remove the index on Hibernate schema update; dropping the table already removes it.
            return isStorageKey(key) ? "" : defaultUniqueDelegate.getAlterTableToDropUniqueKeyCommand(
                    key, metadata, context);
        }
    };

    @Override
    public UniqueDelegate getUniqueDelegate() {
        return storageUniqueDelegate;
    }

    private static boolean isStorageKey(UniqueKey key) {
        String name = key.getName();
        return name != null && key.getTable().getName().equals(STORAGE_KEY_TABLES.get(name.toLowerCase(Locale.ROOT)));
    }
}
