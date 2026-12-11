using System;
using System.Collections.Generic;
using System.Linq;

namespace FileManagerStorageConsole.Tests
{
    internal static class PayloadTests
    {
        internal static void Run(Action<string, Action> test)
        {
            test("FS 保存仅发送该类型字段并保留服务器根目录原文", () =>
            {
                var payload = PayloadBuilder.BuildSourcePayload(" 数据源 ", "FS", " 描述 ", true,
                    new Dictionary<string, object>(StringComparer.OrdinalIgnoreCase)
                    {
                        { "rootDir", " /srv/files " }, { "minFreeSpaceBytes", "0" },
                        { "TrashRetentionDays", "7" }, { "endpoint", "https://example.test" },
                        { "enabled", false }, { "unknown", 8 }
                    });
                Keys(payload, "name", "type", "description", "readOnly", "config");
                Equal("数据源", payload["name"]);
                Equal("FS", payload["type"]);
                Equal(" 描述 ", payload["description"]);
                Equal(true, payload["readOnly"]);
                var config = Config(payload);
                Keys(config, "rootDir", "minFreeSpaceBytes");
                Equal(" /srv/files ", config["rootDir"]);
                Number(0, config["minFreeSpaceBytes"]);
            });

            test("不接受未支持的数据源类型或大小写别名", () =>
            {
                foreach (var type in new[] { null, "fs", " FS ", "S3", "__proto__" })
                    Reject(() => PayloadBuilder.BuildSourcePayload("数据源", type, null, false, null));
            });

            test("MinIO 省略掩码或留空凭据，保留引用并允许清除公开地址", () =>
            {
                var config = Config(PayloadBuilder.BuildSourcePayload("MinIO", "MINIO", null, false,
                    new Dictionary<string, object>
                    {
                        { "endpoint", " https://example.test:9000 " }, { "publicUrl", "  " },
                        { "accessKey", " \uFEFF*•●\u00A0 " }, { "secretKey", "file:/srv/key" },
                        { "rootDir", "/srv/files" }, { "connectTimeoutMs", "\t " }
                    }));
                Keys(config, "endpoint", "publicUrl", "secretKey");
                Equal("https://example.test:9000", config["endpoint"]);
                Equal("", config["publicUrl"]);
                Equal("file:/srv/key", config["secretKey"]);

                config = Config(PayloadBuilder.BuildSourcePayload("MinIO", "MINIO", null, false,
                    new Dictionary<string, object> { { "accessKey", "env:ACCESS" }, { "secretKey", "  " } }));
                Keys(config, "accessKey");
                Equal("env:ACCESS", config["accessKey"]);
            });

            test("远程 Agent payload — 规范化指纹，保留新令牌和公开路径，仅发送本类型字段", RemoteAgentSource);
            test("远程 Agent payload — 保留 endpoint 和 publicUrl 的 URL 结构校验", RemoteAgentUrls);
            test("远程 Agent payload — 非回环 HTTP publicUrl 可用于保存和测试", RemoteAgentHttpPublicUrl);
            test("远程 Agent payload — 新建回环 HTTPS 必须带 pin，编辑允许复用已存 pin", RemoteAgentHttpsPinRequired);
            test("远程 Agent payload — 非回环 HTTP 保存和测试允许留空指纹，仍需 Token", RemoteAgentHttpEndpoint);
            test("远程 Agent payload — 拒绝无效指纹、令牌和超时", RemoteAgentInvalidConfig);
            test("远程 Agent payload — 明文令牌限可打印 ASCII，保留引用", RemoteAgentLiteralToken);
            test("副本物理名称 — 保留 Java 接受的 BOM 与不换行空格", ReplicaPhysicalName);
            test("远程 Agent 编辑保存 — 空或掩码令牌不发送，新令牌可替换", RemoteAgentEdit);
            test("远程 Agent probe — 已保存配置的空或掩码令牌不发送", RemoteAgentProbe);

            test("数值使用非负安全整数并遵守 Java 字段范围", () =>
            {
                Number(9007199254740991L, Numeric("FS", "minFreeSpaceBytes", "9007199254740991"));
                Number(9007199254740991L, Numeric("FS", "minFreeSpaceBytes", 9007199254740991L));
                Number(2147483647, Numeric("FS", "trashRetentionDays", "2147483647"));
                foreach (var timeout in new[] { "connectTimeoutMs", "writeTimeoutMs", "readTimeoutMs" })
                {
                    Number(2147483647, Numeric("MINIO", timeout, 2147483647L));
                    Reject(() => Numeric("MINIO", timeout, "2147483648"));
                }
                Number(1000, Numeric("MINIO", "readTimeoutMs", "1e3"));
                Number(65536, Numeric("LOCAL_ENCRYPTED", "chunkSizeBytes", "65536"));
                Number(4194304, Numeric("LOCAL_ENCRYPTED", "chunkSizeBytes", 4194304));
                Reject(() => Numeric("FS", "trashRetentionDays", 2147483648L));
                Reject(() => Numeric("LOCAL_ENCRYPTED", "chunkSizeBytes", "65535"));
                Reject(() => Numeric("LOCAL_ENCRYPTED", "chunkSizeBytes", 4194305));
                foreach (var input in new object[] { "9007199254740992", 9007199254740992L, -1, "1.5", "1,000",
                    "NaN", double.PositiveInfinity, true, "9007199254740991.01", "1.000000000000000000000000000001" })
                    Reject(() => Numeric("FS", "minFreeSpaceBytes", input));
            });

            test("本地加密保持布尔类型、修剪活动 ID 并筛掉密钥环里的掩码", () =>
            {
                var config = Config(PayloadBuilder.BuildSourcePayload("本地", "LOCAL_ENCRYPTED", null, false,
                    new Dictionary<string, object>
                    {
                        { "encryptionEnabled", false }, { "activeKeyId", " v2 " },
                        { "masterKey", "  ●*** " }, { "masterKeyFile", "file:/srv/key" },
                        { "keyRing", "{\"old\":\"\\u2022*●\",\"blank\":\" \",\"v\\u0032\":\"env:KEY\",\"v3\":\"file:\\/srv\\/key\",\"v4\":\"a*\\\"b\\\\c\\t\\n\",\"v5\":\"env:OLD\",\"v5\":\"env:NEW\"}" },
                        { "keys", "{\"wrong\":\"bad\"}" }, { "accessKey", "ignored" }
                    }));
                Keys(config, "encryptionEnabled", "activeKeyId", "masterKeyFile", "keyRing");
                Equal(false, config["encryptionEnabled"]);
                Equal("v2", config["activeKeyId"]);
                Equal("file:/srv/key", config["masterKeyFile"]);
                var ring = (IDictionary<string, string>)config["keyRing"];
                Equal(4, ring.Count);
                Equal("env:KEY", ring["v2"]);
                Equal("file:/srv/key", ring["v3"]);
                Equal("a*\"b\\c\t\n", ring["v4"]);
                Equal("env:NEW", ring["v5"]);
                Reject(() => Local("encryptionEnabled", "false"));
            });

            test("密钥环只接受严格的 JSON 字符串对象且异常不回显凭据", () =>
            {
                foreach (var input in new[] { "[]", "null", "\"秘密\"", "{\"v1\":null}", "{\"v1\":true}",
                    "{\"v1\":123}", "{\"v1\":{}}", "{\"v1\":[]}", "{'v1':'秘密'}", "{v1:\"秘密\"}",
                    "{\"v1\":\"秘密\",}", "{\"v1\":\"秘密\"}{}", "{\"v1\":\"秘密\n\"}",
                    "{\"v1\":\"秘密\\x41\"}", "{\"v1\":\"秘密\\uZZZZ\"}", "{\u00A0\"v1\":\"秘密\"}",
                    "{\"v1\":1,\"v1\":\"秘密\"}", "/*评论*/{\"v1\":\"秘密\"}" })
                {
                    var error = Reject(() => Local("keyRing", input));
                    Equal(false, error.ToString().Contains("秘密"));
                }
                foreach (var input in new[] { "", " \t", "{}", "{\"v1\":\"\",\"v2\":\"*•●\"}" })
                    Keys(Local("keyRing", input));
            });

            test("连接测试按 id 绑定保存配置且不发送保存专用字段", () =>
            {
                var existing = PayloadBuilder.BuildTestDatasourcePayload("source-1");
                Keys(existing, "id");
                Equal("source-1", existing["id"]);
                var edited = PayloadBuilder.BuildTestDatasourcePayload("source-1", "MINIO", false,
                    new Dictionary<string, object>
                    {
                        { "endpoint", " https://example.test " }, { "accessKey", "****" }, { "name", "wrong" },
                        { "description", "wrong" }, { "enabled", false }, { "id", "wrong" }
                    });
                Keys(edited, "id", "type", "readOnly", "config");
                Equal("source-1", edited["id"]);
                Equal("MINIO", edited["type"]);
                Equal(false, edited["readOnly"]);
                Keys(Config(edited), "endpoint");
                var fresh = PayloadBuilder.BuildTestDatasourcePayload(null, "FS", true, null);
                Keys(fresh, "type", "readOnly", "config");
                Keys(Config(fresh));
            });

            test("创建文件区仅修剪显示和物理名称", () =>
            {
                var payload = PayloadBuilder.BuildZonePayload("src-1", " 混合文件 ", " folder ", " d ", true);
                Keys(payload, "datasourceId", "name", "physicalName", "description", "readOnly");
                Equal("src-1", payload["datasourceId"]);
                Equal("混合文件", payload["name"]);
                Equal("folder", payload["physicalName"]);
                Equal(" d ", payload["description"]);
                Equal(true, payload["readOnly"]);
                Equal("", PayloadBuilder.BuildZonePayload("src-1", "name", "folder", null, false)["description"]);
            });

            test("创建文件区留空物理名称时交给服务器自动生成", () =>
            {
                foreach (var physicalName in new[] { null, "", " \t " })
                    Equal(null, PayloadBuilder.BuildZonePayload("src-1", "name", physicalName, null, false)["physicalName"]);
            });

            test("批量导入按扫描原始物理名滤重并依次回退显示名称", () =>
            {
                var payload = PayloadBuilder.BuildImportPayload(new[]
                {
                    new ImportZoneInput { PhysicalName = "skip", AlreadyImported = true },
                    new ImportZoneInput { PhysicalName = " dir ", DisplayName = " 显示 ", Description = " 保持 ", ReadOnly = true },
                    new ImportZoneInput { PhysicalName = " dir ", DisplayName = "ignored" },
                    new ImportZoneInput { PhysicalName = "case", DisplayName = " \t", SuggestedName = " 建议 " },
                    new ImportZoneInput { PhysicalName = "Case", SuggestedName = "  " }
                });
                Keys(payload, "items");
                var rows = ((IEnumerable<IDictionary<string, object>>)payload["items"]).ToArray();
                Equal(3, rows.Length);
                Keys(rows[0], "physicalName", "displayName", "description", "readOnly");
                Equal(" dir ", rows[0]["physicalName"]);
                Equal("显示", rows[0]["displayName"]);
                Equal(" 保持 ", rows[0]["description"]);
                Equal(true, rows[0]["readOnly"]);
                Equal("case", rows[1]["physicalName"]);
                Equal("建议", rows[1]["displayName"]);
                Equal("", rows[1]["description"]);
                Equal(false, rows[1]["readOnly"]);
                Equal("Case", rows[2]["displayName"]);
            });

            test("批量导入保留 Java 接受的纯不换行空格目录名", () =>
            {
                var payload = PayloadBuilder.BuildImportPayload(new[]
                {
                    new ImportZoneInput { PhysicalName = "\u00A0", SuggestedName = "\u00A0" },
                    new ImportZoneInput { PhysicalName = "\u2007" },
                    new ImportZoneInput { PhysicalName = "\u202F" },
                    new ImportZoneInput { PhysicalName = " \t" },
                    new ImportZoneInput { PhysicalName = "\u3000" },
                    new ImportZoneInput { PhysicalName = "\u001C" },
                    new ImportZoneInput { PhysicalName = "" },
                    new ImportZoneInput { PhysicalName = null }
                });
                var rows = ((IEnumerable<IDictionary<string, object>>)payload["items"]).ToArray();
                var expected = new[] { "\u00A0", "\u2007", "\u202F" };
                Equal(expected.Length, rows.Length);
                for (int i = 0; i < expected.Length; i++)
                {
                    Equal(expected[i], rows[i]["physicalName"]);
                    Equal(expected[i], rows[i]["displayName"]);
                }
            });

            test("字节和计数按 zh-CN 分组，二进制单位只保留一位小数", () =>
            {
                Equal("—", PayloadBuilder.FormatBytes(null));
                Equal("—", PayloadBuilder.FormatCount(-1));
                Equal("0 B", PayloadBuilder.FormatBytes(0));
                Equal("1,023 B", PayloadBuilder.FormatBytes(1023));
                Equal("1 KiB", PayloadBuilder.FormatBytes(1024));
                Equal("1.3 KiB", PayloadBuilder.FormatBytes(1280));
                Equal("1,024 KiB", PayloadBuilder.FormatBytes(1048575));
                Equal("8 EiB", PayloadBuilder.FormatBytes(long.MaxValue));
                Equal("1,234,567", PayloadBuilder.FormatCount(1234567));
                Equal("9,223,372,036,854,775,807", PayloadBuilder.FormatCount(long.MaxValue));
            });

            test("容量缺失或非法时返回空并使用 JavaScript 中点舍入", () =>
            {
                Equal(null, PayloadBuilder.Capacity(null, 1));
                Equal(null, PayloadBuilder.Capacity(1, null));
                Equal(null, PayloadBuilder.Capacity(0, 0));
                Equal(null, PayloadBuilder.Capacity(-1, 20));
                Equal(null, PayloadBuilder.Capacity(1, -1));
                var half = PayloadBuilder.Capacity(199, 200);
                Equal(1L, half.Used);
                Equal(1, half.Percent);
                var over = PayloadBuilder.Capacity(long.MaxValue, 1);
                Equal(0L, over.Used);
                Equal(0, over.Percent);
                var full = PayloadBuilder.Capacity(0, long.MaxValue);
                Equal(long.MaxValue, full.Used);
                Equal(100, full.Percent);
            });
        }

