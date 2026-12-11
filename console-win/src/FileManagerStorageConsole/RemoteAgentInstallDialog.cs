using System;
using System.Drawing;
using System.Globalization;
using System.Net;
using System.Runtime.InteropServices;
using System.Threading;
using System.Threading.Tasks;
using System.Windows.Forms;

namespace FileManagerStorageConsole
{
    internal sealed class RemoteAgentInstallDialog : Form
    {
        private readonly RemoteAgentInstaller installer = new RemoteAgentInstaller();
        private readonly bool hasMainNode;
        private readonly bool hasOpenSsh;
        private readonly Func<RemoteAgentInstallResult, string, CancellationToken, Task<string>> apply;

        private readonly TableLayoutPanel optionsPanel = ZoneDialogLayout.Table();
        private readonly TextBox sshTarget = Field("sshTarget", "SSH 用户@主机");
        private readonly TextBox sshPort = Field("sshPort", "SSH 端口", "22");
        private readonly TextBox identityFile = Field("identityFile", "SSH 私钥（可选）");
        private readonly CheckBox sudo = new CheckBox { Text = "使用 sudo（需免交互）", AutoSize = true, Checked = true };
        private readonly ComboBox mode = new ComboBox
        {
            Name = "agentMode", AccessibleName = "Agent 模式", DropDownStyle = ComboBoxStyle.DropDownList
        };
        private readonly TextBox localJar = Field("localJar", "本地 Agent JAR");
        private readonly TextBox jarUrl = Field("jarUrl", "可信内网 JAR 下载地址");
        private readonly TextBox scriptUrl = Field("scriptUrl", "可信内网 HTTPS 安装脚本地址");
        private readonly TextBox bind = Field("bindAddress", "监听地址", "0.0.0.0");
        private readonly TextBox port = Field("agentPort", "监听端口", "19091");
        private readonly TextBox endpointHost = Field("endpointHost", "对外主机名或 IP（可选）");
        private readonly TextBox rootDirectory = Field("rootDirectory", "data 数据根目录", "/srv/file-manager/agent-storage");
        private readonly CheckBox autoApply = new CheckBox
        {
            Name = "autoApply", Text = "安装后自动回填", AccessibleName = "安装后自动回填", AutoSize = true
        };
        private readonly TextBox applyName = Field("applyName", "回填名称");
        private readonly Label modeHint = Hint("");
        private readonly TextBox log = new TextBox
        {
            Name = "installLog", AccessibleName = "安装实时日志", Dock = DockStyle.Fill,
            ReadOnly = true, Multiline = true, ScrollBars = ScrollBars.Vertical, Margin = Padding.Empty
        };
        private readonly Button start = ZoneDialogLayout.Button("开始远程安装");
        private readonly Button copyOffline = ZoneDialogLayout.Button("复制手动命令（离线）");
        private readonly Button copyOnline = ZoneDialogLayout.Button("复制在线命令");
        private readonly Button close = ZoneDialogLayout.Button("关闭");

        private CancellationTokenSource operation;
        private Task cancellation;
        private bool closePending;
        private bool controlMode;
        private string dataBind = "0.0.0.0";
        private string controlBind = "127.0.0.1";

        internal RemoteAgentInstallDialog() : this(false, null) { }

        internal RemoteAgentInstallDialog(bool hasMainNode, Func<RemoteAgentInstallResult, string, CancellationToken, Task<string>> apply)
        {
            this.hasMainNode = hasMainNode;
            this.apply = apply;
            hasOpenSsh = installer.IsAvailable;

            ZoneDialogLayout.Configure(this, "远程安装 Agent", new Size(920, 640), resizable: true);
            MinimumSize = new Size(780, 590);
            start.Name = "startInstall";
            ConsoleTheme.SetButtonRole(start, ConsoleButtonRole.Primary);
            ConsoleTheme.SetControlRole(log, ConsoleControlRole.Mono | ConsoleControlRole.Soft);

            BuildOptions();
            var sshHint = Hint(hasOpenSsh
                ? "自动安装使用 SSH 密钥免交互连接。首次连接，请先用终端核对并登记目标主机指纹。"
                : "未找到 OpenSSH 客户端（ssh.exe、scp.exe）。请安装 OpenSSH 并加入 PATH，再重启控制台；也可复制命令到目标机执行。");
            if (!hasOpenSsh) ConsoleTheme.SetControlRole(sshHint, ConsoleControlRole.Danger);
            var body = ZoneDialogLayout.Table();
            // An implicit AutoSize column grows to the nested table's preferred width, even past the dialog edge.
            body.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            body.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            body.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            body.RowStyles.Add(new RowStyle(SizeType.AutoSize));
            body.RowStyles.Add(new RowStyle(SizeType.Percent, 100));
            body.Controls.Add(optionsPanel, 0, 0);
            body.Controls.Add(sshHint, 0, 1);
            body.Controls.Add(ZoneDialogLayout.Caption("安装实时日志"), 0, 2);
            body.Controls.Add(log, 0, 3);
            ZoneDialogLayout.Mount(this, body, ZoneDialogLayout.Footer(new[] { copyOffline, copyOnline }, close, start));
            ConsoleTheme.ApplyDialog(this);

            CancelButton = close;
            close.DialogResult = DialogResult.None;
            close.Click += (_, __) => Close();
            start.Click += async (_, __) => await InstallAsync();
            copyOnline.Click += (_, __) => CopyManualCommand(online: true);
            copyOffline.Click += (_, __) => CopyManualCommand(online: false);
            mode.SelectedIndexChanged += (_, __) => UpdateMode();
            autoApply.CheckedChanged += (_, __) => UpdateActions();
            scriptUrl.TextChanged += (_, __) => UpdateActions();
            mode.SelectedIndex = 0;
            ResumeLayout(true);
        }

