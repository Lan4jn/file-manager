using System;
using System.Collections.Generic;
using System.Globalization;
using System.Text;
using System.Text.RegularExpressions;

namespace FileManagerStorageConsole
{
    public sealed class ImportZoneInput
    {
        public string PhysicalName { get; set; }
        public string DisplayName { get; set; }
        public string SuggestedName { get; set; }
        public string Description { get; set; }
        public bool ReadOnly { get; set; }
        public bool AlreadyImported { get; set; }
    }

    public sealed class CapacityInfo
    {
        internal CapacityInfo(long used, int percent)
        {
            Used = used;
            Percent = percent;
        }

        public long Used { get; }
        public int Percent { get; }
    }

    public static class PayloadBuilder
    {
        private const long MaxSafeInteger = 9007199254740991L;
        private const int MinChunkSize = 65536;
        private const int MaxChunkSize = 4194304;
        private const string KeyRingError = "密钥环必须是 JSON 对象，键为密钥 ID，值为字符串。";
        private static readonly CultureInfo Chinese = CultureInfo.GetCultureInfo("zh-CN");
        private static readonly CultureInfo Invariant = CultureInfo.InvariantCulture;
        private static readonly string[] Units = { "B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB" };
        private static readonly char[] FormWhitespace = " \t\r\n\v\f\u00A0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF".ToCharArray();
        // 物理名称由 Java String.isBlank/strip 判断，与表单的 JavaScript trim 不同。
        private static readonly char[] JavaWhitespace =
            " \t\r\n\v\f\u001C\u001D\u001E\u001F\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2008\u2009\u200A\u2028\u2029\u205F\u3000".ToCharArray();
        private static readonly Regex DecimalText = new Regex(@"\A([+-]?)([0-9]*)(?:\.([0-9]*))?(?:[eE]([+-]?[0-9]+))?\z", RegexOptions.CultureInvariant);
        private static readonly Regex RemoteCertificatePin = new Regex(@"\A(?:[0-9A-F]{2}:){31}[0-9A-F]{2}\z", RegexOptions.CultureInvariant);
        private static readonly Dictionary<string, HashSet<string>> FieldsByType =
            new Dictionary<string, HashSet<string>>(StringComparer.Ordinal)
            {
                { "FS", Fields("rootDir", "minFreeSpaceBytes", "trashRetentionDays") },
                { "MINIO", Fields("endpoint", "publicUrl", "accessKey", "secretKey", "connectTimeoutMs", "writeTimeoutMs", "readTimeoutMs") },
                { "REMOTE_AGENT", Fields("endpoint", "certSha256", "dataToken", "publicUrl", "connectTimeoutMs", "writeTimeoutMs", "readTimeoutMs") },
                { "LOCAL_ENCRYPTED", Fields("rootDir", "minFreeSpaceBytes", "trashRetentionDays", "encryptionEnabled",
                    "chunkSizeBytes", "activeKeyId", "masterKey", "masterKeyFile", "keyRing") }
            };

        public static Dictionary<string, object> BuildSourcePayload(string name, string type, string description,
            bool readOnly, IDictionary<string, object> config, bool isEditing = false)
        {
            return new Dictionary<string, object>
            {
                { "name", TrimForm(name) }, { "type", type }, { "description", description ?? "" },
                { "readOnly", readOnly }, { "config", BuildConfig(type, config, isEditing) }
            };
        }

        public static Dictionary<string, object> BuildTestDatasourcePayload(string datasourceId)
        {
            if (TrimForm(datasourceId).Length == 0) throw new ArgumentException("请选择要测试的数据源。", "datasourceId");
            return new Dictionary<string, object> { { "id", datasourceId } };
        }

        public static Dictionary<string, object> BuildTestDatasourcePayload(string datasourceId, string type,
            bool readOnly, IDictionary<string, object> config)
        {
            // 服务端仅用 id 读取已保存的配置，并把本次配置叠加在其上。
            bool isEditing = TrimForm(datasourceId).Length != 0;
            var payload = new Dictionary<string, object>
            {
                { "type", type }, { "readOnly", readOnly }, { "config", BuildConfig(type, config, isEditing) }
            };
            if (isEditing) payload.Add("id", datasourceId);
            return payload;
        }

