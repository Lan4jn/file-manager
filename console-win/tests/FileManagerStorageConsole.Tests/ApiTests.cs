using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace FileManagerStorageConsole.Tests
{
    internal static class ApiTests
    {
        private const string Token = "desktop-test!{=token";
        private const string InfoJson = "{\"version\":\"2.0-beta\",\"hostName\":\"存储主机\",\"osName\":\"Linux\",\"osArch\":\"amd64\",\"controlMode\":\"offline\",\"mainServerOnline\":false,\"mainServerPid\":null,\"tlsEnabled\":false,\"certSha256\":null}";
        private const string SourceJson = "{\"id\":\"源 A\",\"name\":\"共享存储\",\"type\":\"FS\",\"readOnly\":false,\"enabled\":true,\"defaultSource\":true,\"description\":\"数据源\",\"createTime\":1750000000000,\"updateTime\":null,\"zoneCount\":2,\"healthy\":true,\"usableSpaceBytes\":null,\"totalSpaceBytes\":5000000000,\"healthMessage\":\"可用\",\"config\":{\"rootDir\":\"/srv/文件\",\"minFreeSpaceBytes\":4294967296}}";
        private const string ZoneJson = "{\"name\":\"z-1\",\"zoneId\":\"z-1\",\"displayName\":\"归档\",\"physicalName\":\"archive\",\"datasourceId\":\"源 A\",\"datasourceName\":\"共享存储\",\"datasourceType\":\"FS\",\"readOnly\":true,\"description\":null,\"creationDate\":\"2026-01-02T03:04:05\",\"objectCount\":null,\"totalSize\":42,\"compatible\":true,\"statsStatus\":\"FRESH\",\"statsErrorMessage\":null,\"statsUpdatedAt\":\"2026-01-03T01:02:03\"}";
        private const string BrowseRootsJson = "{\"currentPath\":null,\"parentPath\":null,\"roots\":[\"/srv\"],\"entries\":[{\"name\":\"srv\",\"path\":\"/srv\",\"readable\":true,\"writable\":false,\"hidden\":false}]}";

        internal static void Run(Action<string, Action> test)
        {
            test("Agent API — 16 个方法/路径组合、Bearer、UTF-8 JSON 和 wire 模型", Contract);
            test("Agent API — PUT 仅更新文件区元数据，路径保留原始 ID", ZoneUpdateContract);
            test("Agent API — offline 状态仍可通过 /ping 读到完整身份", OfflinePing);
            test("Agent API — 非回环 HTTP 发出 Bearer 请求且不验证证书", NonLoopbackHttp);
            test("Agent API — 容灾概览及副本 CRUD，保留完整 wire 字段", ReplicaContract);
            test("Agent API — 任务查询默认分页、URL 编码与死信重试", ReplicationTaskContract);
            test("Agent API — 对账与恢复报告、失败详情及恢复请求", RecoveryContract);
            test("Agent API — 条件恢复编码配对查询，保留原 JSON 并透传冲突", ConditionalRecoveryContract);
            test("Agent API — 副本删除拒绝非布尔 deleted=true", InvalidReplicaDeleteConfirmation);
            test("Agent API — 容灾路径 ID 与恢复请求不接受非法路径段", InvalidReplicationRouteIds);
            test("Agent API — 容灾对账与恢复支持调用端取消", CancelReplicationOperations);
            test("Agent API — 200 也必须返回有效的阶段二 Info", InvalidInfo);
            test("Agent API — 删除只有布尔 ok=true 才成功", InvalidDeleteConfirmation);
            test("Agent API — 独立 Agent 离线时的管理 503 有明确提示，不掩盖其他 503", OfflineManagement);
            test("Agent API — 401/409 保留 HTTP 状态与中文消息，无 Cookie 或认证重试", AgentErrors);
            test("Agent API — 302 不跟随，系统代理不参与", NoRedirectOrProxy);
            test("Agent API — 原样编码非 NFC ID、空格与加号", NonNormalizedId);
            test("Agent API — 保留 Java 允许的三个非断行空格 ID", NonBreakingSpaceIds);
            test("Agent API — 拒绝无效或可注入的路径 ID", InvalidRouteIds);
            test("Agent API — Dispose 取消在途请求并阻止后续调用", Disposal);
        }

        private static void NonLoopbackHttp()
        {
            var address = Dns.GetHostAddresses(Dns.GetHostName()).FirstOrDefault(ip =>
                ip.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(ip));
            if (address == null) throw new InvalidOperationException("非回环 HTTP 测试需要本机具有非回环 IPv4 地址。");

            // 仅绑定本机网卡的临时端口，不注册 HTTP.sys URL，也不使用真实 Token。
            var listener = new TcpListener(address, 0);
            listener.Start();
            try
            {
                var pin = new CertificatePinValidator(BitConverter.ToString(new byte[32]).Replace('-', ':'),
                    _ => throw new InvalidOperationException("HTTP 不应询问证书信任。"));
                using (var client = new AgentApiClient($"http://{listener.LocalEndpoint}", Token, pin))
                {
                    var server = Task.Run(() => ServeNonLoopbackHttp(listener));
                    try
                    {
                        var info = Await(client.InfoAsync());
                        Equal("存储主机", info.hostName);
                        Equal(false, info.tlsEnabled);
                        Equal(null, pin.ObservedFingerprint);
                    }
                    finally
                    {
                        listener.Stop();
                        Await(server);
                    }
                }
            }
            finally { listener.Stop(); }
        }

        private static void ServeNonLoopbackHttp(TcpListener listener)
        {
            using (var socket = listener.AcceptTcpClient())
            using (var stream = socket.GetStream())
            using (var reader = new StreamReader(stream, Encoding.ASCII))
            {
                stream.ReadTimeout = stream.WriteTimeout = 5000;
                Equal("GET /agent/api/info HTTP/1.1", reader.ReadLine());
                string authorization = null;
                for (string header; !string.IsNullOrEmpty(header = reader.ReadLine());)
                    if (header.StartsWith("Authorization:", StringComparison.OrdinalIgnoreCase))
                        authorization = header.Substring("Authorization:".Length).Trim();
                Equal("Bearer " + Token, authorization);
                byte[] body = Encoding.UTF8.GetBytes(InfoJson);
                byte[] headers = Encoding.ASCII.GetBytes("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\n" +
                    "Content-Length: " + body.Length + "\r\nConnection: close\r\n\r\n");
                stream.Write(headers, 0, headers.Length);
                stream.Write(body, 0, body.Length);
            }
        }

        private static void Contract()
        {
            const string id = "源 A";
            const string sourceRoute = "/datasources/%E6%BA%90%20A";
            const string path = @"C:\目录 &+#%?";
            var sourcePayload = new { name = "共享存储", type = "FS", description = "数据源", readOnly = false,
                config = new { rootDir = "/srv/文件", minFreeSpaceBytes = 4294967296L } };
            const string sourceRequest = "{\"name\":\"共享存储\",\"type\":\"FS\",\"description\":\"数据源\",\"readOnly\":false,\"config\":{\"rootDir\":\"/srv/文件\",\"minFreeSpaceBytes\":4294967296}}";
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                var info = server.Exchange("GET", "/info", InfoJson, () => Await(client.InfoAsync()));
                Equal("存储主机", info.hostName);
                Equal("amd64", info.osArch);
                Equal("offline", info.controlMode);
                Equal(false, info.mainServerOnline);
                Equal(null, info.mainServerPid);

                const string healthJson = "{\"providerType\":\"ROUTED\",\"healthy\":true,\"encryptionEnabled\":false,\"activeKeyId\":null,\"usableSpaceBytes\":5000000000,\"totalSpaceBytes\":6000000000,\"minFreeSpaceBytes\":null,\"supportsTrash\":true,\"trashItemCount\":3,\"trashPlainSizeBytes\":100,\"trashStoredSizeBytes\":120,\"stagingFileCount\":4,\"stagingTotalBytes\":300,\"message\":\"正常\",\"datasources\":[{\"id\":\"源 A\",\"name\":\"共享存储\",\"type\":\"FS\",\"enabled\":true,\"readOnly\":false,\"defaultSource\":true,\"healthy\":true,\"encryptionEnabled\":false,\"usableSpaceBytes\":null,\"totalSpaceBytes\":6000000000,\"zoneCount\":2,\"message\":\"正常\"}]}";
                var health = server.Exchange("GET", "/health", healthJson, () => Await(client.HealthAsync()));
                Equal(5000000000L, health.usableSpaceBytes);
                Equal(true, health.supportsTrash);
                Equal(4L, health.stagingFileCount);
                Equal("共享存储", health.datasources[0].name);
                Equal(null, health.datasources[0].usableSpaceBytes);

                var roots = server.Exchange("GET", "/fs/browse", BrowseRootsJson, () => Await(client.BrowseAsync()));
                Equal(null, roots.currentPath);
                Equal("/srv", roots.roots[0]);
                Equal(true, roots.entries[0].readable);
                Equal(false, roots.entries[0].writable);
                const string directoryJson = "{\"currentPath\":\"C:\\\\目录 &+#%?\",\"parentPath\":\"C:\\\\\",\"roots\":[\"C:\\\\\"],\"entries\":[{\"name\":\".子目录\",\"path\":\"C:\\\\目录 &+#%?\\\\.子目录\",\"readable\":true,\"writable\":true,\"hidden\":true}]}";
                var directory = server.Exchange("GET", "/fs/browse?path=C%3A%5C%E7%9B%AE%E5%BD%95%20%26%2B%23%25%3F",
                    directoryJson, () => Await(client.BrowseAsync(path)),
                    check: request => Equal(path, Uri.UnescapeDataString(request.RawUrl.Substring("/agent/api/fs/browse?path=".Length))));
                Equal(path, directory.currentPath);
                Equal(@"C:\", directory.parentPath);
                Equal(true, directory.entries[0].hidden);

                var sources = server.Exchange("GET", "/datasources", "[" + SourceJson + "]", () => Await(client.ListDatasourcesAsync()));
                Equal(1, sources.Length);
                Equal(id, sources[0].id);
                var source = server.Exchange("GET", sourceRoute, SourceJson, () => Await(client.GetDatasourceAsync(id)));
                Equal(1750000000000L, source.createTime);
                Equal(null, source.updateTime);
                Equal(5000000000L, source.totalSpaceBytes);
                Equal(null, source.usableSpaceBytes);
                Equal("/srv/文件", source.config["rootDir"]);
                Equal(4294967296L, Convert.ToInt64(source.config["minFreeSpaceBytes"], CultureInfo.InvariantCulture));
                var createdSource = server.Exchange("POST", "/datasources", SourceJson, () => Await(client.SaveDatasourceAsync(null, sourcePayload)), sourceRequest);
                Equal("共享存储", createdSource.name);
                var editedSource = server.Exchange("PUT", sourceRoute, SourceJson, () => Await(client.SaveDatasourceAsync(id, sourcePayload)), sourceRequest);
                Equal(id, editedSource.id);
                var probe = server.Exchange("POST", "/datasources/test",
                    "{\"providerType\":\"FS\",\"healthy\":false,\"encryptionEnabled\":false,\"message\":\"无访问权限\",\"usableSpaceBytes\":null,\"totalSpaceBytes\":5000000000,\"stagingFileCount\":0,\"stagingTotalBytes\":0}",
                    () => Await(client.TestDatasourceAsync(new { id })), "{\"id\":\"源 A\"}");
                Equal(false, probe.healthy);
                Equal("无访问权限", probe.message);
                Equal(5000000000L, probe.totalSpaceBytes);
                var toggled = server.Exchange("POST", sourceRoute + "/toggle", SourceJson.Replace("\"enabled\":true", "\"enabled\":false"),
                    () => Await(client.ToggleDatasourceAsync(id, false)), "{\"enabled\":false}");
                Equal(false, toggled.enabled);
                Equal(true, server.Exchange("POST", sourceRoute + "/default", SourceJson, () => Await(client.SetDefaultDatasourceAsync(id))).defaultSource);
                server.Exchange("DELETE", sourceRoute, "{\"ok\":true}", () => Await(client.DeleteDatasourceAsync(id)));

                var scanned = server.Exchange("GET", sourceRoute + "/scan-zones",
                    "[{\"physicalName\":\"archive\",\"alreadyImported\":false,\"existingZoneId\":null,\"suggestedName\":\"归档\"}]",
                    () => Await(client.ScanZonesAsync(id)));
                Equal("archive", scanned[0].physicalName);
                Equal(false, scanned[0].alreadyImported);
                Equal(null, scanned[0].existingZoneId);
                Equal("归档", scanned[0].suggestedName);
                var importPayload = new { items = new[] { new { physicalName = "archive", displayName = "归档", description = "", readOnly = true } } };
                var imported = server.Exchange("POST", sourceRoute + "/import-zones", "[" + ZoneJson + "]",
                    () => Await(client.ImportZonesAsync(id, importPayload)), "{\"items\":[{\"physicalName\":\"archive\",\"displayName\":\"归档\",\"description\":\"\",\"readOnly\":true}]}");
                Equal(1, imported.Length);
                Equal("z-1", imported[0].zoneId);
                Equal("归档", imported[0].displayName);
                Equal("z-1", server.Exchange("GET", "/zones", "[" + ZoneJson + "]", () => Await(client.ListZonesAsync()))[0].name);
                var zonePayload = new { datasourceId = id, name = "归档", physicalName = "archive", description = "", readOnly = true };
                var zone = server.Exchange("POST", "/zones", ZoneJson, () => Await(client.CreateZoneAsync(zonePayload)),
                    "{\"datasourceId\":\"源 A\",\"name\":\"归档\",\"physicalName\":\"archive\",\"description\":\"\",\"readOnly\":true}");
                Equal("共享存储", zone.datasourceName);
                Equal(true, zone.readOnly);
                Equal(null, zone.objectCount);
                Equal(42L, zone.totalSize);
                Equal("2026-01-02T03:04:05", zone.creationDate);
                server.Exchange("DELETE", "/zones/z-1?keepPhysicalData=true", "{\"ok\":true}", () => Await(client.DeleteZoneAsync("z-1", true)));
                server.Exchange("DELETE", "/zones/z-1?keepPhysicalData=false", "{\"ok\":true}", () => Await(client.DeleteZoneAsync("z-1", false)));
            }
        }

        private static void ZoneUpdateContract()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                var zone = server.Exchange("PUT", "/zones/%E5%8C%BA%20e%CC%81%2B", ZoneJson.Replace("归档", "新名称"),
                    () => Await(client.UpdateZoneAsync("区 e\u0301+", "新名称", "说明", true)),
                    "{\"name\":\"新名称\",\"description\":\"说明\",\"readOnly\":true}");
                Equal("新名称", zone.displayName);
                Equal("archive", zone.physicalName);
                Equal("源 A", zone.datasourceId);
                Equal(true, zone.readOnly);
                var missing = server.Exchange("PUT", "/zones/missing", "{\"error\":\"文件区不存在\"}",
                    () => Throws<AgentApiException>(() => Await(client.UpdateZoneAsync("missing", "新名称", null, false))),
                    "{\"name\":\"新名称\",\"description\":null,\"readOnly\":false}", status: 404);
                Equal(HttpStatusCode.NotFound, missing.StatusCode);
                Equal("文件区不存在", missing.Message);
                Throws<ArgumentException>(() => Await(client.UpdateZoneAsync("bad/id", "新名称", null, false)));
            }
        }

        private static void OfflinePing()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                var ping = server.Exchange("GET", "/ping", InfoJson, () => Await(client.PingAsync()));
                Equal("offline", ping.controlMode);
                Equal("存储主机", ping.hostName);
                Equal(false, ping.mainServerOnline);
                Equal(null, ping.mainServerPid);
            }
        }

        private const string ReplicaJson = "{\"id\":\"副本 +?\",\"zoneId\":\"区 A\",\"replicaDatasourceId\":\"源 R\",\"replicaDatasourceName\":\"远程存储\",\"replicaDatasourceType\":\"REMOTE_AGENT\",\"replicaPhysicalName\":\"归档\",\"syncMode\":\"ASYNC\",\"priority\":100,\"enabled\":true,\"lastSyncedAt\":1750000000000,\"lastVerifiedAt\":null,\"lastError\":\"错误\",\"createTime\":1740000000000,\"updateTime\":1750000000001}";
        private const string ReplicaRoute = "/zones/%E5%8C%BA%20A/replicas";
        private const string TaskRoute = "/zones/%E5%8C%BA%20A/replication-tasks";
        private const string ZoneRoute = "/zones/%E5%8C%BA%20A";

        private static void ReplicaContract()
        {
            const string payloadJson = "{\"replicaDatasourceId\":\"源 R\",\"replicaPhysicalName\":\"归档\",\"syncMode\":\"ASYNC\",\"priority\":100,\"enabled\":true}";
            const string itemRoute = ReplicaRoute + "/%E5%89%AF%E6%9C%AC%20%2B%3F";
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                var overview = server.Exchange("GET", "/replication/overview",
                    "{\"replicaCount\":3,\"pendingTaskCount\":5000000000,\"deadTaskCount\":2}", () => Await(client.GetReplicationOverviewAsync()));
                Equal(3L, overview.replicaCount);
                Equal(5000000000L, overview.pendingTaskCount);
                Equal(2L, overview.deadTaskCount);
                var replicas = server.Exchange("GET", ReplicaRoute, "[" + ReplicaJson + "]", () => Await(client.GetReplicasAsync("区 A")));
                Equal(1, replicas.Length);
                var replica = replicas[0];
                Equal("副本 +?", replica.id);
                Equal("区 A", replica.zoneId);
                Equal("源 R", replica.replicaDatasourceId);
                Equal("远程存储", replica.replicaDatasourceName);
                Equal("REMOTE_AGENT", replica.replicaDatasourceType);
                Equal("归档", replica.replicaPhysicalName);
                Equal("ASYNC", replica.syncMode);
                Equal(100, replica.priority);
                Equal(true, replica.enabled);
                Equal(1750000000000L, replica.lastSyncedAt);
                Equal(null, replica.lastVerifiedAt);
                Equal("错误", replica.lastError);
                Equal(1740000000000L, replica.createTime);
                Equal(1750000000001L, replica.updateTime);
                var payload = PayloadBuilder.BuildReplicaPayload("源 R", "归档", "ASYNC", 100, true);
                var created = server.Exchange("POST", ReplicaRoute, ReplicaJson,
                    () => Await(client.CreateReplicaAsync("区 A", payload)), payloadJson);
                Equal(replica.id, created.id);
                var editedPayload = PayloadBuilder.BuildReplicaPayload("源 R", "归档", "SYNC", 13, false);
                var updated = server.Exchange("PUT", itemRoute,
                    ReplicaJson.Replace("ASYNC", "SYNC").Replace("100,", "13,").Replace("true", "false"),
                    () => Await(client.UpdateReplicaAsync("区 A", replica.id, editedPayload)),
                    "{\"replicaDatasourceId\":\"源 R\",\"replicaPhysicalName\":\"归档\",\"syncMode\":\"SYNC\",\"priority\":13,\"enabled\":false}");
                Equal(13, updated.priority);
                Equal("SYNC", updated.syncMode);
                Equal(false, updated.enabled);
                server.Exchange("DELETE", itemRoute, "{\"deleted\":true}", () => Await(client.DeleteReplicaAsync("区 A", replica.id)));
            }
        }

        private static void ReplicationTaskContract()
        {
            const string taskJson = "{\"id\":\"任务 1\",\"zoneId\":\"区 A\",\"replicaId\":\"副本 +?\",\"operation\":\"REPAIR\",\"objectKey\":\"归档/文档\",\"targetKey\":null,\"expectedSize\":5000000000,\"expectedSha256\":\"abcdef\",\"status\":\"DEAD\",\"retryCount\":8,\"maxRetries\":9,\"nextRetryAt\":null,\"lastError\":\"超时\",\"createTime\":1740000000000,\"updateTime\":1750000000001}";
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                var initial = server.Exchange("GET", TaskRoute + "?status=&page=0&size=20", "{\"items\":[],\"total\":0,\"page\":0,\"size\":20,\"totalPages\":0}",
                    () => Await(client.GetReplicationTasksAsync("区 A")));
                Equal(0, initial.items.Length);
                Equal(0L, initial.total);
                Equal(0, initial.page);
                Equal(20, initial.size);
                Equal(0, initial.totalPages);
                var filtered = server.Exchange("GET", TaskRoute + "?status=DEAD&page=2&size=25",
                    "{\"items\":[" + taskJson + "],\"total\":51,\"page\":2,\"size\":25,\"totalPages\":3}", () => Await(client.GetReplicationTasksAsync("区 A", "DEAD", 2, 25)));
                Equal(51L, filtered.total);
                Equal(2, filtered.page);
                Equal(25, filtered.size);
                Equal(3, filtered.totalPages);
                var task = filtered.items[0];
                Equal("任务 1", task.id);
                Equal("区 A", task.zoneId);
                Equal("副本 +?", task.replicaId);
                Equal("REPAIR", task.operation);
                Equal("归档/文档", task.objectKey);
                Equal(null, task.targetKey);
                Equal(5000000000L, task.expectedSize);
                Equal("abcdef", task.expectedSha256);
                Equal("DEAD", task.status);
                Equal(8, task.retryCount);
                Equal(9, task.maxRetries);
                Equal(null, task.nextRetryAt);
                Equal("超时", task.lastError);
                Equal(1740000000000L, task.createTime);
                Equal(1750000000001L, task.updateTime);
                var error = server.Exchange("GET", TaskRoute + "?status=DEAD%26page%3D99&page=0&size=20", "{\"error\":\"状态无效\"}",
                    () => Throws<AgentApiException>(() => Await(client.GetReplicationTasksAsync("区 A", "DEAD&page=99"))), status: 400);
                Equal(HttpStatusCode.BadRequest, error.StatusCode);
                Equal("状态无效", error.Message);
                var retried = server.Exchange("POST", TaskRoute + "/retry-dead", "{\"retriedCount\":5}",
                    () => Await(client.RetryDeadReplicationTasksAsync("区 A")));
                Equal(5, retried.retriedCount);
            }
        }

        private static void RecoveryContract()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                var reconcile = server.Exchange("POST", ZoneRoute + "/reconcile",
                    "{\"zoneId\":\"区 A\",\"checkedReplicaCount\":2,\"comparedObjectCount\":5000000000,\"repairTasksQueued\":13,\"deleteTasksQueued\":3,\"failures\":[{\"replicaId\":\"副本 +?\",\"objectKey\":null,\"message\":\"对象不可读\"}]}",
                    () => Await(client.ReconcileZoneAsync("区 A")));
                Equal("区 A", reconcile.zoneId);
                Equal(2, reconcile.checkedReplicaCount);
                Equal(5000000000L, reconcile.comparedObjectCount);
                Equal(13L, reconcile.repairTasksQueued);
                Equal(3L, reconcile.deleteTasksQueued);
                Equal("副本 +?", reconcile.failures[0].replicaId);
                Equal(null, reconcile.failures[0].objectKey);
                Equal("对象不可读", reconcile.failures[0].message);
                foreach (bool verify in new[] { false, true })
                {
                    var recovery = server.Exchange("POST", ZoneRoute + "/recover",
                        "{\"zoneId\":\"区 A\",\"replicaId\":\"副本 +?\",\"successCount\":2,\"skippedCount\":1,\"bytesCopied\":5000000000,\"failures\":[{\"objectKey\":\"归档/文档\",\"message\":\"校验失败\"}]}",
                        () => Await(client.RecoverZoneAsync("区 A", "副本 +?", verify)),
                        "{\"replicaId\":\"副本 +?\",\"verifySha256\":" + (verify ? "true" : "false") + "}");
                    Equal("区 A", recovery.zoneId);
                    Equal("副本 +?", recovery.replicaId);
                    Equal(2L, recovery.successCount);
                    Equal(1L, recovery.skippedCount);
                    Equal(5000000000L, recovery.bytesCopied);
                    Equal("归档/文档", recovery.failures[0].objectKey);
                    Equal("校验失败", recovery.failures[0].message);
                }
            }
        }

        private static void ConditionalRecoveryContract()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                const string path = ZoneRoute + "/recover?expectedDatasourceId=%E6%BA%90%20R%2B%26" +
                    "&expectedPhysicalName=%E5%BD%92%E6%A1%A3%20%E7%94%B2%3D%E4%B9%99%23";
                const string payload = "{\"replicaId\":\"副本 +?\",\"verifySha256\":true}";
                var error = server.Exchange("POST", path, "{\"error\":\"副本配置已变更，请重新加载\"}",
                    () => Throws<AgentApiException>(() => Await(client.RecoverZoneAsync("区 A", "副本 +?", true,
                        expectedDatasourceId: "源 R+&", expectedPhysicalName: "归档 甲=乙#"))), payload, status: 409);
                Equal(HttpStatusCode.Conflict, error.StatusCode);
                Equal("副本配置已变更，请重新加载", error.Message);
                Throws<ArgumentException>(() => Await(client.RecoverZoneAsync("区 A", "副本 +?", true, "源 R+&", null)));
                Throws<ArgumentException>(() => Await(client.RecoverZoneAsync("区 A", "副本 +?", true, null, "归档 甲=乙#")));
                Equal(1, server.RequestCount);
            }
        }

        private static void InvalidReplicaDeleteConfirmation()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                foreach (string invalid in new[] { "", "{}", "{\"ok\":true}", "{\"deleted\":false}", "{\"deleted\":\"true\"}" })
                    server.Exchange("DELETE", "/zones/z-1/replicas/r-1", invalid,
                        () => Throws<InvalidOperationException>(() => Await(client.DeleteReplicaAsync("z-1", "r-1"))));
            }
        }

        private static void InvalidReplicationRouteIds()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                Throws<ArgumentException>(() => Await(client.GetReplicasAsync("../info")));
                Throws<ArgumentException>(() => Await(client.DeleteReplicaAsync("z-1", "..")));
                Throws<ArgumentException>(() => Await(client.GetReplicationTasksAsync("z/1")));
                Throws<ArgumentException>(() => Await(client.ReconcileZoneAsync("z/1")));
                Throws<ArgumentException>(() => Await(client.RecoverZoneAsync("z-1", "", false)));
                Equal(0, server.RequestCount);
            }
        }

        private static void CancelReplicationOperations()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                foreach (bool recover in new[] { false, true })
                using (var cancel = new CancellationTokenSource())
                {
                    var arrived = new TaskCompletionSource<bool>();
                    var release = new TaskCompletionSource<bool>();
                    server.Enqueue(async context =>
                    {
                        CheckRequest(context.Request, "POST", "/zones/z-1/" + (recover ? "recover" : "reconcile"),
                            recover ? "{\"replicaId\":\"r-1\",\"verifySha256\":false}" : null);
                        arrived.TrySetResult(true);
                        await release.Task.ConfigureAwait(false);
                        context.Response.Abort();
                    });
                    try
                    {
                        Task pending = recover ? (Task)client.RecoverZoneAsync("z-1", "r-1", false, cancel.Token)
                            : client.ReconcileZoneAsync("z-1", cancel.Token);
                        Await(arrived.Task);
                        cancel.Cancel();
                        Throws<OperationCanceledException>(() => Await(pending));
                    }
                    finally { release.TrySetResult(true); }
                }
                Equal(2, server.RequestCount);
            }
        }

        private static void InvalidInfo()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                foreach (string invalid in new[]
                {
                    "{}",
                    InfoJson.Replace("存储主机", "  "),
                    InfoJson.Replace("2.0-beta", ""),
                    InfoJson.Replace("offline", "unknown")
                })
                {
                    server.Exchange("GET", "/info", invalid,
                        () => Throws<InvalidOperationException>(() => Await(client.InfoAsync())));
                }
            }
        }

        private static void InvalidDeleteConfirmation()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                foreach (string body in new[] { "", "<html>代理页面</html>", "{}", "{\"ok\":false}", "{\"ok\":\"true\"}" })
                {
                    server.Exchange("DELETE", "/datasources/ds-1", body,
                        () => Throws<InvalidOperationException>(() => Await(client.DeleteDatasourceAsync("ds-1"))));
                    server.Exchange("DELETE", "/zones/z-1?keepPhysicalData=false", body,
                        () => Throws<InvalidOperationException>(() => Await(client.DeleteZoneAsync("z-1", false))));
                }
            }
        }

        private static void OfflineManagement()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                Equal("offline", server.Exchange("GET", "/info", InfoJson, () => Await(client.InfoAsync())).controlMode);
                var offline = server.Exchange("GET", "/zones", "{\"error\":\"主服务控制面不可用，Agent 仅支持在线管理\"}",
                    () => Throws<AgentApiException>(() => Await(client.ListZonesAsync())), status: 503);
                Equal(HttpStatusCode.ServiceUnavailable, offline.StatusCode);
                Equal("主服务未运行（独立 Agent 仅支持在线控制模式，请先启动主服务）", offline.Message);
                const string uncertain = "主服务控制面请求中断；操作结果未知，未重试";
                var interrupted = server.Exchange("DELETE", "/zones/z-1?keepPhysicalData=true", "{\"error\":\"" + uncertain + "\"}",
                    () => Throws<AgentApiException>(() => Await(client.DeleteZoneAsync("z-1", true))), status: 503);
                Equal(HttpStatusCode.ServiceUnavailable, interrupted.StatusCode);
                Equal(uncertain, interrupted.Message);
            }
        }

        private static void AgentErrors()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                var unauthorized = server.Exchange("GET", "/info", "{\"error\":\"认证失败，请重新连接\"}",
                    () => Throws<AgentApiException>(() => Await(client.InfoAsync())), status: 401, configureResponse: response =>
                    {
                        response.AddHeader("WWW-Authenticate", "Negotiate");
                        response.AddHeader("Set-Cookie", "session=must-not-be-reused; Path=/");
                    });
                Equal(HttpStatusCode.Unauthorized, unauthorized.StatusCode);
                Equal("认证失败，请重新连接", unauthorized.Message);
                var conflict = server.Exchange("DELETE", "/datasources/default", "{\"error\":\"默认数据源不能删除\"}",
                    () => Throws<AgentApiException>(() => Await(client.DeleteDatasourceAsync("default"))), status: 409);
                Equal(HttpStatusCode.Conflict, conflict.StatusCode);
                Equal("默认数据源不能删除", conflict.Message);
                Equal(2, server.RequestCount);
            }
        }

        private static void NoRedirectOrProxy()
        {
            var previous = WebRequest.DefaultWebProxy;
            var proxy = new RejectingProxy();
            try
            {
                WebRequest.DefaultWebProxy = proxy;
                using (var server = new LoopbackAgent())
                using (var target = new LoopbackAgent())
                using (var client = new AgentApiClient(server.BaseUrl, Token, null))
                {
                    var redirect = server.Exchange("GET", "/info", "", () => Throws<AgentApiException>(() => Await(client.InfoAsync())),
                        status: 302, configureResponse: response => response.RedirectLocation = target.BaseUrl + "agent/api/info");
                    Equal(HttpStatusCode.Redirect, redirect.StatusCode);
                    Equal(1, server.RequestCount);
                    Equal(0, target.RequestCount);
                    Equal(0, proxy.Calls);
                }
            }
            finally
            {
                WebRequest.DefaultWebProxy = previous;
            }
        }

        private static void NonNormalizedId()
        {
            const string id = "e\u0301 a+b?#%2e%2e";
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                var response = server.Exchange("GET", "/datasources/e%CC%81%20a%2Bb%3F%23%252e%252e", SourceJson.Replace("源 A", id),
                    () => Await(client.GetDatasourceAsync(id)));
                Equal(id, response.id);
            }
        }

        private static void NonBreakingSpaceIds()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                foreach (var sample in new[]
                {
                    new { Id = "\u00A0", Encoded = "%C2%A0" },
                    new { Id = "\u2007", Encoded = "%E2%80%87" },
                    new { Id = "\u202F", Encoded = "%E2%80%AF" }
                })
                {
                    server.Exchange("DELETE", "/zones/" + sample.Encoded + "?keepPhysicalData=true", "{\"ok\":true}",
                        () => Await(client.DeleteZoneAsync(sample.Id, true)));
                }
            }
        }

        private static void InvalidRouteIds()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            {
                foreach (var id in new[] { null, "", "  ", "\u2003", ".", "..", "../info", "seg/seg", @"seg\seg", "seg\r\n" })
                    Throws<ArgumentException>(() => Await(client.GetDatasourceAsync(id)));
                Throws<ArgumentException>(() => Await(client.SaveDatasourceAsync("..", new { name = "x" })));
                Throws<ArgumentException>(() => Await(client.DeleteZoneAsync("..", false)));
                Equal(0, server.RequestCount);
            }
        }

        private static void Disposal()
        {
            using (var server = new LoopbackAgent())
            using (var client = new AgentApiClient(server.BaseUrl, Token, null))
            using (var arrived = new ManualResetEventSlim())
            {
                var response = new TaskCompletionSource<bool>();
                Task pending = null;
                try
                {
                    server.Enqueue(async context =>
                    {
                        CheckRequest(context.Request, "GET", "/info", null);
                        arrived.Set();
                        await response.Task.ConfigureAwait(false);
                        context.Response.Abort();
                    });
                    pending = client.InfoAsync();
                    if (!arrived.Wait(TimeSpan.FromSeconds(5)))
                        throw new InvalidOperationException("在途请求未到达回环 Agent。");
                    client.Dispose();
                    client.Dispose();
                    Throws<OperationCanceledException>(() => Await(pending));
                    Throws<ObjectDisposedException>(() => Await(client.InfoAsync()));
                    Equal(1, server.RequestCount);
                }
                finally
                {
                    response.TrySetResult(true);
                }
            }
        }

        private static void CheckRequest(HttpListenerRequest request, string method, string path, string requestJson)
        {
            Equal(method, request.HttpMethod);
            Equal("/agent/api" + path, request.RawUrl);
            Equal("Bearer " + Token, request.Headers["Authorization"]);
            Equal(1, request.Headers.GetValues("Authorization").Length);
            Equal(null, request.Headers["X-Agent-Token"]);
            Equal(null, request.Headers["Proxy-Authorization"]);
            Equal(null, request.Headers["Cookie"]);
            Equal("application/json", request.Headers["Accept"]);
            Equal(requestJson != null, request.HasEntityBody);
            if (requestJson == null)
                return;

            Equal("application/json; charset=utf-8", request.ContentType);
            var json = new JavaScriptSerializer();
            using (var reader = new StreamReader(request.InputStream, new UTF8Encoding(false, true)))
            {
                // 反序列化后比较键和值，不把 JSON 属性书写顺序当作契约。
                CompareJson(json.DeserializeObject(requestJson), json.DeserializeObject(reader.ReadToEnd()));
            }
        }

        private static void CompareJson(object expected, object actual)
        {
            var expectedMap = expected as Dictionary<string, object>;
            if (expectedMap != null)
            {
                var actualMap = (Dictionary<string, object>)actual;
                Equal(expectedMap.Count, actualMap.Count);
                foreach (var entry in expectedMap)
                    CompareJson(entry.Value, actualMap[entry.Key]);
                return;
            }
            var expectedItems = expected as object[];
            if (expectedItems != null)
            {
                var actualItems = (object[])actual;
                Equal(expectedItems.Length, actualItems.Length);
                for (int i = 0; i < expectedItems.Length; i++)
                    CompareJson(expectedItems[i], actualItems[i]);
                return;
            }
            Equal(expected, actual);
        }

        private static T Await<T>(Task<T> task)
        {
            Await((Task)task);
            return task.GetAwaiter().GetResult();
        }

        private static void Await(Task task)
        {
            var timeout = Task.Delay(TimeSpan.FromSeconds(8));
            if (Task.WhenAny(task, timeout).GetAwaiter().GetResult() != task)
                throw new TimeoutException("回环 Agent 请求未在 8 秒内结束。");
            task.GetAwaiter().GetResult();
        }

        private static void Equal<T>(T expected, T actual)
        {
            if (!EqualityComparer<T>.Default.Equals(expected, actual))
                throw new InvalidOperationException("预期 <" + expected + ">，实际 <" + actual + ">。");
        }

        private static T Throws<T>(Action action) where T : Exception
        {
            try { action(); }
            catch (T error) { return error; }
            throw new InvalidOperationException("预期异常 " + typeof(T).Name + " 未发生。");
        }

        private sealed class RejectingProxy : IWebProxy
        {
            private int calls;
            internal int Calls { get { return Volatile.Read(ref calls); } }
            public ICredentials Credentials { get; set; }

            public Uri GetProxy(Uri destination)
            {
                Interlocked.Increment(ref calls);
                throw new InvalidOperationException("Agent Bearer 请求不得查询系统代理。");
            }

            public bool IsBypassed(Uri destination)
            {
                Interlocked.Increment(ref calls);
                throw new InvalidOperationException("Agent Bearer 请求不得查询系统代理。");
            }
        }

        internal sealed class LoopbackAgent : IDisposable
        {
            private readonly HttpListener listener;
            private readonly Task pump;
            private readonly System.Collections.Concurrent.ConcurrentQueue<Func<HttpListenerContext, Task>> expectations =
                new System.Collections.Concurrent.ConcurrentQueue<Func<HttpListenerContext, Task>>();
            private Exception failure;
            private int requestCount;
            private int stopped;

            internal int RequestCount { get { return Volatile.Read(ref requestCount); } }
            internal string BaseUrl { get; private set; }

            internal LoopbackAgent()
            {
                HttpListenerException lastError = null;
                // TcpListener 让系统挑选临时端口；在两个监听器交接期间端口可能被占用。
                for (int attempt = 0; attempt < 5; attempt++)
                {
                    var reservation = new TcpListener(IPAddress.Loopback, 0);
                    reservation.Start();
                    int port;
                    try { port = ((IPEndPoint)reservation.LocalEndpoint).Port; }
                    finally { reservation.Stop(); }
                    BaseUrl = "http://127.0.0.1:" + port.ToString(CultureInfo.InvariantCulture) + "/";
                    listener = new HttpListener();
                    listener.Prefixes.Add(BaseUrl);
                    try
                    {
                        listener.Start();
                        pump = PumpAsync();
                        return;
                    }
                    catch (HttpListenerException error)
                    {
                        listener.Close();
                        lastError = error;
                    }
                }
                throw new InvalidOperationException("无法启动临时回环 HttpListener。", lastError);
            }

            internal void Enqueue(Func<HttpListenerContext, Task> handle)
            {
                expectations.Enqueue(handle);
            }

            internal T Exchange<T>(string method, string path, string responseJson, Func<T> call, string requestJson = null,
                int status = 200, Action<HttpListenerResponse> configureResponse = null, Action<HttpListenerRequest> check = null)
            {
                Enqueue(async context =>
                {
                    CheckRequest(context.Request, method, path, requestJson);
                    if (check != null) check(context.Request);
                    context.Response.StatusCode = status;
                    context.Response.ContentType = "application/json; charset=utf-8";
                    if (configureResponse != null) configureResponse(context.Response);
                    byte[] body = Encoding.UTF8.GetBytes(responseJson);
                    context.Response.ContentLength64 = body.Length;
                    await context.Response.OutputStream.WriteAsync(body, 0, body.Length).ConfigureAwait(false);
                });
                T result = call();
                if (failure != null) throw new InvalidOperationException("模拟 Agent 请求断言失败。", failure);
                if (!expectations.IsEmpty) throw new InvalidOperationException("客户端未发出 " + method + " " + path + "。");
                return result;
            }

            internal void Exchange(string method, string path, string responseJson, Action call)
            {
                Exchange(method, path, responseJson, () => { call(); return true; });
            }

            private async Task PumpAsync()
            {
                while (Volatile.Read(ref stopped) == 0)
                {
                    HttpListenerContext context;
                    try { context = await listener.GetContextAsync().ConfigureAwait(false); }
                    catch (HttpListenerException) when (Volatile.Read(ref stopped) != 0) { return; }
                    catch (ObjectDisposedException) when (Volatile.Read(ref stopped) != 0) { return; }
                    Interlocked.Increment(ref requestCount);
                    try
                    {
                        Func<HttpListenerContext, Task> handle;
                        if (!expectations.TryDequeue(out handle))
                            throw new InvalidOperationException("模拟 Agent 收到意外请求：" + context.Request.HttpMethod + " " + context.Request.RawUrl);
                        await handle(context).ConfigureAwait(false);
                    }
                    catch (Exception error)
                    {
                        Interlocked.CompareExchange(ref failure, error, null);
                        context.Response.StatusCode = 500;
                    }
                    finally
                    {
                        try { context.Response.Close(); }
                        catch (HttpListenerException) when (Volatile.Read(ref stopped) != 0) { }
                    }
                }
            }

            public void Dispose()
            {
                Interlocked.Exchange(ref stopped, 1);
                listener.Close();
                Await(pump);
                if (failure != null) throw new InvalidOperationException("模拟 Agent 请求断言失败。", failure);
            }
        }
    }
}
