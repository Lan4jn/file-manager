using System;
using System.Collections.Generic;
using System.Globalization;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Net.Security;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;

namespace FileManagerStorageConsole
{
    public sealed class AgentApiException : Exception
    {
        public HttpStatusCode StatusCode { get; }

        public AgentApiException(HttpStatusCode statusCode, string message) : base(message)
        {
            StatusCode = statusCode;
        }
    }

    public sealed class AgentApiClient : IDisposable
    {
        private const string ApiPrefix = "/agent/api";
        internal const string HttpTransportWarning = "HTTP（无 TLS，仅限可信内网）";
        internal const string OfflineControlMessage = "主服务未运行（独立 Agent 仅支持在线控制模式，请先启动主服务）";
        private static readonly TimeSpan RequestTimeout = TimeSpan.FromSeconds(100);
        // 在线 Agent 的对账/恢复代理时限为 5 分钟，客户端留出响应传输余量。
        private static readonly TimeSpan ReplicationMaintenanceTimeout = TimeSpan.FromSeconds(315);
        private static readonly char[] InvalidIdCharacters = { '/', '\\' };
        private readonly Uri baseUri;
        private readonly AuthenticationHeaderValue authorization;
        private readonly HttpClient client;

        public AgentApiClient(string baseUrl, string token, CertificatePinValidator validator)
        {
            baseUri = HostProfileStore.NormalizeBaseUrl(baseUrl);
            if (token == null || !Regex.IsMatch(token, @"\A[!-~]+\z"))
                throw new ArgumentException("请输入有效的 Agent Bearer Token。", nameof(token));
            authorization = new AuthenticationHeaderValue("Bearer", token);

            var handler = new HttpClientHandler
            {
                AllowAutoRedirect = false,
                UseProxy = false,
                UseCookies = false,
                UseDefaultCredentials = false
            };
            if (baseUri.Scheme == Uri.UriSchemeHttps)
            {
                handler.SslProtocols = TlsBootstrap.Protocols;
                handler.ServerCertificateCustomValidationCallback = (request, certificate, chain, errors) =>
                    validator != null ? validator.Validate(certificate, errors) :
                    certificate != null && errors == SslPolicyErrors.None;
            }
            client = new HttpClient(handler, disposeHandler: true) { Timeout = Timeout.InfiniteTimeSpan };
        }

