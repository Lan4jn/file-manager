using System;
using System.IO;
using System.Net;
using System.Net.Security;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Threading.Tasks;

namespace FileManagerStorageConsole.Tests
{
    internal static class SecurityTests
    {
        private const string OtherFingerprint = "00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00:00";
        private const SslPolicyErrors SelfSignedErrors = SslPolicyErrors.RemoteCertificateChainErrors |
            SslPolicyErrors.RemoteCertificateNameMismatch;

        internal static void Run(Action<string, Action> test)
        {
            test("仅接受 HTTP(S) origin，保留地址结构校验", BaseUrlRequiresOrigin);
            test("非回环 HTTP 主机 origin 可归一化", NonLoopbackHttpOrigins);
            test("DPAPI 档案落盘无明文并可原子替换与往返", ProfileRoundTrip);
            test("档案保存拒绝明文且保留上次的写入", ProfileRejectsPlainToken);
            test("保留磁盘上不可解的 DPAPI 数据以便逐条修复", ProfileKeepsUnreadableToken);
            test("TLS 初始化仅启用 TLS 1.2 或 TLS 1.2+1.3", TlsRequiresModernProtocols);
            test("系统 CA 可信且无历史指纹时不询问", CertificateUsesSystemTrust);
            test("自签名首次确认展示期限及 SHA-256，之后复用指纹", CertificateTrustOnFirstUse);
            test("拒绝首次信任不写入指纹", CertificateRejectsFirstUse);
            test("历史指纹匹配允许 Agent 自签名链与名称不匹配", CertificateAcceptsMatchingPin);
            test("历史指纹变更即使系统 CA 可信也告警并拒绝", CertificateWarnsOnChangedPin);
            test("历史指纹损坏不能自动回退为系统 CA 信任", CertificateRejectsMalformedPin);
            test("证书过期、未生效或缺失时不能用指纹放行", CertificateRequiresValidDates);
            test("证书确认不阻塞属性读取且并发连接不会建立第二个信任", CertificateConfirmationIsThreadSafe);
        }

        private static void BaseUrlRequiresOrigin()
        {
            Equal("https://agent.example:8443/", HostProfileStore.NormalizeBaseUrl(" https://AGENT.Example:8443/ ").AbsoluteUri);
            Equal("https://agent.example/", HostProfileStore.NormalizeBaseUrl("https://agent.example:443").AbsoluteUri);
            Equal("http://localhost:8080/", HostProfileStore.NormalizeBaseUrl("http://localhost:8080/").AbsoluteUri);
            Equal("http://127.0.0.1:8080/", HostProfileStore.NormalizeBaseUrl("http://127.0.0.1:8080").AbsoluteUri);
            Equal("http://[::1]:8080/", HostProfileStore.NormalizeBaseUrl("http://[::1]:8080/").AbsoluteUri);

            foreach (string invalid in new[]
            {
                null, "", "agent.example:8443", "//agent.example", "ftp://agent.example", "http://agent.example/path", "http://user@agent.example",
                "https://u:p@agent.example", "https://@agent.example", "https://agent.example/api", "https://agent.example/a/..",
                "https://agent.example/%2e", "https://agent.example//", "https://agent.example\\",
                "https://agent.example?", "https://agent.example#", "https://agent.example/?q=v", "https://agent.example/#frag"
            })
                RejectInput(() => HostProfileStore.NormalizeBaseUrl(invalid), "接受了无效地址：" + invalid);
        }

        private static void NonLoopbackHttpOrigins()
        {
            Equal("http://agent.example/", HostProfileStore.NormalizeBaseUrl(" HTTP://Agent.Example:80 ").AbsoluteUri);
            Equal("http://192.168.13.20:19091/", HostProfileStore.NormalizeBaseUrl("http://192.168.13.20:19091").AbsoluteUri);
            Equal("http://[fd00::20]:19091/", HostProfileStore.NormalizeBaseUrl("http://[fd00::20]:19091/").AbsoluteUri);
        }