        private const string RemotePin = "AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF:01:23:45:67:89";

        private static void RemoteAgentSource()
        {
            var config = Config(PayloadBuilder.BuildSourcePayload("远程", "REMOTE_AGENT", null, false,
                new Dictionary<string, object>
                {
                    { "endpoint", " https://storage.example.test:19091/ " },
                    { "certSha256", " " + RemotePin.ToLowerInvariant() }, { "dataToken", "file:/srv/agent-token" },
                    { "publicUrl", " https://public.example.test/files/目录 " },
                    { "connectTimeoutMs", "10000" }, { "readTimeoutMs", 300000L }, { "writeTimeoutMs", "2147483647" },
                    { "accessKey", "ignored" }, { "dataTokenDisplay", "******" }, { "dataTokenConfigured", true }
                }));
            Keys(config, "endpoint", "certSha256", "dataToken", "publicUrl", "connectTimeoutMs", "readTimeoutMs", "writeTimeoutMs");
            Equal("https://storage.example.test:19091/", config["endpoint"]);
            Equal(RemotePin, config["certSha256"]);
            Equal("file:/srv/agent-token", config["dataToken"]);
            Equal("https://public.example.test/files/目录", config["publicUrl"]);
            Number(10000, config["connectTimeoutMs"]);
            Number(300000, config["readTimeoutMs"]);
            Number(2147483647, config["writeTimeoutMs"]);
        }

