using System;
using System.Collections.Generic;
using System.Drawing;
using System.Globalization;
using System.Net;
using System.Net.Http;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    public sealed class DatasourceEditorDialog : Form
    {
        private sealed class KeyRingInput : TextBox
        {
            protected override void WndProc(ref Message message)
            {
                const int Paste = 0x0302;
                if (message.Msg == Paste)
                {
                    try
                    {
                        var text = Clipboard.GetText();
                        if (text.IndexOfAny(new[] { '\r', '\n' }) >= 0)
                        {
                            // 密码框为单行；把格式化 JSON 的换行变成空格而不是截断。
                            SelectedText = text.Replace('\r', ' ').Replace('\n', ' ');
                            return;
                        }
                    }
                    catch (System.Runtime.InteropServices.ExternalException) { }
                }
                base.WndProc(ref message);
            }
        }

        private sealed class SourceFields
        {
            public readonly string Type;
            public readonly string Caption;
            public readonly TableLayoutPanel Panel = NewFormTable();
            public readonly Dictionary<string, Control> Inputs = new Dictionary<string, Control>();

            public SourceFields(string type, string caption)
            {
                Type = type;
                Caption = caption;
            }

            public override string ToString() => Caption;
        }

        private readonly AgentApiClient _client;
        private readonly string _sourceId;
        private readonly TableLayoutPanel _fields = NewFormTable();
        private readonly Panel _configuration = new Panel { AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink, Dock = DockStyle.Top };
        private readonly TextBox _name = NewTextBox("数据源名称");
        private readonly ComboBox _type = new ComboBox { DropDownStyle = ComboBoxStyle.DropDownList, AccessibleName = "数据源类型", Dock = DockStyle.Fill };
        private readonly TextBox _description = NewTextBox("描述");
        private readonly CheckBox _readOnly = new CheckBox { AutoSize = true, Text = "将此数据源设为只读", AccessibleName = "数据源只读" };
        private readonly Label _feedback = new Label { Dock = DockStyle.Fill, TextAlign = ContentAlignment.MiddleLeft, AccessibleName = "校验和测试结果" };
        private readonly Button _test = NewButton("测试连接(&T)");
        private readonly Button _accept = NewButton("确定(&S)");
        private bool _busy;
        private bool _closed;
        private CancellationTokenSource _probeCancellation;
        private Dictionary<string, object> _payload;

        public Dictionary<string, object> Payload => _payload;

        public DatasourceEditorDialog(AgentApiClient client, StorageDatasource source = null)
        {
            _client = client ?? throw new ArgumentNullException(nameof(client));
            _sourceId = source?.id;
            SuspendLayout();
            AutoScaleDimensions = new SizeF(96F, 96F);
            AutoScaleMode = AutoScaleMode.Dpi;
            Font = ConsoleTheme.UiFont;
            Text = source == null ? "新增数据源" : "编辑数据源";
            StartPosition = FormStartPosition.CenterParent;
            ShowInTaskbar = false;
            MinimizeBox = false;
            MaximizeBox = false;
            ClientSize = new Size(650, 545);
            MinimumSize = new Size(490, 410);

            var layout = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 1, RowCount = 3 };
            layout.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
            layout.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            layout.RowStyles.Add(new RowStyle(SizeType.Percent, 100F));
            layout.RowStyles.Add(new RowStyle(SizeType.Absolute, 36F));
            layout.Controls.Add(NewHint(source == null
                ? "填写数据源配置后可测试连接；确定后由控制台保存。"
                : "已保存的数据源不能在此更改类型。凭据不回填，留空即可保留。"), 0, 0);

            var scroll = new Panel { Dock = DockStyle.Fill, AutoScroll = true, BorderStyle = BorderStyle.FixedSingle, Padding = new Padding(8), Margin = Padding.Empty };
            ConsoleTheme.SetControlRole(scroll, ConsoleControlRole.Paper);
            scroll.Controls.Add(_fields);
            layout.Controls.Add(scroll, 0, 1);
            layout.Controls.Add(_feedback, 0, 2);

            var cancel = NewButton("取消");
            cancel.DialogResult = DialogResult.Cancel;
            ConsoleTheme.SetButtonRole(_accept, ConsoleButtonRole.Primary);
            ZoneDialogLayout.Mount(this, layout, ZoneDialogLayout.Footer(new[] { _test }, _accept, cancel));
            AcceptButton = _accept;
            CancelButton = cancel;

            _name.MaxLength = 128;
            _description.MaxLength = 500;
            AddRow(_fields, "数据源名称 *", _name);
            AddRow(_fields, "数据源类型", _type);
            AddRow(_fields, "描述", _description);
            AddRow(_fields, null, _readOnly);
            AddFullRow(_fields, _configuration);
            _name.Text = source?.name ?? "";
            _description.Text = source?.description ?? "";
            _readOnly.Checked = source?.readOnly == true;
            _name.TextChanged += ClearFeedback;
            _description.TextChanged += ClearFeedback;
            _readOnly.CheckedChanged += ClearFeedback;

            var choices = new[]
            {
                new SourceFields("FS", "文件系统（FS）"),
                new SourceFields("MINIO", "对象存储（MINIO）"),
                new SourceFields("LOCAL_ENCRYPTED", "本地加密（LOCAL_ENCRYPTED）"),
                new SourceFields("REMOTE_AGENT", "远端存储节点（REMOTE_AGENT）")
            };
            foreach (var fields in choices)
            {
                BuildConfiguration(fields, source?.type == fields.Type ? source.config : null, source != null);
                fields.Panel.Visible = false;
                _configuration.Controls.Add(fields.Panel);
            }
            _type.Items.AddRange(choices);
            _type.SelectedIndexChanged += (_, __) =>
            {
                _configuration.SuspendLayout();
                foreach (var fields in choices)
                    fields.Panel.Visible = ReferenceEquals(_type.SelectedItem, fields);
                _configuration.ResumeLayout(true);
                SetFeedback("");
            };
            _type.SelectedIndex = source == null ? 0 : Array.FindIndex(choices, fields => fields.Type == source.type);
            _type.Enabled = source == null;
            _test.Click += async (_, __) => await TestAsync();
            _accept.Click += (_, __) => AcceptConfiguration();
            _test.Enabled = _accept.Enabled = _type.SelectedItem != null;
            if (_type.SelectedItem == null)
            {
                _fields.Enabled = false;
                SetFeedback("此控制台不支持该数据源类型，不能编辑。", true);
            }
            ActiveControl = _fields.Enabled ? (Control)_name : cancel;
            ConsoleTheme.ApplyDialog(this);
            ResumeLayout(true);
        }

        private void BuildConfiguration(SourceFields fields, Dictionary<string, object> existing, bool editing)
        {
            if (fields.Type == "FS" || fields.Type == "LOCAL_ENCRYPTED")
            {
                var root = AddText(fields, existing, "rootDir", "服务器根目录 *", "例如 /srv/storage 或 D:\\storage", addRow: false);
                var browse = NewButton("浏览目录(&B)");
                browse.Margin = new Padding(6, 3, 2, 3);
                browse.Click += (_, __) => BrowseDirectory(root);
                var row = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 1, AutoSize = true, Margin = Padding.Empty };
                row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
                row.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
                row.Controls.Add(root, 0, 0);
                row.Controls.Add(browse, 1, 0);
                AddRow(fields.Panel, "服务器根目录 *", row);
                AddText(fields, existing, "minFreeSpaceBytes", "最低可用空间（字节）", "非负整数；新建默认 536870912");
                AddText(fields, existing, "trashRetentionDays", "回收站保留天数", "非负整数；新建默认 7");
            }
            if (fields.Type == "MINIO")
            {
                AddText(fields, existing, "endpoint", "MinIO 端点 *", "例如 https://minio.example:9000");
                AddText(fields, existing, "publicUrl", "公开地址（选填）", "例如 https://files.example");
                AddText(fields, existing, "accessKey", "Access Key" + (editing ? "" : " *"), "Access Key，可使用引用", secret: true);
                AddText(fields, existing, "secretKey", "Secret Key" + (editing ? "" : " *"), "Secret Key，可使用引用", secret: true);
                AddText(fields, existing, "connectTimeoutMs", "连接超时（毫秒）", "非负整数；新建默认 30000");
                AddText(fields, existing, "writeTimeoutMs", "写入超时（毫秒）", "非负整数；新建默认 300000");
                AddText(fields, existing, "readTimeoutMs", "读取超时（毫秒）", "非负整数；新建默认 300000");
                if (editing)
                    AddFullRow(fields.Panel, NewHint("更改 MinIO 端点时，须重新填写两项访问凭据。"));
            }
            if (fields.Type == "REMOTE_AGENT")
            {
                AddText(fields, existing, "endpoint", "远端存储节点地址 *", "HTTP(S) 地址，例如 https://storage.example:19091");
                AddText(fields, existing, "certSha256", "证书 SHA-256 指纹", "HTTPS 必填：32 组以冒号分隔的两位十六进制；HTTP 留空");
                AddText(fields, existing, "dataToken", "数据面 Token" + (editing ? "" : " *"),
                    "支持实际 Token、env:变量名或 file:服务器路径", secret: true);
                AddText(fields, existing, "publicUrl", "公开地址（选填）", "例如 https://files.example/downloads");
                AddText(fields, existing, "connectTimeoutMs", "连接超时（毫秒）", "非负整数；新建默认 10000");
                AddText(fields, existing, "readTimeoutMs", "读取超时（毫秒）", "非负整数；新建默认 300000");
                AddText(fields, existing, "writeTimeoutMs", "写入超时（毫秒）", "非负整数；新建默认 300000");
                AddFullRow(fields.Panel, NewHint("HTTPS 必须填写证书指纹；" + AgentApiClient.HttpTransportWarning + "时请留空。" +
                    (editing ? "更改远端地址时，须重新填写数据面 Token。" : "")));
            }
            if (fields.Type == "LOCAL_ENCRYPTED")
            {
                AddText(fields, existing, "chunkSizeBytes", "加密分块大小（字节）", "65536–4194304；新建默认 1048576");
                AddText(fields, existing, "activeKeyId", "活动密钥 ID", "最多 64 个字符；新建默认 v1");
                var encrypted = new CheckBox { Text = "启用本地文件加密", AccessibleName = "启用本地文件加密", AutoSize = true,
                    Checked = existing == null || !existing.TryGetValue("encryptionEnabled", out var value) || !(value is bool enabled) || enabled };
                fields.Inputs.Add("encryptionEnabled", encrypted);
                encrypted.CheckedChanged += ClearFeedback;
                AddRow(fields.Panel, null, encrypted);
                AddText(fields, existing, "masterKey", "主密钥", "主密钥和主密钥文件只能填写一项", secret: true);
                AddText(fields, existing, "masterKeyFile", "主密钥文件", "例如 file:/etc/keys/storage.key", secret: true);
                AddText(fields, existing, "keyRing", "密钥环（JSON 对象）", "例如 {\"v2\":\"env:STORAGE_KEY_V2\"}", secret: true);
                AddFullRow(fields.Panel, NewHint("加密需要主密钥、主密钥文件或密钥环。密钥环使用 JSON 对象，键为密钥 ID，值为字符串。"));
            }
            if (fields.Type != "FS")
                AddFullRow(fields.Panel, NewHint("凭据支持明文、env:变量名或 file:服务器路径。" + (editing ? "留空保留原值。" : "")));
        }

        private TextBox AddText(SourceFields fields, Dictionary<string, object> existing, string key, string caption,
            string help, bool secret = false, bool addRow = true)
        {
            var input = key == "keyRing" ? new KeyRingInput() : new TextBox();
            ConfigureTextBox(input, caption);
            input.Name = key;
            input.AccessibleDescription = help;
            input.UseSystemPasswordChar = secret;
            ConsoleTheme.SetControlRole(input, ConsoleControlRole.Mono);
            if (!secret && existing != null && existing.TryGetValue(key, out var value))
                input.Text = Convert.ToString(value, CultureInfo.InvariantCulture) ?? "";
            fields.Inputs.Add(key, input);
            input.TextChanged += ClearFeedback;
            if (addRow)
                AddRow(fields.Panel, caption, input);
            return input;
        }

        private void BrowseDirectory(TextBox input)
        {
            if (_busy || !IsLive) return;
            using (var dialog = new RemoteDirectoryDialog(_client, input.Text))
            {
                if (dialog.ShowDialog(this) == DialogResult.OK && IsLive)
                    input.Text = dialog.SelectedPath;
            }
        }

        private void AcceptConfiguration()
        {
            if (_busy || !TryBuild(false, out var payload)) return;
            _payload = payload;
            DialogResult = DialogResult.OK;
        }

        private async Task TestAsync()
        {
            if (_busy || !TryBuild(true, out var payload)) return;
            SetBusy(true);
            SetFeedback("正在测试连接…");
            using (var cancellation = new CancellationTokenSource())
            {
                _probeCancellation = cancellation;
                await ProbeAsync(payload, cancellation.Token);
                _probeCancellation = null;
            }
        }

        private async Task ProbeAsync(Dictionary<string, object> payload, CancellationToken cancellationToken)
        {
            try
            {
                var result = await _client.TestDatasourceAsync(payload, cancellationToken);
                if (!IsLive) return;
                if (result != null && result.healthy)
                {
                    var capacity = result.usableSpaceBytes >= 0 ? " 可用空间：" + PayloadBuilder.FormatBytes(result.usableSpaceBytes) + "。" : "";
                    SetFeedback("连接正常。配置尚未保存。" + capacity);
                }
                else
                    SetFeedback("连接测试未通过。请核对目录权限、服务地址及访问凭据。", true);
            }
            catch (AgentApiException ex)
            {
                if (IsLive)
                    SetFeedback(ApiFailure(ex), true);
            }
            catch (TaskCanceledException)
            {
                if (IsLive)
                    SetFeedback("连接测试超时或已取消，请重试。", true);
            }
            catch (HttpRequestException)
            {
                if (IsLive)
                    SetFeedback("无法连接 Agent，请检查网络和 Agent 的 TLS 设置。", true);
            }
            catch (Exception)
            {
                if (IsLive)
                    SetFeedback("无法完成连接测试，请稍后重试。", true);
            }
            finally
            {
                _busy = false;
                if (IsLive) SetBusy(false);
            }
        }

        private bool TryBuild(bool forTest, out Dictionary<string, object> payload)
        {
            payload = null;
            if (!IsLive || !(_type.SelectedItem is SourceFields fields)) return false;
            if (!forTest && string.IsNullOrWhiteSpace(_name.Text))
                return Invalid(_name, "请输入数据源名称。");

            var config = new Dictionary<string, object>();
            foreach (var pair in fields.Inputs)
                config.Add(pair.Key, pair.Value is CheckBox check ? (object)check.Checked : pair.Value.Text);
            if (fields.Type == "MINIO")
            {
                if (!ValidateUrl(fields.Inputs["endpoint"], true)) return false;
                if (!ValidateUrl(fields.Inputs["publicUrl"], false)) return false;
                if (string.IsNullOrEmpty(_sourceId))
                {
                    if (!HasSecret((string)config["accessKey"])) return Invalid(fields.Inputs["accessKey"], "请输入 Access Key。");
                    if (!HasSecret((string)config["secretKey"])) return Invalid(fields.Inputs["secretKey"], "请输入 Secret Key。");
                }
                if (!ValidateNumber(fields, "connectTimeoutMs", 0, int.MaxValue) ||
                    !ValidateNumber(fields, "writeTimeoutMs", 0, int.MaxValue) ||
                    !ValidateNumber(fields, "readTimeoutMs", 0, int.MaxValue)) return false;
            }
            else if (fields.Type == "REMOTE_AGENT")
            {
                if (string.IsNullOrEmpty(_sourceId) && !HasSecret((string)config["dataToken"]))
                    return Invalid(fields.Inputs["dataToken"], "请输入远端存储节点的数据面 Token。");
                if (!ValidateNumber(fields, "connectTimeoutMs", 0, int.MaxValue) ||
                    !ValidateNumber(fields, "readTimeoutMs", 0, int.MaxValue) ||
                    !ValidateNumber(fields, "writeTimeoutMs", 0, int.MaxValue)) return false;
            }
            else
            {
                var root = fields.Inputs["rootDir"];
                if (string.IsNullOrWhiteSpace(root.Text) || root.Text.IndexOf('\0') >= 0)
                    return Invalid(root, "请输入有效的 Agent 服务器根目录。");
                if (!ValidateNumber(fields, "minFreeSpaceBytes", 0, long.MaxValue) ||
                    !ValidateNumber(fields, "trashRetentionDays", 0, int.MaxValue)) return false;
            }
            if (fields.Type == "LOCAL_ENCRYPTED")
            {
                if (!ValidateNumber(fields, "chunkSizeBytes", 65_536, 4_194_304)) return false;
                if (fields.Inputs["activeKeyId"].Text.Trim().Length > 64)
                    return Invalid(fields.Inputs["activeKeyId"], "活动密钥 ID 最多 64 个字符。");
                if (HasSecret((string)config["masterKey"]) && HasSecret((string)config["masterKeyFile"]))
                    return Invalid(fields.Inputs["masterKeyFile"], "主密钥和主密钥文件不能同时填写。");
            }

            try
            {
                payload = forTest
                    ? PayloadBuilder.BuildTestDatasourcePayload(_sourceId, fields.Type, _readOnly.Checked, config)
                    : PayloadBuilder.BuildSourcePayload(_name.Text, fields.Type, _description.Text, _readOnly.Checked, config,
                        isEditing: !string.IsNullOrEmpty(_sourceId));
                if (fields.Type == "LOCAL_ENCRYPTED" && string.IsNullOrEmpty(_sourceId) && (bool)config["encryptionEnabled"] &&
                    payload.TryGetValue("config", out var result) && result is IDictionary<string, object> merged &&
                    !merged.ContainsKey("masterKey") && !merged.ContainsKey("masterKeyFile") && !merged.ContainsKey("keyRing"))
                {
                    payload = null;
                    return Invalid(fields.Inputs["masterKey"], "启用本地加密时，请填写主密钥、主密钥文件或密钥环。");
                }
                return true;
            }
            catch (ArgumentException ex)
            {
                // PayloadBuilder 的校验错误不会回显输入值或凭据。
                SetFeedback(ex.Message, true);
                if (fields.Inputs.TryGetValue("keyRing", out var ring) && !string.IsNullOrWhiteSpace(ring.Text))
                    ring.Focus();
                return false;
            }
        }

        private bool ValidateNumber(SourceFields fields, string key, long min, long max)
        {
            var input = fields.Inputs[key];
            var text = input.Text.Trim();
            if (text.Length == 0) return true;
            if (long.TryParse(text, NumberStyles.None, CultureInfo.InvariantCulture, out var value) && value >= min && value <= max)
                return true;
            return Invalid(input, input.AccessibleName + "须为 " + min.ToString(CultureInfo.InvariantCulture) + " 到 " +
                max.ToString(CultureInfo.InvariantCulture) + " 之间的整数。");
        }

        private bool ValidateUrl(Control input, bool endpoint)
        {
            var text = input.Text.Trim();
            if (!endpoint && text.Length == 0) return true;
            if (Uri.TryCreate(text, UriKind.Absolute, out var uri) &&
                (uri.Scheme == Uri.UriSchemeHttp || uri.Scheme == Uri.UriSchemeHttps) && uri.Host.Length > 0 &&
                uri.UserInfo.Length == 0 && uri.Query.Length == 0 && uri.Fragment.Length == 0 &&
                text.IndexOf('\\') < 0 && (!endpoint || uri.AbsolutePath == "/")) return true;
            return Invalid(input, endpoint
                ? "请输入 HTTP/HTTPS MinIO 端点，不含路径、账号、查询或片段。"
                : "请输入有效的 HTTP/HTTPS 公开地址，不含账号、查询或片段。");
        }

        private static bool HasSecret(string value)
        {
            foreach (var c in value.Trim())
                if (c != '*' && c != '•' && c != '●') return true;
            return false;
        }

        private static string ApiFailure(AgentApiException ex)
        {
            if (ex.StatusCode == HttpStatusCode.Unauthorized || ex.StatusCode == HttpStatusCode.Forbidden)
                return "Agent 拒绝访问，请检查当前连接的 Token 与权限。";
            if (ex.StatusCode == HttpStatusCode.BadRequest || ex.StatusCode == HttpStatusCode.NotFound || ex.StatusCode == HttpStatusCode.Conflict)
                return "连接测试失败：" + ex.Message;
            return "连接测试失败，Agent 返回 HTTP " + (int)ex.StatusCode + "。";
        }

        private bool IsLive => !_closed && !IsDisposed && !Disposing;

        protected override void OnLoad(EventArgs e)
        {
            base.OnLoad(e);
            Rectangle work = Screen.FromControl(this).WorkingArea;
            MinimumSize = new Size(Math.Min(MinimumSize.Width, work.Width), Math.Min(MinimumSize.Height, work.Height));
            int width = Math.Min(Width, work.Width);
            int height = Math.Min(Height, work.Height);
            int left = Math.Max(work.Left, Math.Min(Left, work.Right - width));
            int top = Math.Max(work.Top, Math.Min(Top, work.Bottom - height));
            Bounds = new Rectangle(left, top, width, height);
        }

        protected override void OnFormClosed(FormClosedEventArgs e)
        {
            _closed = true;
            _probeCancellation?.Cancel();
            base.OnFormClosed(e);
        }

        private void SetBusy(bool value)
        {
            _busy = value;
            _fields.Enabled = _test.Enabled = _accept.Enabled = !value;
            UseWaitCursor = value;
        }

        private bool Invalid(Control input, string message)
        {
            SetFeedback(message, true);
            input.Focus();
            return false;
        }

        private void ClearFeedback(object sender, EventArgs e)
        {
            if (!_busy) SetFeedback("");
        }

        private void SetFeedback(string text, bool error = false)
        {
            ZoneDialogLayout.SetStatusStyle(_feedback, error);
            _feedback.Text = text;
            _feedback.AccessibleDescription = text;
        }

        private static TableLayoutPanel NewFormTable()
        {
            var table = new TableLayoutPanel { AutoSize = true, AutoSizeMode = AutoSizeMode.GrowAndShrink,
                Dock = DockStyle.Top, ColumnCount = 2, Margin = Padding.Empty };
            table.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 171F));
            table.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
            return table;
        }

        private static TextBox NewTextBox(string name)
        {
            var input = new TextBox();
            ConfigureTextBox(input, name);
            return input;
        }

        private static void ConfigureTextBox(TextBox input, string name)
        {
            input.AccessibleName = name;
            input.Dock = DockStyle.Fill;
            input.Margin = new Padding(3, 3, 3, 3);
        }

        private static Button NewButton(string text) => new ConsoleButton { Text = text, AutoSize = true, Padding = new Padding(8, 2, 8, 2), UseVisualStyleBackColor = true };

        private static Label NewHint(string text)
        {
            var hint = new Label { Text = text, AutoSize = true, Dock = DockStyle.Fill, Margin = new Padding(0, 3, 0, 6) };
            ConsoleTheme.SetControlRole(hint, ConsoleControlRole.Muted);
            return hint;
        }

        private static void AddRow(TableLayoutPanel table, string caption, Control input)
        {
            var row = table.RowCount++;
            table.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            if (caption != null)
                table.Controls.Add(new Label { Text = caption, AutoSize = true, Anchor = AnchorStyles.Left, Margin = new Padding(0, 3, 2, 3) }, 0, row);
            table.Controls.Add(input, 1, row);
        }

        private static void AddFullRow(TableLayoutPanel table, Control control)
        {
            var row = table.RowCount++;
            table.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            table.Controls.Add(control, 0, row);
            table.SetColumnSpan(control, 2);
        }
    }
}
