using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Net;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

namespace FileManagerStorageConsole.Tests
{
    internal static class AgentEndToEndTests
    {
        internal static void Run(Action<string, Action> test)
        {
            // 启动脚本负责为独立 Java Agent 及可选主服务配置隔离 DB 和控制面目录。
            string url = Environment.GetEnvironmentVariable("AGENT_E2E_URL");
            string token = Environment.GetEnvironmentVariable("AGENT_E2E_TOKEN");
            string fingerprint = Environment.GetEnvironmentVariable("AGENT_E2E_CERT_SHA256");
            string root = Environment.GetEnvironmentVariable("AGENT_E2E_ROOT");
            string mode = Environment.GetEnvironmentVariable("AGENT_E2E_CONTROL_MODE");
            string mainPid = Environment.GetEnvironmentVariable("AGENT_E2E_MAIN_PID");
            if (url == null && token == null && fingerprint == null && root == null && mode == null && mainPid == null)
            {
                Console.WriteLine("SKIP 真实 Java Agent TLS 联调（未设置 AGENT_E2E_* 变量）");
                return;
            }

            test("真实 Java Agent TLS 联调", () =>
            {
                Check(!string.IsNullOrWhiteSpace(url) && !string.IsNullOrWhiteSpace(token) &&
                      !string.IsNullOrWhiteSpace(fingerprint) && !string.IsNullOrWhiteSpace(root),
                    "须同时设置 AGENT_E2E_URL、AGENT_E2E_TOKEN、AGENT_E2E_CERT_SHA256 和 AGENT_E2E_ROOT。");
                Check(Regex.IsMatch(url, @"\Ahttps://127\.0\.0\.1:[0-9]{1,5}\z") &&
                      Uri.TryCreate(url, UriKind.Absolute, out Uri endpoint) && endpoint.Port > 0,
                    "AGENT_E2E_URL 必须为 https://127.0.0.1:<port>。");
                Check(Regex.IsMatch(fingerprint, @"\A(?:[0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2}\z"),
                    "AGENT_E2E_CERT_SHA256 必须填写 Java 启动 stdout 中的 SHA-256 指纹。");
                string pathRoot = Path.GetPathRoot(root);
                Check(pathRoot != null && (pathRoot.StartsWith(@"\\", StringComparison.Ordinal) ||
                      (pathRoot.Length == 3 && pathRoot[1] == ':')),
                    "AGENT_E2E_ROOT 必须是绝对目录路径。");
                string fullRoot = Path.GetFullPath(root);
                Check(Directory.Exists(fullRoot) && Directory.GetParent(fullRoot) != null,
                    "AGENT_E2E_ROOT 必须是脚本预先创建的隔离目录，不得为卷根目录。");

                string controlMode = mode ?? "offline";
                Check(controlMode == "offline" || controlMode == "online",
                    "AGENT_E2E_CONTROL_MODE 必须为 offline 或 online。");
                long? expectedPid = null;
                if (mainPid != null)
                {
                    Check(controlMode == "online", "AGENT_E2E_MAIN_PID 只能用于 online 模式。");
                    Check(long.TryParse(mainPid, NumberStyles.None, CultureInfo.InvariantCulture, out long pid) && pid > 0,
                        "AGENT_E2E_MAIN_PID 必须是正整数。");
                    expectedPid = pid;
                }

                ExerciseAsync(url, token, fingerprint.ToUpperInvariant(), fullRoot, controlMode, expectedPid)
                    .GetAwaiter().GetResult();
            });
        }