        private static void RemoteAgentUrls()
        {
            foreach (var endpoint in new[] { "http://localhost:19091/", "http://127.0.0.1", "http://[::1]" })
                Equal(endpoint, RemoteConfig(endpoint, null)["endpoint"]);
            Equal("https://localhost", RemoteConfig("https://localhost", RemotePin)["endpoint"]);
            foreach (var endpoint in new[] { "", "ftp://remote.test", "https://remote.test:0", "https://remote.test:",
                "https://user@remote.test", "https://@remote.test", "https://remote.test/file", "https://remote.test/a/..",
                "https://remote.test/?", "https://remote.test/#", "https://remote.test:65536", "https://remote.test\\@evil.test" })
                Reject(() => RemoteConfig(endpoint, RemotePin));
            foreach (var url in new[] { "//public.test", "ftp://public.test/files", "http://user@public.test/files",
                "http://public.test/files?a=1", "http://public.test/files#part", "http://public.test:0/files", "http://public.test:/files",
                "https://public.test/files?a=1", "https://public.test/files#part",
                "https://@public.test/files", "https://public.test:0/files", "https://public.test:/files", "https://public.test/files%ZZ" })
                Reject(() => RemoteConfig("https://remote.test", RemotePin, "publicUrl", url));
            Equal("", RemoteConfig("https://remote.test", RemotePin, "publicUrl", " ")["publicUrl"]);
            Equal("http://localhost/files", RemoteConfig("https://remote.test", RemotePin, "publicUrl", "http://localhost/files")["publicUrl"]);
        }