        public static Dictionary<string, object> BuildReplicaPayload(string replicaDatasourceId, string replicaPhysicalName,
            string syncMode, int priority, bool enabled)
        {
            var physical = (replicaPhysicalName ?? string.Empty).Trim(JavaWhitespace);
            if ((replicaDatasourceId ?? string.Empty).Trim(JavaWhitespace).Length == 0)
                throw new ArgumentException("请选择副本数据源。", nameof(replicaDatasourceId));
            if (physical.Length == 0 || physical.Length > 255)
                throw new ArgumentException("副本物理名称必须为 1 至 255 个字符。", nameof(replicaPhysicalName));
            if (syncMode != "ASYNC" && syncMode != "SYNC")
                throw new ArgumentException("请选择有效的同步模式。", nameof(syncMode));
            if (priority < 0)
                throw new ArgumentException("优先级不能为负数。", nameof(priority));
            return new Dictionary<string, object>
            {
                { "replicaDatasourceId", replicaDatasourceId }, { "replicaPhysicalName", physical }, { "syncMode", syncMode },
                { "priority", priority }, { "enabled", enabled }
            };
        }

        public static Dictionary<string, object> BuildZonePayload(string datasourceId, string name, string physicalName,
            string description, bool readOnly)
        {
            var physical = TrimForm(physicalName);
            return new Dictionary<string, object>
            {
                { "datasourceId", datasourceId }, { "name", TrimForm(name) },
                // 空字符串会被拒绝；null 才让服务端自动生成物理名称。
                { "physicalName", physical.Length == 0 ? null : physical },
                { "description", description ?? "" }, { "readOnly", readOnly }
            };
        }

        public static Dictionary<string, object> BuildImportPayload(IEnumerable<ImportZoneInput> entries)
        {
            if (entries == null) throw new ArgumentNullException("entries");
            var seen = new HashSet<string>(StringComparer.Ordinal);
            var items = new List<Dictionary<string, object>>();
            foreach (var entry in entries)
            {
                if (entry == null || entry.AlreadyImported) continue;
                var physical = entry.PhysicalName;
                if (physical == null || physical.Trim(JavaWhitespace).Length == 0 || !seen.Add(physical)) continue;
                var display = TrimForm(entry.DisplayName);
                if (display.Length == 0) display = TrimForm(entry.SuggestedName);
                if (display.Length == 0) display = TrimForm(physical);
                if (display.Length == 0) display = physical;
                items.Add(new Dictionary<string, object>
                {
                    { "physicalName", physical }, { "displayName", display },
                    { "description", entry.Description ?? "" }, { "readOnly", entry.ReadOnly }
                });
            }
            return new Dictionary<string, object> { { "items", items } };
        }

        public static string FormatBytes(long? value)
        {
            if (!value.HasValue || value.Value < 0) return "—";
            decimal size = value.Value;
            int unit = 0;
            while (size >= 1024 && unit < Units.Length - 1)
            {
                size /= 1024;
                unit++;
            }
            return Math.Round(size, 1, MidpointRounding.AwayFromZero).ToString("#,0.#", Chinese) + " " + Units[unit];
        }

        public static string FormatCount(long? value)
        {
            return !value.HasValue || value.Value < 0 ? "—" : value.Value.ToString("N0", Chinese);
        }

        public static CapacityInfo Capacity(long? usable, long? total)
        {
            if (!usable.HasValue || !total.HasValue || usable.Value < 0 || total.Value <= 0) return null;
            long used = Math.Max(0, total.Value - usable.Value);
            int percent = (int)Math.Round((double)used / total.Value * 100, MidpointRounding.AwayFromZero);
            return new CapacityInfo(used, percent);
        }

