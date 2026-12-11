using System;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Security.Cryptography;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Web.Script.Serialization;
using static FileManagerStorageConsole.Tests.RemoteReliabilityEndToEndTests;

namespace FileManagerStorageConsole.Tests
{
    internal sealed class RemoteReliabilityBusinessClient : IDisposable
    {
        private readonly HttpClient client;
        private readonly JavaScriptSerializer json = new JavaScriptSerializer();

        internal RemoteReliabilityBusinessClient(string url)
        {
            var handler = new HttpClientHandler
            {
                AllowAutoRedirect = false,
                UseProxy = false,
                UseCookies = false,
                UseDefaultCredentials = false,
                AutomaticDecompression = DecompressionMethods.None
            };
            client = new HttpClient(handler)
            {
                BaseAddress = new Uri(url), Timeout = TimeSpan.FromSeconds(30), MaxResponseContentBufferSize = 2 * 1024 * 1024
            };
            client.DefaultRequestHeaders.CacheControl = new CacheControlHeaderValue { NoCache = true, NoStore = true };
        }

        internal async Task LoginAsync(string username, string password, CancellationToken request)
        {
            using (var content = new StringContent(json.Serialize(new { username, password }), Encoding.UTF8, "application/json"))
            using (var response = await client.PostAsync("/api/auth/login", content, request))
            {
                var login = await ReadSuccessAsync<LoginData>(response, "登录");
                Check(login.username == username && !string.IsNullOrWhiteSpace(login.token) && login.token.Split('.').Length == 3,
                    "业务登录未返回当前测试账号的 JWT。");
                client.DefaultRequestHeaders.Authorization = new AuthenticationHeaderValue("Bearer", login.token);
            }
        }

        internal async Task UploadAsync(string zoneId, Sample sample, CancellationToken request)
        {
            using (var content = new MultipartFormDataContent())
            {
                content.Add(new StringContent(zoneId), "bucket");
                var part = new ByteArrayContent(sample.Bytes);
                part.Headers.ContentType = new MediaTypeHeaderValue(sample.MediaType);
                content.Add(part, "file", sample.Name);
                using (var response = await client.PostAsync("/api/file/upload", content, request))
                {
                    var result = await ReadSuccessAsync<UploadData>(response, "上传 " + sample.Name);
                    Check(result.objectName == sample.Name && result.size == sample.Bytes.Length,
                        "上传返回对象名称或原始字节长度不符：" + sample.Name);
                }
            }
        }

        internal async Task VerifyDownloadAsync(string zoneId, Sample sample, CancellationToken request)
        {
            string path = "/api/file/download?bucket=" + Uri.EscapeDataString(zoneId) + "&objectName=" + Uri.EscapeDataString(sample.Name);
            byte[] full = await DownloadAsync(path, sample, null, null, request);
            string fullSha = Sample.Hash(full);
            Check(fullSha == sample.Sha256, $"{sample.Name} HTTP 200 SHA-256={fullSha}，期望 {sample.Sha256}。");
            Console.WriteLine($"DOWNLOAD {sample.Name} HTTP 200 bytes={full.Length} SHA-256={fullSha}");

            int split = sample.Bytes.Length / 2;
            byte[] first = await DownloadAsync(path, sample, 0, split - 1, request);
            byte[] second = await DownloadAsync(path, sample, split, sample.Bytes.Length - 1, request);
            using (var joined = new MemoryStream(sample.Bytes.Length))
            {
                joined.Write(first, 0, first.Length);
                joined.Write(second, 0, second.Length);
                joined.Position = 0;
                string rangeSha = Sample.Hash(joined);
                Check(rangeSha == sample.Sha256,
                    $"{sample.Name} HTTP 206 分段拼接 SHA-256={rangeSha}，期望 {sample.Sha256}。");
                Console.WriteLine($"RANGE-JOIN {sample.Name} HTTP 206+206 bytes={joined.Length} SHA-256={rangeSha}");
            }
        }