        private static void RemoteAgentHttpPublicUrl()
        {
            foreach (string url in new[] { "http://public.test/files", "http://192.168.13.20:19080/files/目录", "http://[fd00::20]:19080/files" })
            {
                Equal(url, RemoteConfig("https://remote.test", RemotePin, "publicUrl", " " + url + " ")["publicUrl"]);
                Equal(url, Config(PayloadBuilder.BuildSourcePayload("远程", "REMOTE_AGENT", null, false,
                    new Dictionary<string, object> { { "publicUrl", url } }, isEditing: true))["publicUrl"]);
                Equal(url, Config(PayloadBuilder.BuildTestDatasourcePayload("saved-source", "REMOTE_AGENT", false,
                    new Dictionary<string, object> { { "publicUrl", url } }))["publicUrl"]);
            }
        }

        private static void RemoteAgentHttpsPinRequired()
        {
            foreach (string endpoint in new[] { "https://localhost", "https://127.0.0.1", "https://[::1]", "https://remote.test" })
            {
                var fields = new Dictionary<string, object> { { "endpoint", endpoint }, { "dataToken", "env:AGENT_TOKEN" } };
                Equal("certSha256", Reject(() => PayloadBuilder.BuildSourcePayload("远程", "REMOTE_AGENT", null, false, fields)).ParamName);
                Equal("certSha256", Reject(() => PayloadBuilder.BuildTestDatasourcePayload(null, "REMOTE_AGENT", false, fields)).ParamName);
                Keys(Config(PayloadBuilder.BuildSourcePayload("远程", "REMOTE_AGENT", null, false, fields, isEditing: true)), "endpoint", "dataToken");
                Keys(Config(PayloadBuilder.BuildTestDatasourcePayload("saved-source", "REMOTE_AGENT", false, fields)), "endpoint", "dataToken");
                fields["certSha256"] = " ";
                Equal("certSha256", Reject(() => PayloadBuilder.BuildSourcePayload("远程", "REMOTE_AGENT", null, false, fields, isEditing: true)).ParamName);
            }
            var noEndpointOrPin = new Dictionary<string, object> { { "readTimeoutMs", "10000" } };
            Keys(Config(PayloadBuilder.BuildSourcePayload("远程", "REMOTE_AGENT", null, false, noEndpointOrPin, isEditing: true)), "readTimeoutMs");
        }