        private static async Task ExerciseAsync(string url, string token, string fingerprint, string root,
            string controlMode, long? expectedPid)
        {
            var validator = new CertificatePinValidator(fingerprint, null);
            using (var client = new AgentApiClient(url, token, validator))
            using (var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(90)))
            {
                CancellationToken request = timeout.Token;
                AgentInfo info = await client.InfoAsync(request);
                Check(info.tlsEnabled && validator.ObservedFingerprint == fingerprint && info.certSha256 == fingerprint,
                    "TLS 握手证书的 SHA-256、Java 启动指纹和 /info 指纹必须一致。");
                Check(info.version == "2.0-beta-build162", "Java Agent 未返回 2.0-beta-build162，实际为 " + info.version);
                Check(!string.IsNullOrWhiteSpace(info.hostName) && !string.IsNullOrWhiteSpace(info.osName) &&
                      !string.IsNullOrWhiteSpace(info.osArch), "Java Agent 主机名、操作系统或架构缺失。");
                Check(info.controlMode == controlMode && info.mainServerOnline == (controlMode == "online"),
                    "Java Agent 控制模式或主服务在线状态不符，期望模式为 " + controlMode);
                if (controlMode == "online")
                    Check(info.mainServerPid > 0 && (!expectedPid.HasValue || info.mainServerPid == expectedPid),
                        "Java Agent 未返回正数主服务 PID 或 PID 与 AGENT_E2E_MAIN_PID 不符。");
                else
                    Check(!info.mainServerPid.HasValue, "offline 模式不应返回主服务 PID。");

                AgentInfo ping = await client.PingAsync(request);
                Check(ping.version == info.version && ping.hostName == info.hostName && ping.controlMode == controlMode &&
                      ping.mainServerOnline == info.mainServerOnline && ping.mainServerPid == info.mainServerPid,
                    "/ping 与 /info 报告的 Agent 和主服务状态不一致。");
                if (controlMode == "offline")
                {
                    await CheckOfflineManagementAsync(() => client.HealthAsync(request), "健康检查");
                    await CheckOfflineManagementAsync(() => client.ListDatasourcesAsync(request), "数据源列表");
                    await CheckOfflineManagementAsync(() => client.ListZonesAsync(request), "文件区列表");
                    await CheckOfflineManagementAsync(() => client.UpdateZoneAsync("offline-test-zone", "离线不得更新", null, false, request),
                        "文件区更新");
                    return;
                }

                string fixtureName = "桌面 联调 " + Guid.NewGuid().ToString("N");
                string fixtureRoot = Path.Combine(root, fixtureName);
                const string zoneName = "样本 目录";
                const string displayName = "导入 文件区";
                string zonePath = Path.Combine(fixtureRoot, zoneName);
                string markerPath = Path.Combine(zonePath, "内容 标记.txt");
                byte[] marker = Encoding.UTF8.GetBytes("保留真实物理数据\n" + fixtureName);
                string datasourceId = null, zoneId = null;
                bool completed = false;
                Directory.CreateDirectory(fixtureRoot);
                try
                {
                    Directory.CreateDirectory(zonePath);
                    File.WriteAllBytes(markerPath, marker);

                    DirectoryBrowse browse = await client.BrowseAsync(fixtureRoot, request);
                    Check(SamePath(browse.currentPath, fixtureRoot) && browse.entries != null &&
                          browse.entries.Any(entry => entry.name == zoneName && SamePath(entry.path, zonePath) && entry.readable),
                        "目录浏览未返回隔离目录中可读的 Unicode 子目录。");

                    StorageDatasource datasource = await client.SaveDatasourceAsync(null,
                        PayloadBuilder.BuildSourcePayload(fixtureName, "FS", "真实 Java Agent 联调", false,
                            new Dictionary<string, object> { { "rootDir", fixtureRoot }, { "minFreeSpaceBytes", 0 } }), request);
                    if (datasource.name == fixtureName) datasourceId = datasource.id;
                    Check(!string.IsNullOrWhiteSpace(datasourceId) && datasource.type == "FS" && datasource.enabled &&
                          !datasource.defaultSource && datasource.config != null &&
                          datasource.config.TryGetValue("rootDir", out object savedRoot) && SamePath(savedRoot as string, fixtureRoot),
                        "创建结果未返回启用的非默认 FS 数据源及正确的隔离根目录。");

                    DatasourceProbe probe = await client.TestDatasourceAsync(PayloadBuilder.BuildTestDatasourcePayload(datasourceId), request);
                    Check(probe.healthy && probe.providerType == "fs", "已保存的 FS 数据源连接测试未通过。");

                    ScannedZone[] scanned = await client.ScanZonesAsync(datasourceId, request);
                    Check(scanned.Length == 1 && scanned[0].physicalName == zoneName && !scanned[0].alreadyImported,
                        "扫描未返回隔离根目录中唯一未纳管的样本目录。");
                    StorageZone[] imported = await client.ImportZonesAsync(datasourceId, PayloadBuilder.BuildImportPayload(new[]
                    {
                        new ImportZoneInput
                        {
                            PhysicalName = scanned[0].physicalName,
                            DisplayName = displayName,
                            AlreadyImported = scanned[0].alreadyImported
                        }
                    }), request);
                    if (imported.Length == 1 && imported[0].datasourceId == datasourceId) zoneId = imported[0].zoneId;
                    Check(!string.IsNullOrWhiteSpace(zoneId) && imported[0].physicalName == zoneName &&
                          imported[0].displayName == displayName, "导入未返回匹配数据源及名称的文件区。");
                    Check((await client.ListDatasourcesAsync(request)).Any(item => item.id == datasourceId && item.name == fixtureName),
                        "数据源列表未包含新建的 FS 数据源。");
                    Check((await client.ListZonesAsync(request)).Any(item => item.zoneId == zoneId &&
                          item.datasourceId == datasourceId && item.physicalName == zoneName && item.displayName == displayName),
                        "文件区列表未包含刚导入的样本目录。");

                    const string renamed = "已更新 文件区";
                    const string description = "仅更新文件区元数据";
                    StorageZone updated = await client.UpdateZoneAsync(zoneId, renamed, description, true, request);
                    Check(updated.zoneId == zoneId && updated.datasourceId == datasourceId && updated.physicalName == zoneName &&
                          updated.displayName == renamed && updated.description == description && updated.readOnly,
                        "文件区更新应修改元数据并保持 ID、数据源和物理名不变。");
                    Check((await client.ListZonesAsync(request)).Any(item => item.zoneId == zoneId && item.displayName == renamed &&
                          item.description == description && item.readOnly), "刷新列表后未读到保存的文件区元数据。");
                    Check(File.Exists(markerPath) && File.ReadAllBytes(markerPath).SequenceEqual(marker),
                        "更新文件区元数据后标记文件丢失或内容变更。");

                    Check(await client.GetReplicationOverviewAsync(request) != null &&
                          (await client.GetReplicasAsync(zoneId, request)).Length == 0,
                        "无法读取复制概览，或新导入的文件区意外含有副本。");

                    string detachedId = zoneId;
                    await client.DeleteZoneAsync(detachedId, keepPhysicalData: true, cancellationToken: request);
                    zoneId = null;
                    Check(!(await client.ListZonesAsync(request)).Any(item => item.zoneId == detachedId),
                        "解除纳管后文件区仍在列表中。");
                    Check(File.Exists(markerPath) && File.ReadAllBytes(markerPath).SequenceEqual(marker),
                        "解除纳管后标记文件丢失或内容变更。");

                    string deletedId = datasourceId;
                    await client.DeleteDatasourceAsync(deletedId, request);
                    datasourceId = null;
                    Check(!(await client.ListDatasourcesAsync(request)).Any(item => item.id == deletedId || item.name == fixtureName),
                        "删除后数据源仍在列表中。");
                    Check(File.Exists(markerPath) && File.ReadAllBytes(markerPath).SequenceEqual(marker),
                        "删除数据源后标记文件丢失或内容变更。");
                    completed = true;
                }
                finally
                {
                    // 失败时仅尝试清理本次已确认登记的资源，永远不请求物理删除。
                    if (zoneId != null || datasourceId != null)
                    {
                        using (var cleanup = new CancellationTokenSource(TimeSpan.FromSeconds(15)))
                        {
                            if (zoneId != null)
                                await TryCleanupAsync(() => client.DeleteZoneAsync(zoneId, true, cleanup.Token), "测试文件区");
                            if (datasourceId != null)
                                await TryCleanupAsync(() => client.DeleteDatasourceAsync(datasourceId, cleanup.Token), "测试数据源");
                        }
                    }
                    try { Directory.Delete(fixtureRoot, recursive: true); }
                    catch (Exception error) when (!completed)
                    {
                        Console.Error.WriteLine("WARN 无法清理联调目录：" + error.GetType().Name);
                    }
                }
            }
        }

        private static async Task CheckOfflineManagementAsync(Func<Task> operation, string label)
        {
            try { await operation(); }
            catch (AgentApiException error)
            {
                Check(error.StatusCode == HttpStatusCode.ServiceUnavailable &&
                      error.Message == "主服务未运行（独立 Agent 仅支持在线控制模式，请先启动主服务）",
                    "离线时「" + label + "」未返回预期的 503 和提示：" + (int)error.StatusCode + " " + error.Message);
                return;
            }
            throw new InvalidOperationException("离线时「" + label + "」不应成功。");
        }

        private static async Task TryCleanupAsync(Func<Task> cleanup, string resource)
        {
            try { await cleanup(); }
            catch (Exception error) { Console.Error.WriteLine("WARN 无法清理" + resource + "：" + error.GetType().Name); }
        }

        private static bool SamePath(string left, string right) => string.Equals(left, right, StringComparison.OrdinalIgnoreCase);

        private static void Check(bool condition, string message)
        {
            if (!condition) throw new InvalidOperationException(message);
        }
    }
}
