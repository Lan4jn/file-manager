using System.Collections.Generic;

namespace FileManagerStorageConsole
{
    // 属性名和类型对应 Agent 的 JSON；编辑输入由 payload 层单独定义。
    public sealed class AgentInfo
    {
        public string version { get; set; }
        public string hostName { get; set; }
        public string osName { get; set; }
        public string osArch { get; set; }
        public string controlMode { get; set; }
        public bool mainServerOnline { get; set; }
        public long? mainServerPid { get; set; }
        public bool tlsEnabled { get; set; }
        public string certSha256 { get; set; }
    }

    public sealed class StorageHealth
    {
        public string providerType { get; set; }
        public bool healthy { get; set; }
        public bool encryptionEnabled { get; set; }
        public string activeKeyId { get; set; }
        public long? usableSpaceBytes { get; set; }
        public long? totalSpaceBytes { get; set; }
        public long? minFreeSpaceBytes { get; set; }
        public bool supportsTrash { get; set; }
        public long trashItemCount { get; set; }
        public long trashPlainSizeBytes { get; set; }
        public long trashStoredSizeBytes { get; set; }
        public long stagingFileCount { get; set; }
        public long stagingTotalBytes { get; set; }
        public string message { get; set; }
        public DatasourceHealth[] datasources { get; set; }
    }

    public sealed class DatasourceHealth
    {
        public string id { get; set; }
        public string name { get; set; }
        public string type { get; set; }
        public bool enabled { get; set; }
        public bool readOnly { get; set; }
        public bool defaultSource { get; set; }
        public bool healthy { get; set; }
        public bool encryptionEnabled { get; set; }
        public long? usableSpaceBytes { get; set; }
        public long? totalSpaceBytes { get; set; }
        public long zoneCount { get; set; }
        public string message { get; set; }
    }

    public sealed class DirectoryBrowse
    {
        public string currentPath { get; set; }
        public string parentPath { get; set; }
        public string[] roots { get; set; }
        public DirectoryEntry[] entries { get; set; }
    }

    public sealed class DirectoryEntry
    {
        public string name { get; set; }
        public string path { get; set; }
        public bool readable { get; set; }
        public bool writable { get; set; }
        public bool hidden { get; set; }
    }

    public sealed class StorageDatasource
    {
        public string id { get; set; }
        public string name { get; set; }
        public string type { get; set; }
        public bool readOnly { get; set; }
        public bool enabled { get; set; }
        public bool defaultSource { get; set; }
        public string description { get; set; }
        public long? createTime { get; set; }
        public long? updateTime { get; set; }
        public long zoneCount { get; set; }
        public bool healthy { get; set; }
        public long? usableSpaceBytes { get; set; }
        public long? totalSpaceBytes { get; set; }
        public string healthMessage { get; set; }
        public Dictionary<string, object> config { get; set; }
    }

    public sealed class DatasourceProbe
    {
        public string providerType { get; set; }
        public bool healthy { get; set; }
        public bool encryptionEnabled { get; set; }
        public string message { get; set; }
        public long? usableSpaceBytes { get; set; }
        public long? totalSpaceBytes { get; set; }
        public long stagingFileCount { get; set; }
        public long stagingTotalBytes { get; set; }
    }

    public sealed class ScannedZone
    {
        public string physicalName { get; set; }
        public bool alreadyImported { get; set; }
        public string existingZoneId { get; set; }
        public string suggestedName { get; set; }
    }

    public sealed class StorageZone
    {
        public string zoneId { get; set; }
        public string name { get; set; }
        public string displayName { get; set; }
        public string physicalName { get; set; }
        public string datasourceId { get; set; }
        public string datasourceName { get; set; }
        public string datasourceType { get; set; }
        public bool readOnly { get; set; }
        public string description { get; set; }
        public string creationDate { get; set; }
        public long? objectCount { get; set; }
        public long? totalSize { get; set; }
        public bool? compatible { get; set; }
        public string statsStatus { get; set; }
        public string statsErrorMessage { get; set; }
        public string statsUpdatedAt { get; set; }
    }

    public sealed class AgentReplicationOverview
    {
        public long replicaCount { get; set; }
        public long pendingTaskCount { get; set; }
        public long deadTaskCount { get; set; }
    }

    public sealed class AgentReplica
    {
        public string id { get; set; }
        public string zoneId { get; set; }
        public string replicaDatasourceId { get; set; }
        public string replicaDatasourceName { get; set; }
        public string replicaDatasourceType { get; set; }
        public string replicaPhysicalName { get; set; }
        public string syncMode { get; set; }
        public int priority { get; set; }
        public bool enabled { get; set; }
        public long? lastSyncedAt { get; set; }
        public long? lastVerifiedAt { get; set; }
        public string lastError { get; set; }
        public long? createTime { get; set; }
        public long? updateTime { get; set; }
    }

    public sealed class AgentReplicationTaskPage
    {
        public AgentReplicationTask[] items { get; set; }
        public long total { get; set; }
        public int page { get; set; }
        public int size { get; set; }
        public int totalPages { get; set; }
    }

    public sealed class AgentReplicationTask
    {
        public string id { get; set; }
        public string zoneId { get; set; }
        public string replicaId { get; set; }
        public string operation { get; set; }
        public string objectKey { get; set; }
        public string targetKey { get; set; }
        public long? expectedSize { get; set; }
        public string expectedSha256 { get; set; }
        public string status { get; set; }
        public int retryCount { get; set; }
        public int maxRetries { get; set; }
        public long? nextRetryAt { get; set; }
        public string lastError { get; set; }
        public long? createTime { get; set; }
        public long? updateTime { get; set; }
    }

    public sealed class AgentRetryDeadReport
    {
        public int retriedCount { get; set; }
    }

    public sealed class AgentReconcileReport
    {
        public string zoneId { get; set; }
        public int checkedReplicaCount { get; set; }
        public long comparedObjectCount { get; set; }
        public long repairTasksQueued { get; set; }
        public long deleteTasksQueued { get; set; }
        public AgentReconcileFailure[] failures { get; set; }
    }

    public sealed class AgentReconcileFailure
    {
        public string replicaId { get; set; }
        public string objectKey { get; set; }
        public string message { get; set; }
    }

    public sealed class AgentRecoveryReport
    {
        public string zoneId { get; set; }
        public string replicaId { get; set; }
        public long successCount { get; set; }
        public long skippedCount { get; set; }
        public long bytesCopied { get; set; }
        public AgentRecoveryFailure[] failures { get; set; }
    }

    public sealed class AgentRecoveryFailure
    {
        public string objectKey { get; set; }
        public string message { get; set; }
    }
}
