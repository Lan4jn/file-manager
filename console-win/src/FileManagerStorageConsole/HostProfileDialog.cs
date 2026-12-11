using System;
using System.Drawing;
using System.Security.Cryptography;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    internal sealed class HostProfileDialog : Form
    {
        private readonly HostProfile original;
        private readonly Uri originalOrigin;
        private readonly TextBox nameBox = new TextBox { Dock = DockStyle.Fill, MaxLength = 120 };
        private readonly TextBox urlBox = new TextBox { Dock = DockStyle.Fill, MaxLength = 2048 };
        private readonly TextBox tokenBox = new TextBox { Dock = DockStyle.Fill, UseSystemPasswordChar = true, MaxLength = 4096 };
        private readonly TextBox pinBox = new TextBox { Dock = DockStyle.Fill, ReadOnly = true, TabStop = false };
        private readonly Label status = new Label { Dock = DockStyle.Fill, AutoEllipsis = true };
        private readonly Button reset = new ConsoleButton { Text = "重置证书指纹", AutoSize = true };
        private readonly Button test = new ConsoleButton { Text = "测试连接", AutoSize = true };
        private readonly Button save = new ConsoleButton { Text = "保存", AutoSize = true };
        private readonly Button cancel = new ConsoleButton { Text = "取消", AutoSize = true, DialogResult = DialogResult.Cancel };
        private Uri testedOrigin;
        private string testedPin;
        private bool resetTrust;
        private bool busy;
        private bool closed;
        private CancellationTokenSource testCancellation;
        private bool IsLive => !closed && !IsDisposed && !Disposing;

        internal HostProfile Profile { get; private set; }

        internal HostProfileDialog(HostProfile profile = null)
        {
            original = profile;
            originalOrigin = TryOrigin(profile?.BaseUrl);
            Text = profile == null ? "添加主机档案" : "编辑主机档案";
            ClientSize = new Size(665, 302);
            MinimumSize = new Size(580, 340);
            Font = ConsoleTheme.UiFont;
            SuspendLayout();
            AutoScaleDimensions = new SizeF(96F, 96F);
            AutoScaleMode = AutoScaleMode.Dpi;
            StartPosition = FormStartPosition.CenterParent;
            MinimizeBox = MaximizeBox = ShowInTaskbar = false;
            nameBox.AccessibleName = "档案名称";
            urlBox.AccessibleName = "Agent URL";
            tokenBox.AccessibleName = "管理 Token";
            pinBox.AccessibleName = "已信任证书指纹";
            nameBox.Text = profile?.Name ?? "";
            urlBox.Text = profile?.BaseUrl ?? "https://";

            var fields = new TableLayoutPanel { Dock = DockStyle.Fill, ColumnCount = 2, RowCount = 8 };
            fields.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            fields.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
            for (int i = 0; i < fields.RowCount; i++)
                fields.RowStyles.Add(new RowStyle(i == 7 ? SizeType.Percent : SizeType.AutoSize, i == 7 ? 100F : 0F));

            void AddRow(int row, string title, Control control)
            {
                fields.Controls.Add(new Label { Text = title, AutoSize = true, Anchor = AnchorStyles.Left }, 0, row);
                control.Margin = new Padding(3, 3, 3, 3);
                fields.Controls.Add(control, 1, row);
            }
            void AddNote(int row, string message)
            {
                var note = new Label { AutoSize = true, Text = message, Margin = new Padding(3, 0, 3, 4) };
                ConsoleTheme.SetControlRole(note, ConsoleControlRole.Muted);
                fields.Controls.Add(note, 1, row);
            }
            AddRow(0, "档案名称", nameBox);
            AddRow(1, "Agent URL", urlBox);
            AddNote(2, "填写协议、主机及端口，不含路径；建议使用 HTTPS。");
            AddRow(3, "管理 Token", tokenBox);
            AddNote(4, profile == null ? "Token 仅以当前 Windows 用户的 DPAPI 密文保存。" :
                "同一 Agent 地址留空可保留原 Token；更换地址时必须重新输入。");
            AddRow(5, "信任指纹", pinBox);
            fields.Controls.Add(reset, 1, 6);
            fields.Controls.Add(status, 1, 7);

            ConsoleTheme.SetControlRole(urlBox, ConsoleControlRole.Mono);
            ConsoleTheme.SetControlRole(tokenBox, ConsoleControlRole.Mono);
            ConsoleTheme.SetControlRole(pinBox, ConsoleControlRole.Mono);
            ConsoleTheme.SetControlRole(status, ConsoleControlRole.Muted);
            ConsoleTheme.SetButtonRole(save, ConsoleButtonRole.Primary);
            ZoneDialogLayout.Mount(this, fields, ZoneDialogLayout.Footer(new[] { test }, save, cancel));
            AcceptButton = save;
            CancelButton = cancel;
            urlBox.TextChanged += (_, __) => ShowPin();
            reset.Click += (_, __) => ResetTrust();
            test.Click += async (_, __) => await TestAsync();
            save.Click += (_, __) => SaveDraft();
            ShowPin();
            ConsoleTheme.ApplyDialog(this);
            ResumeLayout(true);
        }

        private static Uri TryOrigin(string value)
        {
            try { return HostProfileStore.NormalizeBaseUrl(value); }
            catch (ArgumentException) { return null; }
            catch (FormatException) { return null; }
        }

        private string EffectivePin(Uri origin)
        {
            if (origin?.Scheme != Uri.UriSchemeHttps) return null;
            if (origin.Equals(testedOrigin)) return testedPin;
            return !resetTrust && origin.Equals(originalOrigin) ? original?.TrustedCertSha256 : null;
        }

        private void ShowPin()
        {
            var origin = TryOrigin(urlBox.Text);
            string pin = EffectivePin(origin);
            pinBox.Text = origin?.Scheme == Uri.UriSchemeHttp ? AgentApiClient.HttpTransportWarning :
                string.IsNullOrEmpty(pin) ? "未固定（使用系统验证或首次确认）" : pin;
            reset.Enabled = !busy && !string.IsNullOrEmpty(pin);
        }

        private void ResetTrust()
        {
            if (MessageBox.Show(this, "重置后下次连接需要重新核对证书。仅在确认 Agent 合法换证后继续。\n" +
                "是否清除这个地址的信任指纹？", "重置信任指纹", MessageBoxButtons.YesNo,
                MessageBoxIcon.Warning, MessageBoxDefaultButton.Button2) != DialogResult.Yes) return;
            if (Equals(TryOrigin(urlBox.Text), originalOrigin)) resetTrust = true;
            testedOrigin = null;
            testedPin = null;
            ShowPin();
            SetStatus("已清除草稿指纹；保存后才会更新主机档案。", false);
        }

        private HostProfile BuildDraft(out string token)
        {
            var origin = HostProfileStore.NormalizeBaseUrl(urlBox.Text);
            var name = nameBox.Text.Trim();
            if (name.Length == 0) throw new ArgumentException("请输入档案名称。");
            var sameOrigin = origin.Equals(originalOrigin);
            var newToken = tokenBox.Text.Trim();
            if (newToken.Length == 0 && (!sameOrigin || string.IsNullOrWhiteSpace(original?.EncryptedToken)))
                throw new ArgumentException("请输入管理 Token。");
            token = newToken.Length > 0 ? newToken : HostProfileStore.DecryptToken(original.EncryptedToken);
            if (token.Length < 32 || token.Length > 4096)
                throw new ArgumentException("管理 Token 长度必须为 32 至 4096 个字符。");
            foreach (char ch in token)
                if (ch < '!' || ch > '~') throw new ArgumentException("管理 Token 不得含空白或非 ASCII 字符。");

            return new HostProfile
            {
                Id = original?.Id ?? Guid.NewGuid().ToString("N"),
                Name = name,
                BaseUrl = origin.GetLeftPart(UriPartial.Authority),
                EncryptedToken = newToken.Length == 0 ? original.EncryptedToken : HostProfileStore.EncryptToken(newToken),
                TrustedCertSha256 = EffectivePin(origin),
                LastConnectedAt = sameOrigin ? original.LastConnectedAt : null
            };
        }

        private void SaveDraft()
        {
            try
            {
                Profile = BuildDraft(out _);
                DialogResult = DialogResult.OK;
            }
            catch (Exception ex) { SetStatus(SafeMessage(ex), true); }
        }

        private async Task TestAsync()
        {
            if (busy || !IsLive) return;
            using (var cancellation = new CancellationTokenSource())
            {
                testCancellation = cancellation;
                SetBusy(true);
                SetStatus("正在连接 Agent…", false);
                try
                {
                    var draft = BuildDraft(out string token);
                    var origin = new Uri(draft.BaseUrl);
                    var validator = origin.Scheme == Uri.UriSchemeHttps ? CertificateUi.Create(this, draft, () => IsLive) : null;
                    using (var client = new AgentApiClient(draft.BaseUrl, token, validator))
                    {
                        var requestToken = cancellation.Token;
                        var info = await Task.Run(() => client.InfoAsync(requestToken), requestToken);
                        if (!IsLive) return;
                        testedOrigin = origin;
                        testedPin = validator?.TrustedFingerprint;
                        SetStatus($"连接成功：{info.hostName} · {info.version} · {info.osName}", false);
                    }
                }
                catch (Exception ex) { if (IsLive) SetStatus(SafeMessage(ex), true); }
                finally
                {
                    testCancellation = null;
                    if (IsLive) SetBusy(false);
                }
            }
        }

        protected override void OnFormClosed(FormClosedEventArgs e)
        {
            closed = true;
            testCancellation?.Cancel();
            base.OnFormClosed(e);
        }

        private void SetBusy(bool value)
        {
            busy = value;
            nameBox.Enabled = urlBox.Enabled = tokenBox.Enabled = test.Enabled = save.Enabled = !value;
            UseWaitCursor = value;
            ShowPin();
        }

        private void SetStatus(string text, bool error)
        {
            ZoneDialogLayout.SetStatusStyle(status, error);
            status.Text = text;
            if (error) MessageBox.Show(this, text, "主机档案", MessageBoxButtons.OK, MessageBoxIcon.Warning);
        }

        private static string SafeMessage(Exception ex)
        {
            if (ex is CryptographicException) return "当前 Windows 用户无法读取档案中的 Token，请重新输入。";
            if (ex is OperationCanceledException) return "连接 Agent 超时，请检查地址和网络。";
            if (ex is System.Net.Http.HttpRequestException) return "无法连接 Agent，请检查地址、网络与证书。";
            return ex.Message;
        }
    }
}