        private static HashSet<string> Fields(params string[] values)
        {
            return new HashSet<string>(values, StringComparer.Ordinal);
        }

        private static Dictionary<string, object> BuildConfig(string type, IDictionary<string, object> input, bool isEditing)
        {
            HashSet<string> allowed;
            if (type == null || !FieldsByType.TryGetValue(type, out allowed))
                throw new ArgumentException("请选择有效的数据源类型。", "type");
            var config = new Dictionary<string, object>(StringComparer.Ordinal);
            if (input == null) input = config;
            // 核对输入键本身，即使调用方用了不区分大小写的字典也不放宽白名单。
            foreach (var field in input)
            {
                var key = field.Key;
                var value = field.Value;
                if (value == null || !allowed.Contains(key)) continue;
                var text = value as string;
                switch (key)
                {
                    case "accessKey":
                    case "secretKey":
                    case "masterKey":
                    case "masterKeyFile":
                        if (IsNewSecret(text)) config.Add(key, text);
                        break;
                    case "dataToken":
                        if (text == null || TrimForm(text).StartsWith("enc:", StringComparison.Ordinal))
                            throw new ArgumentException("dataToken 必须是令牌或 env:/file: 引用，不能提交存储密文。", key);
                        if (IsNewSecret(text))
                        {
                            if (!text.StartsWith("env:", StringComparison.Ordinal) && !text.StartsWith("file:", StringComparison.Ordinal))
                                foreach (char ch in text)
                                    if (ch < '!' || ch > '~')
                                        throw new ArgumentException("dataToken 的明文必须使用不含空格的可打印 ASCII 字符。", key);
                            config.Add(key, text);
                        }
                        break;
                    case "minFreeSpaceBytes":
                    case "trashRetentionDays":
                    case "connectTimeoutMs":
                    case "writeTimeoutMs":
                    case "readTimeoutMs":
                    case "chunkSizeBytes":
                        if (text != null && TrimForm(text).Length == 0) break;
                        config.Add(key, NormalizeNumber(key, value));
                        break;
                    case "keyRing":
                        if (text == null) throw InvalidKeyRing();
                        if (TrimForm(text).Length == 0) break;
                        var ring = ReadKeyRing(text);
                        if (ring.Count != 0) config.Add(key, ring);
                        break;
                    case "encryptionEnabled":
                        if (!(value is bool)) throw new ArgumentException("encryptionEnabled 必须是布尔值。");
                        config.Add(key, value);
                        break;
                    default:
                        if (text == null) throw new ArgumentException(key + " 必须是字符串。");
                        if (key != "rootDir") text = TrimForm(text);
                        if (key != "activeKeyId" || text.Length != 0) config.Add(key, text);
                        break;
                }
            }
            if (type == "REMOTE_AGENT") ValidateRemoteConfig(config, isEditing);
            return config;
        }

        private static void ValidateRemoteConfig(Dictionary<string, object> config, bool isEditing)
        {
            bool hasEndpoint = config.TryGetValue("endpoint", out object endpoint);
            bool hasPin = config.TryGetValue("certSha256", out object pinValue);
            var pin = hasPin ? ((string)pinValue).ToUpperInvariant() : string.Empty;
            if (hasEndpoint || !isEditing)
            {
                var uri = ValidateRemoteUrl((string)endpoint ?? string.Empty, "endpoint", originOnly: true);
                if (pin.Length > 0 && uri.Scheme != Uri.UriSchemeHttps)
                    throw new ArgumentException("certSha256 只能用于 HTTPS 端点。", "certSha256");
                // 编辑时未提交指纹可由服务端复用同端点的已存指纹；显式清空则拒绝。
                if (uri.Scheme == Uri.UriSchemeHttps && pin.Length == 0 && (hasPin || !isEditing))
                    throw new ArgumentException("HTTPS 端点必须填写证书的 SHA-256 指纹。", "certSha256");
            }
            if (hasPin)
            {
                if (pin.Length > 0 && !RemoteCertificatePin.IsMatch(pin))
                    throw new ArgumentException("certSha256 必须为 32 组以冒号分隔的十六进制字节。", "certSha256");
                config["certSha256"] = pin;
            }
            if (config.TryGetValue("publicUrl", out object publicUrl) && ((string)publicUrl).Length > 0)
                ValidateRemoteUrl((string)publicUrl, "publicUrl", originOnly: false);
            // 编辑或测试已保存数据源时，省略空白/掩码 token，留给服务端合并旧值并校验端点变更。
            if (!isEditing && !config.ContainsKey("dataToken"))
                throw new ArgumentException("新建远程 Agent 数据源必须填写 dataToken。", "dataToken");
        }