        private static void ProfileRoundTrip()
        {
            InProfileDirectory((path, store) =>
            {
                Equal(0, store.Load().Count);
                const string secret = "desktop-test-only-token-凭据-Ω";
                var profile = new HostProfile
                {
                    Id = "agent-1", Name = "存储节点", BaseUrl = "https://agent.example:8443/",
                    TrustedCertSha256 = OtherFingerprint, EncryptedToken = HostProfileStore.EncryptToken(secret),
                    LastConnectedAt = new DateTimeOffset(2026, 8, 31, 23, 42, 13, TimeSpan.FromHours(5.5)).AddTicks(789)
                };
                Check(!File.Exists(path), "空档案不应创建占位文件");
                Check(!string.IsNullOrWhiteSpace(profile.EncryptedToken) && !profile.EncryptedToken.Contains(secret), "Token 未加密");
                store.Save(new[] { profile });
                string json = File.ReadAllText(path);
                Check(json.TrimStart().StartsWith("[", StringComparison.Ordinal) && json.Contains(profile.EncryptedToken), "未写入 JSON 密文");
                Check(!json.Contains("desktop-test-only-token") && !json.Contains("凭据"), "明文 Token 落盘");
                var loaded = new HostProfileStore(path).Load();
                Equal(1, loaded.Count);
                Equal(profile.Id, loaded[0].Id);
                Equal(profile.Name, loaded[0].Name);
                Equal(profile.BaseUrl, loaded[0].BaseUrl);
                Equal(profile.TrustedCertSha256, loaded[0].TrustedCertSha256);
                Equal(profile.EncryptedToken, loaded[0].EncryptedToken);
                Equal(profile.LastConnectedAt.Value.ToString("O"), loaded[0].LastConnectedAt.Value.ToString("O"));
                Equal(secret, HostProfileStore.DecryptToken(loaded[0].EncryptedToken));

                profile.Name = "重命名";
                profile.LastConnectedAt = null;
                store.Save(new[] { profile });
                loaded = new HostProfileStore(path).Load();
                Equal("重命名", loaded[0].Name);
                Equal<DateTimeOffset?>(null, loaded[0].LastConnectedAt);
                Equal(1, Directory.GetFiles(Path.GetDirectoryName(path)).Length);
            });
        }

        private static void ProfileRejectsPlainToken()
        {
            InProfileDirectory((path, store) =>
            {
                store.Save(new[] { new HostProfile { Id = "previous", EncryptedToken = HostProfileStore.EncryptToken("test token") } });
                string before = File.ReadAllText(path);
                // 纯粹检查 Base64 不能阻止误传明文：该字符串本身符合 Base64 语法。
                RejectInput(() => store.Save(new[] { new HostProfile { Id = "invalid", EncryptedToken = "plainToken12" } }),
                    "保存了不是当前用户 DPAPI 密文的 Token");
                Equal(before, File.ReadAllText(path));
                Equal(1, Directory.GetFiles(Path.GetDirectoryName(path)).Length);
            });
        }

        private static void ProfileKeepsUnreadableToken()
        {
            InProfileDirectory((path, store) =>
            {
                string encrypted = HostProfileStore.EncryptToken("previous account fixture token");
                var profiles = new[]
                {
                    new HostProfile { Id = "other", EncryptedToken = encrypted },
                    new HostProfile { Id = "current", EncryptedToken = HostProfileStore.EncryptToken("test token") }
                };
                store.Save(profiles);
                byte[] invalid = Convert.FromBase64String(encrypted);
                invalid[invalid.Length - 1] ^= 0xFF;
                string unreadable = Convert.ToBase64String(invalid);
                RejectInput(() => HostProfileStore.DecryptToken(unreadable), "测试数据应当保留 DPAPI 头但无法解密");
                File.WriteAllText(path, File.ReadAllText(path).Replace(encrypted, unreadable));

                var loaded = store.Load();
                loaded[1].Name = "已修复的档案";
                store.Save(loaded);
                loaded = store.Load();
                Equal(unreadable, loaded[0].EncryptedToken);
                Equal("已修复的档案", loaded[1].Name);

                loaded[1].EncryptedToken = unreadable;
                RejectInput(() => store.Save(loaded), "不得将不可解的 DPAPI 数据写入新的档案记录");
            });
        }

