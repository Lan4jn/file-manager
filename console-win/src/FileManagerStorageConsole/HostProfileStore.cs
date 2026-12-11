using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Web.Script.Serialization;

namespace FileManagerStorageConsole
{
    public sealed class HostProfile
    {
        public string Id { get; set; }
        public string Name { get; set; }
        public string BaseUrl { get; set; }
        public string EncryptedToken { get; set; }
        public string TrustedCertSha256 { get; set; }
        public DateTimeOffset? LastConnectedAt { get; set; }
    }

    public sealed class HostProfileStore
    {
        private static readonly Encoding Utf8 = new UTF8Encoding(false, true);
        private readonly string path;

        public HostProfileStore(string path = null)
        {
            this.path = Path.GetFullPath(path ?? Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                "FileManagerStorageConsole", "profiles.json"));
        }

        public List<HostProfile> Load()
        {
            string json;
            try { json = File.ReadAllText(path, Utf8); }
            catch (FileNotFoundException) { return new List<HostProfile>(); }
            catch (DirectoryNotFoundException) { return new List<HostProfile>(); }

            var profiles = new JavaScriptSerializer().Deserialize<List<ProfileRecord>>(json);
            if (profiles == null || profiles.Any(profile => profile == null))
                throw new FormatException("主机档案必须是 JSON 对象数组。");
            return profiles.Select(profile => new HostProfile
            {
                Id = profile.Id,
                Name = profile.Name,
                BaseUrl = profile.BaseUrl,
                EncryptedToken = profile.EncryptedToken,
                TrustedCertSha256 = profile.TrustedCertSha256,
                LastConnectedAt = profile.LastConnectedAt == null ? (DateTimeOffset?)null :
                    DateTimeOffset.ParseExact(profile.LastConnectedAt, "O", CultureInfo.InvariantCulture)
            }).ToList();
        }

        public void Save(IEnumerable<HostProfile> profiles)
        {
            if (profiles == null) throw new ArgumentNullException(nameof(profiles));
            var records = profiles.Select(profile => new ProfileRecord
            {
                Id = profile.Id,
                Name = profile.Name,
                BaseUrl = profile.BaseUrl,
                EncryptedToken = profile.EncryptedToken,
                TrustedCertSha256 = profile.TrustedCertSha256,
                LastConnectedAt = profile.LastConnectedAt?.ToString("O", CultureInfo.InvariantCulture)
            }).ToList();
            List<HostProfile> existingProfiles = null;
            foreach (var record in records)
            {
                if (string.IsNullOrEmpty(record.EncryptedToken)) continue;
                // Reject even Base64-shaped plaintext before creating a temporary file.
                byte[] encrypted = Convert.FromBase64String(record.EncryptedToken);
                try
                {
                    byte[] token = ProtectedData.Unprotect(encrypted, null, DataProtectionScope.CurrentUser);
                    Array.Clear(token, 0, token.Length);
                }
                catch (CryptographicException) when (HasDpapiHeader(encrypted))
                {
                    // Another account's original DPAPI record can remain so profiles can be repaired one at a time.
                    if (existingProfiles == null) existingProfiles = Load();
                    if (!existingProfiles.Any(old => old.Id == record.Id && old.EncryptedToken == record.EncryptedToken)) throw;
                }
            }
            byte[] json = Utf8.GetBytes(new JavaScriptSerializer().Serialize(records));
            string directory = Path.GetDirectoryName(path);
            Directory.CreateDirectory(directory);
            string temporary = Path.Combine(directory, Guid.NewGuid().ToString("N") + ".tmp");
            var output = new FileStream(temporary, FileMode.CreateNew, FileAccess.Write, FileShare.None);
            try
            {
                using (output)
                {
                    output.Write(json, 0, json.Length);
                    output.Flush(true);
                }
                if (File.Exists(path)) File.Replace(temporary, path, null);
                else File.Move(temporary, path);
            }
            finally { File.Delete(temporary); }
        }

        private static bool HasDpapiHeader(byte[] data)
        {
            // Little-endian DPAPI blob version 1 and default provider GUID df9d8cd0-1501-11d1-8c7a-00c04fc297eb.
            byte[] header = { 1, 0, 0, 0, 0xd0, 0x8c, 0x9d, 0xdf, 1, 0x15, 0xd1, 0x11, 0x8c, 0x7a, 0, 0xc0, 0x4f, 0xc2, 0x97, 0xeb };
            return data.Length > header.Length && data.Take(header.Length).SequenceEqual(header);
        }

        public static string EncryptToken(string token)
        {
            if (token == null) return null;
            byte[] bytes = Utf8.GetBytes(token);
            try { return Convert.ToBase64String(ProtectedData.Protect(bytes, null, DataProtectionScope.CurrentUser)); }
            finally { Array.Clear(bytes, 0, bytes.Length); }
        }

        public static string DecryptToken(string encryptedToken)
        {
            if (string.IsNullOrEmpty(encryptedToken)) return encryptedToken;
            byte[] bytes = UnprotectToken(encryptedToken);
            try { return Utf8.GetString(bytes); }
            finally { Array.Clear(bytes, 0, bytes.Length); }
        }

        private static byte[] UnprotectToken(string encryptedToken)
        {
            return ProtectedData.Unprotect(Convert.FromBase64String(encryptedToken), null, DataProtectionScope.CurrentUser);
        }

        public static Uri NormalizeBaseUrl(string baseUrl)
        {
            string value = (baseUrl ?? string.Empty).Trim();
            int schemeLength = value.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ? 8 :
                value.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ? 7 : 0;
            // Uri canonicalizes /a/.., treats backslashes as slashes and can erase empty userinfo.
            // Validate the original authority before asking Uri to normalize the origin.
            string authority = value.Substring(schemeLength);
            if (authority.EndsWith("/", StringComparison.Ordinal)) authority = authority.Substring(0, authority.Length - 1);
            if (schemeLength == 0 || authority.Length == 0 || authority.IndexOfAny(new[] { '/', '\\', '@', '?', '#', '%' }) >= 0 ||
                authority.Any(c => char.IsWhiteSpace(c) || char.IsControl(c)) ||
                !Uri.TryCreate(value, UriKind.Absolute, out var uri) || !uri.IsWellFormedOriginalString() || uri.Host.Length == 0)
                throw new ArgumentException("请输入绝对 HTTP(S) 地址；不可包含用户信息、路径、查询参数或片段。", nameof(baseUrl));

            return uri;
        }

        // Store the instant and its original offset losslessly instead of the legacy JSON date format.
        private sealed class ProfileRecord
        {
            public string Id { get; set; }
            public string Name { get; set; }
            public string BaseUrl { get; set; }
            public string EncryptedToken { get; set; }
            public string TrustedCertSha256 { get; set; }
            public string LastConnectedAt { get; set; }
        }
    }
}