        private static void RemoteAgentHttpEndpoint()
        {
            foreach (var endpoint in new[] { "http://remote.test", "http://192.168.13.20:19091/", "http://[fd00::20]:19091" })
            {
                var config = RemoteConfig(endpoint, null);
                Equal(endpoint, config["endpoint"]);
                Equal(false, config.ContainsKey("certSha256"));
                Equal("env:AGENT_TOKEN", config["dataToken"]);

                var input = new Dictionary<string, object> { { "endpoint", endpoint }, { "certSha256", "  " }, { "dataToken", "env:AGENT_TOKEN" } };
                var probe = Config(PayloadBuilder.BuildTestDatasourcePayload("saved-source", "REMOTE_AGENT", false, input));
                Equal(endpoint, probe["endpoint"]);
                Equal("", probe["certSha256"]);
                Equal("env:AGENT_TOKEN", probe["dataToken"]);

                Equal("certSha256", Reject(() => RemoteConfig(endpoint, RemotePin)).ParamName);
                Equal("dataToken", Reject(() => RemoteConfig(endpoint, null, "dataToken", " ")).ParamName);
            }
            foreach (var endpoint in new[] { "http://remote.test:0", "http://user@remote.test", "http://remote.test/a/..",
                "http://remote.test/?q=1", "http://remote.test/#frag" })
                Equal("endpoint", Reject(() => RemoteConfig(endpoint, null)).ParamName);
        }

        private static void RemoteAgentInvalidConfig()
        {
            Reject(() => RemoteConfig("https://remote.test", null));
            Reject(() => RemoteConfig("http://localhost", RemotePin));
            foreach (var pin in new[] { "01:02", RemotePin.Replace(":", ""), "ZZ" + RemotePin.Substring(2) })
                Reject(() => RemoteConfig("https://remote.test", pin));
            foreach (var token in new object[] { null, "  ", "******", "•●*", "enc:secret-sample", 123 })
            {
                var error = Reject(() => RemoteConfig("https://remote.test", RemotePin, "dataToken", token));
                Equal(false, error.ToString().Contains("secret-sample"));
            }
            foreach (var timeout in new[] { "connectTimeoutMs", "writeTimeoutMs", "readTimeoutMs" })
            {
                foreach (var invalid in new object[] { -1, "1.5", "2147483648", true })
                    Reject(() => RemoteConfig("https://remote.test", RemotePin, timeout, invalid));
                Number(0, RemoteConfig("https://remote.test", RemotePin, timeout, "0")[timeout]);
                Equal(false, RemoteConfig("https://remote.test", RemotePin, timeout, " ").ContainsKey(timeout));
            }
        }

