package com.lan4jn.file.control;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.lan4jn.file.entity.StorageReplicationTaskEntity.Status;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** The same input rules apply before Agent forwarding and on the local listener. */
public final class ReplicationControlParameters {
    private static final Set<String> TASK_QUERY_NAMES = Set.of("status", "page", "size");
    private static final String EXPECTED_DATASOURCE = "expectedDatasourceId";
    private static final String EXPECTED_PHYSICAL_NAME = "expectedPhysicalName";
    private static final Set<String> RECOVERY_QUERY_NAMES = Set.of(EXPECTED_DATASOURCE, EXPECTED_PHYSICAL_NAME);

    private ReplicationControlParameters() {
    }

    public static ObjectMapper requestMapper(ObjectMapper json) {
        ObjectMapper strict = json.copy()
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS,
                        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
        strict.coercionConfigFor(LogicalType.Integer).setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail);
        strict.coercionConfigFor(LogicalType.Boolean).setCoercion(CoercionInputShape.String, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.EmptyString, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail);
        strict.coercionConfigFor(LogicalType.Textual).setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
        return strict;
    }

    public static TaskQuery taskQuery(String rawQuery) {
        Map<String, String> query = readQuery(rawQuery, TASK_QUERY_NAMES);
        String filter = query.getOrDefault("status", "");
        Status status = null;
        if (!filter.isEmpty()) {
            try {
                status = Status.valueOf(filter);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("无效的复制任务状态");
            }
        }
        int page = number(query.getOrDefault("page", "0"));
        int size = number(query.getOrDefault("size", "20"));
        if (size < 1 || size > 100) {
            throw new IllegalArgumentException("复制任务分页大小必须在 1 到 100 之间");
        }
        if ((long) page * size > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("复制任务分页偏移过大");
        }
        return new TaskQuery(status, page, size);
    }

    public static RecoveryTarget recoveryTarget(String rawQuery) {
        Map<String, String> query = readQuery(rawQuery, RECOVERY_QUERY_NAMES);
        String datasourceId = query.get(EXPECTED_DATASOURCE);
        String physicalName = query.get(EXPECTED_PHYSICAL_NAME);
        if (!query.isEmpty() && (!validExpectedValue(datasourceId, 64) || !validExpectedValue(physicalName, 255))) {
            throw new IllegalArgumentException("回迁预期数据源 ID 和物理区名称必须同时有效");
        }
        return new RecoveryTarget(datasourceId, physicalName);
    }

    private static boolean validExpectedValue(String value, int limit) {
        return value != null && !value.isBlank() && value.length() <= limit && value.equals(value.strip());
    }

    private static Map<String, String> readQuery(String rawQuery, Set<String> allowed) {
        Map<String, String> query = new HashMap<>();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            for (String part : rawQuery.split("&", -1)) {
                int separator = part.indexOf('=');
                if (separator < 0) {
                    throw new IllegalArgumentException("无效的查询参数");
                }
                String name = URLDecoder.decode(part.substring(0, separator), StandardCharsets.UTF_8);
                if (!allowed.contains(name) || query.putIfAbsent(name,
                        URLDecoder.decode(part.substring(separator + 1), StandardCharsets.UTF_8)) != null) {
                    throw new IllegalArgumentException("无效或重复的查询参数");
                }
            }
        }
        return query;
    }

    private static int number(String value) {
        if (value.length() <= 10 && value.matches("[0-9]+")) {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException ignored) {
                // Out of integer range.
            }
        }
        throw new IllegalArgumentException("无效的复制任务分页参数");
    }

    public record TaskQuery(Status status, int page, int size) {
    }

    public record RecoveryTarget(String datasourceId, String physicalName) {
    }
}
