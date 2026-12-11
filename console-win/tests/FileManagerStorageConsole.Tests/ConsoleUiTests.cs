using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Linq;
using System.Net;
using System.Reflection;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FileManagerStorageConsole.Tests
{
    internal static class ConsoleUiTests
    {
        internal static void Run(Action<string, Action> test)
        {
            test("console executable reports the current product and file versions", ReleaseVersion);
            test("console exposes the native navigation and inventory layout", Layout);
            test("console palettes preserve the approved light and dark colors", Palette);
            test("console applies light and dark palettes to the same native controls", Themes);
            test("主机属性明确提示 HTTP 不使用 TLS，且不显示保存的指纹", NonLoopbackHttpWarning);
            test("远端数据源编辑：HTTP 可留空指纹，HTTPS 必填，包括回环地址", RemoteAgentPinByProtocol);
            test("远程安装回填：确认主节点在线，创建、测试并刷新 REMOTE_AGENT", RemoteInstallRegistration);
            test("远程安装回填：以受保护凭据新增 control 档案并保留磁盘上的其他档案", RemoteInstallControlProfile);
            test("console never exposes another host's inventory when profile IDs are duplicated", DuplicateProfileIds);
            test("console keeps the Agent connected but disables management when the main server is offline", OfflineControl);
            test("console refreshes one Agent session from online through a confirmed management 503 back to online", ControlRefreshTransition);
            test("console reports identity refresh failure while retaining last known offline state", OfflineIdentityFailure);
            test("console treats replica overview failure as incomplete without mistaking unrelated errors for offline", ReplicationRefreshFailure);
        }

        private static void ReleaseVersion()
        {
            var version = FileVersionInfo.GetVersionInfo(typeof(MainForm).Assembly.Location);
            Check(version.ProductVersion == "2.0-beta-build162", "控制台 EXE 产品版本不符：" + version.ProductVersion);
            Check(version.FileVersion == "2.0.0.162", "控制台 EXE 文件版本不符：" + version.FileVersion);
        }

        private static void Layout()
        {
            using (var form = CreateIsolatedForm())
            {
                var controls = Descendants(form).ToArray();
                var menu = controls.OfType<MenuStrip>().Single();
                Check(menu.Items.Count == 7, "主菜单应有七组命令");
                var hostMenu = menu.Items.OfType<ToolStripMenuItem>().Single(item => item.Text.StartsWith("主机", StringComparison.Ordinal));
                Check(hostMenu.DropDownItems.OfType<ToolStripMenuItem>().Any(item => item.Text == "远程安装 Agent"), "主机菜单缺少远程安装入口");
                Check(controls.OfType<ToolStrip>().Single(strip => strip.AccessibleName == "常用命令").Items.OfType<ToolStripButton>()
                    .Any(item => item.Text == "远程安装 Agent" && item.Enabled), "未连接时工具栏仍须有远程安装入口");
                var split = controls.OfType<SplitContainer>().Single();
                Check(split.Dock == DockStyle.Fill, "导航与工作区应由可调整分隔器填满客户区");
                Check(Descendants(split.Panel1).OfType<TreeView>().Single() is TreeView tree &&
                    tree.ShowLines && tree.FullRowSelect && !tree.HideSelection && tree.ContextMenuStrip != null,
                    "主机树应显示树线，支持整行选择、保留焦点外选择和右键操作");
                var tabs = Descendants(split.Panel2).OfType<TabControl>().Single();
                Check(tabs.TabPages.Count == 2, "工作区应显示两个库存标签页");
                foreach (TabPage tab in tabs.TabPages)
                {
                    var grid = Descendants(tab).OfType<DataGridView>().Single();
                    Check(!grid.EnableHeadersVisualStyles && grid.ContextMenuStrip != null && grid.Dock == DockStyle.Fill,
                        "库存表应铺满剩余空间，支持统一表头与右键操作");
                    Check(grid.Columns.Cast<DataGridViewColumn>().Any(column => column.SortMode != DataGridViewColumnSortMode.NotSortable),
                        "库存表应支持列头排序");
                }
                Check(controls.OfType<StatusStrip>().Single().Items.Count == 4, "状态栏应分为四格");
            }
        }

        private static void Palette()
        {
            var type = typeof(MainForm).Assembly.GetType("FileManagerStorageConsole.ConsoleTheme");
            Check(type != null, "缺少统一主题模块");
            var approved = new[]
            {
                ("Face", "#f3f3f1", "#181a1f"), ("Paper", "#ffffff", "#1e2127"),
                ("Soft", "#f7f7f5", "#14161a"), ("Line", "#d4d4ce", "#2d323b"),
                ("SubtleLine", "#e5e5e0", null), ("Ink", "#17181a", "#e6e8ec"),
                ("Muted", "#4b4e54", "#b8bdc6"), ("Hint", "#63666c", "#8d939d"),
                ("Accent", "#1d4ed8", "#4d7cff"), ("Selection", "#dbeafe", "#1e3a5f"),
                ("Stripe", "#d97706", "#f09a3e"), ("Good", "#2f7a3a", null), ("Teal", "#0f766e", null),
                ("Warn", "#a15c07", null), ("Error", "#c2321f", null), ("Sync", "#1d63c9", null)
            };
            var light = GetTheme(type, "Light");
            var dark = GetTheme(type, "Dark");
            const BindingFlags flags = BindingFlags.Instance | BindingFlags.Public | BindingFlags.NonPublic;
            foreach (var (name, lightHex, darkHex) in approved)
            {
                var property = type.GetProperty(name, flags);
                var field = type.GetField(name, flags);
                Check(property != null || field != null, "缺少色板条目 " + name);
                Color Read(object palette) => (Color)(property?.GetValue(palette) ?? field.GetValue(palette));
                CheckColor(Read(light), lightHex, "浅色 " + name);
                if (darkHex != null) CheckColor(Read(dark), darkHex, "深色 " + name);
            }
        }

        private static object GetTheme(Type type, string name)
        {
            const BindingFlags flags = BindingFlags.Static | BindingFlags.Public | BindingFlags.NonPublic;
            object theme = type.GetProperty(name, flags)?.GetValue(null) ?? type.GetField(name, flags)?.GetValue(null);
            Check(theme != null, "缺少主题 " + name);
            return theme;
        }

        private static void Themes()
        {
            using (var form = CreateIsolatedForm())
            {
                var themeType = typeof(MainForm).Assembly.GetType("FileManagerStorageConsole.ConsoleTheme");
                var apply = typeof(MainForm).GetMethod("ApplyTheme", BindingFlags.Instance | BindingFlags.NonPublic | BindingFlags.Public);
                Check(themeType != null && apply != null, "主窗体应支持双主题");
                var menu = Descendants(form).OfType<MenuStrip>().Single();
                var grid = Descendants(form).OfType<DataGridView>().First();
                foreach (var name in new[] { "Light", "Dark", "Light" })
                {
                    apply.Invoke(form, new[] { GetTheme(themeType, name) });
                    bool dark = name == "Dark";
                    CheckColor(form.BackColor, dark ? "#181a1f" : "#f3f3f1", "窗体底色");
                    CheckColor(menu.BackColor, dark ? "#14161a" : "#f7f7f5", "菜单底色");
                    CheckColor(grid.BackgroundColor, dark ? "#1e2127" : "#ffffff", "表格底色");
                    CheckColor(grid.DefaultCellStyle.SelectionBackColor, dark ? "#1e3a5f" : "#dbeafe", "表格选中底色");
                }
            }
        }

        private static void NonLoopbackHttpWarning()
        {
            using (var form = CreateIsolatedForm())
            {
                const string warning = "HTTP（无 TLS，仅限可信内网）";
                var profile = new HostProfile { Id = "http-agent", Name = "内网 Agent", BaseUrl = "http://agent.example.test:19091", TrustedCertSha256 = "stale-pin" };
                typeof(MainForm).GetField("_profiles", PrivateMember).SetValue(form, new List<HostProfile> { profile });
                typeof(MainForm).GetMethod("BindProfiles", PrivateMember).Invoke(form, new object[] { profile.Id });
                var split = Descendants(form).OfType<SplitContainer>().Single();
                Check(Descendants(split.Panel1).OfType<Label>().Any(label => label.Text == warning), "连接属性必须直接提示明文 HTTP 风险");
                Check(Descendants(split.Panel2).Any(control => control.Text == warning), "节点栏必须直接提示明文 HTTP 风险");
                Check(!Descendants(split.Panel2).Any(control => control.Text == "stale-pin"), "HTTP 不能显示已保存的 TLS 指纹");
            }
        }

        private static void RemoteAgentPinByProtocol()
        {
            using (var client = new AgentApiClient("http://127.0.0.1:1", "isolated-ui-test", null))
            using (var dialog = new DatasourceEditorDialog(client, new StorageDatasource
            {
                id = "remote-source", name = "内网数据源", type = "REMOTE_AGENT",
                config = new Dictionary<string, object> { { "endpoint", "http://agent.example.test:19091" } }
            }))
            {
                var endpoint = Descendants(dialog).OfType<TextBox>().Single(input => input.Name == "endpoint" && input.Text.StartsWith("http://"));
                var tryBuild = typeof(DatasourceEditorDialog).GetMethod("TryBuild", PrivateMember);
                foreach (bool forTest in new[] { false, true })
                {
                    endpoint.Text = "http://agent.example.test:19091";
                    Check((bool)tryBuild.Invoke(dialog, new object[] { forTest, null }), "使用非回环 HTTP 时指纹留空应通过校验");
                    foreach (var https in new[] { "https://agent.example.test:19091", "https://localhost:19091" })
                    {
                        endpoint.Text = https;
                        Check(!(bool)tryBuild.Invoke(dialog, new object[] { forTest, null }), "HTTPS 指纹留空应拒绝：" + https);
                    }
                }
            }
        }

        private static void DuplicateProfileIds()
        {
            const BindingFlags privateMember = BindingFlags.Instance | BindingFlags.NonPublic;
            var type = typeof(MainForm);
            using (var form = CreateIsolatedForm())
            using (var client = new AgentApiClient("http://127.0.0.1:1", "isolated-ui-test", null))
            {
                var profiles = new List<HostProfile>
                {
                    new HostProfile { Id = "duplicate", Name = "节点甲", BaseUrl = "http://127.0.0.1:1" },
                    new HostProfile { Id = "duplicate", Name = "节点乙", BaseUrl = "http://127.0.0.1:2" }
                };
                type.GetField("_profiles", privateMember).SetValue(form, profiles);
                var tree = Descendants(form).OfType<TreeView>().Single();
                Check(tree.Handle != IntPtr.Zero, "需要主机树的原生选择事件");
                type.GetMethod("BindProfiles", privateMember).Invoke(form, new object[] { profiles[0].Id });
                var sessionType = type.GetNestedType("Session", BindingFlags.NonPublic);
                var session = Activator.CreateInstance(sessionType, profiles[0], client, null, false);
                sessionType.GetProperty("Authenticated").SetValue(session, true);
                sessionType.GetProperty("SourcesFresh").SetValue(session, true);
                sessionType.GetProperty("Sources").SetValue(session, new[]
                {
                    new StorageDatasource { id = "source-a", name = "仅属于甲的库存", type = "FS", enabled = true }
                });
                type.GetField("_session", privateMember).SetValue(form, session);
                type.GetMethod("RenderInventory", privateMember).Invoke(form, null);
                var grid = Descendants(Descendants(form).OfType<TabControl>().Single().TabPages[0]).OfType<DataGridView>().Single();
                Check(grid.Rows.Count == 1, "已连接的节点甲应显示自己的库存");

                tree.SelectedNode = tree.Nodes[1];
                Check(form.Text.Contains("节点乙 [未连接]") && grid.Rows.Count == 0 && !grid.Enabled,
                    "切到相同 ID 的节点乙时，不得把甲的连接或库存当作乙的");

                tree.SelectedNode = tree.Nodes[0];
                Check(form.Text.Contains("节点甲 [已连接]") && grid.Rows.Count == 1 && grid.Enabled,
                    "回到节点甲时，原连接和库存仍应可用");
            }
        }

        private static void OfflineControl()
        {
            const BindingFlags privateMember = BindingFlags.Instance | BindingFlags.NonPublic;
            var type = typeof(MainForm);
            using (var form = CreateIsolatedForm())
            {
                var profile = new HostProfile { Id = "offline-agent", Name = "离线控制主机", BaseUrl = "http://127.0.0.1:1" };
                type.GetField("_profiles", privateMember).SetValue(form, new List<HostProfile> { profile });
                type.GetMethod("BindProfiles", privateMember).Invoke(form, new object[] { profile.Id });
                var sessionType = type.GetNestedType("Session", BindingFlags.NonPublic);
                var session = Activator.CreateInstance(sessionType, profile, null, null, false);
                sessionType.GetProperty("Authenticated").SetValue(session, true);
                sessionType.GetProperty("Info").SetValue(session, new AgentInfo
                {
                    hostName = "测试 Agent", version = "2.0-beta-build162", controlMode = "offline", mainServerOnline = false
                });
                sessionType.GetProperty("SourcesFresh").SetValue(session, true);
                sessionType.GetProperty("Sources").SetValue(session, new[]
                {
                    new StorageDatasource { id = "cached-source", name = "缓存数据源", type = "FS", enabled = true }
                });
                type.GetField("_session", privateMember).SetValue(form, session);
                // 连接流程已从 /info 得知离线；不得为了填充库存再发管理请求。
                var refresh = (Task<bool>)type.GetMethod("RefreshAsync", privateMember).Invoke(form, new[] { session, false, false });
                Check(!refresh.GetAwaiter().GetResult(), "离线刷新不得报告库存读取成功");

                var status = Descendants(form).OfType<StatusStrip>().Single();
                Check(form.Text.Contains("离线控制主机 [已连接]"), "主服务离线不等于 Agent 断开");
                Check(status.Items[1].Text == "主服务未运行" &&
                      status.Items[1].ToolTipText == "主服务未运行（独立 Agent 仅支持在线控制模式，请先启动主服务）",
                    "不得把主服务离线误报为可直连 SQLite，且应说明如何恢复管理");
                Check(status.Items[3].Text == "主服务未运行（独立 Agent 仅支持在线控制模式，请先启动主服务）", "状态栏应直接给出恢复步骤");
                Check(!Descendants(form).OfType<DataGridView>().Any(grid => grid.Rows.Count > 0), "主服务离线后不再展示上次库存");
                Check(((Button)type.GetField("_refresh", privateMember).GetValue(form)).Enabled, "离线时仍应可刷新主服务状态");
                Check(!((Button)type.GetField("_addSource", privateMember).GetValue(form)).Enabled, "离线时不得新增数据源");
            }
        }

        private const BindingFlags PrivateMember = BindingFlags.Instance | BindingFlags.NonPublic;
        private const string OfflineMessage = "主服务未运行（独立 Agent 仅支持在线控制模式，请先启动主服务）";

        private static void ControlRefreshTransition() => WithControlRefresh((agent, form, refresh) =>
        {
            QueueRefresh(agent);
            Check(refresh() && CommandEnabled(form, "_addSource"), "初始在线刷新应可管理");
            QueueRefresh(agent, replicationStatus: 503, replicationError: "主服务控制面不可用，Agent 仅支持在线管理");
            bool complete = refresh();
            Check(Mode(form) == "主服务未运行" && Notice(form) == OfflineMessage, "身份仍在线时，明确的管理 503 应更新模式和提示");
            Check(!complete && form.Text.Contains("[已连接]") && !CommandEnabled(form, "_addSource") && CommandEnabled(form, "_refresh"),
                "管理 503 不应断开 Agent，但应停止管理，保留刷新");
            Check(!Descendants(form).OfType<DataGridView>().Any(grid => grid.Rows.Count > 0), "不能把同轮次的迟到成功作为脱机库存");
            QueueRefresh(agent);
            Check(refresh() && Mode(form) == "在线热同步" && CommandEnabled(form, "_addSource"), "主服务恢复时同一会话应恢复管理");
        });

        private static void OfflineIdentityFailure() => WithControlRefresh((agent, form, refresh) =>
        {
            QueueRefresh(agent, mode: "offline");
            Check(!refresh() && Notice(form) == OfflineMessage, "首次应准确给出已确认的离线提示");
            QueueRefresh(agent, mode: "offline", infoFailed: true);
            Check(!refresh() && Mode(form) == "运行模式未知" && Notice(form).Contains("无法刷新 Agent 身份和状态") &&
                  Notice(form).Contains("身份服务暂不可用"), "身份读取失败不能继续断言当前离线");
            Check(!CommandEnabled(form, "_addSource") && CommandEnabled(form, "_refresh"), "身份暂不可读应保留上次可用性判断");
        });

        private static void ReplicationRefreshFailure() => WithControlRefresh((agent, form, refresh) =>
        {
            foreach (var error in new[] { (503, "主服务控制面请求中断；操作结果未知，未重试"), (409, OfflineMessage) })
            {
                QueueRefresh(agent, replicationStatus: error.Item1, replicationError: error.Item2);
                Check(!refresh() && Notice(form).Contains("部分信息读取失败"), "仅复制概览请求失败也应提示刷新不完整");
                Check(Mode(form) == "在线热同步" && CommandEnabled(form, "_addSource"), "不能把其他 503 或同文案非 503 错误误判为离线");
            }
        });

        private static string Mode(MainForm form) => Descendants(form).OfType<StatusStrip>().Single().Items[1].Text;
        private static string Notice(MainForm form) => Descendants(form).OfType<StatusStrip>().Single().Items[3].Text;
        private static bool CommandEnabled(MainForm form, string field) =>
            ((Button)typeof(MainForm).GetField(field, PrivateMember).GetValue(form)).Enabled;

        private static void WithControlRefresh(Action<ApiTests.LoopbackAgent, MainForm, Func<bool>> test)
        {
            using (var form = CreateIsolatedForm())
            using (var agent = new ApiTests.LoopbackAgent())
            using (var client = new AgentApiClient(agent.BaseUrl, "offline-ui-test", null))
            {
                var type = typeof(MainForm);
                var profile = new HostProfile { Id = "refresh-agent", Name = "联调节点", BaseUrl = agent.BaseUrl };
                type.GetField("_profiles", PrivateMember).SetValue(form, new List<HostProfile> { profile });
                type.GetMethod("BindProfiles", PrivateMember).Invoke(form, new object[] { profile.Id });
                var sessionType = type.GetNestedType("Session", BindingFlags.NonPublic);
                var session = Activator.CreateInstance(sessionType, profile, client, null, false);
                sessionType.GetProperty("Authenticated").SetValue(session, true);
                type.GetField("_session", PrivateMember).SetValue(form, session);
                bool Refresh()
                {
                    var task = (Task<bool>)type.GetMethod("RefreshAsync", PrivateMember).Invoke(form, new[] { session, true, false });
                    var wait = Stopwatch.StartNew();
                    while (!task.IsCompleted && wait.Elapsed < TimeSpan.FromSeconds(8))
                    {
                        Application.DoEvents();
                        Thread.Sleep(1);
                    }
                    Check(task.IsCompleted, "刷新未在回环请求的期限内完成");
                    return task.GetAwaiter().GetResult();
                }
                test(agent, form, Refresh);
            }
        }

        private static void RemoteInstallRegistration() => WithControlRefresh((agent, form, refresh) =>
        {
            QueueRefresh(agent);
            Check(refresh(), "主节点应先连接在线");
            const string admin = "test-admin-token-12345678901234567890";
            const string token = "test-data-token-12345678901234567890";
            var install = RemoteAgentInstaller.ParseResult("FM_AGENT_INSTALL_RESULT={\"ok\":true,\"action\":\"install\",\"mode\":\"data\",\"endpoint\":\"http://storage.test:19091\",\"adminToken\":\"" + admin +
                "\",\"dataToken\":\"" + token + "\",\"certSha256\":\"\",\"tlsEnabled\":false,\"version\":\"2.0-beta-build162\",\"installDir\":\"/opt/file-manager-agent\",\"rootDir\":\"/srv/agent-storage\",\"serviceName\":\"file-manager-agent\"}", "data");
            void Reply(string method, string path, string json, Action<string> bodyCheck = null)
            {
                agent.Enqueue(async context =>
                {
                    Check(context.Request.HttpMethod == method && context.Request.RawUrl == "/agent/api" + path, "远程安装发出了意外请求");
                    if (bodyCheck != null)
                        using (var reader = new System.IO.StreamReader(context.Request.InputStream, Encoding.UTF8))
                            bodyCheck(await reader.ReadToEndAsync().ConfigureAwait(false));
                    byte[] bytes = Encoding.UTF8.GetBytes(json);
                    context.Response.ContentLength64 = bytes.Length;
                    await context.Response.OutputStream.WriteAsync(bytes, 0, bytes.Length).ConfigureAwait(false);
                });
            }
            Reply("GET", "/info", "{\"hostName\":\"联调节点\",\"version\":\"2.0-beta-build162\",\"controlMode\":\"online\",\"mainServerOnline\":true}");
            const string source = "{\"id\":\"src-remote\",\"name\":\"新增远端\",\"type\":\"REMOTE_AGENT\",\"enabled\":true}";
            Reply("POST", "/datasources", source, body => Check(body.Contains("REMOTE_AGENT") && body.Contains(token) &&
                body.Contains("http://storage.test:19091") && !body.Contains(admin), "数据源写请求含错误的类型、地址或令牌"));
            Reply("POST", "/datasources/test", "{\"healthy\":true}", body => Check(body == "{\"id\":\"src-remote\"}", "没有以新数据源 ID 测试"));
            QueueRefresh(agent, includeInfo: false, datasources: "[" + source + "]");
            var session = typeof(MainForm).GetField("_session", PrivateMember).GetValue(form);
            var task = (Task<string>)typeof(MainForm).GetMethod("RegisterInstalledDatasourceAsync", PrivateMember)
                .Invoke(form, new object[] { session, install, "新增远端", CancellationToken.None });
            var wait = Stopwatch.StartNew();
            while (!task.IsCompleted && wait.Elapsed < TimeSpan.FromSeconds(8)) { Application.DoEvents(); Thread.Sleep(1); }
            Check(task.IsCompleted && task.GetAwaiter().GetResult().Contains("连通性测试通过"), "回填未报告连通成功");
            Check(Descendants(form).OfType<DataGridView>().Any(grid => grid.Rows.Cast<DataGridViewRow>()
                .Any(row => (row.Tag as StorageDatasource)?.id == "src-remote")), "新增的数据源未出现于主窗列表");
        });

        private static void RemoteInstallControlProfile()
        {
            string file = System.IO.Path.Combine(System.IO.Path.GetTempPath(), "fm-test-" + Guid.NewGuid().ToString("N") + ".json");
            try
            {
                using (var form = CreateIsolatedForm())
                {
                    var store = new HostProfileStore(file);
                    var later = new HostProfile { Id = "later", Name = "安装期间新增", BaseUrl = "http://other.test:19091" };
                    store.Save(new[] { later });
                    typeof(MainForm).GetField("_store", PrivateMember).SetValue(form, store);
                    const string token = "test-control-token-12345678901234567890";
                    var install = new RemoteAgentInstallResult("control", "http://127.0.0.1:19091", token, null, null);
                    string feedback = (string)typeof(MainForm).GetMethod("SaveInstalledControlProfile", PrivateMember)
                        .Invoke(form, new object[] { install, "新控制节点" });
                    Check(feedback.Contains("已保存") && !feedback.Contains(token), "control 回填未成功或反馈包含凭据");
                    var records = store.Load();
                    Check(records.Count == 2 && records[0].Name == later.Name, "安装期间新增的无关档案不能被覆盖");
                    Check(records[1].Name == "新控制节点" && records[1].BaseUrl == install.Endpoint &&
                        HostProfileStore.DecryptToken(records[1].EncryptedToken) == token && !System.IO.File.ReadAllText(file).Contains(token),
                        "安装档案未按返回结果使用 DPAPI 保存");
                }
            }
            finally { System.IO.File.Delete(file); }
        }

        private static void QueueRefresh(ApiTests.LoopbackAgent agent, string mode = "online", bool infoFailed = false,
            int replicationStatus = 200, string replicationError = null, bool includeInfo = true, string datasources = null)
        {
            var responses = new Dictionary<string, (int Status, string Json)>
            {
                ["/info"] = infoFailed ? (500, "{\"error\":\"身份服务暂不可用\"}") :
                    (200, "{\"hostName\":\"联调节点\",\"version\":\"2.0-beta-build162\",\"controlMode\":\"" + mode +
                        "\",\"mainServerOnline\":" + (mode == "online" ? "true" : "false") + "}")
            };
            if (!includeInfo) responses.Remove("/info");
            if (mode == "online")
            {
                responses["/health"] = (200, "{\"healthy\":true}");
                responses["/datasources"] = (200, datasources ?? "[{\"id\":\"src\",\"name\":\"示例\",\"type\":\"FS\",\"enabled\":true}]");
                responses["/zones"] = (200, "[]");
                responses["/replication/overview"] = replicationStatus == 200 ? (200, "{}") :
                    (replicationStatus, "{\"error\":\"" + replicationError + "\"}");
            }
            for (int i = 0, count = responses.Count; i < count; i++)
            {
                agent.Enqueue(async context =>
                {
                    const string prefix = "/agent/api";
                    string url = context.Request.RawUrl;
                    Check(context.Request.HttpMethod == "GET" && url.StartsWith(prefix, StringComparison.Ordinal) &&
                          responses.ContainsKey(url.Substring(prefix.Length)), "刷新发出了意外请求：" + url);
                    string route = url.Substring(prefix.Length);
                    var reply = responses[route];
                    responses.Remove(route);
                    context.Response.StatusCode = reply.Status;
                    byte[] content = Encoding.UTF8.GetBytes(reply.Json);
                    context.Response.ContentLength64 = content.Length;
                    await context.Response.OutputStream.WriteAsync(content, 0, content.Length).ConfigureAwait(false);
                });
            }
        }

        private static MainForm CreateIsolatedForm()
        {
            var ctor = typeof(MainForm).GetConstructor(BindingFlags.Instance | BindingFlags.NonPublic,
                null, new[] { typeof(bool) }, null);
            Check(ctor != null, "应能够在不读取真实主机配置和主题偏好的情况下实例化主窗体");
            return (MainForm)ctor.Invoke(new object[] { false });
        }

        private static IEnumerable<Control> Descendants(Control root) =>
            root.Controls.Cast<Control>().SelectMany(child => new[] { child }.Concat(Descendants(child)));

        private static void CheckColor(Color actual, string expected, string field) =>
            Check(actual.ToArgb() == ColorTranslator.FromHtml(expected).ToArgb(), field + "不符合预期：" + actual);

        private static void Check(bool condition, string message)
        {
            if (!condition) throw new InvalidOperationException(message);
        }
    }
}
