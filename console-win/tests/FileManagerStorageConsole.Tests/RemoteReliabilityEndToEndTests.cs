using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace FileManagerStorageConsole.Tests
{
    internal static class RemoteReliabilityEndToEndTests
    {
        private const string RemoteType = "REMOTE_AGENT";
        private static readonly string[] Handshakes = { "primary-stop", "primary-restart", "replica-stop" };
        private static readonly TimeSpan StageTimeout = TimeSpan.FromSeconds(120);

        internal static int Run(string configPath)
        {
            Settings settings = null;
            var progress = new Progress();
            try
            {
                progress.Step("检查联调配置和隔离目录");
                settings = Settings.Load(configPath);
                using (var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(450)))
                    ExerciseAsync(settings, progress, timeout.Token).GetAwaiter().GetResult();
                Console.WriteLine("PASS 双远端 Agent ASYNC 复制、故障回退与 SHA-256 回迁");
                return 0;
            }
            catch (Exception error)
            {
                string detail = error is AgentApiException agent
                    ? $"控制 API HTTP {(int)agent.StatusCode}：{agent.Message}"
                    : error is OperationCanceledException ? "等待或请求超时" : error.GetBaseException().Message;
                if (settings != null) detail = settings.Redact(detail);
                Console.Error.WriteLine($"FAIL [{progress.Current}] {error.GetType().Name}：{detail}");
                return 1;
            }
        }

        private static async Task ExerciseAsync(Settings settings, Progress progress, CancellationToken request)
        {
            var pin = new CertificatePinValidator(settings.control.certSha256, null);
            using (var control = new AgentApiClient(settings.control.url, settings.control.token, pin))
            using (var business = new RemoteReliabilityBusinessClient(settings.businessUrl))
            {
                progress.Step("控制面 TLS pin 与主服务 PID");
                var info = await control.InfoAsync(request);
                Check(info.tlsEnabled && pin.ObservedFingerprint == settings.control.certSha256 &&
                    info.certSha256 == settings.control.certSha256, "控制面的握手证书与 /info 未同时匹配配置的 SHA-256 pin。");
                Check(info.controlMode == "online" && info.mainServerOnline && info.mainServerPid == settings.mainPid,
                    $"控制面未连接本次主服务，期望 PID={settings.mainPid}，实际 PID={info.mainServerPid}，模式={info.controlMode}。");
                var baseline = await control.GetReplicationOverviewAsync(request);
                Check(baseline.replicaCount == 0 && baseline.pendingTaskCount == 0 && baseline.deadTaskCount == 0 &&
                    !(await control.ListDatasourcesAsync(request)).Any(source => source.type == RemoteType),
                    "主服务不是本次独立数据库：初始即存在远端数据源、副本或 Outbox 任务。");

                string label = "remote-e2e-" + Guid.NewGuid().ToString("N");
                progress.Step("注册并探测 Primary REMOTE_AGENT");
                var primary = await RegisterAsync(control, label + "-primary", settings.primary, request);
                progress.Step("注册并探测 Replica REMOTE_AGENT");
                var replica = await RegisterAsync(control, label + "-replica", settings.replica, request);
                Check(primary.id != replica.id, "Primary 和 Replica 数据源 ID 相同。");

                progress.Step("创建远端主区与 ASYNC 副本");
                string primaryPhysicalName = label + "-primary";
                string replicaPhysicalName = label + "-replica";
                var zone = await control.CreateZoneAsync(PayloadBuilder.BuildZonePayload(primary.id, label,
                    primaryPhysicalName, "独立远端容灾联调", false), request);
                Check(!string.IsNullOrWhiteSpace(zone.zoneId) && zone.datasourceId == primary.id &&
                    zone.datasourceType == RemoteType && zone.physicalName == primaryPhysicalName && !zone.readOnly,
                    "主区未连到预期的远端 Primary 或物理名称不符。");
                var backup = await control.CreateReplicaAsync(zone.zoneId,
                    PayloadBuilder.BuildReplicaPayload(replica.id, replicaPhysicalName, "ASYNC", 0, true), request);
                Check(!string.IsNullOrWhiteSpace(backup.id) && backup.zoneId == zone.zoneId &&
                    backup.replicaDatasourceId == replica.id && backup.replicaDatasourceType == RemoteType &&
                    backup.replicaPhysicalName == replicaPhysicalName && backup.syncMode == "ASYNC" && backup.enabled,
                    "副本未连到预期的远端 Replica 或未启用 ASYNC。");
                Console.WriteLine($"ZONE {zone.zoneId} REPLICA {backup.id} ASYNC");

                progress.Step("业务 JWT 登录");
                await business.LoginAsync(settings.businessUsername, settings.businessPassword, request);
                var objects = RemoteReliabilityBusinessClient.Sample.CreatePair(label);
                foreach (var sample in objects)
                {
                    progress.Step("业务上传 " + sample.Name);
                    Console.WriteLine($"FIXTURE {sample.Name} bytes={sample.Bytes.Length} SHA-256={sample.Sha256}");
                    await business.UploadAsync(zone.zoneId, sample, request);
                }

                progress.Step("等待 Outbox 0/0 及两条 COMPLETED PUT");
                await WaitForOutboxAsync(control, zone.zoneId, backup.id, objects, request);
                VerifyRaw(progress, "停机前 Primary", settings.primary.root, primaryPhysicalName, objects);
                VerifyRaw(progress, "停机前 Replica", settings.replica.root, replicaPhysicalName, objects);

                progress.Step("等待脚本强杀 Primary");
                await HandshakeAsync(settings.RunRoot, Handshakes[0], request, primary.id);
                await AssertPortClosedAsync(settings.primary, "Primary", request);
                await VerifyDownloadsAsync(progress, business, "Primary 停机 / Replica 读", zone.zoneId, objects, request);

                progress.Step("等待脚本清空并重启 Primary");
                await HandshakeAsync(settings.RunRoot, Handshakes[1], request);
                AssertEmpty(settings.primary.root, "重启后 Primary raw root");
                await ProbeAsync(control, primary.id, "重启后的 Primary", request);

                progress.Step("空盘回迁（verifySha256=true）");
                using (var recoveryTimeout = CancellationTokenSource.CreateLinkedTokenSource(request))
                {
                    recoveryTimeout.CancelAfter(StageTimeout);
                    var report = await control.RecoverZoneAsync(zone.zoneId, backup.id, true,
                        replica.id, replicaPhysicalName, recoveryTimeout.Token);
                    string failures = report.failures == null ? "缺少 failures" : string.Join("; ", report.failures.Select(
                        item => item == null ? "null" : $"{item.objectKey ?? "(准备阶段)"}: {item.message}"));
                    Check(report.zoneId == zone.zoneId && report.replicaId == backup.id &&
                        report.successCount == objects.Length && report.skippedCount == 0 &&
                        report.bytesCopied == objects.Sum(sample => (long)sample.Bytes.Length) && report.failures?.Length == 0,
                        $"回迁报告不符合预期：zone={report.zoneId} replica={report.replicaId} success={report.successCount} " +
                        $"skipped={report.skippedCount} bytes={report.bytesCopied} failures=[{failures}]。");
                    Console.WriteLine($"RECOVER verifySha256=true success={report.successCount} skipped={report.skippedCount} " +
                        $"bytes={report.bytesCopied} failures=0");
                }
                VerifyRaw(progress, "回迁后 Primary", settings.primary.root, primaryPhysicalName, objects);

                progress.Step("等待脚本停止 Replica 并结束熔断冷却");
                await HandshakeAsync(settings.RunRoot, Handshakes[2], request);
                await AssertPortClosedAsync(settings.replica, "Replica", request);
                await VerifyDownloadsAsync(progress, business, "Replica 停机 / Primary 回迁读", zone.zoneId, objects, request);
            }
        }

        private static async Task<StorageDatasource> RegisterAsync(AgentApiClient control, string name, Endpoint endpoint,
            CancellationToken request)
        {
            var source = await control.SaveDatasourceAsync(null, PayloadBuilder.BuildSourcePayload(name, RemoteType,
                "独立远端容灾联调", false, new Dictionary<string, object>
                {
                    { "endpoint", endpoint.url }, { "dataToken", endpoint.token }, { "certSha256", endpoint.certSha256 }
                }), request);
            Check(!string.IsNullOrWhiteSpace(source.id) && source.name == name && source.type == RemoteType &&
                source.enabled && !source.readOnly && !source.defaultSource,
                "创建结果未返回已启用、可写、非默认的 REMOTE_AGENT 数据源。");
            await ProbeAsync(control, source.id, name, request);
            return source;
        }

        private static async Task ProbeAsync(AgentApiClient control, string id, string label, CancellationToken request)
        {
            var probe = await control.TestDatasourceAsync(PayloadBuilder.BuildTestDatasourcePayload(id), request);
            Check(probe.healthy && probe.providerType == "remote-agent" && !probe.encryptionEnabled,
                $"{label} 数据源连接探测失败：healthy={probe.healthy} type={probe.providerType} " +
                $"encrypted={probe.encryptionEnabled} message={probe.message}。");
            Console.WriteLine($"HEALTH {label} id={id} REMOTE_AGENT healthy=true");
        }

        private static async Task WaitForOutboxAsync(AgentApiClient control, string zoneId, string backupId,
            RemoteReliabilityBusinessClient.Sample[] objects, CancellationToken request)
        {
            using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(request))
            {
                timeout.CancelAfter(StageTimeout);
                string last = null;
                try
                {
                    while (true)
                    {
                        var overview = await control.GetReplicationOverviewAsync(timeout.Token);
                        string current = $"pending={overview.pendingTaskCount} dead={overview.deadTaskCount}";
                        if (current != last) Console.WriteLine("OUTBOX " + current);
                        last = current;
                        Check(overview.replicaCount == 1, $"隔离数据库应有且仅有 1 个副本，实际 {overview.replicaCount}。");
                        if (overview.deadTaskCount > 0)
                        {
                            var dead = await control.GetReplicationTasksAsync(zoneId, "DEAD", cancellationToken: timeout.Token);
                            string details = string.Join("; ", (dead.items ?? Array.Empty<AgentReplicationTask>()).Select(
                                item => $"{item.objectKey}: retries={item.retryCount}, {item.lastError}"));
                            throw new InvalidOperationException($"Outbox 出现死信，{last}；{details}");
                        }
                        if (overview.pendingTaskCount == 0)
                        {
                            var completed = await control.GetReplicationTasksAsync(zoneId, "COMPLETED", cancellationToken: timeout.Token);
                            Check(completed.total == objects.Length && completed.items?.Length == objects.Length &&
                                objects.All(sample => completed.items.Count(task => task.zoneId == zoneId && task.replicaId == backupId &&
                                    task.operation == "PUT" && task.status == "COMPLETED" && task.objectKey == sample.Name) == 1),
                                "Outbox 已为 0/0，但未查到两条与上传对象及指定副本对应的 COMPLETED PUT 任务。");
                            Console.WriteLine($"OUTBOX READY {last} completedPut={completed.total}");
                            return;
                        }
                        await Task.Delay(500, timeout.Token);
                    }
                }
                catch (OperationCanceledException) when (!request.IsCancellationRequested)
                {
                    throw new TimeoutException($"120 秒内 Outbox 未归零，最近观测：{last ?? "未取得概览"}。");
                }
            }
        }

        private static async Task VerifyDownloadsAsync(Progress progress, RemoteReliabilityBusinessClient business, string label,
            string zoneId, RemoteReliabilityBusinessClient.Sample[] objects, CancellationToken request)
        {
            foreach (var sample in objects)
            {
                progress.Step(label + " " + sample.Name);
                await business.VerifyDownloadAsync(zoneId, sample, request);
            }
        }

        private static void VerifyRaw(Progress progress, string label, string root, string physicalName,
            RemoteReliabilityBusinessClient.Sample[] objects)
        {
            progress.Step(label + " raw 明文校验");
            string zonePath = Path.Combine(root, physicalName);
            AssertDirectory(zonePath, label + " raw 区");
            string[] actualFiles = Directory.GetFileSystemEntries(zonePath).Select(Path.GetFileName).ToArray();
            Check(actualFiles.Length == objects.Length && objects.All(sample => actualFiles.Contains(sample.Name)),
                $"{label} raw 区的物理文件不完全对应两份样本（实际 {actualFiles.Length} 项）。");
            foreach (var sample in objects)
            {
                string path = Path.Combine(zonePath, sample.Name);
                Check((File.GetAttributes(path) & (FileAttributes.Directory | FileAttributes.ReparsePoint)) == 0,
                    $"{label} {sample.Name} 不是实体 raw 文件。");
                using (var input = File.OpenRead(path))
                {
                    string sha256 = RemoteReliabilityBusinessClient.Sample.Hash(input);
                    Check(input.Length == sample.Bytes.Length && sha256 == sample.Sha256,
                        $"{label} {sample.Name} raw 文件不符：bytes={input.Length} SHA-256={sha256}，期望 {sample.Sha256}。");
                    Console.WriteLine($"RAW {label} {sample.Name} bytes={input.Length} SHA-256={sha256}");
                }
            }
        }

        private static async Task HandshakeAsync(string root, string phase, CancellationToken request, string content = null)
        {
            string ready = Path.Combine(root, phase + ".ready");
            string done = Path.Combine(root, phase + ".done");
            string temp = ready + ".tmp";
            Check(!File.Exists(done) && !Directory.Exists(done), "阶段开始前已存在 " + Path.GetFileName(done));
            // 同一目录 rename 原子发布；脚本才拥有停止/重启进程和清盘权限。
            using (var marker = new StreamWriter(File.Open(temp, FileMode.CreateNew, FileAccess.Write, FileShare.None)))
                marker.Write(content);
            File.Move(temp, ready);
            Console.WriteLine("READY " + Path.GetFileName(ready));
            using (var timeout = CancellationTokenSource.CreateLinkedTokenSource(request))
            {
                timeout.CancelAfter(StageTimeout);
                try
                {
                    while (!File.Exists(done)) await Task.Delay(200, timeout.Token);
                    Check((File.GetAttributes(done) & FileAttributes.ReparsePoint) == 0,
                        "阶段回执不能是重解析点：" + Path.GetFileName(done));
                }
                catch (OperationCanceledException) when (!request.IsCancellationRequested)
                {
                    throw new TimeoutException("120 秒内未收到脚本阶段回执 " + Path.GetFileName(done));
                }
            }
            Console.WriteLine("DONE " + Path.GetFileName(done));
        }

        private static async Task AssertPortClosedAsync(Endpoint endpoint, string label, CancellationToken request)
        {
            using (var tcp = new TcpClient(AddressFamily.InterNetwork))
            {
                Task connect = tcp.ConnectAsync(IPAddress.Loopback, new Uri(endpoint.url).Port);
                Check(await Task.WhenAny(connect, Task.Delay(TimeSpan.FromSeconds(3), request)) == connect,
                    label + " 回环端口连接未明确拒绝，无法证明节点已停止。");
                try { await connect; }
                catch (SocketException e) when (e.SocketErrorCode == SocketError.ConnectionRefused)
                {
                    Console.WriteLine("OFFLINE " + label + " TCP connection refused");
                    return;
                }
                throw new InvalidOperationException(label + " 的端口仍可连接，拒绝把业务读取计为故障切换。");
            }
        }

        private static void AssertDirectory(string path, string label)
        {
            Check(Directory.Exists(path) && (File.GetAttributes(path) & FileAttributes.ReparsePoint) == 0,
                label + " 必须为已存在且不含重解析点的实体目录。");
        }

        private static void AssertEmpty(string path, string label)
        {
            AssertDirectory(path, label);
            Check(!Directory.EnumerateFileSystemEntries(path).Any(), label + " 必须为空目录。");
        }

        internal static void Check(bool condition, string message)
        {
            if (!condition) throw new InvalidOperationException(message);
        }

        private sealed class Progress
        {
            internal string Current { get; private set; }
            internal void Step(string stage)
            {
                Current = stage;
                Console.WriteLine("STEP " + stage);
            }
        }

        public sealed class Endpoint
        {
            public string url { get; set; }
            public string token { get; set; }
            public string certSha256 { get; set; }
            public string root { get; set; }
        }

        public sealed class Settings
        {
            public string businessUrl { get; set; }
            public string businessUsername { get; set; }
            public string businessPassword { get; set; }
            public long mainPid { get; set; }
            public Endpoint control { get; set; }
            public Endpoint primary { get; set; }
            public Endpoint replica { get; set; }
            internal string RunRoot { get; private set; }

            internal static Settings Load(string configPath)
            {
                string fullPath = LocalAbsolutePath(configPath, "配置文件");
                var file = new FileInfo(fullPath);
                Check(file.Exists && file.Extension.Equals(".json", StringComparison.OrdinalIgnoreCase) &&
                    file.Length <= 16 * 1024 && (file.Attributes & FileAttributes.ReparsePoint) == 0,
                    "配置必须是绝对路径指向的实体 JSON 文件（≤16 KiB）。");
                string json = File.ReadAllText(fullPath);
                Settings config;
                try { config = new JavaScriptSerializer().Deserialize<Settings>(json); }
                catch (Exception e) when (e is ArgumentException || e is InvalidOperationException || e is FormatException || e is OverflowException)
                { throw new InvalidOperationException("无法解析联调配置 JSON，请核对字段名及字段类型。"); }
                Check(config != null, "联调配置不能为空。");
                config.RunRoot = file.DirectoryName;
                Check(Directory.GetParent(config.RunRoot) != null, "联调工作目录不得为卷根。");
                for (var dir = new DirectoryInfo(config.RunRoot); dir != null; dir = dir.Parent)
                    AssertDirectory(dir.FullName, "联调目录及其上级");
                foreach (string phase in Handshakes)
                    foreach (string suffix in new[] { ".ready", ".done", ".ready.tmp" })
                    {
                        string path = Path.Combine(config.RunRoot, phase + suffix);
                        Check(!File.Exists(path) && !Directory.Exists(path), "工作目录残留阶段文件：" + phase + suffix);
                    }

                Check(config.mainPid > 0 && !string.IsNullOrWhiteSpace(config.businessUsername) &&
                    !string.IsNullOrWhiteSpace(config.businessPassword), "须提供正数 mainPid 和一次性测试账号 businessUsername/businessPassword。");
                int businessPort = Port(config.businessUrl, "http", "businessUrl");
                int controlPort = ValidateEndpoint(config.control, "control");
                int primaryPort = ValidateEndpoint(config.primary, "primary");
                int replicaPort = ValidateEndpoint(config.replica, "replica");
                Check(new[] { businessPort, controlPort, primaryPort, replicaPort }.Distinct().Count() == 4,
                    "业务、控制、Primary、Replica 必须使用四个不同端口。");
                Check(new[] { config.control.token, config.primary.token, config.replica.token }.Distinct(StringComparer.Ordinal).Count() == 3,
                    "control.token 与两台 REMOTE_AGENT 的 Data Token 必须相互独立。");
                config.primary.root = ValidateRoot(config.primary.root, config.RunRoot, "primary.root");
                config.replica.root = ValidateRoot(config.replica.root, config.RunRoot, "replica.root");
                Check(!string.Equals(config.primary.root, config.replica.root, StringComparison.OrdinalIgnoreCase),
                    "Primary/Replica 的 raw 根目录必须相互独立。");
                return config;
            }

            internal string Redact(string text)
            {
                foreach (string secret in new[] { businessPassword, control.token, primary.token, replica.token }
                    .OrderByDescending(value => value.Length))
                    text = text.Replace(secret, "[已隐藏]");
                return text;
            }

            private static int ValidateEndpoint(Endpoint endpoint, string name)
            {
                Check(endpoint != null, "缺少配置 " + name + "。");
                int port = Port(endpoint.url, "https", name + ".url");
                Check(endpoint.token != null && Regex.IsMatch(endpoint.token, @"\A[!-~]+\z"), name + ".token 必须是可打印 ASCII Token。");
                Check(endpoint.certSha256 != null && Regex.IsMatch(endpoint.certSha256, @"\A(?:[0-9A-Fa-f]{2}:){31}[0-9A-Fa-f]{2}\z"),
                    name + ".certSha256 必须是 Java 启动输出的冒号分隔 SHA-256 指纹。");
                endpoint.certSha256 = endpoint.certSha256.ToUpperInvariant();
                return port;
            }

            private static int Port(string url, string scheme, string label)
            {
                if (url == null || !Regex.IsMatch(url, @"\A" + scheme + @"://127\.0\.0\.1:[0-9]{1,5}\z") ||
                    !Uri.TryCreate(url, UriKind.Absolute, out Uri endpoint) || endpoint.Port <= 0)
                    throw new InvalidOperationException(label + " 必须是 " + scheme + "://127.0.0.1:<port>（不带尾斜杠）。");
                return endpoint.Port;
            }

            private static string LocalAbsolutePath(string path, string label)
            {
                Check(path != null && Regex.IsMatch(path, @"\A[A-Za-z]:[\\/]"), label + " 必须是本机绝对盘符路径。");
                return Path.GetFullPath(path);
            }

            private static string ValidateRoot(string root, string runRoot, string label)
            {
                string fullPath = LocalAbsolutePath(root, label).TrimEnd(Path.DirectorySeparatorChar);
                string parent = Path.GetDirectoryName(fullPath);
                Check(string.Equals(parent, runRoot, StringComparison.OrdinalIgnoreCase), label + " 须是联调工作目录的直属子目录。");
                AssertEmpty(fullPath, label);
                return fullPath;
            }
        }
    }
}