        private static Uri ValidateRemoteUrl(string value, string key, bool originOnly)
        {
            int schemeLength = value.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ? 8 :
                value.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ? 7 : 0;
            int pathStart = value.IndexOf('/', schemeLength);
            string authority = pathStart < 0 ? value.Substring(schemeLength) : value.Substring(schemeLength, pathStart - schemeLength);
            // 检查原始 URI，避免 .NET 在解析时归一化端点路径或隐藏空用户信息。
            if (schemeLength == 0 || authority.Length == 0 || authority.EndsWith(":", StringComparison.Ordinal) ||
                authority.IndexOfAny(new[] { '@', '%' }) >= 0 || value.IndexOfAny(new[] { '\\', '?', '#' }) >= 0 ||
                (originOnly && pathStart >= 0 && pathStart != value.Length - 1) ||
                !Uri.TryCreate(value, UriKind.Absolute, out var uri) || !uri.IsWellFormedOriginalString() || uri.Host.Length == 0 || uri.Port == 0)
                throw new ArgumentException(key + " 必须为不含用户信息、查询或片段的 HTTP(S) 地址。端点也不可包含路径。", key);

            return uri;
        }

        private static object NormalizeNumber(string key, object value)
        {
            long number;
            if (!TryReadInteger(value, out number)) throw new ArgumentException(key + " 必须是非负安全整数。");
            if (key == "minFreeSpaceBytes") return number;
            if (key == "chunkSizeBytes" && (number < MinChunkSize || number > MaxChunkSize))
                throw new ArgumentException("chunkSizeBytes 必须介于 65536 与 4194304 之间。");
            if (number > int.MaxValue) throw new ArgumentException(key + " 不能超过 2147483647。");
            return (int)number;
        }

        private static bool TryReadInteger(object value, out long result)
        {
            result = 0;
            var text = value as string;
            if (text != null) return TryReadIntegerText(TrimForm(text), out result);
            if (value.GetType().IsEnum) return false;
            switch (Type.GetTypeCode(value.GetType()))
            {
                case TypeCode.Double:
                case TypeCode.Single:
                    var floating = Convert.ToDouble(value, Invariant);
                    if (!(floating >= 0 && floating <= MaxSafeInteger) || Math.Truncate(floating) != floating) return false;
                    result = (long)floating;
                    return true;
                case TypeCode.Decimal:
                case TypeCode.SByte:
                case TypeCode.Byte:
                case TypeCode.Int16:
                case TypeCode.UInt16:
                case TypeCode.Int32:
                case TypeCode.UInt32:
                case TypeCode.Int64:
                case TypeCode.UInt64:
                    var number = Convert.ToDecimal(value, Invariant);
                    if (number < 0 || number > MaxSafeInteger || Math.Truncate(number) != number) return false;
                    result = (long)number;
                    return true;
                default:
                    return false;
            }
        }

