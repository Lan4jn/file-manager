using System;
using System.IO;
using System.Net;
using System.Net.Security;
using System.Net.Sockets;
using System.Security.Authentication;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Threading.Tasks;

namespace FileManagerStorageConsole.Tests
{
    internal static class TlsIntegrationTests
    {
        internal static void Run(Action<string, Action> test)
        {
            test("实际 TLS 1.2 握手：逐连接确认并复用指纹", TrustAndReuse);
            test("实际 TLS 1.2 握手：拒绝变更证书且不发送 Token", RejectChangedPin);
        }

        private static void TrustAndReuse()
        {
            using (var certificate = CreateLocalCertificate())
            {
                string expected = CertificatePinValidator.GetSha256(certificate);
                int confirmations = 0;
                var first = new CertificatePinValidator(null, prompt =>
                {
                    ++confirmations;
                    return !prompt.IsChanged && prompt.Fingerprint == expected;
                });
                Connect(certificate, first, true);
                Check(first.TrustedFingerprint == expected && confirmations == 1, "首次确认没有绑定实际证书");
                var remembered = new CertificatePinValidator(first.TrustedFingerprint, _ => { ++confirmations; return false; });
                Connect(certificate, remembered, true);
                Check(remembered.ObservedFingerprint == expected && confirmations == 1, "历史指纹匹配不应该再次确认");
            }
        }

        private static void RejectChangedPin()
        {
            using (var certificate = CreateLocalCertificate())
            {
                string original = BitConverter.ToString(new byte[32]).Replace('-', ':');
                int warnings = 0;
                var validator = new CertificatePinValidator(original, prompt =>
                {
                    if (prompt.IsChanged && prompt.PreviousFingerprint == original) ++warnings;
                    return true; // 告警反馈不能覆盖固定指纹变更。
                });
                Connect(certificate, validator, false);
                Check(warnings == 1 && validator.TrustedFingerprint == original, "指纹变更未告警或修改了历史指纹");
            }
        }

        private static X509Certificate2 CreateLocalCertificate()
        {
            using (var key = new RSACng(2048))
            {
                var request = new CertificateRequest("CN=127.0.0.1", key, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
                var san = new SubjectAlternativeNameBuilder();
                san.AddIpAddress(IPAddress.Loopback);
                request.CertificateExtensions.Add(san.Build());
                using (var signed = request.CreateSelfSigned(DateTimeOffset.UtcNow.AddDays(-1), DateTimeOffset.UtcNow.AddDays(1)))
                {
                    // Schannel 需要可以访问私钥的证书；不导入系统信任存储，也不永久保留私钥。
                    return new X509Certificate2(signed.Export(X509ContentType.Pfx), (string)null, X509KeyStorageFlags.UserKeySet);
                }
            }
        }

        private static void Connect(X509Certificate2 certificate, CertificatePinValidator validator, bool success)
        {
            const string token = "tls-fixture-token-not-a-real-agent-secret";
            var listener = new TcpListener(IPAddress.Loopback, 0);
            listener.Start();
            var server = Task.Run(() => Serve(listener, certificate, token, success));
            Exception failure = null;
            AgentInfo info = null;
            try
            {
                var address = $"https://127.0.0.1:{((IPEndPoint)listener.LocalEndpoint).Port}";
                using (var client = new AgentApiClient(address, token, validator))
                using (var timeout = new System.Threading.CancellationTokenSource(TimeSpan.FromSeconds(10)))
                {
                    try { info = client.InfoAsync(timeout.Token).GetAwaiter().GetResult(); }
                    catch (Exception ex) { failure = ex; }
                }
            }
            finally { listener.Stop(); }

            bool sawToken = server.GetAwaiter().GetResult();
            if (success && failure != null) throw new InvalidOperationException("TLS 1.2 握手失败。", failure);
            if (success) Check(info?.hostName == "TLS Mock" && sawToken, "TLS 成功后未正确交换认证与响应");
            else Check(info == null && failure != null && !sawToken, "变更证书时仍发送了认证请求");
        }

        private static bool Serve(TcpListener listener, X509Certificate2 certificate, string token, bool expectSuccess)
        {
            try
            {
                using (var socket = listener.AcceptTcpClient())
                using (var stream = new SslStream(socket.GetStream()))
                {
                    stream.ReadTimeout = stream.WriteTimeout = 5000;
                    stream.AuthenticateAsServer(certificate, false, SslProtocols.Tls12, false);
                    bool sawToken = false;
                    using (var input = new StreamReader(stream, Encoding.ASCII, false, 1024, true))
                    {
                        for (string line; !string.IsNullOrEmpty(line = input.ReadLine());)
                        {
                            if (!expectSuccess) return true; // Any request line after a rejected certificate is a failure.
                            sawToken |= line.Equals("Authorization: Bearer " + token, StringComparison.OrdinalIgnoreCase);
                        }
                    }
                    if (!expectSuccess) return false;
                    const string body = "{\"hostName\":\"TLS Mock\",\"version\":\"fixture\",\"osName\":\"Windows\",\"osArch\":\"amd64\"," +
                        "\"controlMode\":\"offline\",\"mainServerOnline\":false,\"mainServerPid\":null,\"tlsEnabled\":true,\"certSha256\":null}";
                    byte[] response = Encoding.ASCII.GetBytes("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                        "Content-Length: " + body.Length + "\r\nConnection: close\r\n\r\n" + body);
                    stream.Write(response, 0, response.Length);
                    return sawToken;
                }
            }
            catch (AuthenticationException) when (!expectSuccess) { return false; }
            catch (IOException) when (!expectSuccess) { return false; }
        }

        private static void Check(bool value, string message)
        {
            if (!value) throw new InvalidOperationException(message);
        }
    }
}