        private static void RemoteAgentLiteralToken()
        {
            foreach (var token in new[] { "bad token", " token", "token\t", "token\r\n", "令牌", "token\u007f" })
                Equal("dataToken", Reject(() => RemoteConfig("https://remote.test", RemotePin, "dataToken", token)).ParamName);
            foreach (var token in new[] { "!~example", "env:AGENT_TOKEN", "file:/srv/目录/agent token" })
                Equal(token, RemoteConfig("https://remote.test", RemotePin, "dataToken", token)["dataToken"]);
        }

        private static void ReplicaPhysicalName()
        {
            var payload = PayloadBuilder.BuildReplicaPayload("source-id", "\uFEFF归档\u00A0", "ASYNC", 1, true);
            Equal("\uFEFF归档\u00A0", payload["replicaPhysicalName"]);
        }

        private static void RemoteAgentEdit()
        {
            foreach (var token in new[] { null, "  ", "******", "*•●", "env:NEW_TOKEN" })
            {
                var config = Config(PayloadBuilder.BuildSourcePayload("远程", "REMOTE_AGENT", null, false,
                    new Dictionary<string, object>
                    {
                        { "endpoint", "https://remote.test" }, { "certSha256", RemotePin }, { "dataToken", token },
                        { "dataTokenDisplay", "******" }, { "dataTokenConfigured", true }
                    }, isEditing: true));
                if (token == "env:NEW_TOKEN")
                {
                    Keys(config, "endpoint", "certSha256", "dataToken");
                    Equal(token, config["dataToken"]);
                }
                else Keys(config, "endpoint", "certSha256");
            }
        }

        private static void RemoteAgentProbe()
        {
            foreach (var token in new[] { null, "  ", "******", "*•●" })
            {
                var payload = PayloadBuilder.BuildTestDatasourcePayload("saved-source", "REMOTE_AGENT", true,
                    new Dictionary<string, object> { { "endpoint", "https://remote.test" }, { "certSha256", RemotePin }, { "dataToken", token } });
                Equal("saved-source", payload["id"]);
                Keys(Config(payload), "endpoint", "certSha256");
            }
            Reject(() => PayloadBuilder.BuildTestDatasourcePayload(null, "REMOTE_AGENT", false,
                new Dictionary<string, object> { { "endpoint", "https://remote.test" }, { "certSha256", RemotePin } }));
        }

        private static IDictionary<string, object> RemoteConfig(string endpoint, string pin, string field = null, object value = null)
        {
            var config = new Dictionary<string, object> { { "endpoint", endpoint }, { "certSha256", pin }, { "dataToken", "env:AGENT_TOKEN" } };
            if (field != null) config[field] = value;
            return Config(PayloadBuilder.BuildSourcePayload("远程", "REMOTE_AGENT", null, false, config));
        }

        private static IDictionary<string, object> Local(string key, object value)
        {
            return Config(PayloadBuilder.BuildSourcePayload("本地", "LOCAL_ENCRYPTED", null, false,
                new Dictionary<string, object> { { key, value } }));
        }

        private static object Numeric(string type, string key, object value)
        {
            return Config(PayloadBuilder.BuildSourcePayload("数据源", type, null, false,
                new Dictionary<string, object> { { key, value } }))[key];
        }

        private static IDictionary<string, object> Config(IDictionary<string, object> payload)
        {
            return (IDictionary<string, object>)payload["config"];
        }

        private static void Keys(IDictionary<string, object> actual, params string[] expected)
        {
            Equal(string.Join(",", expected.OrderBy(key => key, StringComparer.Ordinal)),
                string.Join(",", actual.Keys.OrderBy(key => key, StringComparer.Ordinal)));
        }

        private static void Number(long expected, object actual)
        {
            if (!(actual is int) && !(actual is long)) throw new Exception("应发送整数而非文本");
            Equal(expected, Convert.ToInt64(actual));
        }

        private static ArgumentException Reject(Action action)
        {
            try { action(); }
            catch (ArgumentException error) { return error; }
            throw new Exception("应拒绝非法输入");
        }

        private static void Equal(object expected, object actual)
        {
            if (!Equals(expected, actual)) throw new Exception("预期：" + expected + "；实际：" + actual);
        }
    }
}