        private static bool TryReadIntegerText(string text, out long result)
        {
            result = 0;
            var match = DecimalText.Match(text);
            if (!match.Success) return false;
            var fraction = match.Groups[3].Value;
            var digits = match.Groups[2].Value + fraction;
            if (digits.Length == 0) return false;
            digits = digits.TrimStart('0');
            if (digits.Length == 0) return true;
            if (match.Groups[1].Value == "-") return false;
            int exponent = 0;
            if (match.Groups[4].Success && !int.TryParse(match.Groups[4].Value, NumberStyles.AllowLeadingSign, Invariant, out exponent))
                return false;
            // 文本按十进制原值判断，避免浮点解析将分数舍入为整数、或将超界值舍入回界内。
            var significant = digits.TrimEnd('0');
            long zeroes = (long)exponent - fraction.Length + digits.Length - significant.Length;
            if (zeroes < 0 || significant.Length + zeroes > 16) return false;
            result = long.Parse(significant.PadRight(significant.Length + (int)zeroes, '0'), Invariant);
            return result <= MaxSafeInteger;
        }

        private static string TrimForm(string text)
        {
            return text == null ? "" : text.Trim(FormWhitespace);
        }

        private static bool IsNewSecret(string value)
        {
            foreach (char ch in TrimForm(value))
                if (ch != '*' && ch != '•' && ch != '●') return true;
            return false;
        }

        // JavaScriptSerializer accepts single-quoted strings and unquoted keys. A key ring needs only the
        // flat JSON grammar below, with no type-metadata handling or permissive coercion.
        private static Dictionary<string, string> ReadKeyRing(string text)
        {
            var ring = new Dictionary<string, string>(StringComparer.Ordinal);
            int pos = 0;
            if (!Take(text, ref pos, '{')) throw InvalidKeyRing();
            if (!Take(text, ref pos, '}'))
            {
                do
                {
                    var key = ReadJsonString(text, ref pos);
                    if (!Take(text, ref pos, ':')) throw InvalidKeyRing();
                    var value = ReadJsonString(text, ref pos);
                    if (IsNewSecret(value)) ring[key] = value;
                    else ring.Remove(key); // 与 JSON.parse 一样，重复键以最后一个成员为准。
                } while (Take(text, ref pos, ','));
                if (!Take(text, ref pos, '}')) throw InvalidKeyRing();
            }
            SkipJsonWhitespace(text, ref pos);
            if (pos != text.Length) throw InvalidKeyRing();
            return ring;
        }

        private static string ReadJsonString(string text, ref int pos)
        {
            if (!Take(text, ref pos, '"')) throw InvalidKeyRing();
            var result = new StringBuilder();
            while (pos < text.Length)
            {
                char ch = text[pos++];
                if (ch == '"') return result.ToString();
                if (ch < ' ') throw InvalidKeyRing();
                if (ch == '\\')
                {
                    if (pos == text.Length) throw InvalidKeyRing();
                    switch (text[pos++])
                    {
                        case '"': ch = '"'; break;
                        case '\\': ch = '\\'; break;
                        case '/': ch = '/'; break;
                        case 'b': ch = '\b'; break;
                        case 'f': ch = '\f'; break;
                        case 'n': ch = '\n'; break;
                        case 'r': ch = '\r'; break;
                        case 't': ch = '\t'; break;
                        case 'u':
                            if (text.Length - pos < 4) throw InvalidKeyRing();
                            int code = 0;
                            for (int i = 0; i < 4; i++)
                            {
                                int digit = "0123456789ABCDEF".IndexOf(char.ToUpperInvariant(text[pos++]));
                                if (digit < 0) throw InvalidKeyRing();
                                code = code * 16 + digit;
                            }
                            ch = (char)code;
                            break;
                        default: throw InvalidKeyRing();
                    }
                }
                result.Append(ch);
            }
            throw InvalidKeyRing();
        }

        private static bool Take(string text, ref int pos, char token)
        {
            SkipJsonWhitespace(text, ref pos);
            if (pos == text.Length || text[pos] != token) return false;
            pos++;
            return true;
        }

        private static void SkipJsonWhitespace(string text, ref int pos)
        {
            while (pos < text.Length && (text[pos] == ' ' || text[pos] == '\t' || text[pos] == '\r' || text[pos] == '\n')) pos++;
        }

        private static ArgumentException InvalidKeyRing()
        {
            return new ArgumentException(KeyRingError, "keyRing");
        }
    }
}