        public Task<AgentInfo> InfoAsync(CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadIdentityAsync("/info", cancellationToken);

        public Task<AgentInfo> PingAsync(CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadIdentityAsync("/ping", cancellationToken);

        private async Task<AgentInfo> ReadIdentityAsync(string path, CancellationToken cancellationToken)
        {
            AgentInfo info = await ReadAsync<AgentInfo>(HttpMethod.Get, path, null, cancellationToken).ConfigureAwait(false);
            if (string.IsNullOrWhiteSpace(info.hostName) || string.IsNullOrWhiteSpace(info.version) ||
                (info.controlMode != "online" && info.controlMode != "offline"))
                throw new InvalidOperationException("Agent 返回的身份信息不完整或无效。");
            return info;
        }

        public Task<StorageHealth> HealthAsync(CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageHealth>(HttpMethod.Get, "/health", null, cancellationToken);

        public Task<DirectoryBrowse> BrowseAsync(string path = null, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<DirectoryBrowse>(HttpMethod.Get, string.IsNullOrEmpty(path) ? "/fs/browse" :
                "/fs/browse?path=" + Uri.EscapeDataString(path), null, cancellationToken);

        public Task<StorageDatasource[]> ListDatasourcesAsync(CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageDatasource[]>(HttpMethod.Get, "/datasources", null, cancellationToken);

        public Task<StorageDatasource> GetDatasourceAsync(string id, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageDatasource>(HttpMethod.Get, DatasourcePath(id), null, cancellationToken);

        public Task<StorageDatasource> SaveDatasourceAsync(string id, object payload, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageDatasource>(id == null ? HttpMethod.Post : HttpMethod.Put,
                id == null ? "/datasources" : DatasourcePath(id), RequirePayload(payload), cancellationToken);

        public Task<DatasourceProbe> TestDatasourceAsync(object payload, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<DatasourceProbe>(HttpMethod.Post, "/datasources/test", RequirePayload(payload), cancellationToken);

        public Task<StorageDatasource> ToggleDatasourceAsync(string id, bool enabled, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageDatasource>(HttpMethod.Post, DatasourcePath(id) + "/toggle", new { enabled }, cancellationToken);

        public Task<StorageDatasource> SetDefaultDatasourceAsync(string id, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageDatasource>(HttpMethod.Post, DatasourcePath(id) + "/default", null, cancellationToken);

        public Task DeleteDatasourceAsync(string id, CancellationToken cancellationToken = default(CancellationToken)) =>
            DeleteAsync(DatasourcePath(id), cancellationToken);

        public Task<ScannedZone[]> ScanZonesAsync(string id, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<ScannedZone[]>(HttpMethod.Get, DatasourcePath(id) + "/scan-zones", null, cancellationToken);

        public Task<StorageZone[]> ImportZonesAsync(string id, object payload, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageZone[]>(HttpMethod.Post, DatasourcePath(id) + "/import-zones", RequirePayload(payload), cancellationToken);

        public Task<StorageZone[]> ListZonesAsync(CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageZone[]>(HttpMethod.Get, "/zones", null, cancellationToken);

        public Task<StorageZone> CreateZoneAsync(object payload, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageZone>(HttpMethod.Post, "/zones", RequirePayload(payload), cancellationToken);

        public Task<StorageZone> UpdateZoneAsync(string id, string name, string description, bool readOnly,
            CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<StorageZone>(HttpMethod.Put, ZonePath(id), new { name, description, readOnly }, cancellationToken);

        public Task DeleteZoneAsync(string id, bool keepPhysicalData, CancellationToken cancellationToken = default(CancellationToken)) =>
            DeleteAsync(ZonePath(id) + "?keepPhysicalData=" + (keepPhysicalData ? "true" : "false"), cancellationToken);

        public Task<AgentReplicationOverview> GetReplicationOverviewAsync(CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<AgentReplicationOverview>(HttpMethod.Get, "/replication/overview", null, cancellationToken);

        public Task<AgentReplica[]> GetReplicasAsync(string zoneId, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<AgentReplica[]>(HttpMethod.Get, ZonePath(zoneId) + "/replicas", null, cancellationToken);

        public Task<AgentReplica> CreateReplicaAsync(string zoneId, object payload, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<AgentReplica>(HttpMethod.Post, ZonePath(zoneId) + "/replicas", RequirePayload(payload), cancellationToken);

        public Task<AgentReplica> UpdateReplicaAsync(string zoneId, string replicaId, object payload,
            CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<AgentReplica>(HttpMethod.Put, ReplicaPath(zoneId, replicaId), RequirePayload(payload), cancellationToken);

        public Task DeleteReplicaAsync(string zoneId, string replicaId, CancellationToken cancellationToken = default(CancellationToken)) =>
            DeleteAsync(ReplicaPath(zoneId, replicaId), cancellationToken, confirmationKey: "deleted");

        public Task<AgentReplicationTaskPage> GetReplicationTasksAsync(string zoneId, string status = null, int page = 0,
            int size = 20, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<AgentReplicationTaskPage>(HttpMethod.Get, ZonePath(zoneId) + "/replication-tasks?status=" +
                Uri.EscapeDataString(status ?? string.Empty) + "&page=" + page.ToString(CultureInfo.InvariantCulture) +
                "&size=" + size.ToString(CultureInfo.InvariantCulture), null, cancellationToken);

        public Task<AgentRetryDeadReport> RetryDeadReplicationTasksAsync(string zoneId, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<AgentRetryDeadReport>(HttpMethod.Post, ZonePath(zoneId) + "/replication-tasks/retry-dead", null, cancellationToken);

        public Task<AgentReconcileReport> ReconcileZoneAsync(string zoneId, CancellationToken cancellationToken = default(CancellationToken)) =>
            ReadAsync<AgentReconcileReport>(HttpMethod.Post, ZonePath(zoneId) + "/reconcile", null, cancellationToken, ReplicationMaintenanceTimeout);

        public Task<AgentRecoveryReport> RecoverZoneAsync(string zoneId, string replicaId, bool verifySha256,
            CancellationToken cancellationToken = default(CancellationToken)) =>
            RecoverZoneCoreAsync(zoneId, replicaId, verifySha256, string.Empty, cancellationToken);

        public Task<AgentRecoveryReport> RecoverZoneAsync(string zoneId, string replicaId, bool verifySha256,
            string expectedDatasourceId, string expectedPhysicalName, CancellationToken cancellationToken = default(CancellationToken))
        {
            if (string.IsNullOrEmpty(expectedDatasourceId))
                throw new ArgumentException("请提供确认时的副本数据源 ID。", nameof(expectedDatasourceId));
            if (string.IsNullOrEmpty(expectedPhysicalName))
                throw new ArgumentException("请提供确认时的副本物理名称。", nameof(expectedPhysicalName));
            string query = "?expectedDatasourceId=" + Uri.EscapeDataString(expectedDatasourceId) +
                "&expectedPhysicalName=" + Uri.EscapeDataString(expectedPhysicalName);
            return RecoverZoneCoreAsync(zoneId, replicaId, verifySha256, query, cancellationToken);
        }

        private Task<AgentRecoveryReport> RecoverZoneCoreAsync(string zoneId, string replicaId, bool verifySha256,
            string query, CancellationToken cancellationToken)
        {
            RequireValidId(replicaId);
            return ReadAsync<AgentRecoveryReport>(HttpMethod.Post, ZonePath(zoneId) + "/recover" + query,
                new { replicaId, verifySha256 }, cancellationToken, ReplicationMaintenanceTimeout);
        }

        private async Task DeleteAsync(string path, CancellationToken cancellationToken, string confirmationKey = "ok")
        {
            string body = await SendAsync(HttpMethod.Delete, path, null, cancellationToken).ConfigureAwait(false);
            var result = TryReadJson<Dictionary<string, object>>(body);
            if (result == null || !result.TryGetValue(confirmationKey, out object value) || !(value is bool success && success))
                throw new InvalidOperationException("Agent 未确认删除请求已成功执行。");
        }

        private async Task<T> ReadAsync<T>(HttpMethod method, string path, object payload, CancellationToken cancellationToken,
            TimeSpan? timeout = null) where T : class
        {
            string body = await SendAsync(method, path, payload, cancellationToken, timeout).ConfigureAwait(false);
            T result = TryReadJson<T>(body);
            if (result == null)
                throw new InvalidOperationException("Agent 返回了无效的 JSON。");
            return result;
        }

        private async Task<string> SendAsync(HttpMethod method, string path, object payload, CancellationToken cancellationToken,
            TimeSpan? timeout = null)
        {
            using (var request = new HttpRequestMessage(method, new Uri(baseUri, ApiPrefix + path)))
            using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(cancellationToken))
            {
                request.Headers.Accept.Add(new MediaTypeWithQualityHeaderValue("application/json"));
                request.Headers.Authorization = authorization;
                request.Headers.CacheControl = new CacheControlHeaderValue { NoStore = true };
                if (payload != null)
                    request.Content = new StringContent(new JavaScriptSerializer().Serialize(payload), Encoding.UTF8, "application/json");

                // ResponseContentRead buffers the body inside the per-request cancellation scope on net48.
                deadline.CancelAfter(timeout ?? RequestTimeout);
                using (HttpResponseMessage response = await client.SendAsync(request, deadline.Token).ConfigureAwait(false))
                {
                    string body = response.Content == null ? string.Empty : Encoding.UTF8.GetString(
                        await response.Content.ReadAsByteArrayAsync().ConfigureAwait(false));
                    if (!response.IsSuccessStatusCode)
                        throw new AgentApiException(response.StatusCode, ErrorMessage(response.StatusCode, body));
                    return body;
                }
            }
        }

        private static string ErrorMessage(HttpStatusCode statusCode, string body)
        {
            var error = TryReadJson<Dictionary<string, object>>(body);
            object value;
            if (error != null && error.TryGetValue("error", out value) && value is string message && !string.IsNullOrWhiteSpace(message))
            {
                // 其他 503（如写请求中断、结果未知）仍需保留 Agent 的原始提示。
                if (statusCode == HttpStatusCode.ServiceUnavailable && message == "主服务控制面不可用，Agent 仅支持在线管理")
                    return OfflineControlMessage;
                return message;
            }
            return "Agent 请求失败（HTTP " + ((int)statusCode).ToString(CultureInfo.InvariantCulture) + "）。";
        }

        private static T TryReadJson<T>(string body) where T : class
        {
            if (string.IsNullOrWhiteSpace(body)) return null;
            try { return new JavaScriptSerializer { MaxJsonLength = int.MaxValue }.Deserialize<T>(body); }
            catch (ArgumentException) { return null; }
            catch (InvalidOperationException) { return null; }
        }

        private static object RequirePayload(object payload) => payload ?? throw new ArgumentNullException(nameof(payload));

        private static string DatasourcePath(string id) => "/datasources/" + EncodeId(id);

        private static string ZonePath(string id) => "/zones/" + EncodeId(id);

        private static string ReplicaPath(string zoneId, string replicaId) => ZonePath(zoneId) + "/replicas/" + EncodeId(replicaId);

        private static string EncodeId(string id)
        {
            RequireValidId(id);
            return Uri.EscapeDataString(id);
        }

        private static void RequireValidId(string id)
        {
            if (string.IsNullOrEmpty(id) || id == "." || id == ".." || id.IndexOfAny(InvalidIdCharacters) >= 0)
                throw new ArgumentException("Agent 资源 ID 不是有效的路径段。", nameof(id));

            bool blank = true;
            foreach (char character in id)
            {
                if (char.IsControl(character))
                    throw new ArgumentException("Agent 资源 ID 不能包含控制字符。", nameof(id));
                // Java String.isBlank 不把这三个非断行空格视为空白。
                if (!char.IsWhiteSpace(character) || character == '\u00A0' || character == '\u2007' || character == '\u202F')
                    blank = false;
            }
            if (blank)
                throw new ArgumentException("Agent 资源 ID 不能仅包含空白。", nameof(id));
        }

        public void Dispose()
        {
            client.Dispose();
        }
    }
}