        private void BuildOptions()
        {
            optionsPanel.AutoSize = true;
            optionsPanel.AutoSizeMode = AutoSizeMode.GrowAndShrink;
            optionsPanel.Margin = Padding.Empty;
            optionsPanel.ColumnCount = 4;
            optionsPanel.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            optionsPanel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 68));
            optionsPanel.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            optionsPanel.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 32));
            for (var row = 0; row < 11; row++) optionsPanel.RowStyles.Add(new RowStyle(SizeType.AutoSize));

            mode.Items.AddRange(new object[] { "data", "control" });
            AddField(0, 0, "SSH 用户@主机", sshTarget);
            AddField(0, 2, "SSH 端口", sshPort);
            AddField(1, 0, "SSH 私钥（可选）", WithBrowse(identityFile, "选择 SSH 私钥", "所有文件 (*.*)|*.*"));
            optionsPanel.Controls.Add(sudo, 2, 1);
            optionsPanel.SetColumnSpan(sudo, 2);
            AddField(2, 0, "Agent 模式", mode);
            AddField(2, 2, "监听端口", port);
            AddField(3, 0, "监听地址", bind);
            AddField(3, 2, "对外主机（可选）", endpointHost);
            AddField(4, 0, "data 数据根目录", rootDirectory, 3);
            AddField(5, 0, "本地 Agent JAR", WithBrowse(localJar, "选择本地 Agent JAR", "Agent JAR (*.jar)|*.jar"), 3);
            AddField(6, 0, "内网 JAR URL", jarUrl, 3);
            AddField(7, 0, "内网脚本 HTTPS", scriptUrl, 3);
            optionsPanel.Controls.Add(autoApply, 0, 8);
            optionsPanel.SetColumnSpan(autoApply, 2);
            AddField(8, 2, "回填名称", applyName);
            optionsPanel.Controls.Add(modeHint, 0, 9);
            optionsPanel.SetColumnSpan(modeHint, 4);
            var manualHint = Hint("自动安装在本地 JAR 与内网 JAR URL 中任选一项。脚本 URL 只用于复制在线命令；离线须先在目标机准备 install-agent.sh。");
            optionsPanel.Controls.Add(manualHint, 0, 10);
            optionsPanel.SetColumnSpan(manualHint, 4);
        }

        private void AddField(int row, int column, string caption, Control input, int span = 1)
        {
            optionsPanel.Controls.Add(ZoneDialogLayout.Caption(caption), column, row);
            input.Anchor = AnchorStyles.Left | AnchorStyles.Right;
            optionsPanel.Controls.Add(input, column + 1, row);
            optionsPanel.SetColumnSpan(input, span);
        }

        private static TextBox Field(string name, string accessibleName, string value = "") =>
            new TextBox { Name = name, AccessibleName = accessibleName, Text = value };

        private static Label Hint(string text)
        {
            var hint = ZoneDialogLayout.Caption(text);
            hint.Margin = new Padding(3, 4, 3, 4);
            ConsoleTheme.SetControlRole(hint, ConsoleControlRole.Muted);
            return hint;
        }

        private Control WithBrowse(TextBox input, string title, string filter)
        {
            var row = new TableLayoutPanel { AutoSize = true, ColumnCount = 2, Margin = Padding.Empty };
            row.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100));
            row.ColumnStyles.Add(new ColumnStyle(SizeType.AutoSize));
            input.Anchor = AnchorStyles.Left | AnchorStyles.Right;
            var browse = ZoneDialogLayout.Button("浏览…");
            browse.AccessibleName = title;
            browse.Margin = new Padding(3, 0, 3, 0);
            row.Controls.Add(input, 0, 0);
            row.Controls.Add(browse, 1, 0);
            browse.Click += (_, __) =>
            {
                using (var picker = new OpenFileDialog { Title = title, Filter = filter, CheckFileExists = true, RestoreDirectory = true })
                    if (picker.ShowDialog(this) == DialogResult.OK) input.Text = picker.FileName;
            };
            return row;
        }

        private void UpdateMode()
        {
            var isControl = mode.SelectedIndex == 1;
            if (controlMode != isControl)
            {
                if (controlMode) controlBind = bind.Text;
                else dataBind = bind.Text;
                controlMode = isControl;
                bind.Text = isControl ? controlBind : dataBind;
            }

            rootDirectory.Enabled = !controlMode;
            modeHint.Text = controlMode
                ? "control 连接目标机的同机主服务，仅监听回环；请通过 SSH 转发或可信代理访问。自动回填须填写名称。"
                : "data 的 HTTP 不加密，仅用于可信内网。" + (hasMainNode ? "回填名称留空时使用 SSH 主机名。" : "当前没有在线主节点，仍可安装，但不能自动注册数据源。");
            UpdateActions();
        }

        private void UpdateActions()
        {
            var available = apply != null && (controlMode || hasMainNode);
            if (!available) autoApply.Checked = false;
            autoApply.Enabled = available;
            applyName.Enabled = available && autoApply.Checked;
            var idle = operation == null;
            optionsPanel.Enabled = idle;
            start.Enabled = idle && hasOpenSsh;
            copyOffline.Enabled = idle;
            copyOnline.Enabled = idle && !string.IsNullOrWhiteSpace(scriptUrl.Text);
            close.Text = idle ? "关闭" : "取消并关闭";
        }

        private RemoteAgentInstallOptions ReadOptions(bool forSsh)
        {
            var ssh = sshTarget.Text.Trim();
            var userEnd = ssh.IndexOf('@');
            var validSshPort = TryPort(sshPort.Text, out var sshPortNumber);
            if (forSsh && (userEnd < 1 || userEnd == ssh.Length - 1 || ssh.LastIndexOf('@') != userEnd))
                return Invalid("请输入 SSH 用户@主机，例如 ops@agent.example。", sshTarget);
            if (forSsh && !validSshPort)
                return Invalid("SSH 端口须为 1–65535 之间的整数。", sshPort);
            if (!TryPort(port.Text, out var portNumber))
                return Invalid("监听端口须为 1–65535 之间的整数。", port);

            var jarPath = localJar.Text.Trim();
            var jarAddress = jarUrl.Text.Trim();
            if ((forSsh && jarPath.Length == 0 && jarAddress.Length == 0) || (jarPath.Length != 0 && jarAddress.Length != 0))
                return Invalid("请选择本地 JAR 或填写内网 JAR URL，不要同时使用两种来源。", localJar);

            var bindAddress = bind.Text.Trim();
            if (bindAddress.Length != 0 && (!IPAddress.TryParse(bindAddress, out var address) ||
                (controlMode && !IPAddress.IsLoopback(address))))
                return Invalid(controlMode ? "control 仅允许使用回环监听地址，例如 127.0.0.1 或 ::1。" : "监听地址须为 IP 地址。", bind);
            var dataRoot = controlMode ? "" : rootDirectory.Text.Trim();
            if (dataRoot.Length != 0 && !dataRoot.StartsWith("/", StringComparison.Ordinal))
                return Invalid("数据根目录须为目标机上的 Linux 绝对路径。", rootDirectory);

            return new RemoteAgentInstallOptions
            {
                SshTarget = ssh, SshPort = validSshPort ? sshPortNumber : 22,
                IdentityFile = identityFile.Text.Trim(), Sudo = sudo.Checked,
                Mode = controlMode ? "control" : "data", LocalJarPath = jarPath, JarUrl = jarAddress,
                ScriptUrl = scriptUrl.Text.Trim(), BindAddress = bindAddress, Port = portNumber,
                EndpointHost = endpointHost.Text.Trim(), RootDirectory = dataRoot
            };
        }

        private static bool TryPort(string value, out int number) =>
            int.TryParse(value.Trim(), NumberStyles.None, CultureInfo.InvariantCulture, out number) && number >= 1 && number <= 65535;

        private RemoteAgentInstallOptions Invalid(string message, Control input)
        {
            AppendLog(message);
            input.Focus();
            return null;
        }

        private void CopyManualCommand(bool online)
        {
            var options = ReadOptions(forSsh: false);
            if (options == null) return;
            // 仅用于生成目标机的模板，不把本地 Windows 路径带到命令中。
            if (!string.IsNullOrEmpty(options.LocalJarPath)) options.LocalJarPath = "./" + RemoteAgentInstaller.ManualJarName;
            string command;
            try
            {
                if (!online) options.ScriptUrl = "";
                var commands = RemoteAgentInstaller.BuildManualCommands(options);
                command = online ? commands.Online : commands.Offline;
            }
            catch (Exception)
            {
                AppendLog("生成手动命令失败。请检查内网 URL、监听配置和数据目录。");
                return;
            }
            if (string.IsNullOrWhiteSpace(command))
            {
                AppendLog("没有可复制的手动命令。复制在线命令前须填写可信内网脚本 URL。");
                return;
            }

            var upload = string.IsNullOrWhiteSpace(options.JarUrl)
                ? " 请先将 JAR 上传到目标机当前目录并命名为 " + RemoteAgentInstaller.ManualJarName + "。" : "";
            var instructions = "请在目标机执行。" + (online ? "" : " 目标机当前目录须含 install-agent.sh。") + upload;
            try
            {
                Clipboard.SetText("# " + instructions + "\n" + command);
                AppendLog("已复制" + (online ? "在线" : "离线") + "命令。" + instructions);
            }
            catch (ExternalException)
            {
                AppendLog("复制失败：无法访问剪贴板，请稍后重试。");
            }
            catch (System.Security.SecurityException)
            {
                AppendLog("复制失败：当前环境不允许访问剪贴板。");
            }
        }

        private async Task InstallAsync()
        {
            if (operation != null || !hasOpenSsh) return;
            var options = ReadOptions(forSsh: true);
            if (options == null) return;
            var auto = autoApply.Checked;
            var name = applyName.Text.Trim();
            if (auto && name.Length == 0)
            {
                if (controlMode)
                {
                    Invalid("自动回填 control 主机时，必须填写回填名称。", applyName);
                    return;
                }
                name = options.SshTarget.Substring(options.SshTarget.IndexOf('@') + 1).Trim('[', ']');
            }

            var source = operation = new CancellationTokenSource();
            log.Clear();
            UpdateActions();
            AppendLog("正在连接目标机并安装 Agent…");
            var installed = false;
            try
            {
                IProgress<string> progress = new Progress<string>(message =>
                {
                    if (!IsDisposed && ReferenceEquals(operation, source)) AppendLog(message);
                });
                var result = await Task.Run(() => installer.InstallAsync(options, progress.Report, source.Token));
                installed = true;
                if (closePending) throw new OperationCanceledException(source.Token);
                if (!auto)
                {
                    AppendLog("远程安装成功。未自动回填；请从目标机受权限保护的令牌文件取得凭据并手动配置。");
                    return;
                }
                AppendLog("远程安装成功，正在自动回填…");
                var feedback = await apply(result, name, source.Token);
                AppendLog(string.IsNullOrWhiteSpace(feedback) ? "自动回填未返回状态，请在控制台确认。" : feedback);
            }
            catch (OperationCanceledException) when (closePending || source.IsCancellationRequested)
            {
                AppendLog(installed ? "远程安装成功；自动回填已取消或状态未确认。" : "已取消安装；请在目标机确认实际安装状态。");
            }
            catch (Exception)
            {
                AppendLog(installed
                    ? "远程安装成功，但自动回填失败。可在控制台手动补录，无需重新安装。"
                    : "远程安装失败。请检查 SSH 主机指纹、密钥、sudo 权限、文件来源及上方日志。");
            }
            finally
            {
                if (cancellation != null) await cancellation;
                source.Dispose();
                operation = null;
                cancellation = null;
                if (!IsDisposed)
                {
                    if (closePending) Close();
                    else UpdateActions();
                }
            }
        }

        protected override void OnFormClosing(FormClosingEventArgs e)
        {
            base.OnFormClosing(e);
            if (operation == null) return;
            e.Cancel = true;
            DialogResult = DialogResult.None;
            if (closePending) return;
            closePending = true;
            close.Enabled = false;
            AppendLog("正在取消操作并等待清理…");
            var source = operation;
            cancellation = Task.Run(() =>
            {
                try { source.Cancel(); }
                catch (AggregateException) { /* 等待安装器结束；不回显取消回调中的异常。 */ }
            });
        }

        private void AppendLog(string message)
        {
            if (string.IsNullOrWhiteSpace(message)) return;
            const int maximum = 32000;
            if (message.Length > maximum) message = message.Substring(0, maximum) + "…";
            if (log.TextLength + message.Length > maximum) log.Clear();
            log.AppendText(message + Environment.NewLine);
        }
    }
}