        private async Task<byte[]> DownloadAsync(string path, Sample sample, int? start, int? end, CancellationToken request)
        {
            using (var message = new HttpRequestMessage(HttpMethod.Get, path))
            {
                if (start.HasValue) message.Headers.Range = new RangeHeaderValue(start, end);
                using (var response = await client.SendAsync(message, request))
                {
                    string label = sample.Name + (start.HasValue ? $" 范围 {start}-{end}" : " 全量");
                    HttpStatusCode expected = start.HasValue ? HttpStatusCode.PartialContent : HttpStatusCode.OK;
                    Check(response.StatusCode == expected,
                        $"{label} HTTP {(int)response.StatusCode}，期望 {(int)expected}。" + await ErrorDetailsAsync(response));
                    long expectedLength = start.HasValue ? end.Value - start.Value + 1L : sample.Bytes.Length;
                    byte[] bytes = await response.Content.ReadAsByteArrayAsync();
                    Check(bytes.LongLength == expectedLength && response.Content.Headers.ContentLength == expectedLength,
                        $"{label} 长度不符：响应体={bytes.LongLength} Content-Length={response.Content.Headers.ContentLength} " +
                        $"，期望 {expectedLength}。" + await ErrorDetailsAsync(response));
                    var range = response.Content.Headers.ContentRange;
                    if (start.HasValue)
                    {
                        Check(range?.Unit == "bytes" && range.From == start && range.To == end && range.Length == sample.Bytes.Length,
                            $"{label} Content-Range={range}，期望 bytes {start}-{end}/{sample.Bytes.Length}。");
                        Console.WriteLine($"RANGE {sample.Name} HTTP 206 Content-Range: {range}");
                    }
                    else Check(range == null, $"{label} HTTP 200 不应返回 Content-Range。");
                    return bytes;
                }
            }
        }

        private async Task<T> ReadSuccessAsync<T>(HttpResponseMessage response, string operation) where T : class
        {
            Check(response.StatusCode == HttpStatusCode.OK,
                $"业务{operation} HTTP {(int)response.StatusCode}。" + await ErrorDetailsAsync(response));
            var payload = ReadJson<Result<T>>(await response.Content.ReadAsStringAsync());
            Check(payload != null, "业务" + operation + "返回无效的 JSON Result。");
            Check(payload.code == 200 && payload.data != null, $"业务{operation}失败：Result.code={payload.code} {payload.message}。");
            return payload.data;
        }

        private async Task<string> ErrorDetailsAsync(HttpResponseMessage response)
        {
            if (response.Content?.Headers.ContentType?.MediaType != "application/json") return string.Empty;
            var error = ReadJson<Result<object>>(await response.Content.ReadAsStringAsync());
            return error == null || error.code == 200 ? string.Empty : $" Result.code={error.code} {error.message}";
        }

        private T ReadJson<T>(string body) where T : class
        {
            try { return json.Deserialize<T>(body); }
            catch (ArgumentException) { return null; }
            catch (InvalidOperationException) { return null; }
        }

        public void Dispose() => client.Dispose();

        public sealed class Result<T>
        {
            public int code { get; set; }
            public string message { get; set; }
            public T data { get; set; }
        }

        public sealed class LoginData
        {
            public string username { get; set; }
            public string token { get; set; }
        }

        public sealed class UploadData
        {
            public string objectName { get; set; }
            public long size { get; set; }
        }

        internal sealed class Sample
        {
            private Sample(string name, string mediaType, byte[] bytes)
            {
                Name = name;
                MediaType = mediaType;
                Bytes = bytes;
                Sha256 = Hash(bytes);
            }

            internal string Name { get; }
            internal string MediaType { get; }
            internal byte[] Bytes { get; }
            internal string Sha256 { get; }

            internal static Sample[] CreatePair(string runLabel)
            {
                byte[] binary = new byte[327763];
                new Random(43119).NextBytes(binary);
                binary[0] = 0;
                binary[1] = 0xff;
                // 同样本跨阶段不变，跨轮次区分，防止旧数据误判。
                Encoding.ASCII.GetBytes(runLabel).CopyTo(binary, 2);
                return new[]
                {
                    new Sample("fixture-text.txt", "text/plain", Encoding.UTF8.GetBytes("真实多节点容灾样本\r\n" + runLabel + "\n")),
                    new Sample("fixture-binary.bin", "application/octet-stream", binary)
                };
            }

            internal static string Hash(byte[] bytes)
            {
                using (var input = new MemoryStream(bytes, writable: false)) return Hash(input);
            }

            internal static string Hash(Stream input)
            {
                using (var sha = SHA256.Create()) return BitConverter.ToString(sha.ComputeHash(input)).Replace("-", "");
            }
        }
    }
}