        private static void TlsRequiresModernProtocols()
        {
            SecurityProtocolType previous = ServicePointManager.SecurityProtocol;
            try
            {
                TlsBootstrap.Configure();
                int enabled = (int)ServicePointManager.SecurityProtocol;
                Check(enabled == 3072 || enabled == (3072 | 12288), "启用了低于 TLS 1.2 的协议，或未启用 TLS 1.2");
            }
            finally { ServicePointManager.SecurityProtocol = previous; }
        }

        private static void CertificateUsesSystemTrust()
        {
            using (var cert = CreateCertificate())
            {
                var validator = new CertificatePinValidator(null, _ => throw new InvalidOperationException("不应询问"));
                Check(validator.Validate(cert, SslPolicyErrors.None), "未尊重系统证书验证通过");
                Equal<string>(null, validator.TrustedFingerprint);
                using (var sha256 = SHA256.Create())
                    Equal(BitConverter.ToString(sha256.ComputeHash(cert.RawData)).Replace('-', ':'), validator.ObservedFingerprint);
            }
        }

        private static void CertificateTrustOnFirstUse()
        {
            using (var cert = CreateCertificate())
            {
                string fingerprint;
                using (var sha256 = SHA256.Create()) fingerprint = BitConverter.ToString(sha256.ComputeHash(cert.RawData)).Replace('-', ':');
                int prompts = 0;
                var validator = new CertificatePinValidator(null, prompt =>
                {
                    ++prompts;
                    Check(!prompt.IsChanged && prompt.PreviousFingerprint == null, "首次连接不是证书变更");
                    Equal(cert.Subject, prompt.Subject);
                    Equal(cert.NotBefore, prompt.NotBefore);
                    Equal(cert.NotAfter, prompt.NotAfter);
                    Equal(fingerprint, prompt.Fingerprint);
                    return true;
                });
                Equal(fingerprint, CertificatePinValidator.GetSha256(cert));
                Check(validator.Validate(cert, SelfSignedErrors), "已确认的自签名证书不应拒绝");
                Check(validator.Validate(cert, SelfSignedErrors), "同一指纹应被复用");
                Equal(fingerprint, validator.TrustedFingerprint);
                Equal(1, prompts);
            }
        }

        private static void CertificateRejectsFirstUse()
        {
            using (var cert = CreateCertificate())
            {
                var validator = new CertificatePinValidator(null, _ => false);
                Check(!validator.Validate(cert, SelfSignedErrors), "用户已拒绝自签名证书");
                Equal<string>(null, validator.TrustedFingerprint);
            }
        }

        private static void CertificateAcceptsMatchingPin()
        {
            using (var cert = CreateCertificate())
            {
                string pin = CertificatePinValidator.GetSha256(cert);
                var validator = new CertificatePinValidator(pin.Replace(":", "").ToLowerInvariant(),
                    _ => throw new InvalidOperationException("匹配的指纹不应询问"));
                Check(validator.Validate(cert, SelfSignedErrors), "历史指纹匹配应放行仍然有效的 Agent 证书");
                Equal(pin, validator.ObservedFingerprint);
            }
        }

        private static void CertificateWarnsOnChangedPin()
        {
            using (var cert = CreateCertificate())
            {
                int warnings = 0;
                var validator = new CertificatePinValidator(OtherFingerprint, prompt =>
                {
                    ++warnings;
                    Check(prompt.IsChanged, "未标识指纹变更");
                    Equal(OtherFingerprint, prompt.PreviousFingerprint);
                    Equal(CertificatePinValidator.GetSha256(cert), prompt.Fingerprint);
                    return true;
                });
                Check(!validator.Validate(cert, SslPolicyErrors.None), "有效系统 CA 不能覆盖历史指纹变更");
                Equal(1, warnings);
                Equal(OtherFingerprint, validator.TrustedFingerprint);
            }
        }

        private static void CertificateRejectsMalformedPin()
        {
            using (var cert = CreateCertificate())
            {
                foreach (string invalid in new[] { "invalid-pin", "   " })
                {
                    CertificateTrustPrompt warning = null;
                    var validator = new CertificatePinValidator(invalid, prompt => { warning = prompt; return true; });
                    Check(!validator.Validate(cert, SslPolicyErrors.None), "不合法的非空历史指纹不能被视为没有指纹");
                    Check(warning?.IsChanged == true, "不合法的历史指纹没有告警");
                }
            }
        }

        private static void CertificateRequiresValidDates()
        {
            using (var expired = CreateCertificate(-2, -1))
            using (var future = CreateCertificate(1, 2))
            {
                foreach (var invalid in new[] { expired, future })
                {
                    var pinned = new CertificatePinValidator(CertificatePinValidator.GetSha256(invalid), _ => true);
                    var fresh = new CertificatePinValidator(null, _ => true);
                    Check(!pinned.Validate(invalid, SelfSignedErrors), "指纹不能覆盖证书有效期错误");
                    Check(!fresh.Validate(invalid, SelfSignedErrors), "首次确认不能覆盖证书有效期错误");
                }
                var validator = new CertificatePinValidator(null, _ => true);
                Check(!validator.Validate(null, SslPolicyErrors.RemoteCertificateNotAvailable), "缺失证书时必须拒绝");
            }
        }

        private static void CertificateConfirmationIsThreadSafe()
        {
            using (var cert = CreateCertificate())
            using (var other = CreateCertificate())
            {
                CertificatePinValidator validator = null;
                int confirmations = 0;
                validator = new CertificatePinValidator(null, prompt =>
                {
                    if (++confirmations != 1) return false;
                    // 模拟同步 UI Invoke 需要在 UI 线程读取属性再返回。
                    var uiRead = Task.Run(() => validator.ObservedFingerprint == prompt.Fingerprint && validator.TrustedFingerprint == null);
                    Check(uiRead.Wait(TimeSpan.FromSeconds(5)) && uiRead.Result, "证书回调持锁阻塞 UI 属性读取");
                    var competing = Task.Run(() => validator.Validate(other, SelfSignedErrors));
                    Check(competing.Wait(TimeSpan.FromSeconds(5)) && !competing.Result, "另一证书在确认期间被接受或等待 UI");
                    return true;
                });
                Check(validator.Validate(cert, SelfSignedErrors), "原确认应完成");
                Equal(CertificatePinValidator.GetSha256(cert), validator.TrustedFingerprint);
                Equal(1, confirmations);
            }
        }

        private static X509Certificate2 CreateCertificate(int startDays = -1, int endDays = 1)
        {
            using (var key = new RSACng(2048))
            {
                var request = new CertificateRequest("CN=Storage Agent", key, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
                DateTimeOffset now = DateTimeOffset.UtcNow;
                return request.CreateSelfSigned(now.AddDays(startDays), now.AddDays(endDays));
            }
        }

        private static void InProfileDirectory(Action<string, HostProfileStore> exercise)
        {
            string directory = Path.Combine(Path.GetTempPath(), "storage-console-security-" + Guid.NewGuid().ToString("N"));
            string path = Path.Combine(directory, "profiles.json");
            try { exercise(path, new HostProfileStore(path)); }
            finally { if (Directory.Exists(directory)) Directory.Delete(directory, true); }
        }

        private static void RejectInput(Action action, string message)
        {
            try { action(); }
            catch (Exception ex) when (ex is ArgumentException || ex is FormatException || ex is CryptographicException) { return; }
            throw new InvalidOperationException(message);
        }

        private static void Equal<T>(T expected, T actual)
        {
            Check(object.Equals(expected, actual), "预期 " + expected + "，实际 " + actual);
        }

        private static void Check(bool value, string message)
        {
            if (!value) throw new InvalidOperationException(message);
        }
    }
}
